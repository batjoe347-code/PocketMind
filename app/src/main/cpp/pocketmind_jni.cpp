// PocketMind JNI wrapper around llama.cpp (+ libmtmd for vision).
// Originally adapted from llama.cpp's examples/llama.android (MIT License, Copyright (c) 2023-2026
// The ggml authors). v0.3.0 changes: Qwen3.5 ChatML formatting with thinking on/off, thinking
// budget + loop breaker, lazy GBNF-constrained tool calls, q8_0 KV cache + flash attention,
// n-gram (prompt-lookup) speculative decoding, persona KV-state save/restore, image input via
// mtmd, a separate bge-small embedder for local RAG, and context-full handling for hybrid
// (recurrent + attention) models that cannot shift their context.

#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <set>
#include <sstream>
#include <string>
#include <vector>
#include <unistd.h>

#include "llama.h"
#include "common.h"
#include "sampling.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#include "logging.h"
#include "utf8.h"

#define JNI_FN(name) Java_app_pocketmind_llm_LlamaNative_##name

constexpr int OVERFLOW_HEADROOM = 8;

// ---- model / context --------------------------------------------------------
static llama_model    *g_model   = nullptr;
static llama_context  *g_context = nullptr;
static mtmd_context   *g_mtmd    = nullptr;
static common_sampler *g_sampler = nullptr;
static common_batch    g_batch;
static std::string     g_mmproj_path;
static int   g_batch_size  = 512;
static int   g_n_ctx       = 8192;
static int   g_threads     = 4;
static float g_temperature = 0.6f;
static std::string g_tool_grammar;     // GBNF for <tool_call> blocks (lazy, triggered by "<tool_call>")
static bool  g_can_shift   = true;     // false for recurrent / hybrid models (Qwen3.5)
static int   g_mtmd_flash  = 1;

// ---- startup progress + abort (read from any thread) ---------------------------------
// g_progress: permille of the current long step (model load, system-prompt prefill), -1 = unknown.
static std::atomic<int>  g_progress{-1};
static std::atomic<bool> g_abort{false};
static bool g_track_progress = false;
static std::string g_sys_info;                // how the last system prompt was set up (Developer info)
static std::vector<llama_token> g_sys_tokens; // tokens of the system prompt held in g_sys_state
static std::vector<uint8_t>     g_sys_state;  // in-RAM snapshot of the context right after the system prompt
constexpr size_t SYS_STATE_RAM_CAP = 160u * 1024u * 1024u;

static long long now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}
static bool abort_cb(void *) { return g_abort.load(); }
static bool load_progress_cb(float p, void *) {
    g_progress.store((int) (p * 1000.0f));
    return !g_abort.load();
}

// ---- speculative (n-gram lookup) ---------------------------------------------
static int   g_draft_max   = 0;        // 0 = off
static int   g_ngram_n     = 3;
static long  g_spec_drafted = 0, g_spec_accepted = 0;
static int   g_turn_drafted = 0, g_turn_accepted = 0;   // adaptive: stop drafting in a turn where drafts keep failing

// ---- speed stats (Developer info) -------------------------------------------------
static int       g_pf_tokens = 0;    // last turn's prompt tokens (prefill)
static long long g_pf_ms = 0;
static int       g_gen_tokens = 0;   // last turn's generated tokens
static long long g_gen_start_ms = 0, g_gen_ms = 0;

// ---- conversation state --------------------------------------------------------
static llama_pos system_prompt_position = 0;
static llama_pos current_position = 0;
static std::vector<llama_token> g_hist;   // tokens in context (text only), for n-gram lookup
static bool g_ctx_full = false;

// ---- generation state -----------------------------------------------------------
static llama_pos   stop_generation_position = 0;
static std::string cached_token_chars;
static bool        assistant_open = false;
static bool        assistant_hit_eog = false;
static llama_token g_pending = LLAMA_TOKEN_NULL;   // sampled but not yet decoded
static bool        g_in_think = false;
static int         g_think_tokens = 0;
static int         g_think_budget = 0;
static std::string g_think_text;
static std::string g_answer_text;
static bool        g_stop_now = false;

// ---- embedder (bge-small) -------------------------------------------------------
static llama_model   *g_emb_model = nullptr;
static llama_context *g_emb_ctx   = nullptr;

static std::string jstr(JNIEnv *env, jstring s) { return pm_jstr(env, s); }

static jstring jutf(JNIEnv *env, const std::string &s) { return pm_utf8(env, s); }

static void reset_long_term_states(bool clear_kv = true) {
    system_prompt_position = 0;
    current_position = 0;
    g_hist.clear();
    g_ctx_full = false;
    if (clear_kv && g_context) llama_memory_clear(llama_get_memory(g_context), false);
}

static void reset_short_term_states() {
    stop_generation_position = 0;
    cached_token_chars.clear();
    assistant_open = false;
    assistant_hit_eog = false;
    g_pending = LLAMA_TOKEN_NULL;
    g_in_think = false;
    g_think_tokens = 0;
    g_think_budget = 0;
    g_think_text.clear();
    g_answer_text.clear();
    g_stop_now = false;
}

