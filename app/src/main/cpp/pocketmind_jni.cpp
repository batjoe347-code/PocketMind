// PocketMind JNI wrapper around llama.cpp.
// Adapted from llama.cpp's examples/llama.android (lib/src/main/cpp/ai_chat.cpp, MIT License,
// Copyright (c) 2023-2026 The ggml authors). Changes: configurable context size / threads /
// temperature, system-prompt KV cache on disk, history replay, role-aware prompts, clean stop.

#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <sstream>
#include <string>
#include <vector>
#include <unistd.h>

#include "llama.h"
#include "common.h"
#include "chat.h"
#include "sampling.h"
#include "logging.h"

#define JNI_FN(name) Java_app_pocketmind_llm_LlamaNative_##name

constexpr int   OVERFLOW_HEADROOM = 4;
static int      g_batch_size      = 512;   // tuned per device in prepare()

static llama_model               *g_model    = nullptr;
static llama_context             *g_context  = nullptr;
static common_batch               g_batch;
static common_chat_templates_ptr  g_chat_templates;
static common_sampler            *g_sampler  = nullptr;
static int                        g_n_ctx    = 8192;

// ---- conversation state ----------------------------------------------------
static std::vector<common_chat_msg> chat_msgs;
static llama_pos system_prompt_position = 0;
static llama_pos current_position = 0;

// ---- generation state ------------------------------------------------------
static llama_pos stop_generation_position = 0;
static std::string cached_token_chars;
static std::ostringstream assistant_ss;
static bool assistant_open = false;   // an assistant turn is being generated and not yet committed
static bool assistant_hit_eog = false;

