package app.pocketmind.tools

import app.pocketmind.files.SafeDownloader
import app.pocketmind.knowledge.KnowledgeRouter
import app.pocketmind.mcp.ConnectorManager
import app.pocketmind.memory.MemoryManager
import app.pocketmind.persona.PersonaLoader
import org.json.JSONObject

/** A tool the model can call. */
interface Tool {
    val name: String
    val description: String
    val params: List<ToolParam>
    /** Counts against the per-question lookup budget (CORE §13: default 3). */
    val isLookup: Boolean get() = false
    suspend fun run(args: JSONObject): String
}

private class SimpleTool(
    override val name: String,
    override val description: String,
    override val params: List<ToolParam>,
    override val isLookup: Boolean = false,
    val block: suspend (JSONObject) -> String,
) : Tool {
    override suspend fun run(args: JSONObject) = block(args)
}

/** Runs tool calls and builds the Qwen3.5 tool block + GBNF grammar for the system prompt. */
class ToolRunner(
    private val memory: MemoryManager,
    private val persona: PersonaLoader,
    private val router: KnowledgeRouter,
    private val connectors: ConnectorManager,
    private val downloader: SafeDownloader,
) {
    private val builtIn: List<Tool> = listOf(
        SimpleTool("memory_search", "Search what PocketMind remembers about the user (saved facts, past chats, the MEMORY.md record, persona Part B). Hybrid keyword + vector search; returns ids.",
            listOf(ToolParam("query", "string", "Short keyword query", required = true), ToolParam("limit", "integer", "Max results (default 5)")), isLookup = true) { a ->
            memory.searchForTool(a.optString("query"), a.optInt("limit", 5), docs = false)
        },
        SimpleTool("memory_save", "Save one self-contained durable fact or preference about the user.",
            listOf(ToolParam("text", "string", "One sentence with provenance", required = true),
                ToolParam("category", "string", "profile, people, facts, plans, notes, insights, shadow"),
                ToolParam("assumption", "boolean", "true when not verified by the user"),
                ToolParam("importance", "integer", "1 (normal) to 3 (critical)"))) { a ->
            val text = a.optString("text").trim()
            if (text.isEmpty()) "error: text is empty"
            else memory.save(text, a.optString("category", "general"), a.optBoolean("assumption", false), "model", a.optInt("importance", 1)).let { "saved [${it.id}]" }
        },
        SimpleTool("memory_update", "Replace a memory's text.",
            listOf(ToolParam("id", "string", "Memory id", required = true), ToolParam("text", "string", "New text", required = true))) { a ->
            memory.update(a.optString("id"), a.optString("text").takeIf { it.isNotBlank() })?.let { "updated [${it.id}]" } ?: "error: no memory with that id"
        },
        SimpleTool("memory_forget", "Delete a memory (every copy, including its search-index entry).",
            listOf(ToolParam("id", "string", "Memory id", required = true))) { a ->
            if (memory.forget(a.optString("id"))) "forgotten" else "error: no memory with that id"
        },
        SimpleTool("persona_section", "Read a Part B reference section of CORE, SOUL, MEMORY or PERSONALITY. Empty title lists sections.",
            listOf(ToolParam("title", "string", "Section title or number, e.g. \"13. Knowledge-Source Protocol\""))) { a ->
            val secs = persona.retrievableSections()
            val t = a.optString("title").trim()
            if (t.isEmpty()) "sections: " + secs.joinToString("; ") { "${it.file} ${it.title}" }
            else secs.firstOrNull { it.title.contains(t, true) }?.let { "## ${it.title} (${it.file})\n${it.body}".take(4000) } ?: "no section matching \"$t\""
        },
        SimpleTool("docs_search", "Search the user's imported documents and indexed folders on this phone.",
            listOf(ToolParam("query", "string", "Keyword query", required = true)), isLookup = true) { a ->
            memory.searchForTool(a.optString("query"), 5, docs = true)
        },
        SimpleTool("calculator", "Exact arithmetic: + - * / % ^, factorial, sqrt, ln, log, trig, min, max, round. Use for any non-trivial arithmetic.",
            listOf(ToolParam("expression", "string", "e.g. (1.07^10 - 1) * 2500", required = true))) { a ->
            runCatching { Calculator.evaluate(a.optString("expression")) }.getOrElse { "error: ${it.message}" }
        },
        SimpleTool("knowledge_search", "PocketMind Knowledge: one search over offline packs and many free public databases (encyclopedias in any language, science and medicine, law and government data, economics, weather, geography, history, books, music, film, art, space, code and security). The app picks the right sources, searches them in parallel and returns results with [n] source, date citations.",
            listOf(ToolParam("query", "string", "What to look up, as short keywords or a place/name/ID", required = true),
                ToolParam("topic", "string", "Optional topic hint, e.g. medicine, law, weather, economics, security, books"),
                ToolParam("lang", "string", "Language code for encyclopedias, default en")), isLookup = true) { a ->
            router.search(a.optString("query"), a.optString("topic").ifBlank { null }, a.optString("lang", "en").ifBlank { "en" })
        },
        SimpleTool("download_file", "Download a file from a web address for the user. PocketMind first scans it (malware hash lists, real file type, risky extensions, archive contents); the user then sees the report and decides whether to save it. Use only when the user asks to download or save a file.",
            listOf(ToolParam("url", "string", "The file's full https:// address", required = true))) { a ->
            val r = downloader.fetchAndScan(a.optString("url"))
            r.summary() + "\nThe user now sees this report with Save and Discard buttons; nothing is saved unless they choose Save. " +
                if (r.verdict.name == "Blocked") "Advise them not to save it." else "Tell them what the scan found."
        },
    )

    /** Built-in tools plus the tools of every enabled, connected MCP connector. */
    fun tools(): List<Tool> {
        val list = builtIn.toMutableList()
        list += connectors.tools()
        return list
    }

    fun find(name: String): Tool? = tools().firstOrNull { it.name == name }

    suspend fun run(call: ToolCall): String {
        val tool = find(call.name) ?: return "error: unknown tool \"${call.name}\""
        // short results keep each turn's prefill small (every character here is read by the brain on the phone)
        return runCatching { tool.run(call.arguments) }.getOrElse { "error: ${it.message}" }.let { shorten(it, MAX_RESULT_CHARS) }
    }

    private fun definitions(): List<JSONObject> = tools().map { t -> ToolProtocol.definition(t.name, t.description, t.params) }

    /** Cuts a tool result at a line break near [max] chars; CHART lines (drawn in the chat, not read by the brain) are kept whole. */
    private fun shorten(r: String, max: Int): String {
        val (charts, rest) = r.lines().partition { it.startsWith("CHART:") }
        val body = rest.joinToString("\n")
        val cut = if (body.length <= max) body else body.take(max).let { t -> t.substring(0, t.lastIndexOf('\n').takeIf { it > max / 2 } ?: t.length) } + "\n[…shortened]"
        return (charts + cut).joinToString("\n")
    }

    companion object { const val MAX_RESULT_CHARS = 1800 }

    /** Qwen3.5 "# Tools" block for the start of the system prompt. */
    fun toolBlock(): String = ToolProtocol.toolBlock(definitions())

    /** GBNF for calls to exactly these tools and parameter names. */
    fun grammar(): String = ToolProtocol.grammar(tools().map { t -> t.name to t.params.map { it.name } })
}
