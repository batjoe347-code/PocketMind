#!/usr/bin/env bash
# Fetches PocketMind's voice parts (never committed), verified by SHA-256:
#  - sherpa-onnx 2.0.4 Android AAR (Apache-2.0)      -> app/libs/
#  - Whisper base multilingual, int8 ONNX (MIT)       -> app/src/main/assets/voice/   (with --models)
set -euo pipefail
cd "$(dirname "$0")/../.."
AAR=app/libs/sherpa-onnx-2.0.4.aar
AAR_SHA=1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc
mkdir -p app/libs
if ! echo "$AAR_SHA  $AAR" | sha256sum -c - >/dev/null 2>&1; then
  curl -fL --retry 5 --retry-all-errors -o "$AAR" https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar
  echo "$AAR_SHA  $AAR" | sha256sum -c -
fi
[ "${1:-}" = "--models" ] || exit 0
V=app/src/main/assets/voice
mkdir -p "$V"
ok() { echo "9759d217388a01b3a4c7c15533201067b48ae819c4daafc8624e64b9409dc02d  $V/base-decoder.int8.onnx
0b8fb1304b6109976038efff5ace81720e00386f3ff6b54ee8c75291ca0a1e11  $V/base-encoder.int8.onnx
b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126  $V/base-tokens.txt" | sha256sum -c -; }
if ! ok >/dev/null 2>&1; then
  curl -fL --retry 5 --retry-all-errors -o /tmp/whisper-base.tar.bz2 https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-base.tar.bz2
  echo "911b2083efd7c0dca2ac3b358b75222660dc09fb716d64fbfc417ba6c99ff3de  /tmp/whisper-base.tar.bz2" | sha256sum -c -
  tar -xjf /tmp/whisper-base.tar.bz2 -C /tmp sherpa-onnx-whisper-base/base-encoder.int8.onnx sherpa-onnx-whisper-base/base-decoder.int8.onnx sherpa-onnx-whisper-base/base-tokens.txt
  mv /tmp/sherpa-onnx-whisper-base/base-* "$V/"
  rm -rf /tmp/whisper-base.tar.bz2 /tmp/sherpa-onnx-whisper-base
  ok
fi
