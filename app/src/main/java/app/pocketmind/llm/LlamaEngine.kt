package app.pocketmind.llm

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    /** [progress] 0..1 for the current step, or -1 when unknown. [step]/[steps] number the startup steps. */
    data class Loading(val what: String, val progress: Float = -1f, val step: Int = 0, val steps: Int = 0) : EngineState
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
    @Volatile private var loadedPath: String? = null
    /** True once the brain AND its system prompt are ready to answer. */
    @Volatile private var brainReady = false
    private var currentGrammar: String = ""
    @Volatile var visionReady: Boolean = false
        private set
    /** A vision projector file was given to load() (loaded lazily by ensureVision()). */
    @Volatile var visionAvailable: Boolean = false
        private set
    /** Stage timings and how the system prompt was set up, for Developer info. */
    @Volatile var lastLoadReport: String = ""
        private set
    private val pollScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pollJob: Job? = null
    var systemInfo: String = ""
        private set
    @Volatile var embedderReady: Boolean = false
        private set

    suspend fun ensureInit() = withContext(dispatcher) { ensureInitBlocking() }

    /**
     * Loads the brain plus the system prompt, restoring its KV state from RAM / disk when possible.
     * The vision projector is NOT loaded here (see [ensureVision]) so chat is ready sooner.
     * Falls back to a smaller context when the phone cannot fit the configured one.
     */
    suspend fun load(
        modelFile: File, mmproj: File?, config: EngineConfig, systemPrompt: String, toolGrammar: String,
        log: (String) -> Unit = {},
    ): Result<Unit> = withContext(dispatcher) {
        runCatching {
            brainReady = false
            ensureInitBlocking()
            LlamaNative.requestAbort(false)
            if (loadedPath != null) {
                LlamaNative.unload(); loadedPath = null; visionReady = false
            }
            val times = mutableListOf<String>()
            var t = System.currentTimeMillis()
            fun lap(name: String) { val now = System.currentTimeMillis(); times += "$name ${now - t} ms"; log("startup: $name took ${now - t} ms"); t = now }

            startStage("Loading $BRAIN_NAME's brain", 1)
            val rcLoad = LlamaNative.load(modelFile.absolutePath, mmproj?.takeIf { it.exists() }?.absolutePath ?: "")
            check(rcLoad != 9) { "Loading was stopped." }
            check(rcLoad == 0) { "Could not load $BRAIN_NAME's brain (${modelFile.name}). The phone may be low on memory: close other apps and tap Retry." }
            visionAvailable = mmproj?.exists() == true
            lap("model load")

            startStage("Preparing working memory", 2, progress = false)
            LlamaNative.setToolGrammar(toolGrammar)
            currentGrammar = toolGrammar
            var cfg = config
            var rc = LlamaNative.prepare(cfg.nCtx, cfg.nThreads, cfg.nBatch, cfg.temperature, cfg.kvQuant, cfg.flashAttn, cfg.draftMax)
            if (rc != 0 && cfg.nCtx > FALLBACK_CTX) {
                // low-RAM phones: try a smaller working memory without speculative decoding
                log("context ${cfg.nCtx} failed (code $rc); retrying with $FALLBACK_CTX")
                cfg = cfg.copy(nCtx = FALLBACK_CTX, draftMax = 0)
                rc = LlamaNative.prepare(cfg.nCtx, cfg.nThreads, cfg.nBatch, cfg.temperature, cfg.kvQuant, cfg.flashAttn, cfg.draftMax)
            }
            check(rc == 0) { "Could not create $BRAIN_NAME's working memory (code $rc). Close other apps and tap Retry, or lower the context size in Settings." }
            activeConfig = cfg
            loadedPath = modelFile.absolutePath
            lap("context")

            startStage("Reading persona (first launch only; later launches reuse it)", 3)
            val sp = LlamaNative.processSystemPrompt(systemPrompt, cacheFile(modelFile, cfg, systemPrompt + toolGrammar).absolutePath)
            check(sp != 9) { "Loading was stopped." }
            check(sp == 0) { "System prompt failed (code $sp). Try a larger context size." }
            lap("persona")
            val info = LlamaNative.sysPromptInfo()
            log(info)
            lastLoadReport = (times + info).joinToString("; ")
            stopPolling()
            brainReady = true
            _state.value = EngineState.Ready(BRAIN_NAME)
        }.onFailure {
            stopPolling()
            if (libsReady) runCatching { LlamaNative.requestAbort(false) }
            brainReady = false
            _state.value = EngineState.Error(it.message ?: "load failed")
        }
    }

    /** The config the brain actually runs with (may be smaller than asked on low-RAM phones). */
    @Volatile var activeConfig: EngineConfig? = null
        private set

    /** Stops a model load / persona read that is in progress (Retry). Safe from any thread. */
    fun abortLoad() { if (libsReady) runCatching { LlamaNative.requestAbort(true) } }

    /** Loads the vision projector if it is bundled and not loaded yet. */
    suspend fun ensureVision(): Boolean = withContext(dispatcher) { loadVisionBlocking() }

    private fun loadVisionBlocking(): Boolean {
        if (visionReady) return true
        if (loadedPath == null || !visionAvailable) return false
        visionReady = LlamaNative.loadVision() == 0 && LlamaNative.visionReady()
        return visionReady
    }

    private fun startStage(what: String, step: Int, progress: Boolean = true) {
        _state.value = EngineState.Loading(what, -1f, step, STEPS)
        stopPolling()
        if (!progress) return
        pollJob = pollScope.launch {
            while (isActive) {
                delay(250)
                val p = runCatching { LlamaNative.progress() }.getOrDefault(-1)
                val cur = _state.value
                if (cur is EngineState.Loading && cur.what == what) {
                    _state.value = cur.copy(progress = if (p < 0) -1f else (p / 1000f).coerceIn(0f, 1f))
                } else break
            }
        }
    }

    private fun stopPolling() { pollJob?.cancel(); pollJob = null }

    /** Resets the conversation to just the system prompt and replays earlier turns (thinking already stripped). */
    suspend fun resetConversation(
        systemPrompt: String, config: EngineConfig, history: List<Pair<String, String>>, toolGrammar: String = currentGrammar,
    ) = withContext(dispatcher) {
        val path = loadedPath ?: return@withContext
        if (!brainReady) return@withContext
        _state.value = EngineState.Loading("Opening conversation")
        if (toolGrammar != currentGrammar) { LlamaNative.setToolGrammar(toolGrammar); currentGrammar = toolGrammar }
        LlamaNative.processSystemPrompt(systemPrompt, cacheFile(File(path), activeConfig ?: config, systemPrompt + toolGrammar).absolutePath)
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
            if (images.isNotEmpty()) loadVisionBlocking()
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

    /** True when the brain and its persona are ready to answer. */
    fun isLoaded() = loadedPath != null && brainReady

    suspend fun contextUsed(): Int = withContext(dispatcher) { if (loadedPath != null) LlamaNative.contextUsed() else 0 }
    suspend fun contextFull(): Boolean = withContext(dispatcher) { loadedPath != null && LlamaNative.contextFull() }
    suspend fun specStats(): String = withContext(dispatcher) { if (loadedPath != null) LlamaNative.specStats() else "" }
    /** Last turn: "prefill N tok … tok/s; decode M tok … tok/s". */
    suspend fun perfStats(): String = withContext(dispatcher) { if (loadedPath != null) LlamaNative.perfStats() else "" }
    suspend fun decodeTps(): Double = withContext(dispatcher) { if (loadedPath != null) LlamaNative.decodeTps() else 0.0 }
    @Volatile var lastPerf: String = ""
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

    @Synchronized
    private fun ensureInitBlocking() {
        ensureInitLibs()
        if (_state.value == EngineState.Uninitialized) {
            systemInfo = LlamaNative.systemInfo()
            _state.value = EngineState.Idle
        }
    }

    private fun cacheFile(model: File, config: EngineConfig, systemPrompt: String): File {
        val dir = File(appContext.filesDir, "kvcache").apply { mkdirs() }
        // keyed by model file (path, size, time it was unpacked), context settings and the exact prompt + grammar
        val key = sha1("${model.absolutePath}|${model.length()}|${model.lastModified()}|${config.nCtx}|${config.kvQuant}|${config.flashAttn}|${config.draftMax}|$systemPrompt")
        val f = File(dir, "$key.bin")
        // keep the 2 most recent other states (e.g. the self-edit builder's), so switching back never recomputes the persona
        dir.listFiles()?.filter { it.name != f.name && !it.name.endsWith(".tmp") }?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }
        dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
        if (f.exists()) f.setLastModified(System.currentTimeMillis())
        return f
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        @Volatile private var libsReady = false
        const val STEPS = 3
        const val FALLBACK_CTX = 8192
    }
}
