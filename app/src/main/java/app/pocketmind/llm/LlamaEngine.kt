package app.pocketmind.llm

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

data class EngineConfig(val nCtx: Int, val nThreads: Int, val nBatch: Int = 512, val temperature: Float = 0.6f)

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

/**
 * On-device inference through llama.cpp. Every native call runs on one dedicated thread,
 * because the native layer keeps a single global model/context.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LlamaEngine(private val appContext: Context) {
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val _state = MutableStateFlow<EngineState>(EngineState.Uninitialized)
    val state: StateFlow<EngineState> = _state

    @Volatile private var stopRequested = false
    private var loadedPath: String? = null
    var systemInfo: String = ""
        private set

    suspend fun ensureInit() = withContext(dispatcher) {
        if (_state.value == EngineState.Uninitialized) {
            LlamaNative.init(appContext.applicationInfo.nativeLibraryDir)
            systemInfo = LlamaNative.systemInfo()
            _state.value = EngineState.Idle
        }
    }

    /** Loads a GGUF model and the system prompt (restoring its KV cache from disk when possible). */
    suspend fun load(modelFile: File, config: EngineConfig, systemPrompt: String): Result<Unit> = withContext(dispatcher) {
        ensureInitBlocking()
        runCatching {
            if (loadedPath != null) {
                LlamaNative.unload(); loadedPath = null
            }
            _state.value = EngineState.Loading("Waking up $BRAIN_NAME")
            check(LlamaNative.load(modelFile.absolutePath) == 0) { "Could not load $BRAIN_NAME's brain (${modelFile.name})" }
            check(LlamaNative.prepare(config.nCtx, config.nThreads, config.nBatch, config.temperature) == 0) { "Could not create a context" }
            loadedPath = modelFile.absolutePath
            _state.value = EngineState.Loading("Reading persona (first run can take a minute)")
            val rc = LlamaNative.processSystemPrompt(systemPrompt, cacheFile(modelFile, config, systemPrompt).absolutePath)
            check(rc == 0) { "System prompt failed (code $rc). Try a larger context size." }
            _state.value = EngineState.Ready(BRAIN_NAME)
        }.onFailure { _state.value = EngineState.Error(it.message ?: "load failed") }
    }

    /** Resets the conversation to just the system prompt and replays earlier turns. */
    suspend fun resetConversation(systemPrompt: String, config: EngineConfig, history: List<Pair<String, String>>) = withContext(dispatcher) {
        val path = loadedPath ?: return@withContext
        _state.value = EngineState.Loading("Opening conversation")
        LlamaNative.processSystemPrompt(systemPrompt, cacheFile(File(path), config, systemPrompt).absolutePath)
        history.forEach { (role, content) -> LlamaNative.addHistory(role, content) }
        _state.value = EngineState.Ready(BRAIN_NAME)
    }

    /** Streams the model's reply to a prompt from [role]. Cancel or call [stop] to end early. */
    fun generate(role: String, text: String, maxTokens: Int = 1024): Flow<String> = flow {
        check(loadedPath != null) { "No model loaded" }
        stopRequested = false
        _state.value = EngineState.Generating
        try {
            check(LlamaNative.processPrompt(role, text, maxTokens) == 0) { "Prompt processing failed" }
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

    private fun ensureInitBlocking() {
        if (_state.value == EngineState.Uninitialized) {
            LlamaNative.init(appContext.applicationInfo.nativeLibraryDir)
            systemInfo = LlamaNative.systemInfo()
            _state.value = EngineState.Idle
        }
    }

    private fun cacheFile(model: File, config: EngineConfig, systemPrompt: String): File {
        val dir = File(appContext.filesDir, "kvcache").apply { mkdirs() }
        val key = sha1("${model.absolutePath}|${model.length()}|${config.nCtx}|$systemPrompt")
        val f = File(dir, "$key.bin")
        // keep only the current cache file to save storage
        dir.listFiles()?.filter { it.name != f.name }?.forEach { it.delete() }
        return f
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
