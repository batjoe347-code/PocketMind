# Third-party notices

PocketMind's own code is MIT licensed (see LICENSE). It builds on and talks to the following, each under its own terms.

## Code
- **llama.cpp / ggml / libmtmd** (git submodule `third_party/llama.cpp`, pinned to v1.2.0, commit 7b923e6) — MIT License, Copyright (c) 2023-2026 The ggml authors. `app/src/main/cpp/pocketmind_jni.cpp` and `logging.h` started from llama.cpp's `examples/llama.android`. libmtmd vendors miniaudio (public domain / MIT-0), Wuffs (Apache-2.0) and other small libraries under their own permissive licences (see `third_party/llama.cpp/vendor`).
- **SQLite** 3.55.0 amalgamation — public domain (https://sqlite.org/copyright.html). Fetched at build time with a pinned SHA-256.
- **sqlite-vec** v0.1.9 (Alex Garcia) — MIT OR Apache-2.0. Fetched at build time with a pinned SHA-256.
- Gradle wrapper — Apache License 2.0, Gradle Inc.
- AndroidX / Jetpack Compose, Jetpack Security (security-crypto), Kotlin, kotlinx.coroutines — Apache License 2.0.

## Built-in models (bundled inside the APK; not stored in git, fetched by CI and verified by SHA-256)
- **Qwen3.5-2B** text weights, GGUF Q4_K_M (`Qwen3.5-2B-Q4_K_M.gguf`, 1,280,835,840 bytes, from https://huggingface.co/unsloth/Qwen3.5-2B-GGUF; original model https://huggingface.co/Qwen/Qwen3.5-2B), Copyright (c) Alibaba Cloud / the Qwen team, **Apache License 2.0**. A copy of the licence ships in the app (`assets/licenses/Qwen3.5-LICENSE.txt`, Settings → About).
- **Qwen3.5-2B vision projector**, GGUF Q8_0 (`Qwen3.5-2B.mmproj-Q8_0.gguf`, 364,664,384 bytes, quantised by mradermacher, https://huggingface.co/mradermacher/Qwen3.5-2B-GGUF), same model and licence (Apache-2.0).
  - Modifications for both: none to the weights; files renamed to `pocketmind.gguf` / `pocketmind-vision.gguf` and presented in the app as "PocketMind". Persona files are supplied as a system prompt at runtime.
- **bge-small-en-v1.5**, GGUF Q8_0 (`bge-small-en-v1.5-q8_0.gguf`, 36,806,944 bytes, from https://huggingface.co/CompendiumLabs/bge-small-en-v1.5-gguf; original https://huggingface.co/BAAI/bge-small-en-v1.5), BAAI, **MIT License**. Used only for local search embeddings.
- Optional (Settings → Brain, off by default): users may import their own `.gguf` file, which keeps its own licence.

## Voice (v0.4)
| Component | Licence |
|---|---|
| sherpa-onnx 2.0.4 Android AAR (k2-fsa) | Apache-2.0 |
| ONNX Runtime (inside the sherpa-onnx AAR) | MIT, © Microsoft |
| Whisper base, multilingual, int8 ONNX export by sherpa-onnx (OpenAI weights) | MIT |

## Model Context Protocol
- Connectors are found through the official MCP Registry (https://registry.modelcontextprotocol.io). Each connected server is a third-party service under its own terms; PocketMind only sends it the tool calls the brain makes.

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
| Yahoo Finance public chart/search endpoints (quotes, history, headlines) | Yahoo terms; personal, non-commercial use; data may be delayed |
| SEC EDGAR (company tickers, submissions, XBRL company facts) | public domain (US government); declared User-Agent, ≤10 requests/s |
| CoinGecko public API (crypto prices, charts) | data by CoinGecko; attribution required |
| CoinDesk and Cointelegraph RSS feeds (crypto headlines) | headlines link to the publishers |
| CIRCL hashlookup (file hash lookups for the download scan) | free public service by CIRCL (Luxembourg) |
| Team Cymru Malware Hash Registry (via DNS TXT, queried through Google Public DNS over HTTPS) | free for non-commercial use |

### PocketMind Knowledge catalog
`app/src/main/assets/knowledge/catalog.json` lists further keyless public APIs queried through `knowledge_search` (e.g. Europe PMC, PubMed E-utilities, openFDA, ClinicalTrials.gov, GBIF, iNaturalist, PubChem, UniProt, DOAJ, Semantic Scholar, DataCite, Zenodo, Open Food Facts, TheMealDB, Gutendex, Google Books, Library of Congress, Internet Archive, MusicBrainz, iTunes Search, TVmaze, The Met, Art Institute of Chicago, Cleveland Museum of Art, V&A, Openverse, NASA Images, Spaceflight News, USGS, Free Dictionary API, Datamuse, GitHub, Stack Exchange, Hacker News, npm, crates.io, endoflife.date, US Federal Register, CourtListener, data.gov / data.gov.uk / open.canada.ca / data.gov.au, World Bank, DBnomics, Frankfurter, CoinGecko, US Treasury Fiscal Data, TheSportsDB, Jolpica F1, NHTSA vPIC, Nager.Date, Open-Meteo). Each entry records its licence/terms; results are shown with the source name and link. Reference-only entries (seeded from github.com/public-apis/public-apis, MIT) are pointers and are not queried.
