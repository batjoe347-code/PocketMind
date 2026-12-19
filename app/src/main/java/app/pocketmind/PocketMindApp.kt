package app.pocketmind

import android.app.Application
import android.content.Context
import app.pocketmind.chat.ConversationStore
import app.pocketmind.device.DeviceProfile
import app.pocketmind.device.DeviceProfiler
import app.pocketmind.knowledge.KnowledgeRegistry
import app.pocketmind.llm.LlamaEngine
import app.pocketmind.memory.MemoryStore
import app.pocketmind.models.ModelCatalog
import app.pocketmind.models.ModelManager
import app.pocketmind.models.Recommendation
import app.pocketmind.persona.PersonaLoader
import app.pocketmind.tools.ToolRunner

/** Holds app-wide singletons. No network calls happen here; nothing is sent to any AI provider. */
class PocketMindApp : Application() {
    lateinit var engine: LlamaEngine; private set
    lateinit var models: ModelManager; private set
    lateinit var memory: MemoryStore; private set
    lateinit var persona: PersonaLoader; private set
    lateinit var knowledge: KnowledgeRegistry; private set
    lateinit var tools: ToolRunner; private set
    lateinit var conversations: ConversationStore; private set
    lateinit var settings: Settings; private set

    override fun onCreate() {
        super.onCreate()
        engine = LlamaEngine(this)
        models = ModelManager(this)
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

    var firstLaunchDone: Boolean
        get() = p.getBoolean("first_launch_done", false)
        set(v) = p.edit().putBoolean("first_launch_done", v).apply()
    var modelPath: String?
        get() = p.getString("model_path", null)
        set(v) = p.edit().putString("model_path", v).apply()
    var recommendedModelId: String?
        get() = p.getString("recommended_model", null)
        set(v) = p.edit().putString("recommended_model", v).apply()
    var threads: Int
        get() = p.getInt("threads", 4)
        set(v) = p.edit().putInt("threads", v).apply()
    var nCtx: Int
        get() = p.getInt("n_ctx", 10240)
        set(v) = p.edit().putInt("n_ctx", v).apply()
    var temperature: Float
        get() = p.getFloat("temperature", 0.6f)
        set(v) = p.edit().putFloat("temperature", v).apply()

    /** Applies the device-based recommendation (first launch, or when the user taps "Use recommended"). */
    fun applyRecommendation(r: Recommendation) {
        recommendedModelId = r.model.id
        threads = r.threads
        nCtx = r.nCtx
    }

    companion object {
        fun detect(context: Context): Pair<DeviceProfile, Recommendation> {
            val profile = DeviceProfiler.profile(context)
            return profile to ModelCatalog.recommend(profile)
        }
    }
}
