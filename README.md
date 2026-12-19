# PocketMind

An AI that lives entirely on your Android phone. PocketMind's brain is **built into the app**: there's nothing to download, no account and no API key, and your conversations never go to an AI provider. It runs on-device with [llama.cpp](https://github.com/ggml-org/llama.cpp). It has a persistent persona (the files in [`/persona`](persona)), a memory you can edit, and tools for looking things up in free public knowledge sources when you're online.

> Status: **v0.2.0**: built-in brain (no model downloads), text chat, persona, memory, tools and knowledge sources. Voice, video and offline packs come in Phase 2.

## Install

1. On your phone, open **[Releases](https://github.com/batjoe347-code/PocketMind/releases)** and download `PocketMind-v0.2.0-debug.apk` (about **1.2 GB**, because the brain is inside it).
   (Every build is also attached as an artifact to its run in the [Actions](https://github.com/batjoe347-code/PocketMind/actions) tab.)
2. Open the file. If Android asks, allow "Install unknown apps" for your browser or file manager.
3. On first launch PocketMind shows **"Setting up PocketMind's brain…"** while it unpacks the built-in model into its private storage (once, usually under a minute). This needs about **2.5 GB of free storage** (the installed APK plus the unpacked brain). If there isn't enough room, it tells you how much to free and lets you try again.
4. Then open **Chat**. The first load reads the persona (about 6k tokens), which can take a minute on mid-range phones. After that, the processed persona is cached on the phone and loads quickly.

Nothing is downloaded to make PocketMind think. Updating from v0.1.0 removes models that version downloaded, to free the space.

This is a debug-signed build. Android may warn that it comes from an unknown developer.

## Supported phones

| | Minimum | Recommended |
|---|---|---|
| Android | 8.0 (API 26) | 12+ |
| CPU | 64-bit ARM (arm64-v8a) | ARMv8.2+ with dotprod / i8mm (Snapdragon 8-series, Tensor, Dimensity 9000+) |
| RAM | 4 GB | 8 GB+ |
| Free storage | ~2.5 GB (first launch) | 4 GB+ |

PocketMind's brain is based on [Qwen2.5-1.5B-Instruct](https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF) (Q4_K_M GGUF, 1.1 GB, Apache-2.0), shipped inside the APK. The app checks your RAM and CPU and tunes how it runs:

| RAM | Context window | Batch | Threads |
|---|---|---|---|
| ≤ 4–5 GB | 8k tokens (the smallest that fits the ~6k-token persona plus a conversation) | 256 | performance cores, 2–6 |
| 6–8 GB | 12k tokens | 512 | performance cores, 2–6 |
| ≥ 10 GB | 16k tokens | 512 | performance cores, 2–6 |

32-bit phones and x86 emulators aren't supported. Inference runs on the CPU, and llama.cpp picks the fastest ARM code path at runtime.

## What's inside

- **Built-in brain**: the model ships in the APK (stored uncompressed) and is copied once to internal storage on first launch, with a progress screen and a size check. It's called PocketMind everywhere in the app.
- **Device screen**: total and available RAM, CPU cores and performance cores, ABI, Android version, GPU renderer (read through EGL/GLES), free storage, and the threads, context size and batch size tuned for this phone.
- **Settings**: adjust threads and context window, reset to device tuning, and the About section with licenses. Under **Advanced** (off by default) you can run a local `.gguf` file instead of the built-in brain.
- **Chat**: streams tokens as they're generated, with a **Stop** button and saved conversation history (stored on the phone).
- **Persona**: at session start the system prompt is `CORE.md → SOUL.md → MEMORY.md`, plus only the *Runtime Card* section of `PERSONALITY.md`. The model reads the other `PERSONALITY.md` sections with the `persona_section` tool.
- **Memory**: a local, editable JSON store. You can save, update and forget memories, and search them with keyword + BM25. The model uses the same store through the `memory_*` tools.
- **Tools**: a simple JSON protocol in the prompt, `<tool_call>{"name": ..., "arguments": {...}}</tool_call>`. The app parses each call, runs it, and sends the result back as `<tool_response>…</tool_response>`, up to 4 calls per answer.
- **Sources**: a screen for switching each knowledge source on or off.

## Knowledge sources

All of these are free, public and keyless. They're only used when you're online, and their answers are cached on the phone. Each source implements a small `KnowledgeSource` interface (`app/src/main/java/app/pocketmind/knowledge/`), so adding a new one only takes one class plus one line in `KnowledgeRegistry`.

| id | Source | Endpoint |
|---|---|---|
| `wikipedia` | Wikipedia (any language) | `https://{lang}.wikipedia.org/api/rest_v1/page/summary/…` + `w/api.php?list=search` |
| `wikidata` | Wikidata | `wbsearchentities` + SPARQL at `query.wikidata.org/sparql` |
| `wiktionary` | Wiktionary | `en.wiktionary.org/api/rest_v1/page/definition/…` |
| `openalex` | OpenAlex | `api.openalex.org/works?search=` |
| `arxiv` | arXiv | `export.arxiv.org/api/query` |
| `crossref` | Crossref | `api.crossref.org/works` |
| `openlibrary` | Open Library | `openlibrary.org/search.json` |
| `nominatim` | OpenStreetMap Nominatim | `nominatim.openstreetmap.org/search` (1 req/s, identifying User-Agent) |
| `nvd` | NIST NVD CVE API 2.0 | `services.nvd.nist.gov/rest/json/cves/2.0` |
| `cisa_kev` | CISA Known Exploited Vulnerabilities | `cisa.gov/…/known_exploited_vulnerabilities.json` |
| `osv` | OSV.dev | `api.osv.dev/v1/query`, `/v1/vulns/{id}` |
| `mitre_attack` | MITRE ATT&CK Enterprise | STIX bundle from `mitre/cti` on GitHub (~50 MB on first use; off by default) |
| `mitre_atlas` | MITRE ATLAS | `mitre-atlas/atlas-data` `dist/v6` on GitHub |

OpenCVE isn't included because its API requires an account. The security sources are defensive references (vulnerability lookup, exposure checks, threat models). PocketMind doesn't include any offensive-security training data.

## Build it yourself

```bash
git clone --recursive https://github.com/batjoe347-code/PocketMind.git
cd PocketMind
./gradlew assembleDebug        # needs JDK 17, Android SDK 35, NDK 29.0.13113456, CMake 3.31.6
```

The model isn't in git (it's over GitHub's 100 MB file limit). Before building locally, put it where the build expects it:

```bash
mkdir -p app/src/main/assets/model
curl -L -o app/src/main/assets/model/pocketmind.gguf \
  https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf
```

GitHub Actions (`.github/workflows/android.yml`) does this automatically (cached between runs, SHA-256 checked), builds the APK on every push to `main`, uploads it as an artifact, and attaches it to the `v0.2.0` pre-release.

## Roadmap

**Phase 2**
- Voice in and out: speech-to-text with [whisper.cpp](https://github.com/ggml-org/whisper.cpp) and text-to-speech with [Piper](https://github.com/rhasspy/piper)
- Video frame analysis: sample frames from a video and describe them with a small on-device vision model
- Offline knowledge packs: Kiwix ZIM files for Wikipedia, StackExchange and Project Gutenberg, searchable with no connection

The interfaces for these are already in `app/src/main/java/app/pocketmind/phase2/` (`SpeechToText`, `TextToSpeech`, `VisionAnalyzer`, `OfflinePackStore`).

**Phase 3**
- Fine-tune custom PocketMind weights (LoRA) from the persona files, so the personality lives in the brain itself and the system prompt can shrink

**Later**: GPU offload (Vulkan/OpenCL), and memory/persona sync to a folder you choose.

## Privacy

The model runs on your phone, and nothing you type goes to an AI provider. The only network calls are to the knowledge sources you've switched on, which only send the lookup PocketMind makes. The brain itself never touches the network. Memory, chats and the persona cache stay in the app's private storage.

## License

PocketMind's own code is [MIT](LICENSE). llama.cpp is MIT. The built-in brain is based on Qwen2.5-1.5B-Instruct by the Qwen team (Alibaba Cloud), licensed under [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0). Data sources keep their own licenses; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
