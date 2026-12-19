package app.pocketmind.chat

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pocketmind.PocketMindApp
import app.pocketmind.Settings
import app.pocketmind.device.DeviceProfile
import app.pocketmind.llm.EngineConfig
import app.pocketmind.llm.EngineState
import app.pocketmind.memory.MemoryItem
import app.pocketmind.models.ModelSpec
import app.pocketmind.models.Recommendation
import app.pocketmind.tools.ToolProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Screen { Chat, Models, Device, Sources, Memory }

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as PocketMindApp
    val engine = app.engine
    val models = app.models
    val knowledge = app.knowledge
    val settings: Settings = app.settings

    val screen = mutableStateOf(Screen.Chat)
    val device = mutableStateOf<DeviceProfile?>(null)
    val recommendation = mutableStateOf<Recommendation?>(null)
    val messages = mutableStateListOf<ChatMessage>()
    val conversations = mutableStateListOf<Conversation>()
    val memories = mutableStateListOf<MemoryItem>()
    val installed = mutableStateListOf<File>()
    val generating = mutableStateOf(false)
    val notice = mutableStateOf<String?>(null)
    val contextUsed = mutableStateOf(0)

    private var conversationId: String = app.conversations.newId()
    private var conversationTitle = "New chat"
    private var genJob: Job? = null
    private var downloadJob: Job? = null
    private var promptDirty = false

    init {
        refreshInstalled()
        refreshMemories()
        refreshConversations()
        viewModelScope.launch {
            val (profile, rec) = withContext(Dispatchers.Default) { Settings.detect(app) }
            device.value = profile
            recommendation.value = rec
            if (!settings.firstLaunchDone) {
                settings.applyRecommendation(rec)
                settings.firstLaunchDone = true
                screen.value = Screen.Device
            }
            autoLoad()
        }
        viewModelScope.launch { knowledge.enabled.drop(1).collect { promptDirty = true } }
    }

    // ---------------------------------------------------------------- models

    private fun config() = EngineConfig(settings.nCtx, settings.threads, settings.temperature)

    private fun systemPrompt() = app.persona.buildSystemPrompt(app.tools.instructions())

    private suspend fun autoLoad() {
        val path = settings.modelPath?.let { File(it) }?.takeIf { it.exists() }
            ?: recommendation.value?.model?.let { models.fileFor(it) }?.takeIf { it.exists() }
            ?: installed.firstOrNull()
        if (path != null) loadModel(path)
    }

    fun selectModel(file: File) = viewModelScope.launch { loadModel(file) }

    private suspend fun loadModel(file: File) {
        settings.modelPath = file.absolutePath
        promptDirty = false
        engine.load(file, config(), systemPrompt()).onSuccess {
            replayHistory()
        }.onFailure { notice.value = it.message }
    }

    private suspend fun replayHistory() {
        if (messages.isEmpty()) { contextUsed.value = engine.contextUsed(); return }
        engine.resetConversation(systemPrompt(), config(), historyForModel())
        contextUsed.value = engine.contextUsed()
    }

    private fun historyForModel(): List<Pair<String, String>> = messages.map { m ->
        (if (m.role == "assistant") "assistant" else "user") to m.raw
    }

    fun download(spec: ModelSpec) {
        if (downloadJob?.isActive == true) return
        downloadJob = viewModelScope.launch {
            models.download(spec).onSuccess {
                refreshInstalled()
                if (!engine.isLoaded()) loadModel(it)
            }.onFailure { notice.value = "Download paused: ${it.message}. Tap Resume to continue." }
        }
    }

    fun cancelDownload() { downloadJob?.cancel() }

    fun importModel(uri: Uri) = viewModelScope.launch {
        notice.value = "Importing model…"
        models.import(uri).onSuccess {
            refreshInstalled(); notice.value = "Imported ${it.name}"
            if (!engine.isLoaded()) loadModel(it)
        }.onFailure { notice.value = "Import failed: ${it.message}" }
    }

    fun deleteModel(file: File) {
        if (settings.modelPath == file.absolutePath) settings.modelPath = null
        models.delete(file); refreshInstalled()
    }

    fun refreshInstalled() { installed.clear(); installed.addAll(models.installed()) }

    fun useRecommended() {
        recommendation.value?.let { settings.applyRecommendation(it) }
        notice.value = "Applied recommended settings. Reload the model to use them."
    }

    fun setThreads(n: Int) { settings.threads = n.coerceIn(1, 12) }
    fun setContext(n: Int) { settings.nCtx = n.coerceIn(4096, 32768) }

    fun reloadModel() { settings.modelPath?.let { selectModel(File(it)) } }

    // ---------------------------------------------------------------- chat

    fun send(text: String) {
        val userText = text.trim()
        if (userText.isEmpty() || generating.value) return
        if (!engine.isLoaded()) { notice.value = "No model loaded yet. Open Models to download or import one."; return }
        genJob = viewModelScope.launch {
            generating.value = true
            try {
                if (promptDirty) { promptDirty = false; replayHistoryWithNewPrompt() }
                if (messages.isEmpty()) conversationTitle = userText.take(40)
                val now = SimpleDateFormat("EEE yyyy-MM-dd HH:mm zzz", Locale.US).format(Date())
                val raw = "[Now: $now]\n$userText"
                messages += ChatMessage("user", userText, raw)
                var role = "user"
                var prompt = raw
                for (step in 0 until MAX_TOOL_STEPS + 1) {
                    val reply = streamReply(role, prompt)
                    val calls = ToolProtocol.parse(reply)
                    if (calls.isEmpty() || step == MAX_TOOL_STEPS || !generating.value) break
                    val call = calls.first()
                    val result = app.tools.run(call)
                    val response = ToolProtocol.response(call.name, result)
                    messages += ChatMessage("tool", "${call.name} ${call.arguments}\n→ ${result.take(600)}", response, call.name)
                    if (call.name.startsWith("memory_")) refreshMemories()
                    role = "user"; prompt = response
                }
            } catch (e: Exception) {
                notice.value = "Generation error: ${e.message}"
            } finally {
                generating.value = false
                contextUsed.value = engine.contextUsed()
                persist()
            }
        }
    }

    private suspend fun streamReply(role: String, prompt: String): String {
        val idx = messages.size
        messages += ChatMessage("assistant", "", "")
        val sb = StringBuilder()
        engine.generate(role, prompt).collect { piece ->
            sb.append(piece)
            val raw = sb.toString()
            messages[idx] = ChatMessage("assistant", ToolProtocol.visibleText(raw), raw)
        }
        val raw = sb.toString()
        messages[idx] = ChatMessage("assistant", ToolProtocol.visibleText(raw).ifBlank { if (ToolProtocol.parse(raw).isNotEmpty()) "(using a tool…)" else "" }, raw)
        return raw
    }

    private suspend fun replayHistoryWithNewPrompt() {
        engine.resetConversation(systemPrompt(), config(), historyForModel())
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
        viewModelScope.launch { replayHistory() }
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
        if (id == conversationId) { messages.clear(); conversationId = app.conversations.newId() }
        refreshConversations()
    }

    private fun persist() {
        if (messages.isEmpty()) return
        app.conversations.save(Conversation(conversationId, conversationTitle, System.currentTimeMillis(), messages.toList()))
        refreshConversations()
    }

    private fun refreshConversations() { conversations.clear(); conversations.addAll(app.conversations.list()) }

    // ---------------------------------------------------------------- memory

    fun refreshMemories() { memories.clear(); memories.addAll(app.memory.all()) }
    fun addMemory(text: String, category: String) { if (text.isNotBlank()) app.memory.save(text, category.ifBlank { "general" }); refreshMemories() }
    fun updateMemory(id: String, text: String) { app.memory.update(id, text); refreshMemories() }
    fun forgetMemory(id: String) { app.memory.forget(id); refreshMemories() }
    fun searchMemories(q: String): List<MemoryItem> = if (q.isBlank()) app.memory.all() else app.memory.search(q, 20).map { it.first }

    // ---------------------------------------------------------------- sources

    fun setSourceEnabled(id: String, on: Boolean) = knowledge.setEnabled(id, on)
    fun clearSourceCache() { knowledge.http.clearCache(); notice.value = "Source cache cleared" }

    val engineStateFlow get() = engine.state
    fun isReady(s: EngineState) = s is EngineState.Ready

    companion object {
        const val MAX_TOOL_STEPS = 4
    }
}
