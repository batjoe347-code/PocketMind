package app.pocketmind

import android.app.Application
import android.content.Context
import app.pocketmind.chat.ConversationStore
import app.pocketmind.device.DeviceProfile
import app.pocketmind.device.DeviceProfiler
import app.pocketmind.knowledge.KnowledgeRegistry
import app.pocketmind.llm.LlamaEngine
import app.pocketmind.memory.MemoryStore
import app.pocketmind.models.BuiltInBrain
import app.pocketmind.models.RuntimeTuning
import app.pocketmind.models.Tuning
import app.pocketmind.persona.PersonaLoader
import app.pocketmind.tools.ToolRunner
import app.pocketmind.knowledge.KnowledgeRouter
import app.pocketmind.knowledge.OfflinePacks
import app.pocketmind.mcp.ConnectorManager
import app.pocketmind.memory.MemoryManager
import app.pocketmind.rag.RagStore
import app.pocketmind.security.SecureStore

/** Holds app-wide singletons. Thinking happens on the phone; nothing is sent to any AI provider. */
class PocketMindApp : Application() {
    lateinit var engine: LlamaEngine; private set
    lateinit var brain: BuiltInBrain; private set
    lateinit var secure: SecureStore; private set
    lateinit var memoryStore: MemoryStore; private set
    lateinit var rag: RagStore; private set
    lateinit var memory: MemoryManager; private set
    lateinit var persona: PersonaLoader; private set
    lateinit var knowledge: KnowledgeRegistry; private set
    lateinit var packs: OfflinePacks; private set
    lateinit var router: KnowledgeRouter; private set
    lateinit var connectors: ConnectorManager; private set
    lateinit var tools: ToolRunner; private set
    lateinit var conversations: ConversationStore; private set
    lateinit var settings: Settings; private set
    lateinit var downloader: app.pocketmind.files.SafeDownloader; private set
    lateinit var selfEdit: app.pocketmind.selfedit.SelfEditStore; private set
    val log = DevLog()

    override fun onCreate() {
        super.onCreate()
        log.attach(java.io.File(filesDir, "devlog.txt"))
        log.add("app start (v${runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"})")
        engine = LlamaEngine(this)
        brain = BuiltInBrain(this)
        secure = SecureStore(this)
        memoryStore = MemoryStore(this, secure)
        val embed: suspend (String) -> FloatArray? = { engine.embed(it) }
        rag = RagStore(this, embed)
        persona = PersonaLoader(this)
        memory = MemoryManager(memoryStore, rag, persona)
        knowledge = KnowledgeRegistry(this)
        packs = OfflinePacks(this)
        router = KnowledgeRouter(this, knowledge, packs, embed)
        connectors = ConnectorManager(runCatching { secure.prefs("connectors") }.getOrElse { getSharedPreferences("connectors_plain", Context.MODE_PRIVATE) })
        downloader = app.pocketmind.files.SafeDownloader(this)
        // GitHub token for self-edit mode: Keystore-encrypted prefs only (never a plain fallback).
        selfEdit = app.pocketmind.selfedit.SelfEditStore(runCatching { secure.prefs("github") }.getOrNull(), getSharedPreferences("selfedit", Context.MODE_PRIVATE))
        tools = ToolRunner(memory, persona, router, connectors, downloader)
        conversations = ConversationStore(this)
        settings = Settings(this)
    }
}

/** A small in-app log for Settings → Developer info, kept on disk so a stuck startup can be read after a restart. */
class DevLog {
    private val lines = ArrayDeque<String>()
    private val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
    private var file: java.io.File? = null

    @Synchronized fun attach(f: java.io.File) {
        file = f
        runCatching {
            if (f.exists()) {
                val prev = f.readLines().takeLast(120)
                prev.forEach { lines.addLast(it) }
                f.writeText(prev.joinToString("\n", postfix = if (prev.isEmpty()) "" else "\n"))
            }
        }
    }

    @Synchronized fun add(msg: String) {
        val line = "${fmt.format(java.util.Date())} $msg"
        lines.addLast(line)
        while (lines.size > 300) lines.removeFirst()
        runCatching { file?.appendText(line.replace('\n', ' ') + "\n") }
    }
    @Synchronized fun all(): List<String> = lines.toList()
}

/** User settings, auto-filled from device detection on first launch. */
class Settings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Bumped when the tuning rules change, so phones updating from v0.1.0 get re-tuned once. */
    var tunedVersion: Int
        get() = p.getInt("tuned_version", 0)
        set(v) = p.edit().putInt("tuned_version", v).apply()
    var threads: Int
        get() = p.getInt("threads", 4)
        set(v) = p.edit().putInt("threads", v).apply()
    var nCtx: Int
        get() = p.getInt("n_ctx", RuntimeTuning.MIN_CTX)
        set(v) = p.edit().putInt("n_ctx", v).apply()
    var nBatch: Int
        get() = p.getInt("n_batch", 512)
        set(v) = p.edit().putInt("n_batch", v).apply()
    var temperature: Float
        get() = p.getFloat("temperature", 0.6f)
        set(v) = p.edit().putFloat("temperature", v).apply()
    var draftMax: Int
        get() = p.getInt("draft_max", 4)
        set(v) = p.edit().putInt("draft_max", v).apply()
    var thinkBudget: Int
        get() = p.getInt("think_budget", 768)
        set(v) = p.edit().putInt("think_budget", v).apply()
    var maxFrames: Int
        get() = p.getInt("max_frames", 16)
        set(v) = p.edit().putInt("max_frames", v).apply()
    /** Thinking mode for every answer (off: only when the user taps Think or asks). */
    var thinking: Boolean
        get() = p.getBoolean("thinking", false)
        set(v) = p.edit().putBoolean("thinking", v).apply()
    var kvQuant: Boolean
        get() = p.getBoolean("kv_quant", true)
        set(v) = p.edit().putBoolean("kv_quant", v).apply()
    var verifyAnswers: Boolean
        get() = p.getBoolean("verify", false)   // off by default since v0.4.1: a second pass doubled answer time
        set(v) = p.edit().putBoolean("verify", v).apply()
    /** Two-brain router (Qwen3.5-0.8B for quick turns). Stub: the small brain is not bundled (APK size). */
    var twoBrain: Boolean
        get() = p.getBoolean("two_brain", false)
        set(v) = p.edit().putBoolean("two_brain", v).apply()

    /** Advanced, off by default: run an imported .gguf instead of the built-in brain. */
    var useCustomModel: Boolean
        get() = p.getBoolean("use_custom_model", false)
        set(v) = p.edit().putBoolean("use_custom_model", v).apply()
    var customModelPath: String?
        get() = p.getString("custom_model_path", null)
        set(v) = p.edit().putString("custom_model_path", v).apply()

    fun applyTuning(t: Tuning) {
        threads = t.threads
        nCtx = t.nCtx
        nBatch = t.nBatch
        draftMax = t.draftMax
        thinkBudget = t.thinkBudget
        maxFrames = t.maxFrames
    }

    companion object {
        const val TUNING_VERSION = 4   // v0.4.1: performance-core threads, bigger prompt batch

        fun detect(context: Context, brainBytesNeeded: Long): Pair<DeviceProfile, Tuning> {
            val profile = DeviceProfiler.profile(context)
            return profile to RuntimeTuning.forDevice(profile, brainBytesNeeded)
        }
    }
}
