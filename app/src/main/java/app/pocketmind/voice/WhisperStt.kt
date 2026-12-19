package app.pocketmind.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Speech-to-text on the phone (v0.4): OpenAI Whisper base (multilingual, MIT weights), int8 ONNX,
 * run by sherpa-onnx (Apache-2.0). The model ships inside the APK (assets/voice), nothing is
 * downloaded, and audio never leaves the phone.
 */
class WhisperStt(private val context: Context) : SpeechToText {
    private var recognizer: OfflineRecognizer? = null

    fun bundled(): Boolean = runCatching { context.assets.list("voice")?.contains(ENCODER.substringAfter('/')) == true }.getOrDefault(false)

    @Synchronized
    private fun ensure(threads: Int): OfflineRecognizer = recognizer ?: OfflineRecognizer(
        context.assets,
        OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(encoder = ENCODER, decoder = DECODER, language = "", task = "transcribe"),
                tokens = TOKENS, numThreads = threads, modelType = "whisper",
            ),
        ),
    ).also { recognizer = it }

    override suspend fun load(model: File): Result<Unit> = withContext(Dispatchers.Default) { runCatching { ensure(2); Unit } }

    override suspend fun transcribe(pcm16kMono: FloatArray, language: String?): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            val r = ensure(2)
            val s = r.createStream()
            try {
                s.acceptWaveform(pcm16kMono, 16_000)
                r.decode(s)
                r.getResult(s).text.trim()
            } finally { s.release() }
        }
    }

    @Synchronized
    override fun release() { recognizer?.release(); recognizer = null }

    companion object {
        const val ENCODER = "voice/base-encoder.int8.onnx"
        const val DECODER = "voice/base-decoder.int8.onnx"
        const val TOKENS = "voice/base-tokens.txt"
    }
}

/** Records 16 kHz mono from the microphone until [keepGoing] turns false (max [maxSeconds]). */
class MicRecorder {
    @SuppressLint("MissingPermission") // the chat asks for RECORD_AUDIO before calling this
    suspend fun record(maxSeconds: Int = 60, keepGoing: () -> Boolean): FloatArray = withContext(Dispatchers.IO) {
        val rate = 16_000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 2)
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "microphone unavailable" }
        val out = FloatArray(rate * maxSeconds)
        var n = 0
        val buf = ShortArray(min / 2)
        rec.startRecording()
        try {
            while (keepGoing() && n < out.size && isActive) {
                val k = rec.read(buf, 0, buf.size)
                if (k <= 0) continue
                for (i in 0 until minOf(k, out.size - n)) out[n + i] = buf[i] / 32768f
                n += minOf(k, out.size - n)
            }
        } finally { rec.stop(); rec.release() }
        out.copyOf(n)
    }
}
