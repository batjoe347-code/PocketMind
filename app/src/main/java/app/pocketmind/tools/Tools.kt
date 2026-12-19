package app.pocketmind.tools

import app.pocketmind.knowledge.KnowledgeRegistry
import app.pocketmind.memory.MemoryStore
import app.pocketmind.persona.PersonaLoader
import org.json.JSONObject

/** A tool the model can call. */
interface Tool {
    val name: String
    /** One-line signature + purpose, shown to the model. */
    val spec: String
    suspend fun run(args: JSONObject): String
}

/** Runs tool calls and builds the tool section of the system prompt. */
class ToolRunner(
    private val memory: MemoryStore,
    private val persona: PersonaLoader,
    private val knowledge: KnowledgeRegistry,
) {
    private val tools: List<Tool> = listOf(
        object : Tool {
            override val name = "memory_search"
            override val spec = """memory_search {"query": str} — search saved memories (keyword + BM25). Returns ids."""
            override suspend fun run(args: JSONObject): String {
                val hits = memory.search(args.optString("query"), args.optInt("limit", 5))
                return if (hits.isEmpty()) "no matching memories" else hits.joinToString("\n") { (m, _) ->
                    "[${m.id}] ${if (m.assumption) "ASSUMPTION: " else ""}${m.text} (${m.category})"
                }
            }
        },
        object : Tool {
            override val name = "memory_save"
            override val spec = """memory_save {"text": str, "category": str, "assumption": bool} — save one self-contained durable fact or preference."""
            override suspend fun run(args: JSONObject): String {
                val text = args.optString("text").trim()
                if (text.isEmpty()) return "error: text is empty"
                val m = memory.save(text, args.optString("category", "general"), args.optBoolean("assumption", false), "model")
                return "saved [${m.id}]"
            }
        },
        object : Tool {
            override val name = "memory_update"
            override val spec = """memory_update {"id": str, "text": str} — replace a memory's text."""
            override suspend fun run(args: JSONObject): String =
                memory.update(args.optString("id"), args.optString("text").takeIf { it.isNotBlank() })?.let { "updated [${it.id}]" } ?: "error: no memory with that id"
        },
        object : Tool {
            override val name = "memory_forget"
            override val spec = """memory_forget {"id": str} — delete a memory."""
            override suspend fun run(args: JSONObject): String =
                if (memory.forget(args.optString("id"))) "forgotten" else "error: no memory with that id"
        },
        object : Tool {
            override val name = "persona_section"
            override val spec = """persona_section {"title": str} — read a PERSONALITY.md section; empty title lists sections."""
            override suspend fun run(args: JSONObject): String {
                val secs = persona.retrievableSections()
                val t = args.optString("title").trim()
                if (t.isEmpty()) return "sections: " + secs.joinToString("; ") { it.title }
                val s = secs.firstOrNull { it.title.contains(t, true) } ?: return "no section matching \"$t\""
                return "## ${s.title}\n${s.body}".take(4000)
            }
        },
        object : Tool {
            override val name = "knowledge"
            override val spec = """knowledge {"source": str, "query": str, "lang": str} — look something up in an enabled public source (online only)."""
            override suspend fun run(args: JSONObject): String {
                val id = args.optString("source")
                val src = knowledge.byId(id) ?: return "error: unknown source \"$id\""
                if (src.id !in knowledge.enabled.value) return "error: source \"$id\" is switched off in Sources"
                return runCatching {
                    src.query(args.optString("query"), args.optString("lang", "en").ifBlank { "en" }, args.optInt("limit", 5))
                }.getOrElse { "error from ${src.name}: ${it.message}" }
            }
        },
    )

    suspend fun run(call: ToolCall): String {
        val tool = tools.firstOrNull { it.name == call.name } ?: return "error: unknown tool \"${call.name}\""
        return runCatching { tool.run(call.arguments) }.getOrElse { "error: ${it.message}" }.take(6000)
    }

    /** Tool section of the system prompt. Lists only enabled sources. */
    fun instructions(): String = buildString {
        appendLine("## Tools available in this app")
        appendLine("To call a tool, write exactly one line and then stop:")
        appendLine("""<tool_call>{"name": "tool_name", "arguments": {...}}</tool_call>""")
        appendLine("The app runs it and replies with <tool_response>{...}</tool_response>. Then continue. Use at most 4 calls per answer.")
        tools.forEach { appendLine("- ${it.spec}") }
        val srcs = knowledge.enabledSources()
        if (srcs.isNotEmpty()) {
            appendLine("Knowledge sources (use as \"source\"):")
            srcs.forEach { appendLine("  - ${it.id}: ${it.description}") }
        }
    }
}