// Discards the older half of the tokens after the system prompt (attention-only models).
static bool shift_context() {
    if (!g_can_shift) { g_ctx_full = true; return false; }
    const int n_discard = (current_position - system_prompt_position) / 2;
    if (n_discard <= 0) { g_ctx_full = true; return false; }
    LOGi("shift_context: discarding %d tokens", n_discard);
    auto *mem = llama_get_memory(g_context);
    if (!llama_memory_seq_rm(mem, 0, system_prompt_position, system_prompt_position + n_discard)) { g_ctx_full = true; return false; }
    llama_memory_seq_add(mem, 0, system_prompt_position + n_discard, current_position, -n_discard);
    current_position -= n_discard;
    return true;
}

static int decode_tokens(const llama_tokens &tokens, bool compute_last_logit) {
    for (int i = 0; i < (int) tokens.size(); i += g_batch_size) {
        const int n = std::min((int) tokens.size() - i, g_batch_size);
        g_batch.clear();
        if (current_position + n >= g_n_ctx - OVERFLOW_HEADROOM) {
            if (!shift_context()) return 3;
        }
        for (int j = 0; j < n; j++) {
            const bool want_logit = compute_last_logit && (i + j == (int) tokens.size() - 1);
            g_batch.add(tokens[i + j], current_position + j, 0, want_logit);
        }
        if (llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, g_batch.get()) != 0) {
            LOGe("decode failed");
            return 1;
        }
        current_position += n;
        g_hist.insert(g_hist.end(), tokens.begin() + i, tokens.begin() + i + n);
        if (g_track_progress) g_progress.store((int) ((long long) (i + n) * 1000 / std::max<size_t>(1, tokens.size())));
        if (g_abort.load()) return 1;
    }
    return 0;
}

// ---- Qwen3.5 ChatML -------------------------------------------------------------
// Matches Qwen/Qwen3.5-2B chat_template.jinja: <|im_start|>role\n...<|im_end|>\n; generation
// prompt "<|im_start|>assistant\n" + "<think>\n" (thinking) or "<think>\n\n</think>\n\n" (not).
// Earlier assistant turns are rendered without their thinking.
static std::string chatml(const std::string &role, const std::string &content) {
    return "<|im_start|>" + role + "\n" + content + "<|im_end|>\n";
}
static std::string gen_prompt(bool thinking) {
    return std::string("<|im_start|>assistant\n") + (thinking ? "<think>\n" : "<think>\n\n</think>\n\n");
}

static void free_sampler() { if (g_sampler) { common_sampler_free(g_sampler); g_sampler = nullptr; } }

static void build_sampler(bool with_grammar) {
    free_sampler();
    common_params_sampling sp;
    sp.temp = g_temperature;
    sp.top_k = 20;           // Qwen3.5 card recommends top_k 20, top_p 0.8 (non-thinking) / 0.95 (thinking)
    sp.top_p = 0.9f;
    sp.min_p = 0.0f;
    sp.penalty_present = 0.5f;
    if (with_grammar && !g_tool_grammar.empty()) {
        try {
            const auto *vocab = llama_model_get_vocab(g_model);
            for (const char *w : {"<tool_call>", "</tool_call>"}) {
                auto ids = common_tokenize(vocab, w, false, true);
                if (ids.size() == 1) sp.preserved_tokens.insert(ids[0]);
            }
            sp.grammar = common_grammar(COMMON_GRAMMAR_TYPE_TOOL_CALLS, g_tool_grammar);
            sp.grammar_lazy = true;
            common_sampling_add_grammar_triggers(sp, vocab, {{COMMON_GRAMMAR_TRIGGER_TYPE_WORD, "<tool_call>"}});
            g_sampler = common_sampler_init(g_model, sp);
        } catch (const std::exception &e) {
            LOGe("tool grammar rejected: %s", e.what());
            g_sampler = nullptr;
        }
        if (g_sampler) return;
        LOGw("falling back to unconstrained sampling");
        sp = common_params_sampling();
        sp.temp = g_temperature; sp.top_k = 20; sp.top_p = 0.9f; sp.min_p = 0.0f; sp.penalty_present = 0.5f;
    }
    g_sampler = common_sampler_init(g_model, sp);
}

extern "C" JNIEXPORT void JNICALL
JNI_FN(init)(JNIEnv *env, jobject, jstring nativeLibDir) {
    llama_log_set(pm_android_log_callback, nullptr);
    mtmd_helper_log_set(pm_android_log_callback, nullptr);
    const std::string dir = jstr(env, nativeLibDir);
    LOGi("Loading ggml backends from %s", dir.c_str());
    ggml_backend_load_all_from_path(dir.c_str());
    llama_backend_init();
}

