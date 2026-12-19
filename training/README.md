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
