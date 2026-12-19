# Fine-tuning PocketMind's brain

`PocketMind_LoRA_Colab.ipynb` LoRA fine-tunes Qwen3.5-2B (Unsloth, free Colab T4) on an SFT set built from `/persona` plus tool-call examples in Qwen3.5's native format, merges it and exports GGUF Q4_K_M.

1. Open the notebook in Colab: https://colab.research.google.com/github/batjoe347-code/PocketMind/blob/main/training/PocketMind_LoRA_Colab.ipynb
2. Runtime → Change runtime type → T4 GPU → Run all (≈30–60 min). Optionally upload `extra.jsonl` with your own conversations first.
3. Download the exported `.gguf` and note the size and SHA-256 the last cell prints.
4. Test it: PocketMind → Settings → Brain → Use a custom .gguf file → import.
5. Ship it: host the file publicly (< 2 GB per file), replace the first line of `MODELS:` in `.github/workflows/android.yml` (URL, size, SHA-256), push. CI bundles it into the APK.

The notebook has not been run by the maintainers' assistant; check each cell's output.