extern "C" JNIEXPORT jint JNICALL
JNI_FN(load)(JNIEnv *env, jobject, jstring jpath, jstring jmmproj) {
    llama_model_params mp = llama_model_default_params();
    mp.progress_callback = load_progress_cb;
    mp.progress_callback_user_data = nullptr;
    const std::string path = jstr(env, jpath);
    g_abort.store(false);
    g_progress.store(0);
    const long long t0 = now_ms();
    auto *model = llama_model_load_from_file(path.c_str(), mp);
    if (!model && !g_abort.load()) {
        // mmap can fail on some phones / file systems: read the weights into RAM instead
        LOGw("model load failed (default mode); retrying without mmap");
        mp.load_mode = LLAMA_LOAD_MODE_NONE;
        model = llama_model_load_from_file(path.c_str(), mp);
    }
    if (!model) return g_abort.load() ? 9 : 1;
    LOGi("model loaded in %lld ms", now_ms() - t0);
    g_model = model;
    g_sys_tokens.clear(); g_sys_state.clear(); g_sys_state.shrink_to_fit();
    g_mmproj_path = jstr(env, jmmproj);
    g_can_shift = !(llama_model_is_recurrent(model) || llama_model_is_hybrid(model));
    return 0;
}

// kvQuant: q8_0 K/V cache (needs flash attention). draftMax: n-gram speculative draft length (0 = off).
extern "C" JNIEXPORT jint JNICALL
JNI_FN(prepare)(JNIEnv *, jobject, jint nCtx, jint nThreads, jint nBatch, jfloat temperature,
                jboolean kvQuant, jboolean flashAttn, jint draftMax) {
    if (!g_model) return 1;
    g_batch_size = nBatch >= 32 ? std::min((int) nBatch, 2048) : 512;
    g_n_ctx = nCtx > 0 ? nCtx : 8192;
    const int trained = llama_model_n_ctx_train(g_model);
    if (trained > 0 && g_n_ctx > trained) g_n_ctx = trained;
    g_temperature = temperature;
    g_draft_max = std::max(0, std::min((int) draftMax, 8));

    int threads = nThreads;
    if (threads <= 0) threads = std::max(2, std::min(4, (int) sysconf(_SC_NPROCESSORS_ONLN) - 2));
    g_threads = threads;

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = g_n_ctx;
    cp.n_batch = g_batch_size;
    cp.n_ubatch = std::min(g_batch_size, 512);   // big logical batch for prompt eval, compute buffer stays small
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    // recurrent-state snapshots let a hybrid model roll back rejected draft tokens
    if (g_draft_max > 0 && !g_can_shift) cp.n_rs_seq = g_draft_max + 1;
    if (flashAttn) cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
    if (kvQuant && flashAttn) { cp.type_k = GGML_TYPE_Q8_0; cp.type_v = GGML_TYPE_Q8_0; }
    g_context = llama_init_from_model(g_model, cp);
    if (!g_context && (kvQuant || flashAttn || cp.n_rs_seq > 0)) {
        LOGw("context with q8_0 KV / flash attention / rollback failed; retrying with defaults");
        cp = llama_context_default_params();
        cp.n_ctx = g_n_ctx; cp.n_batch = g_batch_size; cp.n_ubatch = std::min(g_batch_size, 512);
        cp.n_threads = threads; cp.n_threads_batch = threads;
        g_draft_max = 0;
        g_context = llama_init_from_model(g_model, cp);
    }
    if (!g_context) return 2;

    g_batch = common_batch(g_context);
    build_sampler(true);
    if (!g_sampler) return 3;

    // The vision projector is NOT loaded here: chat comes first. loadVision() loads it later
    // (in the background once the brain is ready, or when the user attaches an image).
    g_mtmd_flash = flashAttn ? 1 : 0;
    llama_set_abort_callback(g_context, abort_cb, nullptr);
    g_sys_tokens.clear(); g_sys_state.clear(); g_sys_state.shrink_to_fit();
    LOGi("prepared: n_ctx=%d threads=%d batch=%d temp=%.2f kvq8=%d fa=%d draft=%d shift=%d vision=%d",
         g_n_ctx, threads, g_batch_size, temperature, (int) kvQuant, (int) flashAttn, g_draft_max, (int) g_can_shift, g_mtmd != nullptr);
    return 0;
}

/** Sets the GBNF grammar used for tool calls (empty = none) and rebuilds the sampler. */
/** Loads the vision projector (mmproj) if it is not loaded yet. 0 = ready, 1 = failed, 2 = none bundled. */
extern "C" JNIEXPORT jint JNICALL
JNI_FN(loadVision)(JNIEnv *, jobject) {
    if (g_mtmd) return 0;
    if (!g_model || g_mmproj_path.empty() || access(g_mmproj_path.c_str(), R_OK) != 0) return 2;
    const long long t0 = now_ms();
    mtmd_context_params mp = mtmd_context_params_default();
    mp.use_gpu = false;
    mp.n_threads = g_threads;
    mp.print_timings = false;
    mp.warmup = false;
    mp.media_marker = mtmd_default_marker();
    mp.flash_attn_type = g_mtmd_flash ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_AUTO;
    g_mtmd = mtmd_init_from_file(g_mmproj_path.c_str(), g_model, mp);
    if (!g_mtmd) { LOGw("vision projector failed to load; images disabled"); return 1; }
    LOGi("vision projector loaded in %lld ms", now_ms() - t0);
    return 0;
}

