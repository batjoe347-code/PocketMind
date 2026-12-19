package app.pocketmind.voice

import java.io.File

/*
 * Hands-free voice — STUB in v0.3.0 (interfaces only; nothing is bundled yet).
 *
 * TODO(v0.4) plan, all permissive licences, no GPL code linked:
 *  - STT: whisper.cpp (MIT) with ggml-base q5_1 (~60 MB, multilingual), built as a separate JNI
 *    module. whisper.cpp vendors its own ggml; build it against llama.cpp's ggml (or as a separate
 *    .so with hidden symbols) to avoid duplicate-symbol clashes.
 *  - VAD: Silero VAD (MIT) via sherpa-onnx (Apache-2.0).
 *  - TTS: sherpa-onnx with Kitten-TTS Nano (Apache-2.0 weights) or a Piper *voice* (voice licence
 *    per model) run by sherpa-onnx — never the GPL piper1-gpl engine.
 *  - Wake word: sherpa-onnx keyword spotting.
 *  - Spoken replies follow CORE §14 "Voice out".
 */

interface SpeechToText {
    suspend fun load(model: File): Result<Unit>
    /** Transcribes 16 kHz mono PCM float samples. */
    suspend fun transcribe(pcm16kMono: FloatArray, language: String? = null): Result<String>
    fun release()
}

interface VoiceActivityDetector {
    /** Returns speech segments as (startSample, endSample). */
    fun segments(pcm16kMono: FloatArray): List<Pair<Int, Int>>
}

interface TextToSpeech {
    suspend fun load(modelDir: File): Result<Unit>
    /** Returns 16-bit PCM samples and their sample rate. */
    suspend fun synthesize(text: String): Result<Pair<ShortArray, Int>>
    fun release()
}

interface WakeWord {
    fun start(keyword: String, onWake: () -> Unit)
    fun stop()
}
