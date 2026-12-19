package app.pocketmind.chat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * role: "user", "assistant", "tool" (carries the <tool_response> turn in [raw]) or "toolview"
 * (display only). [raw] is exactly what the model saw / produced; [thought] is the thinking text,
 * shown collapsed and never replayed into the model's history.
 */
data class ChatMessage(val role: String, val text: String, val raw: String = text, val toolName: String? = null, val thought: String? = null)

data class Conversation(val id: String, val title: String, val updatedAt: Long, val messages: List<ChatMessage>)

/** Conversation history as one JSON file per conversation, on the phone only. */
class ConversationStore(context: Context) {
    private val dir = File(context.filesDir, "chats").apply { mkdirs() }

    fun list(): List<Conversation> =
        dir.listFiles { f -> f.name.endsWith(".json") }?.mapNotNull { load(it.nameWithoutExtension) }
            ?.sortedByDescending { it.updatedAt } ?: emptyList()

    fun load(id: String): Conversation? = runCatching {
        val o = JSONObject(File(dir, "$id.json").readText())
        val arr = o.getJSONArray("messages")
        Conversation(id, o.optString("title", "Chat"), o.optLong("updatedAt"), (0 until arr.length()).map {
            val m = arr.getJSONObject(it)
            ChatMessage(m.getString("role"), m.getString("text"), m.optString("raw", m.getString("text")),
                if (m.has("tool")) m.getString("tool") else null, if (m.has("thought")) m.getString("thought") else null)
        })
    }.getOrNull()

    fun save(c: Conversation) {
        val arr = JSONArray()
        c.messages.forEach { m ->
            arr.put(JSONObject().put("role", m.role).put("text", m.text).put("raw", m.raw).apply { m.toolName?.let { put("tool", it) }; m.thought?.let { put("thought", it) } })
        }
        File(dir, "${c.id}.json").writeText(JSONObject().put("title", c.title).put("updatedAt", c.updatedAt).put("messages", arr).toString())
    }

    fun delete(id: String) { File(dir, "$id.json").delete() }

    fun newId(): String = UUID.randomUUID().toString().take(12)
}
