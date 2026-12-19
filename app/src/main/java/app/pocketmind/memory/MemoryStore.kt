package app.pocketmind.memory

import android.content.Context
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
) {
    fun toJson() = JSONObject().put("id", id).put("text", text).put("category", category)
        .put("assumption", assumption).put("source", source).put("createdAt", createdAt).put("updatedAt", updatedAt)

    companion object {
        fun fromJson(o: JSONObject) = MemoryItem(
            o.getString("id"), o.getString("text"), o.optString("category", "general"),
            o.optBoolean("assumption", false), o.optString("source", "user"),
            o.optLong("createdAt"), o.optLong("updatedAt")
        )
    }
}

/** Local, editable memory kept as JSON in app storage. Never leaves the phone. */
class MemoryStore(context: Context) {
    private val file = File(context.filesDir, "memory.json")
    private val lock = Any()
    private var items: MutableList<MemoryItem> = load()

    private fun load(): MutableList<MemoryItem> = runCatching {
        val arr = JSONArray(file.readText())
        (0 until arr.length()).map { MemoryItem.fromJson(arr.getJSONObject(it)) }.toMutableList()
    }.getOrDefault(mutableListOf())

    private fun persist() {
        val arr = JSONArray().apply { items.forEach { put(it.toJson()) } }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(arr.toString(2))
        tmp.renameTo(file)
    }

    fun all(): List<MemoryItem> = synchronized(lock) { items.sortedByDescending { it.updatedAt } }

    fun save(text: String, category: String = "general", assumption: Boolean = false, source: String = "user"): MemoryItem = synchronized(lock) {
        val now = System.currentTimeMillis()
        val item = MemoryItem(UUID.randomUUID().toString().take(8), text.trim(), category, assumption, source, now, now)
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