static std::string jstr(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

static void reset_long_term_states(bool clear_kv = true) {
    chat_msgs.clear();
    system_prompt_position = 0;
    current_position = 0;
    if (clear_kv && g_context) llama_memory_clear(llama_get_memory(g_context), false);
}

static void reset_short_term_states() {
    stop_generation_position = 0;
    cached_token_chars.clear();
    assistant_ss.str("");
    assistant_ss.clear();
    assistant_open = false;
    assistant_hit_eog = false;
}

// Discard the older half of the tokens after the system prompt (keeps persona intact).
static void shift_context() {
    const int n_discard = (current_position - system_prompt_position) / 2;
    if (n_discard <= 0) return;
    LOGi("shift_context: discarding %d tokens", n_discard);
    auto *mem = llama_get_memory(g_context);
    llama_memory_seq_rm(mem, 0, system_prompt_position, system_prompt_position + n_discard);
    llama_memory_seq_add(mem, 0, system_prompt_position + n_discard, current_position, -n_discard);
    current_position -= n_discard;
}

static bool has_template() {
    return common_chat_templates_was_explicit(g_chat_templates.get());
}

static std::string chat_add_and_format(const std::string &role, const std::string &content, bool add_ass) {
    common_chat_msg msg;
    msg.role = role;
    msg.content = content;
    auto formatted = common_chat_format_single(g_chat_templates.get(), chat_msgs, msg, add_ass, /*use_jinja*/ false);
    chat_msgs.push_back(msg);
    return formatted;
}

static int decode_tokens(const llama_tokens &tokens, bool compute_last_logit) {
    for (int i = 0; i < (int) tokens.size(); i += g_batch_size) {
        const int n = std::min((int) tokens.size() - i, g_batch_size);
        g_batch.clear();
        if (current_position + n >= g_n_ctx - OVERFLOW_HEADROOM) {
            shift_context();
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
    }
    return 0;
}

// Commits the in-progress assistant turn to the chat history. When generation was stopped
// early (no end-of-generation token), an end-of-turn token is decoded so the KV cache stays
// consistent with the chat template.
static void commit_assistant() {
    if (!assistant_open) return;
    if (!assistant_hit_eog) {
        const auto *vocab = llama_model_get_vocab(g_model);
        llama_token end = llama_vocab_eot(vocab);
        if (end == LLAMA_TOKEN_NULL) end = llama_vocab_eos(vocab);
        if (end != LLAMA_TOKEN_NULL) {
            llama_tokens t = {end};
            decode_tokens(t, false);
        }
    }
    if (!cached_token_chars.empty()) {
        assistant_ss << cached_token_chars;
        cached_token_chars.clear();
    }
    chat_add_and_format("assistant", assistant_ss.str(), false);
    assistant_open = false;
}

extern "C" JNIEXPORT void JNICALL
JNI_FN(init)(JNIEnv *env, jobject, jstring nativeLibDir) {
    llama_log_set(pm_android_log_callback, nullptr);
    const std::string dir = jstr(env, nativeLibDir);
    LOGi("Loading ggml backends from %s", dir.c_str());
    ggml_backend_load_all_from_path(dir.c_str());
    llama_backend_init();
}

extern "C" JNIEXPORT jint JNICALL
JNI_FN(load)(JNIEnv *env, jobject, jstring jpath) {
    llama_model_params mp = llama_model_default_params();
    const std::string path = jstr(env, jpath);
    auto *model = llama_model_load_from_file(path.c_str(), mp);
    if (!model) return 1;
    g_model = model;
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
JNI_FN(prepare)(JNIEnv *, jobject, jint nCtx, jint nThreads, jint nBatch, jfloat temperature) {
    if (!g_model) return 1;
    g_batch_size = nBatch >= 32 ? std::min((int) nBatch, 2048) : 512;
    g_n_ctx = nCtx > 0 ? nCtx : 8192;
    const int trained = llama_model_n_ctx_train(g_model);
    if (trained > 0 && g_n_ctx > trained) g_n_ctx = trained;

    int threads = nThreads;
    if (threads <= 0) threads = std::max(2, std::min(4, (int) sysconf(_SC_NPROCESSORS_ONLN) - 2));

    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = g_n_ctx;
    cp.n_batch = g_batch_size;
    cp.n_ubatch = g_batch_size;
    cp.n_threads = threads;
    cp.n_threads_batch = threads;
    g_context = llama_init_from_model(g_model, cp);
    if (!g_context) return 2;

    g_batch = common_batch(g_context);
    g_chat_templates = common_chat_templates_init(g_model, "");
    common_params_sampling sp;
    sp.temp = temperature;
    g_sampler = common_sampler_init(g_model, sp);
    LOGi("prepared: n_ctx=%d threads=%d batch=%d temp=%.2f", g_n_ctx, threads, g_batch_size, temperature);
    return 0;
}

extern "C" JNIEXPORT jstring JNICALL
JNI_FN(systemInfo)(JNIEnv *env, jobject) {
    return env->NewStringUTF(llama_print_system_info());
}

// Processes the system prompt. If cachePath points to a saved KV state for exactly these
// tokens, it is restored instead of recomputed (saves a long prefill on every launch).
extern "C" JNIEXPORT jint JNICALL
JNI_FN(processSystemPrompt)(JNIEnv *env, jobject, jstring jprompt, jstring jcachePath) {
    reset_long_term_states();
    reset_short_term_states();
    common_sampler_reset(g_sampler);

    std::string prompt = jstr(env, jprompt);
    const std::string cache_path = jstr(env, jcachePath);
    const bool tmpl = has_template();
    if (tmpl) prompt = chat_add_and_format("system", prompt, false);

    const auto tokens = common_tokenize(g_context, prompt, tmpl, tmpl);
    if ((int) tokens.size() > g_n_ctx - OVERFLOW_HEADROOM - 256) {
        LOGe("system prompt too long: %d tokens (n_ctx %d)", (int) tokens.size(), g_n_ctx);
        return 1;
    }

    if (!cache_path.empty() && access(cache_path.c_str(), R_OK) == 0) {
        std::vector<llama_token> cached(tokens.size() + 8);
        size_t n_loaded = 0;
        const size_t ok = llama_state_seq_load_file(g_context, cache_path.c_str(), 0,
                                                    cached.data(), cached.size(), &n_loaded);
        if (ok > 0 && n_loaded == tokens.size() &&
            std::equal(tokens.begin(), tokens.end(), cached.begin())) {
            system_prompt_position = current_position = (llama_pos) tokens.size();
            LOGi("system prompt restored from cache (%d tokens)", (int) tokens.size());
            return 0;
        }
        llama_memory_clear(llama_get_memory(g_context), false);
        LOGw("system prompt cache miss; recomputing");
    }

    current_position = 0;
    if (decode_tokens(tokens, false)) return 2;
    system_prompt_position = current_position;

    if (!cache_path.empty()) {
        llama_state_seq_save_file(g_context, cache_path.c_str(), 0, tokens.data(), tokens.size());
    }
    return 0;
}

// Replays one earlier message into the context (no generation). Used when reopening a chat.
extern "C" JNIEXPORT jint JNICALL
JNI_FN(addHistory)(JNIEnv *env, jobject, jstring jrole, jstring jcontent) {
    const std::string role = jstr(env, jrole);
    std::string content = jstr(env, jcontent);
    const bool tmpl = has_template();
    if (tmpl) content = chat_add_and_format(role, content, false);
    const auto tokens = common_tokenize(g_context, content, false, tmpl);
    return decode_tokens(tokens, false) ? 2 : 0;
}

// Adds a prompt from `role` (normally "user"; tool results are sent as user turns wrapped in
// <tool_response>) and prepares generation of up to nPredict tokens.
extern "C" JNIEXPORT jint JNICALL
JNI_FN(processPrompt)(JNIEnv *env, jobject, jstring jrole, jstring jtext, jint nPredict) {
    commit_assistant();
    reset_short_term_states();

    const std::string role = jstr(env, jrole);
    std::string text = jstr(env, jtext);
    const bool tmpl = has_template();
    if (tmpl) text = chat_add_and_format(role, text, true);

    auto tokens = common_tokenize(g_context, text, false, tmpl);
    const int max_tokens = g_n_ctx - OVERFLOW_HEADROOM - system_prompt_position - 64;
    if ((int) tokens.size() > max_tokens && max_tokens > 0) {
        tokens.erase(tokens.begin(), tokens.end() - max_tokens);
    }
    if (decode_tokens(tokens, true)) return 2;

    stop_generation_position = current_position + nPredict;
    assistant_open = true;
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

// Returns the next piece of text, "" while a multi-byte character is incomplete, or null when done.
extern "C" JNIEXPORT jstring JNICALL
JNI_FN(generateNextToken)(JNIEnv *env, jobject) {
    if (!assistant_open) return nullptr;
    if (current_position >= g_n_ctx - OVERFLOW_HEADROOM) shift_context();
    if (current_position >= stop_generation_position) return nullptr;

    const llama_token id = common_sampler_sample(g_sampler, g_context, -1);
    common_sampler_accept(g_sampler, id, true);

    if (llama_vocab_is_eog(llama_model_get_vocab(g_model), id)) {
        // decode the end token so the KV cache contains the full turn
        g_batch.clear();
        g_batch.add(id, current_position, 0, false);
        llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, g_batch.get());
        current_position++;
        assistant_hit_eog = true;
        return nullptr;
    }

    g_batch.clear();
    g_batch.add(id, current_position, 0, true);
    if (llama_process(g_context, LLAMA_PROCESS_TYPE_DECODE, g_batch.get()) != 0) {
        LOGe("decode failed for generated token");
        return nullptr;
    }
    current_position++;

    cached_token_chars += common_token_to_piece(g_context, id);
    if (is_valid_utf8(cached_token_chars.c_str())) {
        jstring out = env->NewStringUTF(cached_token_chars.c_str());
        assistant_ss << cached_token_chars;
        cached_token_chars.clear();
        return out;
    }
    return env->NewStringUTF("");
}

// Ends the current assistant turn (after EOG, the token limit, or the user pressing Stop).
extern "C" JNIEXPORT void JNICALL
JNI_FN(finishTurn)(JNIEnv *, jobject) {
    commit_assistant();
    reset_short_term_states();
}

extern "C" JNIEXPORT jint JNICALL
JNI_FN(contextUsed)(JNIEnv *, jobject) {
    return current_position;
}

extern "C" JNIEXPORT void JNICALL
JNI_FN(unload)(JNIEnv *, jobject) {
    reset_short_term_states();
    if (g_context) reset_long_term_states();
    if (g_sampler) { common_sampler_free(g_sampler); g_sampler = nullptr; }
    g_chat_templates.reset();
    g_batch = common_batch();
    if (g_context) { llama_free(g_context); g_context = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
}

extern "C" JNIEXPORT void JNICALL
JNI_FN(shutdown)(JNIEnv *, jobject) {
    llama_backend_free();
}