/** Progress of the current long step in permille (-1 = unknown). Safe from any thread. */
extern "C" JNIEXPORT jint JNICALL
JNI_FN(progress)(JNIEnv *, jobject) { return g_progress.load(); }

/** Asks a running model load / prefill to stop (Retry, timeouts). Safe from any thread. */
extern "C" JNIEXPORT void JNICALL
JNI_FN(requestAbort)(JNIEnv *, jobject, jboolean on) { g_abort.store(on); }

/** How the last system prompt was set up: restored from RAM / file or computed, with timings. */
extern "C" JNIEXPORT jstring JNICALL
JNI_FN(sysPromptInfo)(JNIEnv *env, jobject) { return env->NewStringUTF(g_sys_info.c_str()); }

extern "C" JNIEXPORT jint JNICALL
JNI_FN(setToolGrammar)(JNIEnv *env, jobject, jstring jgbnf) {
    g_tool_grammar = jstr(env, jgbnf);
    if (!g_model) return 0;
    build_sampler(true);
    return g_sampler ? 0 : 1;
}

extern "C" JNIEXPORT void JNICALL
JNI_FN(setThreads)(JNIEnv *, jobject, jint n) {
    if (!g_context || n <= 0) return;
    g_threads = n;
    llama_set_n_threads(g_context, n, n);
}

extern "C" JNIEXPORT jint JNICALL
JNI_FN(setDraftMax)(JNIEnv *, jobject, jint n) {
    // can only be lowered at runtime: rollback snapshots were sized when the context was created
    if (!g_can_shift && g_context && (uint32_t) n + 1 > llama_n_rs_seq(g_context)) return 1;
    g_draft_max = std::max(0, std::min((int) n, 8));
    return 0;
}

extern "C" JNIEXPORT jstring JNICALL
JNI_FN(systemInfo)(JNIEnv *env, jobject) {
    return env->NewStringUTF(llama_print_system_info());
}

extern "C" JNIEXPORT jboolean JNICALL
JNI_FN(visionReady)(JNIEnv *, jobject) {
    return g_mtmd != nullptr && mtmd_support_vision(g_mtmd);
}

// Processes the system prompt. If cachePath holds a saved state for exactly these tokens, it is
// restored instead of recomputed. The Kotlin side changes the path whenever the persona changes.
static void snapshot_system_prompt(const std::vector<llama_token> &tokens) {
    g_sys_tokens.clear(); g_sys_state.clear();
    const size_t n = llama_state_seq_get_size(g_context, 0);
    if (n == 0 || n > SYS_STATE_RAM_CAP) { g_sys_state.shrink_to_fit(); return; }
    g_sys_state.resize(n);
    if (llama_state_seq_get_data(g_context, g_sys_state.data(), n, 0) != n) { g_sys_state.clear(); g_sys_state.shrink_to_fit(); return; }
    g_sys_tokens = tokens;
}

