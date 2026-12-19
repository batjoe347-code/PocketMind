# Fine-tuning PocketMind's brain

`PocketMind_LoRA_Colab.ipynb` LoRA fine-tunes Qwen3.5-2B (Unsloth, free Colab T4) on an SFT set built from `/persona` plus tool-call examples in Qwen3.5's native format, merges it and exports GGUF Q4_K_M.

1. Open the notebook in Colab: https://colab.research.google.com/github/batjoe347-code/PocketMind/blob/main/training/PocketMind_LoRA_Colab.ipynb
2. Runtime → Change runtime type → T4 GPU → Run all (≈30–60 min). Optionally upload `extra.jsonl` with your own conversations first.
3. Download the exported `.gguf` and note the size and SHA-256 the last cell prints.
4. Test it: PocketMind → Settings → Brain → Use a custom .gguf file → import.
5. Ship it: host the file publicly (< 2 GB per file), replace the first line of `MODELS:` in `.github/workflows/android.yml` (URL, size, SHA-256), push. CI bundles it into the APK.

The notebook has not been run by the maintainers' assistant; check each cell's output.

## Mega Textbook notebook

`PocketMind_Mega_Textbook_Colab.ipynb` builds a ~8k-row "mega textbook" (open coding, finance, function-calling, maths, chat and Cosmopedia textbook data, each licence listed in the notebook) plus ~1.4k PocketMind rows generated from `/persona` and the real tools in `Tools.kt`, cleans and dedupes it, saves it to `MyDrive/PocketMind/mega_textbook.jsonl`, trains LoRA with checkpoints on Drive (auto-resume, 80-minute time box) and exports `MyDrive/PocketMind/pocketmind-mega-q4_k_m.gguf`.

Open in Colab: https://colab.research.google.com/github/batjoe347-code/PocketMind/blob/main/training/PocketMind_Mega_Textbook_Colab.ipynb

## Mega Brain tracks (5 notebooks)

Five focused textbooks built with the same pipeline as the Supreme Brain (below), one notebook each. Each streams only its track's sources from `supreme_sources.json`, cleans and de-duplicates them, adds ~17% PocketMind info-gathering drills for that track's knowledge sources, trains LoRA (80-minute time box, Drive checkpoints every 50 steps, auto-resume, `EXPORT_ONLY`) and exports `MyDrive/PocketMind/pocketmind-brain<N>-<track>-q4_k_m.gguf`. Default ~8k rows each.

| # | Track | Colab |
|---|---|---|
| 1 | Science, medicine & health | https://colab.research.google.com/github/batjoe347-code/PocketMind/blob/main/training/PocketMind_Mega_Brain_1_Science_Medicine_Health_Colab.ipynb |
| 2 | History, geography, humanities & languages | https://colab.research.google.com/github/batjoe347-code/PocketMind/blob/main/training/PocketMind_Mega_Brain_2_Humanities_Languages_Colab.ipynb |
| 3 | Law, government, business & economics | https://colab.research.google.com/github/batjoe347-code/PocketMind/blob/main/training/PocketMind_Mega_Brain_3_Law_Government_Business_Colab.ipynb |
| 4 | Creative: game design, art, music, writing & sound | https://colab.research.google.com/github/batjoe347-code/PocketMind/blob/main/training/PocketMind_Mega_Brain_4_Creative_Colab.ipynb |
| 5 | Everyday life, practical skills & general reasoning | https://colab.research.google.com/github/batjoe347-code/PocketMind/blob/main/training/PocketMind_Mega_Brain_5_Everyday_Reasoning_Colab.ipynb |

## Supreme Brain

`PocketMind_Supreme_Brain_Colab.ipynb` combines everything into one textbook: all 221 registry sources (148 openly licensed datasets: the Mega Textbook's sources, the five tracks, plus coding, maths, tool calling and reasoning), merged with `mega_textbook.jsonl` and any `brain*_*.jsonl` already on Drive. Optimisation: quality filter (empty/short/over-long/repetitive/refusal/identity-confused rows dropped, reasoning traces stripped), exact de-dup, MinHash/LSH near-duplicate removal, topic (22%) and source caps, ~17% PocketMind rows, shuffle. Saves `MyDrive/PocketMind/supreme_brain.jsonl` and `supreme_stats.json` (sources used, rows per source/topic, duplicates removed). Default 40k rows → ~2,500 steps, so training spans several free Colab sessions: just Run all again each session; it resumes and prints how many sessions are left, then exports `pocketmind-supreme-q4_k_m.gguf`.

Open in Colab: https://colab.research.google.com/github/batjoe347-code/PocketMind/blob/main/training/PocketMind_Supreme_Brain_Colab.ipynb

Files: `supreme_sources.json` (registry: dataset, config, split, topic, track, licence, converter), `supreme_lib.py` (streaming, converters, quality, de-dup, balance, catalog drills), `catalog_drill_specs.py` (lookup drills for every queryable knowledge source), `build_notebooks.py` (regenerates the six notebooks).
