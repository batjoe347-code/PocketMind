package app.pocketmind.persona

import android.content.Context

data class PersonaSection(val file: String, val title: String, val body: String)

/**
 * Loads the bundled persona files (assets, copied from /persona in the repo), v7 layout.
 *
 * Each file has an always-loaded Part A that ends at `<!-- PM:END-OF-ALWAYS-LOADED -->`, and a
 * Part B reference that is NOT in the system prompt; Part B sections are read with the
 * persona_section tool (and are indexed for memory_search).
 *
 * System prompt order (CORE §3): CORE Part A → SOUL Part A → MEMORY boot set → PERSONALITY
 * Runtime Card. MEMORY.md has no marker: its boot set is §2 Narrative Identity, the newest
 * §3 Reflection Log entry and the active (non-ARCHIVED) §4 shadow items.
 */
class PersonaLoader(private val context: Context) {
    private fun asset(name: String): String =
        runCatching { context.assets.open(name).bufferedReader().use { it.readText() } }.getOrDefault("")

    val core by lazy { asset("CORE.md") }
    val soul by lazy { asset("SOUL.md") }
    val memory by lazy { asset("MEMORY.md") }
    val personality by lazy { asset("PERSONALITY.md") }

    private fun files() = listOf("CORE.md" to core, "SOUL.md" to soul, "MEMORY.md" to memory, "PERSONALITY.md" to personality)

    /** Text before the end-of-always-loaded marker, without the file's title/version header block. */
    fun partA(text: String): String {
        val i = text.indexOf(MARKER)
        val head = if (i >= 0) text.substring(0, i) else text
        val a = head.indexOf("# Part A")
        return (if (a >= 0) head.substring(head.indexOf('\n', a) + 1) else head).trim()
    }

    fun partB(text: String): String {
        val i = text.indexOf(MARKER)
        return if (i >= 0) text.substring(i + MARKER.length).trim() else ""
    }

    /** Splits markdown into "## " sections. */
    fun sections(file: String, text: String): List<PersonaSection> {
        val out = mutableListOf<PersonaSection>()
        var title = "Preamble"
        val buf = StringBuilder()
        text.lineSequence().forEach { line ->
            if (line.startsWith("## ")) {
                if (buf.isNotBlank()) out += PersonaSection(file, title, buf.toString().trim())
                title = line.removePrefix("## ").trim()
                buf.clear()
            } else buf.appendLine(line)
        }
        if (buf.isNotBlank()) out += PersonaSection(file, title, buf.toString().trim())
        return out
    }

    /** PERSONALITY.md Runtime Card (its Part A, from the "Runtime Card" heading to the marker). */
    fun runtimeCard(): String {
        val a = partA(personality)
        val i = a.indexOf("## 1. Runtime Card").takeIf { it >= 0 } ?: a.indexOf("Runtime Card").takeIf { it >= 0 }?.let { a.lastIndexOf("## ", it) }
        return (if (i != null && i >= 0) a.substring(i) else a).trim()
    }

    /** MEMORY.md boot set: §2, the newest §3 entry, active §4 shadow items. */
    fun memoryBootSet(): String {
        val secs = sections("MEMORY.md", memory)
        fun sec(prefix: String) = secs.firstOrNull { it.title.startsWith(prefix) }
        return buildString {
            sec("2.")?.let { appendLine("## ${it.title}"); appendLine(it.body); appendLine() }
            sec("3.")?.let { s ->
                val newest = s.body.lines().lastOrNull { it.startsWith("- [") }
                if (newest != null) { appendLine("## Reflection Log (newest entry; full log via memory_search)"); appendLine(newest); appendLine() }
            }
            sec("4.")?.let { s ->
                val active = s.body.lines().filter { it.startsWith("- ") && !it.contains("ARCHIVED") }
                if (active.isNotEmpty()) { appendLine("## Active shadow items"); active.forEach { appendLine(it) } }
            }
        }.trim()
    }

    /** Every Part B section of every file (plus MEMORY.md sections outside the boot set). */
    fun retrievableSections(): List<PersonaSection> = files().flatMap { (name, text) ->
        if (name == "MEMORY.md") sections(name, memory).filterNot { it.title.startsWith("2.") }
        else sections(name, partB(text))
    }

    /**
     * Shrinks the always-loaded text without changing what it says: drops HTML comments and markdown
     * bold markers, trailing spaces and blank lines inside lists. Fewer tokens = faster first launch.
     */
    fun compact(text: String): String = text
        .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        .replace("**", "")
        .lines().joinToString("\n") { it.trimEnd() }
        .replace(Regex("\n{3,}"), "\n\n")
        .replace(Regex("\n\n(?=(- |\\d+\\. ))"), "\n")
        .trim()

    /** The whole system prompt: Qwen3.5 tool block first (as its chat template does), then the persona boot set. */
    fun buildSystemPrompt(toolBlock: String, brainDescription: String): String = compact(buildPrompt(toolBlock, brainDescription))

    private fun buildPrompt(toolBlock: String, brainDescription: String): String = buildString {
        if (toolBlock.isNotBlank()) { appendLine(toolBlock.trim()); appendLine() }
        appendLine("You are PocketMind, an AI that lives entirely on this phone. Your brain is built into the PocketMind app and runs on-device; " +
            "you need no internet connection, credits or API key to think. When asked who or what you are, say you are PocketMind. " +
            "If asked about the underlying technology, be truthful: $brainDescription")
        appendLine(); appendLine("# CORE.md (Part A)"); appendLine(partA(core))
        appendLine(); appendLine("# SOUL.md (Part A)"); appendLine(partA(soul))
        appendLine(); appendLine("# MEMORY.md (boot set)"); appendLine(memoryBootSet())
        appendLine(); appendLine("# PERSONALITY.md (Runtime Card)"); appendLine(runtimeCard())
        appendLine()
        appendLine("## Each turn")
        appendLine("The user's message starts with a [Now: …] line (local date and time) and a [Device: …] line (CORE §17). " +
            "It may include [Relevant memory] lines retrieved for this turn. Part B of every persona file is available through persona_section.")
    }

    companion object {
        const val MARKER = "<!-- PM:END-OF-ALWAYS-LOADED -->"
    }
}
