package app.pocketmind.persona

import android.content.Context

data class PersonaSection(val file: String, val title: String, val body: String)

/**
 * Loads the bundled persona files (assets, copied from /persona in the repo).
 * System prompt = CORE.md -> SOUL.md -> MEMORY.md, then only the "Runtime Card" section of
 * PERSONALITY.md. Every other PERSONALITY.md section stays retrievable via the persona_section tool.
 */
class PersonaLoader(private val context: Context) {
    private fun asset(name: String): String =
        runCatching { context.assets.open(name).bufferedReader().use { it.readText() } }.getOrDefault("")

    val core by lazy { asset("CORE.md") }
    val soul by lazy { asset("SOUL.md") }
    val memory by lazy { asset("MEMORY.md") }
    val personality by lazy { asset("PERSONALITY.md") }

    /** Splits a markdown file into "## " sections. */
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

    fun runtimeCard(): String =
        sections("PERSONALITY.md", personality).firstOrNull { it.title.contains("Runtime Card", ignoreCase = true) }
            ?.let { "## ${it.title}\n${it.body}" } ?: ""

    /** Retrievable sections (everything except the runtime card). */
    fun retrievableSections(): List<PersonaSection> =
        sections("PERSONALITY.md", personality).filterNot { it.title.contains("Runtime Card", true) }

    fun buildSystemPrompt(toolInstructions: String): String = buildString {
        appendLine(core.trim()); appendLine(); appendLine("---"); appendLine()
        appendLine(soul.trim()); appendLine(); appendLine("---"); appendLine()
        appendLine(memory.trim()); appendLine(); appendLine("---"); appendLine()
        appendLine("# PERSONALITY.md (runtime card only; other sections via persona_section)")
        appendLine(runtimeCard().trim()); appendLine(); appendLine("---"); appendLine()
        appendLine("## Now")
        appendLine("The current local date and time are given in a [Now: ...] line at the start of each user message.")
        appendLine()
        appendLine(toolInstructions.trim())
    }
}
