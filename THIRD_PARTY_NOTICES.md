# Third-party notices

PocketMind's own code is MIT licensed (see LICENSE). It builds on and talks to the following, each under its own terms.

## Code
- **llama.cpp / ggml** (git submodule `third_party/llama.cpp`, pinned to tag v1.2.0) — MIT License, Copyright (c) 2023-2026 The ggml authors. `app/src/main/cpp/pocketmind_jni.cpp` and `logging.h` are adapted from llama.cpp's `examples/llama.android`.
- Gradle wrapper (`gradlew`, `gradle/wrapper/gradle-wrapper.jar`) — Apache License 2.0, Gradle Inc.
- AndroidX / Jetpack Compose, Kotlin, kotlinx.coroutines — Apache License 2.0.

## Models (downloaded by the user at runtime, not bundled)
- Qwen2.5-1.5B-Instruct and Qwen2.5-7B-Instruct — Apache 2.0 (Alibaba Cloud / Qwen team). 7B GGUF quantised by bartowski.
- Qwen2.5-3B-Instruct — Qwen Research License (non-commercial terms; read before commercial use).
- Llama 3.1 8B Instruct — Llama 3.1 Community License (Meta). GGUF quantised by bartowski.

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
