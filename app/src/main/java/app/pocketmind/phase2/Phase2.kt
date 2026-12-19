package app.pocketmind.phase2

import java.io.File

/*
 * Phase 2 extension points. These are interfaces only; nothing here is implemented in Phase 1.
 * Each will get a native (JNI) implementation in its own Gradle module so Phase 1 stays small.
 */

/** Speech-to-text, planned backend: whisper.cpp (https://github.com/ggml-org/whisper.cpp). */
interface SpeechToText {
    /** Loads a ggml whisper model, e.g. ggml-base.en.bin. */
    suspend fun load(model: File): Result<Unit>
    /** Transcribes 16 kHz mono PCM float samples. */
    suspend fun transcribe(pcm16kMono: FloatArray, language: String? = null): Result<String>
    fun release()
}

/** Text-to-speech, planned backend: Piper (https://github.com/rhasspy/piper) ONNX voices. */
interface TextToSpeech {
    suspend fun loadVoice(onnxModel: File, configJson: File): Result<Unit>
    /** Returns 16-bit PCM samples and their sample rate. */
    suspend fun synthesize(text: String): Result<Pair<ShortArray, Int>>
    fun release()
}

/** A frame sampled from a video for analysis. */
data class VideoFrame(val timestampMs: Long, val jpeg: ByteArray)

/** Vision model over sampled video frames, planned backend: llama.cpp multimodal (mtmd) with a small VLM. */
interface VisionAnalyzer {
    suspend fun load(model: File, projector: File): Result<Unit>
    /** Picks frames from a video (e.g. one every N seconds, plus scene changes). */
    suspend fun sampleFrames(video: File, everyMs: Long = 2000, maxFrames: Int = 16): List<VideoFrame>
    suspend fun describe(frames: List<VideoFrame>, prompt: String): Result<String>
    fun release()
}

/** An offline knowledge pack, e.g. wikipedia_en_all_nopic.zim, from https://library.kiwix.org. */
data class OfflinePack(val id: String, val title: String, val language: String, val sizeBytes: Long, val url: String)

/** Kiwix ZIM offline packs (Wikipedia, StackExchange, Project Gutenberg), planned backend: libzim / libkiwix. */
interface OfflinePackStore {
    suspend fun catalog(): Result<List<OfflinePack>>
    suspend fun download(pack: OfflinePack, onProgress: (Long, Long) -> Unit): Result<File>
    fun installed(): List<File>
    /** Full-text search inside an installed ZIM. */
    suspend fun search(zim: File, query: String, limit: Int = 5): Result<List<Pair<String, String>>>
    suspend fun article(zim: File, path: String): Result<String>
}
