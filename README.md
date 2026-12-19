# PocketMind

An AI that lives entirely on your Android phone. PocketMind's brain is **built into the app**: nothing to download, no account, **no credits and no API keys**, and your conversations never go to an AI provider. It runs on-device with [llama.cpp](https://github.com/ggml-org/llama.cpp). It has a persistent persona (the files in [`/persona`](persona)), an encrypted memory you can edit, and tools for looking things up when you're online.

> Status: **v0.3.0 "brain overhaul"** (pre-release). New brain (Qwen3.5-2B with vision), faster engine, unified knowledge search, local RAG, connectors (MCP), minimal UI. See [what's implemented and what's still a stub](#v030-status).

## Install

1. On your phone, open **[Releases](https://github.com/batjoe347-code/PocketMind/releases)** and download `PocketMind-v0.3.0-debug.apk` (about **1.7 GB**: the brain, its vision projector and a small search embedder are inside it). Every build is also an artifact on its run in the [Actions](https://github.com/batjoe347-code/PocketMind/actions) tab.
2. Open the file. If Android asks, allow "Install unknown apps" for your browser or file manager.
3. On first launch PocketMind shows **"Setting up PocketMind's brain…"** while it unpacks the models into private storage (once). This needs about **2.2 GB of free storage**.
4. Chat. The first load processes the persona; after that the processed persona is saved on the phone and loads quickly.

This is a debug-signed build; Android may warn that it comes from an unknown developer.

### Brain packs (for files over 2 GB)

GitHub release files must be under 2 GB. v0.3.0 fits in one APK, but future add-ons (the 0.8B "second brain", offline knowledge packs, an image generator) will ship as **packs**: a `NAME.manifest.json` plus `NAME.part1`, `NAME.part2`, … each under 2 GB, attached to the same release. Download all of them (e.g. to Downloads), then pick them together in PocketMind; it checks every part's SHA-256, joins them into its private storage, verifies the whole file and works offline from then on. Packs are made with `scripts/packs/split_pack.py` (installer: `app/src/main/java/app/pocketmind/packs/PackInstaller.kt`; no pack is published yet and the pack picker UI comes with the first pack).

## Supported phones

| | Minimum | Recommended |
|---|---|---|
| Android | 8.0 (API 26) | 12+ |
| CPU | 64-bit ARM (arm64-v8a) | ARMv8.2+ with dotprod / i8mm |
| RAM | 4 GB | 8 GB+ |
| Free storage | ~2.2 GB (first launch) | 4 GB+ |

The app tunes itself from RAM, CPU, heat and battery:

| Tier | RAM | Context | Speculative decoding | Thinking budget | Video frames |
|---|---|---|---|---|---|
| light | < 5.5 GB | 8k | off | 256 (only when asked) | 4 |
| standard | 6–8 GB | 16k | 4 draft tokens | 768 | 16 |
| strong | ≥ 11 GB | 32k | 6 draft tokens | 1536 | 32 |

When the phone is hot or the battery is under 20% (not charging), PocketMind uses fewer threads, skips thinking unless you ask, samples fewer frames and skips the self-check.

## What's inside

- **Brain**: [Qwen3.5-2B](https://huggingface.co/Qwen/Qwen3.5-2B) (Apache-2.0) Q4_K_M + its vision projector (Q8_0), via llama.cpp v1.2.0 with libmtmd. Qwen3.5's own chat template (ChatML with `<think>`), thinking mode with a token budget and a loop breaker; old thinking is stripped from history.
- **Engine**: q8_0 KV cache + flash attention; n-gram (prompt-lookup) speculative decoding; persona KV state saved to disk (`llama_state_seq_save_file`) and rebuilt whenever the persona or tool list changes; context-full handling for Qwen3.5's hybrid (recurrent + attention) layers.
- **Tools**: Qwen3.5's native `<tool_call><function=…><parameter=…>` format, enforced by a lazy GBNF grammar built from the tool list. A ReAct loop runs several calls in parallel, with a budget of 3 lookups per question, then (on standard/strong phones) one verification pass on sourced answers.
- **PocketMind Knowledge** (`knowledge_search`): one tool over a bundled catalog (`app/src/main/assets/knowledge/catalog.json`) of 14 built-in sources + 74 keyless JSON APIs across science, medicine, law/government, economics, weather, geography, history, books, music, film, art, space, language, code and security, plus 832 reference-only pointers seeded from [public-apis](https://github.com/public-apis/public-apis). A router picks the 3–6 best entries per question (topic match + bge-small similarity), queries them in parallel with timeouts and caching, merges and ranks results, and returns them with `[n] source, date` citations. Sources failing 3 times in a row pause for 24 h. Re-validate with `scripts/knowledge/validate_catalog.py` or the *Validate knowledge catalog* workflow.
- **Memory**: MemGPT-style tiers (core boot set + pinned memories, recall over past chats, archival memories/documents) with relevance → importance → recency scoring, over SQLite FTS5 + sqlite-vec + bge-small-en-v1.5 embeddings. Memory is encrypted at rest (Android Keystore); export/import is password-encrypted (AES-256-GCM, PBKDF2).
- **Vision**: attach a photo, a camera shot, a video (1 fps candidates, scene changes kept, capped by tier, each frame timestamped) or a PDF (pages rendered with PdfRenderer and read by the model).
- **Connectors**: Settings → Connectors searches the official [MCP Registry](https://registry.modelcontextprotocol.io) and connects remote MCP servers (Streamable HTTP or SSE). Their tools join the tool loop. Local stdio servers show as "desktop-only". Sign-in by pasting your own access token for that service (stored in EncryptedSharedPreferences); OAuth sign-in is next.
- **UI**: just Chat (with a subtle status dot). Settings holds Brain, Memory, Connectors, Device, **Developer info** (working memory %, exact token counts on tap/long-press, tokens/s, threads, model files, KV cache, speculation, catalog health, log) and About.
- **Persona v7**: only Part A of CORE, SOUL and PERSONALITY (Runtime Card) and the MEMORY boot set are in the system prompt; Part B sections are read with `persona_section` and indexed for `memory_search`.

## v0.4.0 status

| Item | Status |
|---|---|
| Secret self-edit mode: three-finger touch opens a hidden builder chat | done |
| In-app GitHub sign-in (Device Flow with your own OAuth App client ID, or your own fine-grained token); token in Keystore-encrypted prefs only | done |
| On-device brain reads repo files, proposes search/replace edits, shows them; approve → new branch + draft PR; second approve → merge; check CI; offer the new APK | done (a 2B brain writes simple code; keep requests small and name the file) |
| Money: live stock/ETF/index quotes + price history (Yahoo Finance public endpoints), company profiles, SEC EDGAR filings + XBRL earnings, market news | done; free quotes can be ~15 min delayed. SEC endpoints could not be reached from the build sandbox, so they are unverified |
| Crypto prices, market data and charts (CoinGecko public API) + crypto news (CoinDesk, Cointelegraph RSS) | done (information only; no trading, wallets or transactions) |
| Money questions always reach the live market sources; answers reused for about 1 minute | done |
| Price charts drawn in the chat | done |
| Web file download with a safety scan before saving (CIRCL hashlookup + Team Cymru malware hash registry, magic-byte type check, risky extensions, double extensions, EICAR, ZIP contents), user chooses Save or Discard | done (`download_file` tool + Settings → Files). abuse.ch exports now need a key, so they are not used |
| Personal folder index (SAF folder picker → docs_search) | done |
| Voice input: Whisper base (int8 ONNX, multilingual) via sherpa-onnx, mic button in the chat | done (bundled, ~160 MB; sherpa-onnx's Whisper build is int8 ONNX rather than whisper.cpp's q5_1) |
| Spoken replies (Piper voices via sherpa-onnx) + hands-free mode | **stub**: Piper voices need a phonemizer and espeak-ng is GPL; waits for a licence-clean lexicon setup |
| MCP OAuth 2.1 sign-in | **stub** (token sign-in only) |
| Offline ZIM search | **stub** (import/list only) |
| Live CameraX mode | **stub** (single snapshot) |
| Creative suite (SFX/music, 3D, sprites) and on-device image generator (stable-diffusion.cpp) | **not started** (planned as split packs) |

Nothing in v0.4.0 has been tested on a phone yet.

## v0.3.0 status

| Item | Status |
|---|---|
| Persona v7, Part A loading, Part B via `persona_section`, tool names mapped | done |
| Qwen3.5-2B + mmproj Q8_0 bundled, Qwen3.5 template, thinking budget + loop breaker | done |
| GBNF tool calls, KV state cache, q8_0 KV + FA, n-gram speculation, ReAct loop + router + parallel cached lookups, verify pass | done |
| Local RAG (FTS5 + sqlite-vec + bge-small), memory tiers, device/thermal/battery tuning | done |
| Vision: images, camera snapshot, video frames, PDF pages | done |
| Exact-math `calculator` (safe BigDecimal evaluator) | done |
| Offline translation | done (via the model; "Translate to English" in the attach menu) |
| Encrypted memory + encrypted export/import | done |
| Unified `knowledge_search` + catalog + health; Sources screen removed | done |
| Connectors (MCP registry search, remote servers, token sign-in) | done; **OAuth 2.1 sign-in: TODO** |
| Pack split/join mechanism | done (installer + script); pack picker UI comes with the first pack |
| Live camera mode (continuous CameraX) | **stub**: single camera snapshot only |
| Offline ZIM packs | **stub**: import/list only, search not yet (needs a ZIM reader) |
| Personal folder index (SAF folders) | **stub**: single text documents only |
| Overnight self-reflection job | **TODO** (WorkManager) |
| Hands-free voice (whisper.cpp, Silero VAD, sherpa-onnx TTS, wake word) | **stub** (interfaces in `voice/Voice.kt`) |
| Two-brain router with Qwen3.5-0.8B | **stub** setting (would exceed 2 GB; will ship as a pack) |
| On-device image generator | **not started** |

## Fine-tuning (optional)

[`training/PocketMind_LoRA_Colab.ipynb`](training/) fine-tunes Qwen3.5-2B with LoRA on a free Colab T4 (Unsloth), from the persona files plus tool-call examples, merges it and exports a Q4_K_M GGUF. See [`training/README.md`](training/README.md) for how to put the result into a build.

## Build it yourself

```bash
git clone --recursive https://github.com/batjoe347-code/PocketMind.git
cd PocketMind
mkdir -p app/src/main/assets/model
curl -L -o app/src/main/assets/model/pocketmind.gguf https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf
curl -L -o app/src/main/assets/model/pocketmind-vision.gguf https://huggingface.co/mradermacher/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B.mmproj-Q8_0.gguf
curl -L -o app/src/main/assets/model/embedder.gguf https://huggingface.co/CompendiumLabs/bge-small-en-v1.5-gguf/resolve/main/bge-small-en-v1.5-q8_0.gguf
./gradlew assembleDebug        # JDK 17, Android SDK 35, NDK 29.0.13113456, CMake 3.31.6 (fetches SQLite + sqlite-vec)
```

GitHub Actions does all of this (models cached between runs, sizes and SHA-256 checked), builds the APK on every push to `main`, and attaches it to the pre-release.

## Privacy

The brain runs on your phone; nothing you type goes to an AI provider. Network calls happen only when the brain uses `knowledge_search` (just the search words go to the chosen public sources) or a connector you added. Memory is encrypted on the phone; chats and the persona cache stay in the app's private storage.

## License

PocketMind's own code is [MIT](LICENSE). llama.cpp is MIT. The built-in brain is based on Qwen3.5-2B by the Qwen team (Alibaba Cloud), [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0); the embedder bge-small-en-v1.5 (BAAI) is MIT. Details: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
