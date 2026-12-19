"""Generates the Mega Brain track notebooks and the Supreme Brain notebook from one template.

    python3 training/build_notebooks.py

Every notebook clones this repo in Colab, reuses the Mega Textbook notebook's PocketMind cells (persona, tools,
identity/tool rows) and training/supreme_lib.py (streaming, cleaning, MinHash de-dup, catalog drills).
"""
import json, os, textwrap
from collections import Counter

HERE = os.path.dirname(os.path.abspath(__file__))
REG = json.load(open(os.path.join(HERE, "supreme_sources.json")))
ENTRIES = REG["sources"]

TRACKS = {
    1: ("Science_Medicine_Health", "Science, Medicine & Health", "science, medicine, health and maths", "science"),
    2: ("Humanities_Languages", "History, Geography, Humanities & Languages", "history, geography, philosophy, mythology, literature, world knowledge and languages", "humanities"),
    3: ("Law_Government_Business", "Law, Government, Business & Economics", "law, government and civics, business, finance, marketing and economics", "law_business"),
    4: ("Creative", "Creative: Game Design, Art, Music, Writing & Sound", "game design, art, music theory, creative writing, poetry, screenwriting and stories", "creative"),
    5: ("Everyday_Reasoning", "Everyday Life, Practical Skills & General Reasoning", "everyday life, practical how-tos, conversation, empathy and general reasoning", "everyday"),
}


