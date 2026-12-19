package app.pocketmind.memory

import android.content.Context
import app.pocketmind.security.SecureStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class MemoryItem(
    val id: String,
    val text: String,
    val category: String,
    val assumption: Boolean,
    val source: String,
    val createdAt: Long,
    val updatedAt: Long,
    /** 1 normal, 2 important ("!"), 3 critical ("!!"). */
    val importance: Int = 1,
) {
    fun toJson() = JSONObject().put("id", id).put("text", text).put("category", category)
        .put("assumption", assumption).put("source", source).put("createdAt", createdAt).put("updatedAt", updatedAt).put("importance", importance)

    companion object {
        fun fromJson(o: JSONObject) = MemoryItem(
            o.getString("id"), o.getString("text"), o.optString("category", "general"),
            o.optBoolean("assumption", false), o.optString("source", "user"),
            o.optLong("createdAt"), o.optLong("updatedAt"), o.optInt("importance", 1)
        )
    }
}

/**
 * Local, editable memory, encrypted at rest (AES-256-GCM, key in the Android Keystore).
 * Never leaves the phone unless the user exports it (password-encrypted).
 * v0.2.0's plaintext memory.json is migrated on first start and then deleted.
 */
class MemoryStore(context: Context, private val secure: SecureStore) {
    private val legacy = File(context.filesDir, "memory.json")
    private val file = File(context.filesDir, "memory.enc")
    private val lock = Any()
    private var items: MutableList<MemoryItem> = load()

    private fun parse(text: String): MutableList<MemoryItem> = runCatching {
        val arr = JSONArray(text)
        (0 until arr.length()).map { MemoryItem.fromJson(arr.getJSONObject(it)) }.toMutableList()
    }.getOrDefault(mutableListOf())

    private fun load(): MutableList<MemoryItem> {
        secure.readText(file)?.let { return parse(it) }
        if (legacy.exists()) {
            val migrated = parse(legacy.readText())
            runCatching { secure.writeText(file, JSONArray().apply { migrated.forEach { put(it.toJson()) } }.toString()) }
                .onSuccess { legacy.delete() }
            return migrated
        }
        return mutableListOf()
    }

    private fun persist() {
        secure.writeText(file, JSONArray().apply { items.forEach { put(it.toJson()) } }.toString())
    }

    fun get(id: String): MemoryItem? = synchronized(lock) { items.firstOrNull { it.id == id } }

    /** Plain JSON of every memory (for the password-encrypted export). */
    fun exportJson(): String = synchronized(lock) { JSONArray().apply { items.forEach { put(it.toJson()) } }.toString(2) }

    /** Merges an export back in (by id). Returns how many were added or replaced. */
    fun importJson(text: String): Int = synchronized(lock) {
        val incoming = parse(text)
        incoming.forEach { m -> items.removeAll { it.id == m.id }; items.add(m) }
        persist(); incoming.size
    }

    fun all(): List<MemoryItem> = synchronized(lock) { items.sortedByDescending { it.updatedAt } }

    fun save(text: String, category: String = "general", assumption: Boolean = false, source: String = "user", importance: Int = 1): MemoryItem = synchronized(lock) {
        val now = System.currentTimeMillis()
        val item = MemoryItem(UUID.randomUUID().toString().take(8), text.trim(), category, assumption, source, now, now, importance.coerceIn(1, 3))
        items.add(item); persist(); item
    }

    fun update(id: String, text: String? = null, category: String? = null, assumption: Boolean? = null): MemoryItem? = synchronized(lock) {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0) return null
        val old = items[i]
        val new = old.copy(
            text = text?.trim() ?: old.text, category = category ?: old.category,
            assumption = assumption ?: old.assumption, updatedAt = System.currentTimeMillis()
        )
        items[i] = new; persist(); new
    }

    fun forget(id: String): Boolean = synchronized(lock) {
        val removed = items.removeAll { it.id == id }
        if (removed) persist()
        removed
    }

    fun search(query: String, limit: Int = 5): List<Pair<MemoryItem, Double>> = synchronized(lock) {
        Bm25.rank(items.toList(), { "${it.category} ${it.text}" }, query, limit)
    }
}
