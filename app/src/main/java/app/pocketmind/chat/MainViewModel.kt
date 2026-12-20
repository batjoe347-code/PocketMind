package app.pocketmind.chat

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pocketmind.PocketMindApp
import app.pocketmind.Settings
import app.pocketmind.device.DeviceProfile
import app.pocketmind.device.DeviceState
import app.pocketmind.llm.BRAIN_NAME
import app.pocketmind.llm.ContextFullException
import app.pocketmind.llm.EngineConfig
import app.pocketmind.llm.EngineState
import app.pocketmind.mcp.McpRegistry
import app.pocketmind.mcp.RegistryServer
import app.pocketmind.media.Frame
import app.pocketmind.media.MediaInput
import app.pocketmind.memory.MemoryItem
import app.pocketmind.models.BrainFiles
import app.pocketmind.models.RuntimeTuning
import app.pocketmind.models.Tuning
import app.pocketmind.rag.RagStore
import app.pocketmind.security.SecureStore
import app.pocketmind.selfedit.SelfEditController
import app.pocketmind.files.FolderIndexer
import app.pocketmind.voice.MicRecorder
import app.pocketmind.voice.WhisperStt
import app.pocketmind.tools.ToolProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Screen { Chat, Settings, Builder }

/** Media waiting to be sent with the next message. */
data class Attachment(val label: String, val frames: List<Frame>, val note: String)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as PocketMindApp
    val engine = app.engine
    val brain = app.brain
    val settings: Settings = app.settings
    val router = app.router
    val connectors = app.connectors
    val log = app.log

    val screen = mutableStateOf(Screen.Chat)
    val device = mutableStateOf<DeviceProfile?>(null)
    val tuning = mutableStateOf<Tuning?>(null)
    val messages = mutableStateListOf<ChatMessage>()
    val conversations = mutableStateListOf<Conversation>()
    val memories = mutableStateListOf<MemoryItem>()
    val customModels = mutableStateListOf<File>()
    val generating = mutableStateOf(false)
    val notice = mutableStateOf<String?>(null)
    val contextUsed = mutableStateOf(0)
    val tokensPerSec = mutableStateOf(0.0)
    val attachment = mutableStateOf<Attachment?>(null)
    val thinkNext = mutableStateOf(false)
    val registryResults = mutableStateListOf<RegistryServer>()
    val registryBusy = mutableStateOf(false)
    /** A message typed before the brain was ready: sent automatically the moment it is. */
    val queued = mutableStateOf<String?>(null)
    private var queuedTranslate: String? = null
    private var queueJob: Job? = null
    /** Set when startup failed or stalled: the chat shows it with a Retry button. */
    val startupProblem = mutableStateOf<String?>(null)

    val downloader = app.downloader

    /** Secret self-edit mode: the builder runs the same on-device brain on its own short conversation. */
    val selfEdit = SelfEditController(app.selfEdit, viewModelScope) { system, prompt ->
        check(engine.isLoaded()) { "PocketMind's brain is still waking up." }
        check(!generating.value) { "PocketMind is busy answering in the chat." }
        generating.value = true
        try {
            engine.resetConversation(system, config(), emptyList())
            val sb = StringBuilder()
            engine.generate("user", prompt, maxTokens = 1536).collect { sb.append(it) }
            ToolProtocol.stripThinking(sb.toString()).trim()
        } finally {
            kvNeedsReset = true
            generating.value = false
        }
    }

    private var conversationId: String = app.conversations.newId()
    private var conversationTitle = "New chat"
    private var genJob: Job? = null
    private var setupJob: Job? = null
    private var promptDirty = false
    /** Thinking or a verify pass went into the KV cache: re-open the chat (thinking stripped) before the next turn. */
    private var kvNeedsReset = false
    private var files: BrainFiles? = null

    init {
        refreshCustomModels()
        refreshMemories()
        refreshConversations()
        viewModelScope.launch {
            val t0 = System.currentTimeMillis()
            // Device detection probes the GPU through EGL, which can stall on some phones: never let it hold up the brain.
            val detect = viewModelScope.async(Dispatchers.Default) { runCatching { Settings.detect(app, brain.bytesNeeded()) }.getOrNull() }
            val res = withTimeoutOrNull(DETECT_TIMEOUT_MS) { detect.await() }
            if (res != null) applyDetected(res) else {
                log.add("startup: device detection slow or failed; loading with saved settings")
                viewModelScope.launch { detect.await()?.let { applyDetected(it) } }
            }
            log.add("startup: device detection ${System.currentTimeMillis() - t0} ms")
            setupAndLoad()
        }
        viewModelScope.launch {
            var first = true
            connectors.list.collect { if (first) first = false else promptDirty = true }
        }
        watchStartup()
    }

    private fun applyDetected(res: Pair<DeviceProfile, Tuning>) {
        val (profile, t) = res
        device.value = profile
        tuning.value = t
        if (settings.tunedVersion < Settings.TUNING_VERSION) {
            settings.applyTuning(t)
            settings.tunedVersion = Settings.TUNING_VERSION
        }
    }

    /** Never hang silently: if a startup step makes no progress for a long time, say so and offer Retry. */
    private fun watchStartup() = viewModelScope.launch {
        var lastKey = ""
        var since = System.currentTimeMillis()
        while (true) {
            delay(2_000)
            val st = engine.state.value
            if (st is EngineState.Loading && !engine.isLoaded()) {
                val key = "${st.what}|${(st.progress * 100).toInt()}"
                if (key != lastKey) { lastKey = key; since = System.currentTimeMillis(); if (startupProblem.value?.startsWith(SLOW) == true) startupProblem.value = null }
                else if (System.currentTimeMillis() - since > STALL_MS && startupProblem.value == null) {
                    startupProblem.value = "$SLOW \"${st.what}\" has not moved for ${STALL_MS / 60_000} minutes. You can keep waiting, or tap Retry."
                    log.add("startup: stalled at ${st.what} (${(st.progress * 100).toInt()}%)")
                }
            } else lastKey = ""
        }
    }

    // ---------------------------------------------------------------- brain

    val brainState get() = brain.state
    val engineStateFlow get() = engine.state

    /** Free RAM was under ~1.8 GB when the phone was checked: start small (8k context, no speculation). */
    private fun lowRamNow(): Boolean = device.value?.let { it.availRamBytes in 1 until 1_800_000_000L } == true

    private fun config(): EngineConfig {
        val low = lowRamNow()
        return EngineConfig(
            if (low) RuntimeTuning.MIN_CTX else settings.nCtx.coerceAtLeast(RuntimeTuning.MIN_CTX), settings.threads, settings.nBatch, settings.temperature,
            kvQuant = settings.kvQuant, flashAttn = true, draftMax = if (low) 0 else settings.draftMax,
        )
    }

    fun brainDescription(): String {
        val custom = settings.useCustomModel && settings.customModelPath != null
        return if (custom) "you are currently running a custom model file the user imported, with llama.cpp, shaped by the persona files below."
        else "your built-in brain is based on the open-weight Qwen3.5-2B model (Apache-2.0, Qwen team, Alibaba Cloud) with its vision projector, " +
            "run with llama.cpp, and shaped by the persona files below. It has had a first PocketMind fine-tune (LoRA round 1, persona); more training rounds are planned."
    }

    private fun systemPrompt() = app.persona.buildSystemPrompt(app.tools.toolBlock(), brainDescription())

    fun setupAndLoad() {
        if (setupJob?.isActive == true) return
        startupProblem.value = null
        setupJob = viewModelScope.launch {
            val custom = settings.customModelPath?.let { File(it) }?.takeIf { settings.useCustomModel && it.exists() }
            val t0 = System.currentTimeMillis()
            brain.ensureInstalled().onSuccess { f ->
                log.add("startup: brain files checked in ${System.currentTimeMillis() - t0} ms")
                files = f
                if (loadModel(custom ?: f.model, if (custom == null) f.mmproj else null)) startBackgroundExtras(f)
            }.onFailure { log.add("startup: setup failed: ${it.message}") }
        }
    }

    fun retrySetup() = setupAndLoad()

    /** Retry from the chat screen: stops a stuck load and starts again. */
    fun retryStartup() {
        if (engine.state.value is EngineState.Loading && !engine.isLoaded()) engine.abortLoad()
        setupJob?.cancel()
        startupProblem.value = null
        log.add("startup: retry requested")
        setupAndLoad()
    }

    /** Things chat does not need first: embedder + memory index, then the vision projector, each when the brain is idle. */
    private fun startBackgroundExtras(f: BrainFiles) {
        startEmbedder(f)
        if (f.mmproj != null && !settings.useCustomModel) viewModelScope.launch {
            delay(VISION_PRELOAD_DELAY_MS)
            while (generating.value) delay(2_000)
            val t0 = System.currentTimeMillis()
            val ok = engine.ensureVision()
            log.add("startup: vision ${if (ok) "ready" else "unavailable"} (${System.currentTimeMillis() - t0} ms, in background)")
        }
    }

    private fun startEmbedder(f: BrainFiles) = viewModelScope.launch {
        val emb = f.embedder ?: return@launch log.add("embedder missing: vector search off, keyword search only")
        val t0 = System.currentTimeMillis()
        if (engine.loadEmbedder(emb, 2)) {
            log.add("startup: embedder ready in ${System.currentTimeMillis() - t0} ms (bge-small-en-v1.5, background)")
            if (app.rag.open()) {
                // indexing is heavy: wait until the brain is not answering
                delay(INDEX_DELAY_MS)
                while (generating.value) delay(2_000)
                if (app.rag.count() == 0) { app.memory.reindexAll(); log.add("memory + persona indexed") }
                val n = app.rag.backfillVectors(); if (n > 0) log.add("embedded $n older chunks")
            } else log.add("RAG database unavailable: ${app.rag.lastError}")
        } else log.add("embedder failed to load")
    }

    private suspend fun loadModel(file: File, mmproj: File?): Boolean {
        promptDirty = false
        log.add("loading ${file.name}; ctx ${config().nCtx}, threads ${config().nThreads}, batch ${config().nBatch}, draft ${config().draftMax}; vision loads later")
        val t0 = System.currentTimeMillis()
        val sys = withContext(Dispatchers.Default) { systemPrompt() to app.tools.grammar() }
        log.add("startup: system prompt ${sys.first.length} chars")
        var ok = false
        engine.load(file, mmproj, config(), sys.first, sys.second) { log.add(it) }.onSuccess {
            log.add("startup: brain ready in ${(System.currentTimeMillis() - t0) / 1000}s (${engine.lastLoadReport})")
            if (messages.isNotEmpty()) replayHistory()
            startupProblem.value = null
            ok = true
            // a message typed while a failed load was retried: send it now
            queued.value?.let { q -> if (queueJob?.isActive != true) queueUntilReady(q, queuedTranslate) }
        }.onFailure {
            startupProblem.value = it.message ?: "PocketMind's brain could not start."
            log.add("load failed: ${it.message}")
        }
        return ok
    }

    private suspend fun replayHistory(trimTo: Int? = null) {
        val hist = historyForModel().let { h -> if (trimTo != null) h.takeLast(trimTo) else h }
        engine.resetConversation(systemPrompt(), config(), hist, app.tools.grammar())
        kvNeedsReset = false
        contextUsed.value = engine.contextUsed()
    }

    private fun historyForModel(): List<Pair<String, String>> = messages.filter { it.role == "user" || it.role == "assistant" || it.role == "tool" }.map { m ->
        val role = if (m.role == "assistant") "assistant" else "user"
        val content = if (m.role == "assistant") ToolProtocol.forHistory(m.raw) else m.raw.replace(MEDIA, "[media not kept in history]")
        role to content
    }

    fun useDeviceTuning() {
        tuning.value?.let { settings.applyTuning(it) }
        notice.value = "Applied device-tuned settings. Tap Apply to restart PocketMind's brain with them."
    }

    fun setThreads(n: Int) { settings.threads = n.coerceIn(1, 12) }
    fun setContext(n: Int) { settings.nCtx = n.coerceIn(RuntimeTuning.MIN_CTX, 65536) }

    fun reloadModel() {
        if (generating.value) return
        setupJob?.cancel()
        setupAndLoad()
    }

    // ---------------------------------------------------------------- advanced: custom model

    fun setUseCustomModel(on: Boolean) {
        settings.useCustomModel = on
        if (!on || settings.customModelPath != null) reloadModel()
    }

    fun importCustomModel(uri: Uri) = viewModelScope.launch {
        notice.value = "Importing model…"
        brain.importCustom(uri).onSuccess {
            refreshCustomModels(); notice.value = "Imported ${it.name}"
            settings.customModelPath = it.absolutePath
            if (settings.useCustomModel) reloadModel()
        }.onFailure { notice.value = "Import failed: ${it.message}" }
    }

    fun selectCustomModel(file: File) {
        settings.customModelPath = file.absolutePath
        if (settings.useCustomModel) reloadModel()
    }

    fun deleteCustomModel(file: File) {
        val wasActive = settings.customModelPath == file.absolutePath
        if (wasActive) settings.customModelPath = null
        brain.deleteCustom(file); refreshCustomModels()
        if (wasActive && settings.useCustomModel) reloadModel()
    }

    fun refreshCustomModels() { customModels.clear(); customModels.addAll(brain.customModels()) }

    // ---------------------------------------------------------------- attachments (vision)

    private fun maxFrames(): Int {
        val s = DeviceState.read(app)
        return RuntimeTuning.forTurn(tuning.value, settings.threads, s).maxFrames.coerceAtMost(settings.maxFrames)
    }

    private fun needVision(): Boolean {
        val possible = engine.visionReady || engine.visionAvailable ||
            (!engine.isLoaded() && !settings.useCustomModel && brain.mmprojFile.exists())
        if (!possible) { notice.value = "Vision isn't available with the current brain."; return false }
        if (!engine.visionReady && engine.isLoaded()) viewModelScope.launch { engine.ensureVision() }
        return true
    }

    fun attachImage(uri: Uri) = viewModelScope.launch {
        if (!needVision()) return@launch
        MediaInput.image(app, uri)?.let { attachment.value = Attachment("Image", listOf(it), "") } ?: run { notice.value = "Couldn't read that image" }
    }

    fun attachCamera(bmp: Bitmap) {
        if (!needVision()) return
        attachment.value = Attachment("Camera photo", listOf(MediaInput.bitmap(bmp)), "")
    }

    fun attachVideo(uri: Uri) = viewModelScope.launch {
        if (!needVision()) return@launch
        notice.value = "Sampling video frames…"
        runCatching { MediaInput.video(app, uri, maxFrames()) }.onSuccess { v ->
            attachment.value = Attachment("Video (${v.frames.size} frames)", v.frames, "[Video: ${v.coverage}. Each frame is labelled with its timestamp.]")
        }.onFailure { notice.value = "Couldn't read that video: ${it.message}" }
    }

    fun attachPdf(uri: Uri) = viewModelScope.launch {
        if (!needVision()) return@launch
        runCatching { MediaInput.pdfPages(app, uri, maxFrames().coerceAtMost(8)) }.onSuccess { (pages, total) ->
            attachment.value = Attachment("PDF (${pages.size} of $total pages)", pages,
                "[Document: ${pages.size} of $total pages rendered as images. Read the text exactly; say which pages were not included.]")
        }.onFailure { notice.value = "Couldn't open that PDF: ${it.message}" }
    }

    fun clearAttachment() { attachment.value = null }

    // ---------------------------------------------------------------- chat (ReAct loop + router + verify)

    fun send(text: String, translateTo: String? = null) {
        val typed = text.trim()
        val att = attachment.value
        if ((typed.isEmpty() && att == null) || generating.value) return
        if (!engine.isLoaded()) { queueUntilReady(typed, translateTo); return }
        val userText = if (translateTo != null) "Translate into $translateTo. Reply with the translation only.\n\n$typed" else typed.ifEmpty { "What is this?" }
        attachment.value = null
        val askThink = thinkNext.value
        thinkNext.value = false
        genJob = viewModelScope.launch {
            generating.value = true
            try {
                if (promptDirty || kvNeedsReset || engine.contextFull()) { promptDirty = false; replayHistory() }
                if (messages.none { it.role == "user" }) conversationTitle = userText.take(40)
                val state = DeviceState.read(app)
                val policy = RuntimeTuning.forTurn(tuning.value, settings.threads, state)
                engine.setThreads(policy.threads)
                val wantsThink = askThink || settings.thinking || Regex("(?i)\\b(think (it )?through|step by step|think hard|reason carefully)\\b").containsMatchIn(userText)
                val thinking = wantsThink && (policy.thinkingAllowed || askThink)
                val budget = if (policy.thinkingAllowed) settings.thinkBudget else policy.thinkBudget.coerceAtLeast(256)
                val now = SimpleDateFormat("EEE yyyy-MM-dd HH:mm zzz", Locale.US).format(Date())
                // small talk needs no memory lookup and no tools: answer straight away
                val quick = att == null && translateTo == null && isSmallTalk(userText)
                val memoryLines = if (quick) "" else runCatching { app.memory.turnContext(userText) }.getOrDefault("")
                val frames = att?.frames ?: emptyList()
                val raw = buildString {
                    appendLine("[Now: $now]")
                    appendLine(state.line(device.value))
                    policy.note?.let { appendLine("[Mode: $it]") }
                    if (memoryLines.isNotBlank()) appendLine(memoryLines)
                    att?.note?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
                    frames.forEach { appendLine("${it.label}: $MEDIA") }
                    if (quick) appendLine("[Small talk: reply directly, no tools.]")
                    append(userText)
                }
                messages += ChatMessage("user", (att?.let { "📎 ${it.label}\n" } ?: "") + typed.ifEmpty { userText }, raw)
                log.add("turn: thinking=$thinking budget=$budget frames=${frames.size} threads=${policy.threads}")

                var role = "user"
                var prompt = raw
                var lookups = 0
                var images = frames.map { it.image }
                var finalIdx = -1
                for (step in 0 until MAX_TOOL_STEPS + 1) {
                    val (reply, idx) = streamReply(role, prompt, thinking, budget, images)
                    images = emptyList()
                    // v0.4.1: the thinking stays in the KV cache instead of re-reading the whole chat next turn
                    // (it is still left out whenever the chat is re-opened from history).
                    finalIdx = idx
                    val calls = ToolProtocol.parse(reply)
                    if (calls.isEmpty() || step == MAX_TOOL_STEPS || !generating.value) break
                    if (quick) {
                        if (messages[idx].text == "(looking things up…)") messages[idx] = messages[idx].copy(text = "I'm here. What would you like to do?")
                        log.add("small talk: tool call skipped")
                        break
                    }
                    // router budget: at most LOOKUP_BUDGET lookups per question; extra lookups are refused, not run
                    val rawResults = calls.take(6).map { call ->
                        async {
                            val tool = app.tools.find(call.name)
                            val result = if (tool?.isLookup == true && lookups >= LOOKUP_BUDGET) {
                                "skipped: lookup budget ($LOOKUP_BUDGET per question) reached; answer with what you have and say what is unchecked"
                            } else {
                                if (tool?.isLookup == true) lookups++
                                app.tools.run(call)
                            }
                            call to result
                        }
                    }.awaitAll()
                    // Market sources send "CHART:{json}" lines: draw them in the chat, keep them out of the brain's context.
                    val charts = mutableListOf<String>()
                    val results = rawResults.map { (call, r) ->
                        val (ch, rest) = r.lines().partition { it.startsWith("CHART:") }
                        charts += ch.map { it.removePrefix("CHART:") }
                        call to rest.joinToString("\n")
                    }
                    results.forEach { (call, result) ->
                        messages += ChatMessage("tool", "${call.name} ${call.arguments}\n→ ${result.take(600)}", "", call.name)
                        if (call.name.startsWith("memory_")) refreshMemories()
                    }
                    val response = ToolProtocol.responses(results.map { (c, r) -> c.name to r })
                    // the tool turn's raw is the response block, kept on the last tool message for history replay
                    val last = messages.lastIndex
                    messages[last] = messages[last].copy(raw = response)
                    for (i in last - results.size + 1 until last) messages[i] = messages[i].copy(role = "toolview")
                    charts.distinct().take(2).forEach { json ->
                        val title = runCatching { org.json.JSONObject(json).optString("title") }.getOrDefault("Chart")
                        messages += ChatMessage("chart", title, json)
                    }
                    role = "user"; prompt = response
                }
                if (policy.verify && settings.verifyAnswers && lookups > 0 && finalIdx >= 0 && generating.value) verify(finalIdx)
            } catch (e: ContextFullException) {
                notice.value = "Working memory was full: PocketMind re-opened the chat with the most recent messages. Please send again."
                log.add("context full → reopened with recent history")
                replayHistory(trimTo = 8)
            } catch (e: Exception) {
                notice.value = "Generation error: ${e.message}"
                log.add("error: ${e.message}")
            } finally {
                generating.value = false
                contextUsed.value = engine.contextUsed()
                runCatching {
                    val perf = engine.perfStats()
                    engine.lastPerf = perf
                    tokensPerSec.value = engine.decodeTps()
                    log.add("speed: $perf; spec ${engine.specStats()}")
                }
                persist()
            }
        }
    }

    /** Holds the message (and any attachment) until the brain is ready, then sends it. */
    private fun queueUntilReady(text: String, translateTo: String?) {
        queued.value = text.ifEmpty { attachment.value?.label ?: "" }
        queuedTranslate = translateTo
        log.add("message queued until the brain is ready")
        if (queueJob?.isActive == true) return
        queueJob = viewModelScope.launch {
            engine.state.first { engine.isLoaded() || it is EngineState.Error }
            if (!engine.isLoaded()) return@launch   // failed: keep the queued text visible; Retry sends it after loading
            val q = queued.value ?: return@launch
            queued.value = null
            send(if (attachment.value != null && q == attachment.value?.label) "" else q, queuedTranslate)
        }
    }

    fun cancelQueued() { queued.value = null; queueJob?.cancel() }

    /** One verify pass on factual answers (CORE §15 step 5, Chain-of-Verification style). */
    private suspend fun verify(idx: Int) {
        val answer = messages.getOrNull(idx)?.text?.takeIf { it.isNotBlank() } ?: return
        val sb = StringBuilder()
        engine.generate("user",
            "[Verification pass, not from the user] Check your last answer against the tool results above: numbers, names, dates, citations. " +
                "If everything is supported, reply exactly VERIFIED. Otherwise reply with the corrected answer only, nothing else.",
            maxTokens = 600).collect { sb.append(it) }
        kvNeedsReset = true
        val v = ToolProtocol.visibleText(sb.toString())
        if (v.isNotBlank() && !v.trim().startsWith("VERIFIED", ignoreCase = true) && v.length > 20) {
            messages[idx] = ChatMessage("assistant", "$v\n\n_(revised after a self-check)_", v)
            log.add("verify: answer revised")
        } else log.add("verify: ok")
    }

    private suspend fun streamReply(role: String, prompt: String, thinking: Boolean, budget: Int, images: List<app.pocketmind.llm.RgbImage>): Pair<String, Int> {
        val idx = messages.size
        messages += ChatMessage("assistant", "", "")
        val sb = StringBuilder()
        var pieces = 0
        val t0 = System.nanoTime()
        var lastUi = 0L
        val maxTokens = if (thinking) MAX_TOKENS_THINKING else MAX_TOKENS
        engine.generate(role, prompt, maxTokens = maxTokens, thinking = thinking, thinkBudget = budget, images = images).collect { piece ->
            sb.append(piece); pieces++
            // stream to the screen as tokens arrive, at most ~25 redraws a second
            val nowNs = System.nanoTime()
            if (nowNs - lastUi >= 40_000_000L || pieces <= 2) {
                lastUi = nowNs
                val raw = (if (thinking) "<think>\n" else "") + sb.toString()
                messages[idx] = ChatMessage("assistant", ToolProtocol.visibleText(raw), raw, thought = ToolProtocol.thinking(raw))
            }
        }
        val raw = (if (thinking) "<think>\n" else "") + sb.toString()
        val visible = ToolProtocol.visibleText(raw).ifBlank { if (ToolProtocol.parse(raw).isNotEmpty()) "(looking things up…)" else "" }
        messages[idx] = ChatMessage("assistant", visible, raw, thought = ToolProtocol.thinking(raw))
        return raw to idx
    }

    fun stop() {
        generating.value = false
        engine.stop()
    }

    fun newConversation() {
        if (generating.value) return
        persist()
        conversationId = app.conversations.newId()
        conversationTitle = "New chat"
        messages.clear()
        viewModelScope.launch { if (engine.isLoaded()) replayHistory() }
        screen.value = Screen.Chat
    }

    fun openConversation(id: String) {
        if (generating.value) return
        persist()
        val c = app.conversations.load(id) ?: return
        conversationId = c.id
        conversationTitle = c.title
        messages.clear(); messages.addAll(c.messages)
        viewModelScope.launch { if (engine.isLoaded()) replayHistory() }
        screen.value = Screen.Chat
    }

    fun deleteConversation(id: String) {
        app.conversations.delete(id)
        viewModelScope.launch { app.memory.removeConversation(id) }
        if (id == conversationId) { messages.clear(); conversationId = app.conversations.newId() }
        refreshConversations()
    }

    private fun persist() {
        if (messages.isEmpty()) return
        val c = Conversation(conversationId, conversationTitle, System.currentTimeMillis(), messages.toList())
        app.conversations.save(c)
        refreshConversations()
        viewModelScope.launch { runCatching { app.memory.indexConversation(c) } }
    }

    private fun refreshConversations() { conversations.clear(); conversations.addAll(app.conversations.list()) }

    // ---------------------------------------------------------------- memory + documents

    fun refreshMemories() { memories.clear(); memories.addAll(app.memory.all()) }
    fun addMemory(text: String, category: String) = viewModelScope.launch {
        if (text.isNotBlank()) app.memory.save(text, category.ifBlank { "general" }); refreshMemories()
    }
    fun updateMemory(id: String, text: String) = viewModelScope.launch { app.memory.update(id, text); refreshMemories() }
    fun forgetMemory(id: String) = viewModelScope.launch { app.memory.forget(id); refreshMemories() }
    fun searchMemories(q: String): List<MemoryItem> = if (q.isBlank()) app.memory.all() else app.memoryStore.search(q, 20).map { it.first }

    /** Imports a text/markdown document into the local RAG index (docs_search). */
    fun importDocument(uri: Uri) = viewModelScope.launch {
        runCatching {
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "document"
            val text = withContext(Dispatchers.IO) { app.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() } }
            require(text.isNotBlank()) { "the file has no text" }
            app.rag.replace("doc", uri.toString(), name, RagStore.chunk(text), importance = 0.3)
            name
        }.onSuccess { notice.value = "Indexed $it for docs_search" }.onFailure { notice.value = "Import failed: ${it.message}" }
    }

    fun exportMemory(uri: Uri, password: String) = viewModelScope.launch {
        runCatching {
            val data = SecureStore.encryptExport(app.memoryStore.exportJson().toByteArray(), password.toCharArray())
            withContext(Dispatchers.IO) { app.contentResolver.openOutputStream(uri)!!.use { it.write(data) } }
        }.onSuccess { notice.value = "Memory exported (encrypted)" }.onFailure { notice.value = "Export failed: ${it.message}" }
    }

    fun importMemory(uri: Uri, password: String) = viewModelScope.launch {
        runCatching {
            val data = withContext(Dispatchers.IO) { app.contentResolver.openInputStream(uri)!!.use { it.readBytes() } }
            val n = app.memoryStore.importJson(String(SecureStore.decryptExport(data, password.toCharArray())))
            app.memory.reindexAll(); n
        }.onSuccess { refreshMemories(); notice.value = "Imported $it memories" }
            .onFailure { notice.value = "Import failed (wrong password or not a PocketMind export)" }
    }

    // ---------------------------------------------------------------- files: folder index + safe downloads

    val folderIndexer = FolderIndexer(app, app.rag)
    val folders = mutableStateListOf<String>().apply { addAll(folderIndexer.folders()) }
    val folderBusy = mutableStateOf<Int?>(null)

    fun indexFolder(uri: Uri) = viewModelScope.launch {
        folderBusy.value = 0
        runCatching { folderIndexer.index(uri) { n -> folderBusy.value = n } }
            .onSuccess { (done, skipped) -> notice.value = "Indexed $done files for docs_search ($skipped skipped: not text or over 2 MB)" }
            .onFailure { notice.value = "Folder index failed: ${it.message}" }
        folderBusy.value = null
        folders.clear(); folders.addAll(folderIndexer.folders())
    }

    fun forgetFolder(uri: String) { folderIndexer.forget(uri); folders.clear(); folders.addAll(folderIndexer.folders()) }

    fun scanUrl(url: String) = viewModelScope.launch {
        runCatching { downloader.fetchAndScan(url) }.onFailure { notice.value = "Download failed: ${it.message}" }
    }

    fun saveDownload(uri: Uri) = viewModelScope.launch {
        downloader.saveTo(uri).onSuccess { notice.value = "Saved" }.onFailure { notice.value = "Save failed: ${it.message}" }
    }

    // ---------------------------------------------------------------- voice in (Whisper base via sherpa-onnx, on the phone)

    val stt = WhisperStt(app)
    private val mic = MicRecorder()
    val listening = mutableStateOf(false)
    val transcribing = mutableStateOf(false)
    /** Transcribed speech waiting to be dropped into the message box. */
    val voiceText = mutableStateOf<String?>(null)

    fun startListening() {
        if (listening.value || transcribing.value) return
        if (!stt.bundled()) { notice.value = "Speech recognition isn't bundled in this build."; return }
        listening.value = true
        viewModelScope.launch {
            val pcm = runCatching { mic.record { listening.value } }.getOrElse {
                listening.value = false; notice.value = "Microphone error: ${it.message}"; return@launch
            }
            listening.value = false
            if (pcm.size < 8_000) return@launch      // under half a second
            transcribing.value = true
            stt.transcribe(pcm).onSuccess { t -> if (t.isNotBlank()) voiceText.value = t else notice.value = "Didn't catch that." }
                .onFailure { notice.value = "Speech recognition failed: ${it.message}"; log.add("stt: ${it.message}") }
            transcribing.value = false
        }
    }

    fun stopListening() { listening.value = false }

    // ---------------------------------------------------------------- connectors (MCP)

    fun searchRegistry(q: String) = viewModelScope.launch {
        registryBusy.value = true
        runCatching { McpRegistry.search(q) }.onSuccess { registryResults.clear(); registryResults.addAll(it) }
            .onFailure { notice.value = "Registry search failed: ${it.message}" }
        registryBusy.value = false
    }

    fun connect(server: RegistryServer, token: String?) = viewModelScope.launch {
        connectors.connect(server, token?.takeIf { it.isNotBlank() })
            .onSuccess { c -> notice.value = "${c.title}: ${c.status}" + if (c.tools.isNotEmpty()) " (${c.tools.size} tools)" else "" }
            .onFailure { notice.value = it.message }
    }

    fun setConnectorToken(id: String, token: String) = viewModelScope.launch {
        connectors.setToken(id, token)
        connectors.list.value.firstOrNull { it.id == id }?.let { notice.value = "${it.title}: ${connectors.refresh(it).status}" }
    }

    fun setConnectorEnabled(id: String, on: Boolean) = connectors.setEnabled(id, on)
    fun removeConnector(id: String) = connectors.remove(id)

    companion object {
        const val MAX_TOOL_STEPS = 3
        /** Default reply cap (tokens); thinking turns get more room. */
        const val MAX_TOKENS = 768
        const val MAX_TOKENS_THINKING = 1536
        private val SMALL_TALK = Regex(
            "^(hi|hey|hello|hiya|yo|sup|thanks|thank you|thx|ty|ok|okay|k|cool|nice|great|awesome|good (morning|afternoon|evening|night)|bye|goodbye|see you|lol|haha|how are you|how's it going|what's up|whats up|who are you|what are you)\\b.*",
            RegexOption.IGNORE_CASE)

        /** Greetings, thanks and acknowledgements: no tools or memory lookup needed. */
        fun isSmallTalk(text: String): Boolean {
            val t = text.trim().trimEnd('!', '.', '?', ' ')
            if (t.isEmpty() || t.length > 40 || t.any { it.isDigit() }) return false
            return t.split(Regex("\\s+")).size <= 6 && SMALL_TALK.matches(t)
        }
        const val LOOKUP_BUDGET = 3
        const val MEDIA = "<__media__>"
        const val DETECT_TIMEOUT_MS = 4_000L
        const val STALL_MS = 180_000L
        const val VISION_PRELOAD_DELAY_MS = 20_000L
        const val INDEX_DELAY_MS = 15_000L
        const val SLOW = "Still starting:"
    }
}
