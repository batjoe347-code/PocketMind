package app.pocketmind.llm

/** JNI bindings to app/src/main/cpp/pocketmind_jni.cpp. Call only from LlamaEngine's single thread. */
internal object LlamaNative {
    init {
        System.loadLibrary("pocketmind")
    }

    external fun init(nativeLibDir: String)
    external fun load(modelPath: String): Int
    external fun prepare(nCtx: Int, nThreads: Int, nBatch: Int, temperature: Float): Int
    external fun systemInfo(): String
    external fun processSystemPrompt(prompt: String, cachePath: String): Int
    external fun addHistory(role: String, content: String): Int
    external fun processPrompt(role: String, text: String, nPredict: Int): Int
    external fun generateNextToken(): String?
    external fun finishTurn()
    external fun contextUsed(): Int
    external fun unload()
    external fun shutdown()
}
