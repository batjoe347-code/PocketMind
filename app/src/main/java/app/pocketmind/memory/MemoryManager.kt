package app.pocketmind.memory

import app.pocketmind.chat.Conversation
import app.pocketmind.persona.PersonaLoader
import app.pocketmind.rag.Passage
import app.pocketmind.rag.RagStore

/**
 * MemGPT-style memory tiers (after Letta/MemGPT, Apache-2.0, and Generative Agents' retrieval):
 *  - core:     the persona boot set in the system prompt (KV-cached) + pinned memories (importance 3),
 *              injected into each turn so editing them never invalidates the persona cache;
 *  - recall:   past conversations, indexed per chat (source "chat");
 *  - archival: saved memories ("memory"), the MEMORY.md record and persona Part B ("persona"),
 *              imported documents ("doc") and indexed folders ("file").
 * Retrieval scores relevance first, then importance, then recency (RagStore.search). When the
 * vector index is unavailable, BM25 over the memory list is the fallback.
 */
class MemoryManager(val store: MemoryStore, val rag: RagStore, private val persona: PersonaLoader) {

    fun all() = store.all()

    suspend fun save(text: String, category: String = "general", assumption: Boolean = false, source: String = "user", importance: Int = 1): MemoryItem {
        val m = store.save(text, category, assumption, source, importance)
        index(m)
        return m
    }

    suspend fun update(id: String, text: String?): MemoryItem? = store.update(id, text)?.also { index(it) }

    suspend fun forget(id: String): Boolean {
        val ok = store.forget(id)
        if (ok) rag.delete("memory", id)
        return ok
    }

    private suspend fun index(m: MemoryItem) {
        rag.replace("memory", m.id, m.category, listOf(label(m)), importance = m.importance / 3.0, created = m.createdAt)
    }

    private fun label(m: MemoryItem) = (if (m.assumption) "ASSUMPTION: " else "") + m.text

    /** Rebuilds the memory + persona parts of the index (first start, or after an import). */
    suspend fun reindexAll() {
        if (!rag.open()) return
        rag.deleteSource("memory")
        store.all().forEach { index(it) }
        rag.deleteSource("persona")
        persona.retrievableSections().forEach { s ->
            rag.replace("persona", "${s.file}#${s.title}", "${s.file} — ${s.title}", RagStore.chunk(s.body), importance = 0.4)
        }
    }

    /** Indexes one conversation's turns for recall (user + visible assistant text only). */
    suspend fun indexConversation(c: Conversation) {
        val text = c.messages.filter { it.role == "user" || it.role == "assistant" }
            .joinToString("\n") { (if (it.role == "user") "User: " else "PocketMind: ") + it.text }
        rag.replace("chat", c.id, "Chat: ${c.title}", RagStore.chunk(text, 1000, 120), importance = 0.2, created = c.updatedAt)
    }

    suspend fun removeConversation(id: String) = rag.delete("chat", id)

    private suspend fun search(query: String, limit: Int, sources: Set<String>): List<Passage> =
        if (rag.available || rag.open()) rag.search(query, limit, sources) else emptyList()

    /** Tool output for memory_search / docs_search. */
    suspend fun searchForTool(query: String, limit: Int, docs: Boolean): String {
        val sources = if (docs) setOf("doc", "file") else setOf("memory", "persona", "chat")
        val hits = search(query, limit.coerceIn(1, 10), sources)
        if (hits.isEmpty() && !docs) {
            val bm = store.search(query, limit)
            if (bm.isNotEmpty()) return bm.joinToString("\n") { (m, _) -> "[${m.id}] ${label(m)} (${m.category})" }
        }
        if (hits.isEmpty()) return if (docs) "no matching documents (import some in Settings → Memory → Documents)" else "no matching memories"
        return hits.joinToString("\n") { p ->
            val head = when (p.source) {
                "memory" -> "[${p.ref}]"
                "chat" -> "[past chat ${p.title.removePrefix("Chat: ")}]"
                else -> "[${p.title}]"
            }
            "$head ${p.text.take(700)}"
        }
    }

    /**
     * Per-turn core context: pinned memories plus the few most relevant memory lines for this
     * message (CORE §16: relevance, then importance, then recency; never padded).
     */
    suspend fun turnContext(message: String, max: Int = 4): String {
        val pinned = store.all().filter { it.importance >= 3 }.take(5)
        val relevant = search(message, max + pinned.size, setOf("memory"))
            .filter { p -> pinned.none { it.id == p.ref } && p.score > 0.35 }
            .take(max)
        if (pinned.isEmpty() && relevant.isEmpty()) return ""
        return buildString {
            pinned.forEach { appendLine("[Relevant memory ${it.id}] ${label(it)}") }
            relevant.forEach { appendLine("[Relevant memory ${it.ref}] ${it.text}") }
        }.trim()
    }
}
