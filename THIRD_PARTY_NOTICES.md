# Third-party notices

PocketMind's own code is MIT licensed (see LICENSE). It builds on and talks to the following, each under its own terms.

## Code
- **llama.cpp / ggml** (git submodule `third_party/llama.cpp`, pinned to tag v1.2.0) — MIT License, Copyright (c) 2023-2026 The ggml authors. `app/src/main/cpp/pocketmind_jni.cpp` and `logging.h` are adapted from llama.cpp's `examples/llama.android`.
- Gradle wrapper (`gradlew`, `gradle/wrapper/gradle-wrapper.jar`) — Apache License 2.0, Gradle Inc.
- AndroidX / Jetpack Compose, Kotlin, kotlinx.coroutines — Apache License 2.0.

## Built-in model (bundled inside the APK)
- **Qwen2.5-1.5B-Instruct** (GGUF, Q4_K_M quantisation, file `qwen2.5-1.5b-instruct-q4_k_m.gguf` from https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF), Copyright (c) Alibaba Cloud / the Qwen team. Licensed under the **Apache License, Version 2.0**; a copy of the license ships in the app (`assets/licenses/Qwen2.5-LICENSE.txt`, viewable under Settings → About) and is available at https://www.apache.org/licenses/LICENSE-2.0.
  - Modifications: none to the weights. The file is renamed to `pocketmind.gguf`, bundled in the APK, and presented in the app as "PocketMind"; PocketMind's persona files are supplied as a system prompt at runtime.
  - The model file is not stored in this git repository; the CI workflow fetches it from the URL above at build time and verifies its SHA-256.
- Optional (Settings → Advanced, off by default): users may import their own `.gguf` file, which keeps its own license.

## Data sources (queried at runtime)
| Source | Terms |
|---|---|
| Wikipedia, Wiktionary | CC BY-SA 4.0 (Wikimedia Foundation) |
| Wikidata | CC0 |
| OpenAlex | CC0 |
| arXiv API | metadata CC0; please respect 1 request / 3 s |
| Crossref | metadata facts free to reuse |
| Open Library | CC0 metadata (Internet Archive) |
| OpenStreetMap Nominatim | ODbL; usage policy: max 1 request/s, identifying User-Agent |
| NIST NVD CVE API 2.0 | public domain; "This product uses the NVD API but is not endorsed or certified by the NVD." |
| CISA KEV | public domain |
| OSV.dev | CC BY 4.0 (varies by upstream database) |
| MITRE ATT&CK | © The MITRE Corporation, used under the ATT&CK Terms of Use |
| MITRE ATLAS (mitre-atlas/atlas-data) | Apache 2.0, © The MITRE Corporation |