// Processes the system prompt. Fastest first: (1) the in-RAM snapshot taken last time (every new
// chat / turn reset), (2) the state file saved on an earlier launch (keyed by model + settings +
// prompt hash on the Kotlin side, tokens re-checked here), (3) compute it once and save it.
extern "C" JNIEXPORT jint JNICALL
JNI_FN(processSystemPrompt)(JNIEnv *env, jobject, jstring jprompt, jstring jcachePath) {
    reset_long_term_states();
    reset_short_term_states();
    if (g_sampler) common_sampler_reset(g_sampler);
    g_abort.store(false);
    const long long t0 = now_ms();

    const std::string prompt = chatml("system", jstr(env, jprompt));
    const std::string cache_path = jstr(env, jcachePath);
    const auto tokens = common_tokenize(g_context, prompt, false, true);
    if ((int) tokens.size() > g_n_ctx - OVERFLOW_HEADROOM - 512) {
        LOGe("system prompt too long: %d tokens (n_ctx %d)", (int) tokens.size(), g_n_ctx);
        g_sys_info = "system prompt too long for the context";
        return 1;
    }
    char info[200];

    if (!g_sys_state.empty() && g_sys_tokens == tokens) {
        if (llama_state_seq_set_data(g_context, g_sys_state.data(), g_sys_state.size(), 0) > 0) {
            system_prompt_position = current_position = (llama_pos) tokens.size();
            g_hist = tokens;
            snprintf(info, sizeof info, "system prompt: %d tokens restored from RAM in %lld ms", (int) tokens.size(), now_ms() - t0);
            g_sys_info = info;
            return 0;
        }
        llama_memory_clear(llama_get_memory(g_context), false);
        g_sys_tokens.clear(); g_sys_state.clear();
    }

    if (!cache_path.empty() && access(cache_path.c_str(), R_OK) == 0) {
        g_progress.store(-1);
        std::vector<llama_token> cached(tokens.size() + 8);
        size_t n_loaded = 0;
        const size_t ok = llama_state_seq_load_file(g_context, cache_path.c_str(), 0,
                                                    cached.data(), cached.size(), &n_loaded);
        if (ok > 0 && n_loaded == tokens.size() &&
            std::equal(tokens.begin(), tokens.end(), cached.begin())) {
            system_prompt_position = current_position = (llama_pos) tokens.size();
            g_hist = tokens;
            snapshot_system_prompt(tokens);
            snprintf(info, sizeof info, "system prompt: %d tokens restored from saved cache in %lld ms", (int) tokens.size(), now_ms() - t0);
            g_sys_info = info;
            LOGi("%s", info);
            return 0;
        }
        llama_memory_clear(llama_get_memory(g_context), false);
        unlink(cache_path.c_str());
        LOGw("system prompt cache miss; recomputing");
    }

    current_position = 0;
    g_hist.clear();
    g_progress.store(0);
    g_track_progress = true;
    const int rc = decode_tokens(tokens, false);
    g_track_progress = false;
    if (rc) {
        g_sys_info = g_abort.load() ? "system prompt: stopped" : "system prompt: decode failed";
        llama_memory_clear(llama_get_memory(g_context), false);
        current_position = 0; g_hist.clear();
        return g_abort.load() ? 9 : 2;
    }
    system_prompt_position = current_position;
    const long long t_dec = now_ms() - t0;

    bool saved = false;
    if (!cache_path.empty()) {
        const std::string tmp = cache_path + ".tmp";
        saved = llama_state_seq_save_file(g_context, tmp.c_str(), 0, tokens.data(), tokens.size()) > 0 &&
                rename(tmp.c_str(), cache_path.c_str()) == 0;
        if (!saved) unlink(tmp.c_str());
    }
    snapshot_system_prompt(tokens);
    snprintf(info, sizeof info, "system prompt: %d tokens computed in %lld ms (%.1f tok/s); saved for next launch: %s; RAM snapshot: %s",
             (int) tokens.size(), t_dec, t_dec > 0 ? tokens.size() * 1000.0 / t_dec : 0.0, saved ? "yes" : "NO",
             g_sys_state.empty() ? "no" : "yes");
    g_sys_info = info;
    LOGi("%s", info);
    return 0;
}

// Replays one earlier message into the context (no generation). Used when reopening a chat.
extern "C" JNIEXPORT jint JNICALL
JNI_FN(addHistory)(JNIEnv *env, jobject, jstring jrole, jstring jcontent) {
    const std::string role = jstr(env, jrole);
    const auto tokens = common_tokenize(g_context, chatml(role, jstr(env, jcontent)), false, true);
    const int rc = decode_tokens(tokens, false);
    return rc == 3 ? 3 : (rc ? 2 : 0);
}

static int eval_with_images(const std::string &text, JNIEnv *env, jobjectArray images, jintArray widths, jintArray heights) {
    const int n = env->GetArrayLength(images);
    std::vector<int> ws(n), hs(n);
    env->GetIntArrayRegion(widths, 0, n, ws.data());
    env->GetIntArrayRegion(heights, 0, n, hs.data());
    std::vector<mtmd_bitmap *> bitmaps;
    for (int i = 0; i < n; i++) {
        auto arr = (jbyteArray) env->GetObjectArrayElement(images, i);
        const jsize len = env->GetArrayLength(arr);
        if (len != ws[i] * hs[i] * 3) { env->DeleteLocalRef(arr); continue; }
        jbyte *data = env->GetByteArrayElements(arr, nullptr);
        bitmaps.push_back(mtmd_bitmap_init(ws[i], hs[i], reinterpret_cast<const unsigned char *>(data)));
        env->ReleaseByteArrayElements(arr, data, JNI_ABORT);
        env->DeleteLocalRef(arr);
    }
    mtmd_input_text in;
    in.text = text.c_str();
    in.text_len = text.size();
    in.add_special = false;
    in.parse_special = true;
    mtmd_input_chunks *chunks = mtmd_input_chunks_init();
    int rc = mtmd_tokenize(g_mtmd, chunks, &in, (const mtmd_bitmap **) bitmaps.data(), bitmaps.size());
    for (auto *b : bitmaps) mtmd_bitmap_free(b);
    if (rc != 0) { LOGe("mtmd_tokenize failed: %d", rc); mtmd_input_chunks_free(chunks); return 4; }

    const llama_pos need = mtmd_helper_get_n_pos(chunks);
    if (current_position + need >= g_n_ctx - OVERFLOW_HEADROOM - 64) {
        mtmd_input_chunks_free(chunks);
        g_ctx_full = true;
        return 3;
    }
    // keep text tokens for n-gram lookup
    for (size_t i = 0; i < mtmd_input_chunks_size(chunks); i++) {
        const auto *ch = mtmd_input_chunks_get(chunks, i);
        if (mtmd_input_chunk_get_type(ch) == MTMD_INPUT_CHUNK_TYPE_TEXT) {
            size_t nt = 0;
            const llama_token *t = mtmd_input_chunk_get_tokens_text(ch, &nt);
            g_hist.insert(g_hist.end(), t, t + nt);
        }
    }
    llama_pos new_pos = current_position;
    rc = mtmd_helper_eval_chunks(g_mtmd, g_context, chunks, current_position, 0, g_batch_size, true, &new_pos);
    mtmd_input_chunks_free(chunks);
    if (rc != 0) { LOGe("mtmd eval failed: %d", rc); return 2; }
    current_position = new_pos;
    return 0;
}

