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
        slug, tracks_py, target, pm_share = "supreme", "None", 30000, 0.17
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
    1. **Streams every source** in `training/supreme_sources.json` (no full downloads; 2 at a time, each in its own short-lived process so free Colab's RAM stays bounded, at most 600 rows per source). Each source contributes a small sampled slice, converted to chat format. Every finished source is cached on Drive, so a disconnect resumes where it stopped.
    2. **Optimises the textbook:** drops empty, too-short, over-long, repetitive, refusal ("As an AI language model…") and identity-confused rows (ChatGPT/Claude/Qwen/Llama claims); strips reasoning traces (training uses `enable_thinking=False`); **exact de-dup** on prompt+answer and prompt; **near-duplicate removal** with MinHash/LSH on 5-word shingles; caps any one topic (22% in the Supreme Brain) and any one source; shuffles.
    3. **PocketMind rows (~{int(pm_share*100)}%)**: identity, voice and the app's real tools from the Mega Textbook notebook, plus **drills for every source in `assets/knowledge/catalog.json`**: pick the right source fast, tight `knowledge_search` keywords, two lookups in one turn for two-part questions, one tighter retry then stop, cite `[source, date]`, stop once answered, say what couldn't be checked offline, and point to reference-only sources honestly.
    4. **Trains** a LoRA on Qwen3.5-2B (Unsloth, assistant turns only) **as a background process**, so it keeps going when the tab is idle; time-boxed to 330 minutes per session, checkpoints to Drive every 50 steps and **auto-resumes** on the next Run all. The *Progress* cell shows the step, loss and time left.
    5. **Exports** `MyDrive/PocketMind/{out_name}` (GGUF Q4_K_M + `.sha256`) automatically once training finishes. If the runtime dies after training, set `EXPORT_ONLY = True` and Run all.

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
    MAX_SEQ = 1536               # T4 has 15 GB VRAM and Qwen3.5 trains in float32 here; longer rows are left out
    BATCH = 1                    # rows per GPU step (2 x 2048 tokens ran the T4 out of memory)
    GRAD_ACC = 16                # effective batch = BATCH x GRAD_ACC = 16
    STREAM_WORKERS = 2           # sources streamed at once, each in its own process (keeps RAM bounded on free Colab)
    WORKER_RAM_MB = 1500         # a source process using more RAM than this is stopped (retried once alone with a small buffer)
    MAX_PER_SOURCE = 600         # cap on rows sampled from any one source
    SOURCE_SECONDS = 120         # max time spent sampling one source
    RETRY_FAILED = False         # True = retry sources that failed or were stopped last time
    TRAIN_MINUTES = 330          # time box per Colab session (checkpoints go to Drive every 50 steps anyway, so a disconnect loses little)
    EPOCHS = 1
    LR = 2e-4
    SAVE_STEPS = 50
    REBUILD_DATA = False         # True = rebuild the textbook even if it is on Drive
    EXPORT_ONLY = False          # True = skip training, load the saved adapter and export
    FORCE_EXPORT = False         # True = export even if training has not finished yet
    SEED = 3407

    import os
    os.environ.setdefault("PYTORCH_CUDA_ALLOC_CONF", "expandable_segments:True")   # less VRAM fragmentation on the T4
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
    # Memory-bounded build (free Colab has 12.7 GB RAM): each source streams in its own short-lived process,
    # at most STREAM_WORKERS at a time, straight to Drive ({NAME}_parts/<source>.jsonl); finished sources are skipped
    # on a re-run. Cleaning + de-dup is one streaming pass over the part files (8-byte hashes + MinHash LSH in RAM,
    # rows on local disk), balancing works on (source, topic) pairs, and only the final rows are written out.
    import math, time, gc, glob, resource
    from collections import Counter
    if os.path.exists(DATA_PATH) and not REBUILD_DATA:
        n_rows = L._count_lines(DATA_PATH)
        stats = json.load(open(STATS_PATH)) if os.path.exists(STATS_PATH) else {}
        print("Reusing", DATA_PATH, n_rows, "rows")
    else:
        t0 = time.time()
        target_ext = int(TARGET_ROWS * (1 - PM_SHARE))
        budget = sum(min(MAX_PER_SOURCE, e["rows"]) for e in entries)
        scale = max(0.3, min(3.0, 1.35 * target_ext / budget))   # sample a bit more than needed; cleaning and de-dup remove some
        print(f"Streaming {len(entries)} sources (scale {scale:.2f}, <= {MAX_PER_SOURCE} rows each) ...")
        report = L.stream_all(entries, PARTS_DIR, workers=STREAM_WORKERS, scale=scale, max_per_source=MAX_PER_SOURCE,
                              child_mb=WORKER_RAM_MB, retry_failed=RETRY_FAILED, seed=SEED, time_limit=SOURCE_SECONDS, max_chars=MAX_CHARS)
        peak_stream = report.pop("_peak_stream_mb", None)
        n_streamed = sum(v.get("kept", 0) for v in report.values())
        print(f"Streamed {n_streamed} rows; peak RAM while streaming ~{peak_stream} MB; notebook now {L.rss_mb():.0f} MB")
        # merge earlier PocketMind textbooks on Drive (Mega Textbook + Mega Brain tracks) when present
        merged_files = []
        def all_rows():
            yield from L.iter_parts(entries, PARTS_DIR)
            if TRACKS is None:
                for p in [f"{DRIVE}/mega_textbook.jsonl"] + sorted(glob.glob(f"{DRIVE}/brain*_*.jsonl")):
                    if os.path.exists(p):
                        k = 0
                        for r in L.iter_jsonl(p):
                            k += 1
                            if r.get("source") == "pocketmind": continue
                            r.setdefault("topic", "mega"); r.setdefault("track", 0)
                            yield r
                        merged_files.append((os.path.basename(p), k))
        TMP = f"/tmp/{NAME}_dedup.jsonl"     # local disk, not RAM
        meta, drops = L.dedupe_to_disk(all_rows(), TMP, max_chars=MAX_CHARS, threshold=NEAR_DUP)
        qdrop = {k[8:]: v for k, v in drops.items() if k.startswith("quality_")}
        exact_d, near_d = drops.get("exact", 0), drops.get("near", 0)
        print(f"Clean rows after de-dup: {len(meta)} (exact dups {exact_d}, near dups {near_d}); notebook {L.rss_mb():.0f} MB")
        n_topics = len({e["topic"] for e in entries})
        topic_cap = 0.22 if TRACKS is None else (1.0 if n_topics <= 2 else 0.5)
        keep, capped = L.balance_indices(meta, max_topic_share=topic_cap, max_source_share=0.03 if TRACKS is None else 0.10, seed=SEED)
        trimmed = max(0, len(keep) - target_ext)
        keep = set(keep[:target_ext])
        by_src = Counter(meta[i][0] for i in keep)
        by_topic = Counter(meta[i][1] for i in keep)
        del meta; gc.collect()
        # PocketMind rows: catalog drills for these tracks + identity/tool rows from the Mega Textbook cell
        H = dict(U=U, call=call, calls=calls, resp=resp, kres=kres, PM_SYS=PM_SYS)
        drills = L.catalog_drills(catalog, H, tracks=TRACKS, reps=8 if TRACKS is None else 6, ref_reps=1, seed=SEED)
        pm_target = int(len(keep) * PM_SHARE / (1 - PM_SHARE))
        base = [dict(r, topic="pocketmind", track=0) for r in pm_rows]
        n_base = min(len(base), max(pm_target - len(drills), pm_target // 4))
        pm_mix = drills + base[:n_base]
        pm_mix, pm_dup = L.exact_dedupe(pm_mix)
        while len(pm_mix) < pm_target and pm_mix:            # top up by repeating (at most ~2x) if short
            pm_mix += pm_mix[: pm_target - len(pm_mix)]
        pm_mix = pm_mix[:pm_target]
        # final file: the kept lines as raw strings (~100-200 MB for 40k rows) + PocketMind rows, shuffled
        lines = list(L.select_lines(TMP, keep)) + [json.dumps(r, ensure_ascii=False) for r in pm_mix]
        n_ext, n_pm = len(keep), len(pm_mix)
        del drills, base, pm_mix, keep; gc.collect()
        random.Random(SEED + 1).shuffle(lines)
        with open(DATA_PATH + ".tmp", "w", encoding="utf-8") as f:
            for l in lines: f.write(l + "\\n")
        os.replace(DATA_PATH + ".tmp", DATA_PATH)
        n_rows = len(lines)
        del lines; gc.collect()
        os.remove(TMP)
        peak_nb = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024
        by_topic["pocketmind"] = by_topic.get("pocketmind", 0) + n_pm
        stats = {"name": NAME, "rows": n_rows, "external_rows": n_ext, "pocketmind_rows": n_pm,
                 "sources_in_registry": len(entries), "sources_used": len(by_src), "datasets_used": len({s.split(":")[0] for s in by_src}),
                 "streamed_rows": n_streamed, "merged_textbooks": merged_files, "quality_dropped": qdrop,
                 "exact_duplicates_removed": exact_d, "near_duplicates_removed": near_d, "capped_for_balance": capped, "trimmed_to_target": trimmed,
                 "rows_per_topic": dict(by_topic.most_common()), "rows_per_source": dict(by_src.most_common()),
                 "failed_sources": {k: v.get("error_msg") for k, v in report.items() if v.get("error")},
                 "peak_ram_mb": {"streaming_total": peak_stream, "notebook": round(peak_nb)}, "minutes": round((time.time() - t0) / 60, 1)}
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
        print("peak RAM (MB):", stats.get("peak_ram_mb"))
    gc.collect()
    ''')
    md("## 2. Train in the background (keeps going when the tab is idle), then export GGUF to Drive")
    code('''
    # Training runs as a background process (training/supreme_train.py): a notebook cell running trainer.train()
    # stalled whenever no browser was attached. It checkpoints to Drive every SAVE_STEPS steps, resumes from the newest
    # checkpoint, and once the last step is done it exports the GGUF + SHA-256 to Drive. Re-running this cell is safe.
    import subprocess, psutil, gc
    gc.collect()
    STATUS_PATH = f"{DRIVE}/{NAME}_train_status.json"
    LOG_PATH = f"/content/{NAME}_train.log"
    cfg = dict(NAME=NAME, DATA_PATH=DATA_PATH, DRIVE=DRIVE, CKPT_DIR=CKPT_DIR, ADAPTER_DIR=ADAPTER_DIR, GGUF_NAME=GGUF_NAME,
               STATUS_PATH=STATUS_PATH, MAX_SEQ=MAX_SEQ, BATCH=BATCH, GRAD_ACC=GRAD_ACC, EPOCHS=EPOCHS, LR=LR, SAVE_STEPS=SAVE_STEPS,
               SEED=SEED, TRAIN_MINUTES=TRAIN_MINUTES, EXPORT_ONLY=EXPORT_ONLY, FORCE_EXPORT=FORCE_EXPORT, PM_SYS=PM_SYS)
    json.dump(cfg, open(f"/content/{NAME}_train_cfg.json", "w"))
    running = [p for p in psutil.process_iter(["cmdline"]) if "supreme_train.py" in " ".join(p.info["cmdline"] or [])]
    if os.path.exists(f"{DRIVE}/{GGUF_NAME}") and not (EXPORT_ONLY or FORCE_EXPORT):
        print("Already exported:", f"{DRIVE}/{GGUF_NAME}", os.path.getsize(f"{DRIVE}/{GGUF_NAME}"), "bytes")
    elif running:
        print("Training is already running in the background (pid", running[0].pid, ")")
    else:
        TRAIN_PROC = subprocess.Popen(f"nohup {sys.executable} -u PocketMind/training/supreme_train.py /content/{NAME}_train_cfg.json >> {LOG_PATH} 2>&1 &",
                                      shell=True, cwd="/content")
        print("Started training in the background. Log:", LOG_PATH, "| status on Drive:", STATUS_PATH)
        print("Run the next cell any time to see progress; you can leave this tab.")
    ''')
    md("## 3. Progress (run this cell again any time)")
    code('''
    import time
    time.sleep(20)
    if os.path.exists(STATUS_PATH):
        st = json.load(open(STATUS_PATH))
        st.pop("traceback", None) if st.get("state") != "error" else None
        print(json.dumps({k: v for k, v in st.items() if k != "quick_check"}, indent=1))
    print("--- last log lines ---")
    if os.path.exists(LOG_PATH):
        lines = open(LOG_PATH, encoding="utf-8", errors="replace").read().splitlines()
        print("\\n".join(l[-300:] for l in lines[-15:]))
    else:
        print("no log yet")
    ''')
    md(f'''
    ## 4. Put it into PocketMind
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
