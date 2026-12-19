package app.pocketmind.llm

/** JNI bindings to app/src/main/cpp/pocketmind_jni.cpp. Call only from LlamaEngine's single thread. */
internal object LlamaNative {
    init {
        System.loadLibrary("pocketmind")
    }

    external fun init(nativeLibDir: String)
    /** [mmprojPath] may be "" (no vision). */
    external fun load(modelPath: String, mmprojPath: String): Int
    external fun prepare(nCtx: Int, nThreads: Int, nBatch: Int, temperature: Float, kvQuant: Boolean, flashAttn: Boolean, draftMax: Int): Int
    external fun setToolGrammar(gbnf: String): Int
    external fun setThreads(n: Int)
    external fun setDraftMax(n: Int): Int
    external fun systemInfo(): String
    external fun visionReady(): Boolean
    external fun processSystemPrompt(prompt: String, cachePath: String): Int
    external fun addHistory(role: String, content: String): Int
    /** Images are packed RGB (w*h*3 bytes); the text marks each with <__media__>. */
    external fun processPrompt(
        role: String, text: String, nPredict: Int, thinking: Boolean, thinkBudget: Int,
        images: Array<ByteArray>?, widths: IntArray?, heights: IntArray?,
    ): Int
    external fun generateNextToken(): String?
    external fun finishTurn()
    external fun contextUsed(): Int
    external fun contextFull(): Boolean
    external fun specStats(): String
    external fun unload()

    external fun loadEmbedder(path: String, nThreads: Int): Int
    external fun embed(text: String): FloatArray?
    external fun unloadEmbedder()

    external fun shutdown()
}
