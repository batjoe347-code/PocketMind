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

/** Holds app-wide singletons. No network calls happen here; nothing is sent to any AI provider. */
class PocketMindApp : Application() {
    lateinit var engine: LlamaEngine; private set
    lateinit var brain: BuiltInBrain; private set
    lateinit var memory: MemoryStore; private set
    lateinit var persona: PersonaLoader; private set
    lateinit var knowledge: KnowledgeRegistry; private set
    lateinit var tools: ToolRunner; private set
    lateinit var conversations: ConversationStore; private set
    lateinit var settings: Settings; private set

    override fun onCreate() {
        super.onCreate()
        engine = LlamaEngine(this)
        brain = BuiltInBrain(this)
        memory = MemoryStore(this)
        persona = PersonaLoader(this)
        knowledge = KnowledgeRegistry(this)
        tools = ToolRunner(memory, persona, knowledge)
        conversations = ConversationStore(this)
        settings = Settings(this)
    }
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
    }

    companion object {
        const val TUNING_VERSION = 2

        fun detect(context: Context, brainBytesNeeded: Long): Pair<DeviceProfile, Tuning> {
            val profile = DeviceProfiler.profile(context)
            return profile to RuntimeTuning.forDevice(profile, brainBytesNeeded)
        }
    }
}