def nb_cells(kind, track=None):
    cells = []
    md = lambda s: cells.append({"cell_type": "markdown", "metadata": {}, "source": textwrap.dedent(s).strip("\n")})
    code = lambda s: cells.append({"cell_type": "code", "metadata": {}, "execution_count": None, "outputs": [], "source": textwrap.dedent(s).strip("\n")})
    if kind == "supreme":
        ents = ENTRIES
        title = "PocketMind Supreme Brain"
        slug, tracks_py, target, pm_share = "supreme", "None", 40000, 0.17
        out_name, data_name = "pocketmind-supreme-q4_k_m.gguf", "supreme_brain.jsonl"
        blurb = (f"**One textbook built from {len(ents)} open sources ({len({e['dataset'] for e in ents})} datasets)** across every topic — the Mega Textbook's "
                 "sources, all five Mega Brain tracks, plus coding, maths, tool calling and reasoning — merged, optimised and checked for repetition, then used to fine-tune PocketMind's brain.")
    else:
        ents = [e for e in ENTRIES if e["track"] == track]
        fname, name, desc, slug = TRACKS[track]
        title = f"PocketMind Mega Brain {track}: {name}"
        tracks_py, target, pm_share = f"[{track}]", 8000, 0.17
        out_name, data_name = f"pocketmind-brain{track}-{slug}-q4_k_m.gguf", f"brain{track}_{slug}.jsonl"
        blurb = f"**A focused Mega Brain textbook on {desc}**, built from {len(ents)} open sources ({len({e['dataset'] for e in ents})} datasets), plus PocketMind's own fast info-gathering drills for this track."
    topics = Counter(e["topic"] for e in ents)
    lic = Counter(e["license"] for e in ents)
    table = "\n    ".join(f"| {t} | {n} |" for t, n in topics.most_common())
    md(f'''
    # {title} (Qwen3.5-2B, free Colab T4)

    {blurb}

    **Run:** Runtime → Change runtime type → **T4 GPU**, then Runtime → Run all, and allow Google Drive. Not run by Hark; check each step's output.

    **How it works**
    1. **Streams every source** in `training/supreme_sources.json` (no full downloads, 8 at a time). Each source contributes a small sampled slice, converted to chat format. Every finished source is cached on Drive, so a disconnect resumes where it stopped.
    2. **Optimises the textbook:** drops empty, too-short, over-long, repetitive, refusal ("As an AI language model…") and identity-confused rows (ChatGPT/Claude/Qwen/Llama claims); strips reasoning traces (training uses `enable_thinking=False`); **exact de-dup** on prompt+answer and prompt; **near-duplicate removal** with MinHash/LSH on 5-word shingles; caps any one topic (22% in the Supreme Brain) and any one source; shuffles.
    3. **PocketMind rows (~{int(pm_share*100)}%)**: identity, voice and the app's real tools from the Mega Textbook notebook, plus **drills for every source in `assets/knowledge/catalog.json`**: pick the right source fast, tight `knowledge_search` keywords, two lookups in one turn for two-part questions, one tighter retry then stop, cite `[source, date]`, stop once answered, say what couldn't be checked offline, and point to reference-only sources honestly.
    4. **Trains** a LoRA on Qwen3.5-2B (Unsloth, assistant turns only), **time-boxed to 80 minutes per session**, checkpoints to Drive every 50 steps and **auto-resumes** on the next Run all. It prints how many sessions are left.
    5. **Exports** `MyDrive/PocketMind/{out_name}` (GGUF Q4_K_M + SHA-256) once training finishes. If the runtime dies after training, set `EXPORT_ONLY = True` and Run all.

    **Saved to Drive (`MyDrive/PocketMind/`):** `{data_name}` (the textbook), `{slug}_stats.json` (sources used, rows per source/topic, duplicates removed), `{slug}_parts/`, `{slug}_checkpoints/`, `{slug}_lora_adapter/`, `{out_name}`.

    ## Sources: {len(ents)} entries from {len({e['dataset'] for e in ents})} openly licensed datasets
    Licences verified in bulk on the Hugging Face API on 2026-12-19; only permissive licences kept ({", ".join(f"{k} ×{v}" for k, v in lic.most_common())}). Full list with licence, topic and link: `training/supreme_sources.json`. CC-BY sources need attribution if you redistribute the dataset or model. Some sources are partly model-generated; check upstream terms before commercial redistribution.

    | Topic | Sources |
    |---|---|
    {table}
    ''')
    code('''
    %%capture
    !pip install -q unsloth
    !pip install -q --upgrade "transformers>=4.57" "trl>=0.20" datasets datasketch
    ''')
    code(f'''
    # ---- Settings ----
    NAME = "{slug}"
    TRACKS = {tracks_py}            # None = every source (Supreme Brain); [n] = one Mega Brain track
    TARGET_ROWS = {target}          # rows in the final textbook (after cleaning and de-dup)
    PM_SHARE = {pm_share}            # share of PocketMind rows (identity, tools, info-gathering drills)
    NEAR_DUP = 0.8               # MinHash Jaccard threshold for near-duplicates
    MAX_CHARS = 7000             # ~2k tokens; longer rows are dropped
    MAX_SEQ = 2048
    STREAM_WORKERS = 8           # sources streamed in parallel
    SOURCE_SECONDS = 120         # max time spent sampling one source
    TRAIN_MINUTES = 80           # time box per Colab session; a checkpoint is saved when it stops
    EPOCHS = 1
    LR = 2e-4
    SAVE_STEPS = 50
    REBUILD_DATA = False         # True = rebuild the textbook even if it is on Drive
    EXPORT_ONLY = False          # True = skip training, load the saved adapter and export
    FORCE_EXPORT = False         # True = export even if training has not finished yet
    SEED = 3407

    import os
    from google.colab import drive
    drive.mount('/content/drive')
    DRIVE = '/content/drive/MyDrive/PocketMind'
    DATA_PATH = f'{{DRIVE}}/{data_name}'
    STATS_PATH = f'{{DRIVE}}/{{NAME}}_stats.json'
    PARTS_DIR = f'{{DRIVE}}/{{NAME}}_parts'
    CKPT_DIR = f'{{DRIVE}}/{{NAME}}_checkpoints'
    ADAPTER_DIR = f'{{DRIVE}}/{{NAME}}_lora_adapter'
    GGUF_NAME = '{out_name}'
    os.makedirs(CKPT_DIR, exist_ok=True)
    try:   # optional: a Hugging Face token in Colab secrets (key icon) raises download rate limits
        from google.colab import userdata
        os.environ.setdefault("HF_TOKEN", userdata.get("HF_TOKEN") or "")
    except Exception:
        pass
    print('Drive ready:', DRIVE)
    ''')
    code('''
    # ---- Repo, PocketMind cells from the Mega Textbook notebook, and the shared pipeline ----
    import json, re, random, subprocess, sys
    REPO = "https://github.com/batjoe347-code/PocketMind.git"
    if not os.path.exists("PocketMind"):
        subprocess.run(["git", "clone", "--depth", "1", REPO], check=True)
    else:
        subprocess.run(["git", "-C", "PocketMind", "pull", "-q"], check=False)
    mega = json.load(open("PocketMind/training/PocketMind_Mega_Textbook_Colab.ipynb"))
    mega_code = ["".join(c["source"]) for c in mega["cells"] if c["cell_type"] == "code"]
    def mega_cell(marker): return next(s for s in mega_code if marker in s)
    PM_TARGET = 1400
    exec(mega_cell("def parse_tools"))                  # persona files, the app's real tools, PM_SYS
    exec(mega_cell("rng = random.Random(SEED)\\npm = []"))  # identity / voice / tool-loop rows -> pm_rows
    sys.path.insert(0, "PocketMind/training")
    import importlib, supreme_lib as L; importlib.reload(L)
    exec(mega_cell("def g_opencode"))                   # converters: xml_args, schema_type, hermes_convert
    L.TOOL_HELPERS.update(definition=definition, tool_block=tool_block, call=call, calls=calls, xml_args=xml_args, schema_type=schema_type, hermes_convert=hermes_convert)
    registry = json.load(open("PocketMind/training/supreme_sources.json"))["sources"]
    entries = [e for e in registry if TRACKS is None or e["track"] in TRACKS]
    catalog = json.load(open("PocketMind/app/src/main/assets/knowledge/catalog.json"))["entries"]
    print(len(entries), "sources from", len({e["dataset"] for e in entries}), "datasets;", len(catalog), "knowledge sources to drill")
    ''')
    md("## 1. Build the textbook: stream, clean, de-duplicate, balance, add PocketMind drills")
    code('''
    import math, time
    from collections import Counter
    if os.path.exists(DATA_PATH) and not REBUILD_DATA:
        rows = [json.loads(l) for l in open(DATA_PATH, encoding="utf-8")]
        stats = json.load(open(STATS_PATH)) if os.path.exists(STATS_PATH) else {}
        print("Reusing", DATA_PATH, len(rows), "rows")
    else:
        t0 = time.time()
        target_ext = int(TARGET_ROWS * (1 - PM_SHARE))
        budget = sum(e["rows"] for e in entries)
        scale = max(0.3, min(3.0, 1.35 * target_ext / budget))   # sample a bit more than needed; cleaning and de-dup remove some
        print(f"Streaming {len(entries)} sources (scale {scale:.2f}) ...")
        ext, report = L.stream_all(entries, PARTS_DIR, workers=STREAM_WORKERS, scale=scale, seed=SEED, time_limit=SOURCE_SECONDS, max_chars=MAX_CHARS)
        n_streamed = len(ext)
        # merge earlier PocketMind textbooks on Drive (Mega Textbook + Mega Brain tracks) when present
        merged_files = []
        if TRACKS is None:
            import glob
            for p in [f"{DRIVE}/mega_textbook.jsonl"] + sorted(glob.glob(f"{DRIVE}/brain*_*.jsonl")):
                if os.path.exists(p):
                    extra = [json.loads(l) for l in open(p, encoding="utf-8")]
                    for r in extra:
                        r.setdefault("topic", "pocketmind" if r.get("source") == "pocketmind" else "mega"); r.setdefault("track", 0)
                    ext += [r for r in extra if r.get("source") != "pocketmind"]
                    merged_files.append((os.path.basename(p), len(extra)))
        qdrop = Counter()
        clean = []
        for r in ext:
            why = L.quality(r["messages"], MAX_CHARS, allow_short=True)
            if why: qdrop[why] += 1
            else: clean.append(r)
        clean, exact_d = L.exact_dedupe(clean)
        clean, near_d = L.near_dedupe(clean, threshold=NEAR_DUP)
        n_topics = len({e["topic"] for e in entries})
        topic_cap = 0.22 if TRACKS is None else (1.0 if n_topics <= 2 else 0.5)
        clean, capped = L.balance(clean, max_topic_share=topic_cap, max_source_share=0.03 if TRACKS is None else 0.10, seed=SEED)
        random.Random(SEED).shuffle(clean)
        trimmed = max(0, len(clean) - target_ext)
        clean = clean[:target_ext]
        # PocketMind rows: catalog drills for these tracks + identity/tool rows from the Mega Textbook cell
        H = dict(U=U, call=call, calls=calls, resp=resp, kres=kres, PM_SYS=PM_SYS)
        drills = L.catalog_drills(catalog, H, tracks=TRACKS, reps=8 if TRACKS is None else 6, ref_reps=1, seed=SEED)
        pm_target = int(len(clean) * PM_SHARE / (1 - PM_SHARE))
        base = [dict(r, topic="pocketmind", track=0) for r in pm_rows]
        n_base = min(len(base), max(pm_target - len(drills), pm_target // 4))
        pm_mix = drills + base[:n_base]
        pm_mix, pm_dup = L.exact_dedupe(pm_mix)
        while len(pm_mix) < pm_target and pm_mix:            # top up by repeating (at most ~2x) if short
            pm_mix += pm_mix[: pm_target - len(pm_mix)]
        pm_mix = pm_mix[:pm_target]
        rows = clean + pm_mix
        random.Random(SEED + 1).shuffle(rows)
        with open(DATA_PATH, "w", encoding="utf-8") as f:
            for r in rows: f.write(json.dumps(r, ensure_ascii=False) + "\\n")
        by_src = Counter(r["source"] for r in rows if r["source"] != "pocketmind")
        stats = {"name": NAME, "rows": len(rows), "external_rows": len(clean), "pocketmind_rows": len(pm_mix),
                 "sources_in_registry": len(entries), "sources_used": len(by_src), "datasets_used": len({s.split(":")[0] for s in by_src}),
                 "streamed_rows": n_streamed, "merged_textbooks": merged_files, "quality_dropped": dict(qdrop),
                 "exact_duplicates_removed": exact_d, "near_duplicates_removed": near_d, "capped_for_balance": capped, "trimmed_to_target": trimmed,
                 "rows_per_topic": dict(Counter(r["topic"] for r in rows).most_common()), "rows_per_source": dict(by_src.most_common()),
                 "failed_sources": {k: v.get("error_msg") for k, v in report.items() if v.get("error")}, "minutes": round((time.time() - t0) / 60, 1)}
        json.dump(stats, open(STATS_PATH, "w"), indent=1)
        print("Saved", DATA_PATH)
    if stats:
        print(f"\\n=== {NAME}: {stats['rows']} rows ({stats['external_rows']} textbook + {stats['pocketmind_rows']} PocketMind) ===")
        print(f"sources used: {stats['sources_used']} of {stats['sources_in_registry']} ({stats['datasets_used']} datasets); streamed {stats['streamed_rows']} rows")
        print(f"duplicates removed: {stats['exact_duplicates_removed']} exact + {stats['near_duplicates_removed']} near (MinHash); quality drops: {stats['quality_dropped']}")
        print(f"capped for balance: {stats['capped_for_balance']}; trimmed to target: {stats['trimmed_to_target']}; merged: {stats['merged_textbooks']}")
        print("rows per topic:", stats["rows_per_topic"])
        print("failed sources:", list(stats["failed_sources"]) or "none")
        print("top sources:", list(stats["rows_per_source"].items())[:15])
    ''')
    md("## 2. Load Qwen3.5-2B and add LoRA adapters")
    code('''
    from unsloth import FastLanguageModel
    import glob
    if EXPORT_ONLY and os.path.exists(ADAPTER_DIR):
        model, tokenizer = FastLanguageModel.from_pretrained(ADAPTER_DIR, max_seq_length=MAX_SEQ, load_in_4bit=True)
        print("Loaded saved adapter from", ADAPTER_DIR)
    else:
        model, tokenizer = FastLanguageModel.from_pretrained("unsloth/Qwen3.5-2B", max_seq_length=MAX_SEQ, load_in_4bit=True)
        model = FastLanguageModel.get_peft_model(model, r=16, lora_alpha=32, lora_dropout=0,
            target_modules=["q_proj","k_proj","v_proj","o_proj","gate_proj","up_proj","down_proj"],
            use_gradient_checkpointing="unsloth", random_state=SEED)
    tok = getattr(tokenizer, "tokenizer", tokenizer)
    ''')
    code('''
    from datasets import Dataset
    def to_text(ex):
        return {"text": tokenizer.apply_chat_template(ex["messages"], tokenize=False, add_generation_prompt=False, enable_thinking=False)}
    ds = Dataset.from_list([{"messages": r["messages"]} for r in rows]).map(to_text, remove_columns=["messages"])
    ds = ds.filter(lambda e: len(tok(e["text"]).input_ids) <= MAX_SEQ)
    TOTAL_STEPS = math.ceil(len(ds) * EPOCHS / 16)
    print(len(ds), "rows fit in", MAX_SEQ, "tokens ->", TOTAL_STEPS, "training steps")
    print(ds[0]["text"][:800])
    ''')
    md("## 3. Train (checkpoints to Drive every 50 steps, auto-resume, 80-minute time box)")
    code('''
    from trl import SFTTrainer, SFTConfig
    from transformers import TrainerCallback

    class TimeBox(TrainerCallback):
        def __init__(self, minutes): self.limit, self.t0, self.s0 = minutes * 60, None, 0
        def on_train_begin(self, args, state, control, **kw): self.t0, self.s0 = time.time(), state.global_step
        def on_step_end(self, args, state, control, **kw):
            if time.time() - self.t0 > self.limit:
                print(f"Time box of {TRAIN_MINUTES} min reached at step {state.global_step}; saving and stopping.")
                control.should_save = True; control.should_training_stop = True
            return control

    TRAINING_DONE = False
    if not EXPORT_ONLY:
        timebox = TimeBox(TRAIN_MINUTES)
        trainer = SFTTrainer(model=model, tokenizer=tokenizer, train_dataset=ds, callbacks=[timebox],
            args=SFTConfig(dataset_text_field="text", per_device_train_batch_size=2, gradient_accumulation_steps=8,
                           num_train_epochs=EPOCHS, learning_rate=LR, warmup_steps=30, logging_steps=10, fp16=True,
                           optim="adamw_8bit", lr_scheduler_type="cosine", weight_decay=0.01, seed=SEED,
                           output_dir=CKPT_DIR, save_strategy="steps", save_steps=SAVE_STEPS, save_total_limit=3,
                           report_to="none", max_seq_length=MAX_SEQ))
        try:
            from unsloth.chat_templates import train_on_responses_only
            trainer = train_on_responses_only(trainer, instruction_part="<|im_start|>user\\n", response_part="<|im_start|>assistant\\n")
            print("Training on assistant turns only")
        except Exception as e:
            print("train_on_responses_only unavailable, training on full text:", repr(e))
        ckpts = sorted(glob.glob(f"{CKPT_DIR}/checkpoint-*"), key=lambda p: int(p.rsplit("-", 1)[1]))
        print("Resuming from", ckpts[-1] if ckpts else "scratch")
        trainer.train(resume_from_checkpoint=ckpts[-1] if ckpts else None)
        step, total = trainer.state.global_step, trainer.state.max_steps
        TRAINING_DONE = step >= total
        model.save_pretrained(ADAPTER_DIR); tokenizer.save_pretrained(ADAPTER_DIR)
        done_now = max(1, step - timebox.s0); per_step = (time.time() - timebox.t0) / done_now
        left = max(0, total - step); sessions_left = math.ceil(left * per_step / (TRAIN_MINUTES * 60)) if left else 0
        print(f"Adapter saved to {ADAPTER_DIR}. Step {step} of {total} ({100*step/total:.0f}%), {per_step:.1f} s/step.")
        print("TRAINING FINISHED - exporting below." if TRAINING_DONE else
              f"Not finished: about {sessions_left} more session(s). Next time just Run all again; it resumes from the last checkpoint.")
    ''')
    md("## 4. Quick check (non-fatal)")
    code('''
    try:
        FastLanguageModel.for_inference(model)
        tests = ["Who are you, and do I need credits to use you?", "What are the side effects of ibuprofen?",
                 "Two quick ones: weather in Tokyo tomorrow, and the EUR to USD rate?", "Explain the 'risk vs reward' pattern in game design in two sentences."]
        for t in tests:
            u = "[Now: Sat 2026-12-19 14:00 PST]\\n[Device: Google Pixel 8, 8 GB RAM, 3.1 GB free RAM, 40.2 GB free storage, battery 80%, thermal none, network unmetered]\\n" + t
            msgs = [{"role": "system", "content": PM_SYS}, {"role": "user", "content": u}]
            prompt = tokenizer.apply_chat_template(msgs, add_generation_prompt=True, tokenize=False, enable_thinking=False)
            ids = tok(prompt, return_tensors="pt").input_ids.to("cuda")
            out = model.generate(input_ids=ids, max_new_tokens=160, do_sample=False)
            print("Q:", t); print("A:", tok.decode(out[0][ids.shape[1]:], skip_special_tokens=True).strip()); print("-" * 60)
    except Exception as e:
        print("Quick check skipped (non-fatal):", repr(e))
    ''')
    md("## 5. Merge and export GGUF Q4_K_M to Drive (runs once training has finished)")
    code(f'''
    import shutil, hashlib
    if TRAINING_DONE or EXPORT_ONLY or FORCE_EXPORT:
        model.save_pretrained_gguf("pocketmind-{slug}-gguf", tokenizer, quantization_method="q4_k_m")
        # Unsloth writes the files to "<dir>_gguf/"; look in both
        ggufs = [f for f in glob.glob("pocketmind-{slug}-gguf*/*.gguf") if "mmproj" not in f.lower()]
        src = max(ggufs, key=os.path.getsize)
        dst = f"{{DRIVE}}/{{GGUF_NAME}}"
        shutil.copy(src, dst)
        h = hashlib.sha256()
        with open(dst, "rb") as f:
            for b in iter(lambda: f.read(1 << 24), b""): h.update(b)
        open(f"{{DRIVE}}/{{GGUF_NAME}}.sha256", "w").write(h.hexdigest() + "  " + GGUF_NAME + "\\n")
        print("Saved", dst, os.path.getsize(dst), "bytes"); print("SHA-256", h.hexdigest())
    else:
        print("Training not finished yet, so no export this session. Run all again in a new session to continue.")
    ''')
    md(f'''
    ## 6. Put it into PocketMind
    - **Try it on your phone:** download `{out_name}` from Drive → Settings → Brain → *Use a custom .gguf file*. The LoRA only changes text weights, so the built-in vision projector keeps working.
    - **Ship it in the APK:** share the file (anyone with the link) or upload it, then put its URL, size and SHA-256 in the `MODELS:` line of `.github/workflows/android.yml`.
    - **Retrain or resize:** change `TARGET_ROWS` / `PM_SHARE`, set `REBUILD_DATA = True` (cached sources in `{slug}_parts/` are reused), delete `{slug}_checkpoints/` for a fresh run, and Run all.
    ''')
    return cells


def write(path, cells):
    nb = {"cells": cells, "metadata": {"accelerator": "GPU", "colab": {"provenance": [], "gpuType": "T4"},
          "kernelspec": {"display_name": "Python 3", "name": "python3"}, "language_info": {"name": "python"}}, "nbformat": 4, "nbformat_minor": 0}
    for c in nb["cells"]:
        lines = c["source"].split("\n")
        c["source"] = [l + "\n" for l in lines[:-1]] + [lines[-1]]
    json.dump(nb, open(path, "w"), indent=1, ensure_ascii=False)
    print("wrote", os.path.basename(path), len(cells), "cells")


if __name__ == "__main__":
    for t, (fname, *_rest) in TRACKS.items():
        write(os.path.join(HERE, f"PocketMind_Mega_Brain_{t}_{fname}_Colab.ipynb"), nb_cells("track", t))
    write(os.path.join(HERE, "PocketMind_Supreme_Brain_Colab.ipynb"), nb_cells("supreme"))