// Adds a turn from `role` ("user"; tool results are user turns made of <tool_response> blocks),
// optionally with RGB images (marked in the text with <__media__>), and opens the assistant turn.
extern "C" JNIEXPORT jint JNICALL
JNI_FN(processPrompt)(JNIEnv *env, jobject, jstring jrole, jstring jtext, jint nPredict,
                      jboolean thinking, jint thinkBudget,
                      jobjectArray images, jintArray widths, jintArray heights) {
    reset_short_term_states();
    if (g_ctx_full) return 3;
    g_abort.store(false);
    const long long pf_t0 = now_ms();
    const llama_pos pf_p0 = current_position;
    const std::string role = jstr(env, jrole);
    const std::string text = chatml(role, jstr(env, jtext)) + gen_prompt(thinking);

    int rc;
    if (images && env->GetArrayLength(images) > 0 && g_mtmd) {
        rc = eval_with_images(text, env, images, widths, heights);
    } else {
        auto tokens = common_tokenize(g_context, text, false, true);
        if (!g_can_shift && current_position + (int) tokens.size() >= g_n_ctx - OVERFLOW_HEADROOM - 64) {
            g_ctx_full = true;
            return 3;
        }
        rc = decode_tokens(tokens, true);
    }
    if (rc) return rc;
    g_pf_tokens = (int) (current_position - pf_p0);
    g_pf_ms = now_ms() - pf_t0;
    g_gen_tokens = 0; g_gen_ms = 0; g_gen_start_ms = now_ms();
    g_turn_drafted = 0; g_turn_accepted = 0;

    stop_generation_position = current_position + nPredict;
    assistant_open = true;
    g_in_think = thinking;
    g_think_budget = thinkBudget > 0 ? thinkBudget : 1024;
    return 0;
}

static bool is_valid_utf8(const char *s) {
    if (!s) return true;
    const auto *b = (const unsigned char *) s;
    while (*b) {
        int n;
        if ((*b & 0x80) == 0x00) n = 1;
        else if ((*b & 0xE0) == 0xC0) n = 2;
        else if ((*b & 0xF0) == 0xE0) n = 3;
        else if ((*b & 0xF8) == 0xF0) n = 4;
        else return false;
        b++;
        for (int i = 1; i < n; ++i) {
            if ((*b & 0xC0) != 0x80) return false;
            b++;
        }
    }
    return true;
}

// The tail of `s` repeats at least `times` times: a thinking or answer loop.
static bool looping(const std::string &s, size_t tail, int times) {
    if (s.size() < tail * (size_t) times + 64) return false;
    const std::string t = s.substr(s.size() - tail);
    int count = 0;
    for (size_t p = s.find(t); p != std::string::npos; p = s.find(t, p + 1)) {
        if (++count >= times) return true;
    }
    return false;
}

// Prompt-lookup drafting: find the latest earlier occurrence of the last n tokens and propose
// the tokens that followed it. No draft model needed.
static std::vector<llama_token> ngram_draft(const std::vector<llama_token> &h, int n, int max) {
    std::vector<llama_token> out;
    const int sz = (int) h.size();
    if (max <= 0 || sz < n + 1) return out;
    const auto *vocab = llama_model_get_vocab(g_model);
    for (int i = sz - n - 1; i >= 0; --i) {
        bool match = true;
        for (int k = 0; k < n; k++) if (h[i + k] != h[sz - n + k]) { match = false; break; }
        if (!match) continue;
        for (int j = i + n; j < sz - n && (int) out.size() < max; j++) {
            if (llama_vocab_is_eog(vocab, h[j])) break;
            out.push_back(h[j]);
        }
        break;
    }
    return out;
}

// Decodes forced text (used to close a thinking block that ran over budget or looped).
static std::string force_text(const std::string &s) {
    auto toks = common_tokenize(g_context, s, false, true);
    for (auto t : toks) common_sampler_accept(g_sampler, t, true);
    if (decode_tokens(toks, true)) return "";
    return s;
}

static void track_think(const std::string &piece) {
    if (!g_in_think) { g_answer_text += piece; return; }
    g_think_text += piece;
    const size_t end = g_think_text.find("</think>");
    if (end != std::string::npos) {
        g_in_think = false;
        g_answer_text += g_think_text.substr(end + 8);
    }
}

