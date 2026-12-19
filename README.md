# PocketMind

An AI that lives entirely on your Android phone. PocketMind runs an open-weight language model on-device with [llama.cpp](https://github.com/ggml-org/llama.cpp). You need no account and no API key, and your conversations never go to an AI provider. It has a persistent persona (the files in [`/persona`](persona)), a memory you can edit, and tools for looking things up in free public knowledge sources when you're online.

> Status: **Phase 1** (v0.1.0). Text chat, persona, memory, tools and knowledge sources. Voice, video and offline packs come in Phase 2.

## Install

1. On your phone, open **[Releases](https://github.com/batjoe347-code/PocketMind/releases)** and download `PocketMind-v0.1.0-debug.apk` from the latest release.
   (Every build is also attached as an artifact to its run in the [Actions](https://github.com/batjoe347-code/PocketMind/actions) tab.)
2. Open the file. If Android asks, allow "Install unknown apps" for your browser or file manager.
3. On first launch PocketMind checks your phone and opens the **Device** screen with a recommended model. Tap **Get this model** and then **Download**. Downloads resume if they're interrupted. You can also **Import a local .gguf** that's already on the phone.
4. When the model has loaded, open **Chat**. The first load reads the persona (about 6k tokens), which can take a minute on mid-range phones. After that, the processed persona is cached on the phone and loads quickly.

This is a debug-signed build. Android may warn that it comes from an unknown developer.

## Supported phones

| | Minimum | Recommended |
|---|---|---|
| Android | 8.0 (API 26) | 12+ |
| CPU | 64-bit ARM (arm64-v8a) | ARMv8.2+ with dotprod / i8mm (Snapdragon 8-series, Tensor, Dimensity 9000+) |
| RAM | 4 GB | 8 GB+ |
| Free storage | ~2 GB | 6 GB+ for 7B/8B models |

The app picks a model and thread count automatically from your RAM and CPU:

| RAM | Model (Q4_K_M GGUF) | Size |
|---|---|---|
| ≤ 4–5 GB | [Qwen2.5-1.5B-Instruct](https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF) | 1.1 GB |
| 6–8 GB | [Qwen2.5-3B-Instruct](https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF) | 2.1 GB |
| ≥ 10 GB | [Qwen2.5-7B-Instruct](https://huggingface.co/bartowski/Qwen2.5-7B-Instruct-GGUF) or [Llama-3.1-8B-Instruct](https://huggingface.co/bartowski/Meta-Llama-3.1-8B-Instruct-GGUF) | 4.7 / 4.9 GB |

32-bit phones and x86 emulators aren't supported. Inference runs on the CPU, and llama.cpp picks the fastest ARM code path at runtime.

## What's inside

- **Device screen**: total and available RAM, CPU cores and performance cores, ABI, Android version, GPU renderer (read through EGL/GLES), free storage, and the recommended model, threads and context size.
- **Models**: download with progress, pause and resume (HTTP Range), import a local `.gguf`, and switch between models. You can also set threads and the context window.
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

GitHub Actions (`.github/workflows/android.yml`) builds the APK on every push to `main`, uploads it as an artifact, and attaches it to the `v0.1.0` release.

## Roadmap

**Phase 2**
- Voice in and out: speech-to-text with [whisper.cpp](https://github.com/ggml-org/whisper.cpp) and text-to-speech with [Piper](https://github.com/rhasspy/piper)
- Video frame analysis: sample frames from a video and describe them with a small on-device vision model
- Offline knowledge packs: Kiwix ZIM files for Wikipedia, StackExchange and Project Gutenberg, searchable with no connection

The interfaces for these are already in `app/src/main/java/app/pocketmind/phase2/` (`SpeechToText`, `TextToSpeech`, `VisionAnalyzer`, `OfflinePackStore`).

**Later**: GPU offload (Vulkan/OpenCL), background model download service, and memory/persona sync to a folder you choose.

## Privacy

The model runs on your phone, and nothing you type goes to an AI provider. Network calls happen in only two cases: downloading a model, and the knowledge sources you've switched on, which only send the lookup the model makes. Memory, chats and the persona cache stay in the app's private storage.

## License

PocketMind's own code is [MIT](LICENSE). llama.cpp is MIT. Models and data sources keep their own licenses; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
