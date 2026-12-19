package app.pocketmind.knowledge

/**
 * A pluggable, keyless, public knowledge source. To add one: implement this interface and add it
 * to [KnowledgeRegistry.all]. It then appears on the Sources screen and in the model's tool list.
 */
interface KnowledgeSource {
    /** Stable id the model uses in tool calls, e.g. "wikipedia". */
    val id: String
    val name: String
    /** One line for the model and the Sources screen: what it is good for and how to query it. */
    val description: String
    val homepage: String
    /** Data license / terms, shown on the Sources screen. */
    val terms: String
    val enabledByDefault: Boolean get() = true
    /** How long an answer may be reused. Live market sources use ~1 minute. */
    val cacheTtlMs: Long get() = 30 * 60_000L

    /** Returns plain text (already trimmed for a small context window). Throws on failure. */
    suspend fun query(query: String, lang: String = "en", limit: Int = 5): String
}

class KnowledgeException(message: String) : Exception(message)
