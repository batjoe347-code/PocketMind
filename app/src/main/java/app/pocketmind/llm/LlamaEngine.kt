package app.pocketmind.llm

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

data class EngineConfig(
    val nCtx: Int,
    val nThreads: Int,
    val nBatch: Int = 512,
    val temperature: Float = 0.6f,
    /** q8_0 K/V cache: about half the RAM of f16 (needs flash attention). */
    val kvQuant: Boolean = true,
    val flashAttn: Boolean = true,
    /** n-gram (prompt-lookup) speculative decoding draft length; 0 = off. */
    val draftMax: Int = 0,
)

/** A packed RGB image (w*h*3 bytes) for the vision projector. */
class RgbImage(val width: Int, val height: Int, val rgb: ByteArray)

/** The name the UI shows for the model, whatever file backs it. */
const val BRAIN_NAME = "PocketMind"

sealed interface EngineState {
    data object Uninitialized : EngineState
    data object Idle : EngineState
    data class Loading(val what: String) : EngineState
    data class Ready(val modelName: String) : EngineState
    data object Generating : EngineState
    data class Error(val message: String) : EngineState
}

class ContextFullException : IllegalStateException("The conversation filled PocketMind's context window")

/**
 * On-device inference through llama.cpp. Every native call runs on one dedicated thread,
 * because the native layer keeps a single global model/context. The embedder has its own thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LlamaEngine(private val appContext: Context) {
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val embedDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val _state = MutableStateFlow<EngineState>(EngineState.Uninitialized)
    val state: StateFlow<EngineState> = _state

    @Volatile private var stopRequested = false
    private var loadedPath: String? = null
    private var currentGrammar: String = ""
    var visionReady: Boolean = false
        private set
    var systemInfo: String = ""
        private set
    @Volatile var embedderReady: Boolean = false
        private set

    suspend fun ensureInit() = withContext(dispatcher) { ensureInitBlocking() }

    /** Loads the brain (and its vision projector) plus the system prompt, restoring its KV state from disk when possible. */
    suspend fun load(
        modelFile: File, mmproj: File?, config: EngineConfig, systemPrompt: String, toolGrammar: String,
    ): Result<Unit> = withContext(dispatcher) {
        ensureInitBlocking()
        runCatching {
            if (loadedPath != null) {
                LlamaNative.unload(); loadedPath = null
            }
            _state.value = EngineState.Loading("Waking up $BRAIN_NAME")
            check(LlamaNative.load(modelFile.absolutePath, mmproj?.takeIf { it.exists() }?.absolutePath ?: "") == 0) {
                "Could not load $BRAIN_NAME's brain (${modelFile.name})"
            }
            LlamaNative.setToolGrammar(toolGrammar)
            currentGrammar = toolGrammar
            val rc = LlamaNative.prepare(config.nCtx, config.nThreads, config.nBatch, config.temperature,
                config.kvQuant, config.flashAttn, config.draftMax)
            check(rc == 0) { "Could not create a context (code $rc)" }
            visionReady = LlamaNative.visionReady()
            loadedPath = modelFile.absolutePath
            _state.value = EngineState.Loading("Reading persona (first run can take a minute)")
            val sp = LlamaNative.processSystemPrompt(systemPrompt, cacheFile(modelFile, config, systemPrompt + toolGrammar).absolutePath)
            check(sp == 0) { "System prompt failed (code $sp). Try a larger context size." }
            _state.value = EngineState.Ready(BRAIN_NAME)
        }.onFailure { _state.value = EngineState.Error(it.message ?: "load failed") }
    }

    /** Resets the conversation to just the system prompt and replays earlier turns (thinking already stripped). */
    suspend fun resetConversation(
        systemPrompt: String, config: EngineConfig, history: List<Pair<String, String>>, toolGrammar: String = currentGrammar,
    ) = withContext(dispatcher) {
        val path = loadedPath ?: return@withContext
        _state.value = EngineState.Loading("Opening conversation")
        if (toolGrammar != currentGrammar) { LlamaNative.setToolGrammar(toolGrammar); currentGrammar = toolGrammar }
        LlamaNative.processSystemPrompt(systemPrompt, cacheFile(File(path), config, systemPrompt + toolGrammar).absolutePath)
        for ((role, content) in history) {
            if (LlamaNative.addHistory(role, content) != 0) break   // context full: keep what fits
        }
        _state.value = EngineState.Ready(BRAIN_NAME)
    }

    /**
     * Streams the model's reply to a prompt from [role]. With [thinking], the reply starts inside a
     * <think> block that the native side closes after [thinkBudget] tokens or when it loops.
     */
    fun generate(
        role: String, text: String, maxTokens: Int = 1024,
        thinking: Boolean = false, thinkBudget: Int = 512, images: List<RgbImage> = emptyList(),
    ): Flow<String> = flow {
        check(loadedPath != null) { "No model loaded" }
        stopRequested = false
        _state.value = EngineState.Generating
        try {
            val imgs = images.takeIf { it.isNotEmpty() && visionReady }
            val rc = LlamaNative.processPrompt(
                role, text, maxTokens, thinking, thinkBudget,
                imgs?.map { it.rgb }?.toTypedArray(), imgs?.map { it.width }?.toIntArray(), imgs?.map { it.height }?.toIntArray()
            )
            if (rc == 3) throw ContextFullException()
            check(rc == 0) { "Prompt processing failed (code $rc)" }
            while (!stopRequested) {
                val piece = LlamaNative.generateNextToken() ?: break
                if (piece.isNotEmpty()) emit(piece)
            }
        } finally {
            LlamaNative.finishTurn()
            _state.value = EngineState.Ready(BRAIN_NAME)
        }
    }.flowOn(dispatcher)

    fun stop() { stopRequested = true }

    fun isLoaded() = loadedPath != null

    suspend fun contextUsed(): Int = withContext(dispatcher) { if (loadedPath != null) LlamaNative.contextUsed() else 0 }
    suspend fun contextFull(): Boolean = withContext(dispatcher) { loadedPath != null && LlamaNative.contextFull() }
    suspend fun specStats(): String = withContext(dispatcher) { if (loadedPath != null) LlamaNative.specStats() else "" }
    suspend fun setThreads(n: Int) = withContext(dispatcher) { if (loadedPath != null) LlamaNative.setThreads(n) }
    suspend fun setDraftMax(n: Int) = withContext(dispatcher) { if (loadedPath != null) LlamaNative.setDraftMax(n) }

    /** Deletes saved persona KV states (called when a persona file or the memory boot set is edited). */
    fun invalidatePersonaCache() {
        File(appContext.filesDir, "kvcache").listFiles()?.forEach { it.delete() }
    }

    // ------------------------------------------------------------------ embedder

    suspend fun loadEmbedder(file: File, threads: Int = 2): Boolean = withContext(embedDispatcher) {
        if (embedderReady) return@withContext true
        ensureInitLibs()
        embedderReady = file.exists() && LlamaNative.loadEmbedder(file.absolutePath, threads) == 0
        embedderReady
    }

    suspend fun embed(text: String): FloatArray? = withContext(embedDispatcher) {
        if (!embedderReady) null else LlamaNative.embed(text)
    }

    // ------------------------------------------------------------------

    @Synchronized
    private fun ensureInitLibs() {
        if (!libsReady) {
            LlamaNative.init(appContext.applicationInfo.nativeLibraryDir)
            libsReady = true
        }
    }

    private fun ensureInitBlocking() {
        ensureInitLibs()
        if (_state.value == EngineState.Uninitialized) {
            systemInfo = LlamaNative.systemInfo()
            _state.value = EngineState.Idle
        }
    }

    private fun cacheFile(model: File, config: EngineConfig, systemPrompt: String): File {
        val dir = File(appContext.filesDir, "kvcache").apply { mkdirs() }
        val key = sha1("${model.absolutePath}|${model.length()}|${config.nCtx}|${config.kvQuant}|${config.flashAttn}|${config.draftMax}|$systemPrompt")
        val f = File(dir, "$key.bin")
        // keep only the current cache file to save storage
        dir.listFiles()?.filter { it.name != f.name }?.forEach { it.delete() }
        return f
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        @Volatile private var libsReady = false
    }
}