// Returns the next piece of text, "" while a multi-byte character is incomplete, or null when done.
extern "C" JNIEXPORT jstring JNICALL
JNI_FN(generateNextToken)(JNIEnv *env, jobject) {
    if (!assistant_open || g_stop_now || g_ctx_full) return nullptr;
    if (current_position >= stop_generation_position) return nullptr;
    const auto *vocab = llama_model_get_vocab(g_model);

    llama_token id;
    if (g_pending != LLAMA_TOKEN_NULL) { id = g_pending; g_pending = LLAMA_TOKEN_NULL; }
    else {
        id = common_sampler_sample(g_sampler, g_context, -1);
        common_sampler_accept(g_sampler, id, true);
    }

    if (llama_vocab_is_eog(vocab, id)) {
        g_batch.clear();
        g_batch.add(id, current_position, 0, false);
        llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, g_batch.get());
        current_position++;
        g_hist.push_back(id);
        assistant_hit_eog = true;
        return nullptr;
    }

    // n-gram draft without copying the whole history every token; skipped for the rest of a turn
    // once drafts are mostly rejected (each rejected draft costs a wider decode + a state rollback)
    std::vector<llama_token> draft;
    const bool drafting_pays = g_turn_drafted < 24 || g_turn_accepted * 10 >= g_turn_drafted * 4;
    if (g_draft_max > 0 && drafting_pays) {
        g_hist.push_back(id);
        draft = ngram_draft(g_hist, g_ngram_n, g_draft_max);
        g_hist.pop_back();
        if (draft.size() < 2) draft.clear();
    }

    if (current_position + 1 + (int) draft.size() >= g_n_ctx - OVERFLOW_HEADROOM) {
        if (!shift_context()) return nullptr;
    }

    const llama_pos start = current_position;
    g_batch.clear();
    g_batch.add(id, start, 0, true);
    for (size_t k = 0; k < draft.size(); k++) g_batch.add(draft[k], start + 1 + (int) k, 0, true);
    if (llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, g_batch.get()) != 0) {
        LOGe("decode failed for generated token");
        return nullptr;
    }

    std::vector<llama_token> emitted = {id};
    if (draft.empty()) {
        current_position = start + 1;
    } else {
        const auto ids = common_sampler_sample_and_accept_n(g_sampler, g_context, draft);
        const int n_acc = (int) ids.size() - 1;
        g_spec_drafted += (long) draft.size();
        g_spec_accepted += n_acc;
        g_turn_drafted += (int) draft.size();
        g_turn_accepted += n_acc;
        current_position = start + 1 + n_acc;
        if (!llama_memory_seq_rm(llama_get_memory(g_context), 0, current_position, -1)) {
            LOGe("draft rollback failed; speculative decoding switched off");
            g_draft_max = 0;
            g_ctx_full = true;   // state can no longer be trusted: the app re-opens the conversation
        }
        for (int k = 0; k < n_acc; k++) emitted.push_back(draft[k]);
        g_pending = ids.back();
    }
    g_hist.insert(g_hist.end(), emitted.begin(), emitted.end());
    g_gen_tokens += (int) emitted.size();
    g_gen_ms = now_ms() - g_gen_start_ms;

    std::string piece_out;
    for (auto t : emitted) piece_out += common_token_to_piece(g_context, t);
    cached_token_chars += piece_out;
    if (!is_valid_utf8(cached_token_chars.c_str())) return env->NewStringUTF("");
    std::string out = cached_token_chars;
    cached_token_chars.clear();
    track_think(out);

    // thinking budget + loop breaker: close the thinking block and move on to the answer
    if (g_in_think) {
        g_think_tokens += (int) emitted.size();
        if (g_think_tokens >= g_think_budget || looping(g_think_text, 48, 3)) {
            LOGi("closing thinking (%d tokens, loop=%d)", g_think_tokens, (int) (g_think_tokens < g_think_budget));
            g_pending = LLAMA_TOKEN_NULL;
            const std::string forced = force_text("\n\n(Thinking stopped: budget reached or a loop detected. Answering with what is established.)\n</think>\n\n");
            out += forced;
            track_think(forced);
        }
    } else if (looping(g_answer_text, 64, 4)) {
        LOGw("answer is repeating itself; stopping");
        g_stop_now = true;
    }
    return jutf(env, out);
}

// Ends the current assistant turn (after EOG, the token limit, or Stop). A turn stopped early gets
// an end-of-turn token so the context stays consistent with the template.
extern "C" JNIEXPORT void JNICALL
JNI_FN(finishTurn)(JNIEnv *, jobject) {
    if (assistant_open && !assistant_hit_eog && !g_ctx_full && g_context) {
        g_pending = LLAMA_TOKEN_NULL;
        auto toks = common_tokenize(g_context, "<|im_end|>\n", false, true);
        decode_tokens(toks, false);
    }
    reset_short_term_states();
}

extern "C" JNIEXPORT jint JNICALL
JNI_FN(contextUsed)(JNIEnv *, jobject) { return current_position; }

extern "C" JNIEXPORT jboolean JNICALL
JNI_FN(contextFull)(JNIEnv *, jobject) { return g_ctx_full; }

/** Last turn: prefill and decode speed. */
extern "C" JNIEXPORT jstring JNICALL
JNI_FN(perfStats)(JNIEnv *env, jobject) {
    char buf[200];
    snprintf(buf, sizeof buf, "prefill %d tok in %lld ms (%.1f tok/s); decode %d tok in %lld ms (%.1f tok/s); threads %d, batch %d",
             g_pf_tokens, g_pf_ms, g_pf_ms > 0 ? g_pf_tokens * 1000.0 / g_pf_ms : 0.0,
             g_gen_tokens, g_gen_ms, g_gen_ms > 0 ? g_gen_tokens * 1000.0 / g_gen_ms : 0.0, g_threads, g_batch_size);
    return env->NewStringUTF(buf);
}

/** Last turn's decode speed in tokens/s (0 when unknown). */
extern "C" JNIEXPORT jdouble JNICALL
JNI_FN(decodeTps)(JNIEnv *, jobject) { return g_gen_ms > 0 ? g_gen_tokens * 1000.0 / g_gen_ms : 0.0; }

extern "C" JNIEXPORT jstring JNICALL
JNI_FN(specStats)(JNIEnv *env, jobject) {
    char buf[96];
    snprintf(buf, sizeof buf, "draft=%d drafted=%ld accepted=%ld", g_draft_max, g_spec_drafted, g_spec_accepted);
    return env->NewStringUTF(buf);
}

extern "C" JNIEXPORT void JNICALL
JNI_FN(unload)(JNIEnv *, jobject) {
    reset_short_term_states();
    if (g_context) reset_long_term_states();
    free_sampler();
    g_batch = common_batch();
    if (g_mtmd) { mtmd_free(g_mtmd); g_mtmd = nullptr; }
    g_sys_tokens.clear(); g_sys_state.clear(); g_sys_state.shrink_to_fit();
    if (g_context) { llama_free(g_context); g_context = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
}

// ---------------------------------------------------------------------------------
// Embedder (bge-small-en-v1.5): mean/CLS pooling as stored in the GGUF, L2-normalised.
// ---------------------------------------------------------------------------------

extern "C" JNIEXPORT jint JNICALL
JNI_FN(loadEmbedder)(JNIEnv *env, jobject, jstring jpath, jint nThreads) {
    if (g_emb_ctx) return 0;
    const std::string path = jstr(env, jpath);
    llama_model_params mp = llama_model_default_params();
    g_emb_model = llama_model_load_from_file(path.c_str(), mp);
    if (!g_emb_model) return 1;
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = 512; cp.n_batch = 512; cp.n_ubatch = 512;
    cp.n_threads = std::max(1, (int) nThreads); cp.n_threads_batch = cp.n_threads;
    cp.embeddings = true;
    g_emb_ctx = llama_init_from_model(g_emb_model, cp);
    if (!g_emb_ctx) { llama_model_free(g_emb_model); g_emb_model = nullptr; return 2; }
    return 0;
}

extern "C" JNIEXPORT jfloatArray JNICALL
JNI_FN(embed)(JNIEnv *env, jobject, jstring jtext) {
    if (!g_emb_ctx) return nullptr;
    auto toks = common_tokenize(g_emb_ctx, jstr(env, jtext), true, false);
    if (toks.size() > 510) toks.resize(510);
    if (toks.empty()) return nullptr;
    if (auto *mem = llama_get_memory(g_emb_ctx)) llama_memory_clear(mem, true);
    common_batch b(g_emb_ctx);
    for (size_t i = 0; i < toks.size(); i++) b.add(toks[i], (llama_pos) i, 0, true);
    if (llama_process(g_emb_ctx, LLAMA_PROCESS_TYPE_DECODE, b.get()) < 0) return nullptr;
    const int n_embd = llama_model_n_embd(g_emb_model);
    const float *e = llama_get_embeddings_seq(g_emb_ctx, 0);
    if (!e) e = llama_get_embeddings_ith(g_emb_ctx, 0);
    if (!e) return nullptr;
    std::vector<float> v(e, e + n_embd);
    double norm = 0; for (float x : v) norm += (double) x * x;
    norm = std::sqrt(norm); if (norm > 0) for (float &x : v) x = (float) (x / norm);
    jfloatArray out = env->NewFloatArray(n_embd);
    env->SetFloatArrayRegion(out, 0, n_embd, v.data());
    return out;
}

extern "C" JNIEXPORT void JNICALL
JNI_FN(unloadEmbedder)(JNIEnv *, jobject) {
    if (g_emb_ctx) { llama_free(g_emb_ctx); g_emb_ctx = nullptr; }
    if (g_emb_model) { llama_model_free(g_emb_model); g_emb_model = nullptr; }
}

extern "C" JNIEXPORT void JNICALL
JNI_FN(shutdown)(JNIEnv *, jobject) {
    llama_backend_free();
}
