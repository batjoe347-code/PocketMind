package app.pocketmind.tools

import org.json.JSONArray
import org.json.JSONObject

data class ToolCall(val name: String, val arguments: JSONObject, val raw: String)

/** One tool parameter, as listed to the model (JSON-schema subset). */
data class ToolParam(val name: String, val type: String, val description: String, val required: Boolean = false, val enum: List<String>? = null)

/**
 * Qwen3.5's native tool-call format (from its chat_template.jinja):
 *
 *   <tool_call>
 *   <function=NAME>
 *   <parameter=ARG>
 *   value
 *   </parameter>
 *   </function>
 *   </tool_call>
 *
 * Results go back as a user turn made of <tool_response>…</tool_response> blocks. A legacy JSON
 * body ({"name":…, "arguments":…}) inside <tool_call> is still accepted.
 */
object ToolProtocol {
    private val CALL = Regex("<tool_call>(.*?)</tool_call>", RegexOption.DOT_MATCHES_ALL)
    private val OPEN_ONLY = Regex("<tool_call>((?:(?!<tool_call>).)*)$", RegexOption.DOT_MATCHES_ALL)
    private val FUNC = Regex("<function=([A-Za-z0-9_\\-]+)>(.*?)(?:</function>|$)", RegexOption.DOT_MATCHES_ALL)
    private val PARAM = Regex("<parameter=([A-Za-z0-9_\\-]+)>\\n?(.*?)\\n?</parameter>", RegexOption.DOT_MATCHES_ALL)
    private val THINK = Regex("<think>.*?</think>", RegexOption.DOT_MATCHES_ALL)

    fun parse(text: String): List<ToolCall> {
        val body = stripThinking(text)
        val found = CALL.findAll(body).mapNotNull { m -> toCall(m.groupValues[1], m.value) }.toList()
        if (found.isNotEmpty()) return found
        // tolerate a missing closing tag when generation stopped right after the call
        return OPEN_ONLY.find(body)?.let { m -> listOfNotNull(toCall(m.groupValues[1], m.value)) } ?: emptyList()
    }

    private fun toCall(inner: String, raw: String): ToolCall? {
        FUNC.find(inner)?.let { f ->
            val args = JSONObject()
            PARAM.findAll(f.groupValues[2]).forEach { p ->
                val v = p.groupValues[2].trim()
                args.put(p.groupValues[1], parseValue(v))
            }
            return ToolCall(f.groupValues[1], args, raw)
        }
        return runCatching {
            val o = JSONObject(inner.trim())
            val args = o.optJSONObject("arguments") ?: o.optJSONObject("parameters") ?: JSONObject()
            ToolCall(o.getString("name"), args, raw)
        }.getOrNull()
    }

    private fun parseValue(v: String): Any = when {
        v == "true" -> true
        v == "false" -> false
        v.matches(Regex("-?\\d{1,9}")) -> v.toInt()
        v.startsWith("{") -> runCatching { JSONObject(v) }.getOrDefault(v)
        v.startsWith("[") -> runCatching { JSONArray(v) }.getOrDefault(v)
        else -> v
    }

    fun stripThinking(text: String): String =
        text.replace(THINK, "").let { s -> val i = s.indexOf("<think>"); if (i >= 0) s.substring(0, i) else s }

    /** The thinking text of a reply (shown collapsed in the UI, never stored in history). */
    fun thinking(text: String): String? {
        val a = text.indexOf("<think>").takeIf { it >= 0 } ?: return null
        val b = text.indexOf("</think>", a)
        return (if (b >= 0) text.substring(a + 7, b) else text.substring(a + 7)).trim().ifEmpty { null }
    }

    /** Text shown to the user: the reply without thinking and tool-call markup. */
    fun visibleText(text: String): String =
        stripThinking(text).replace(CALL, "").replace(Regex("<tool_call>.*$", RegexOption.DOT_MATCHES_ALL), "").trim()

    /** What goes back into history for an assistant turn: thinking removed (Qwen3.5 best practice). */
    fun forHistory(text: String): String = stripThinking(text).trim()

    /** One user turn carrying several tool results, as Qwen3.5's template renders consecutive tool messages. */
    fun responses(results: List<Pair<String, String>>): String =
        results.joinToString("\n") { (name, result) -> "<tool_response>\n[$name] $result\n</tool_response>" }

    /** The tool block that opens Qwen3.5's system prompt when tools are present (from chat_template.jinja). */
    fun toolBlock(defs: List<JSONObject>): String = buildString {
        append("# Tools\n\nYou have access to the following functions:\n\n<tools>")
        defs.forEach { append("\n").append(it.toString()) }
        append("\n</tools>")
        append("\n\nIf you choose to call a function ONLY reply in the following format with NO suffix:\n\n<tool_call>\n<function=example_function_name>\n<parameter=example_parameter_1>\nvalue_1\n</parameter>\n<parameter=example_parameter_2>\nThis is the value for the second parameter\nthat can span\nmultiple lines\n</parameter>\n</function>\n</tool_call>\n\n<IMPORTANT>\nReminder:\n- Function calls MUST follow the specified format: an inner <function=...></function> block must be nested within <tool_call></tool_call> XML tags\n- Required parameters MUST be specified\n- You may provide optional reasoning for your function call in natural language BEFORE the function call, but NOT after\n- If there is no function call available, answer the question like normal with your current knowledge and do not tell the user about function calls\n</IMPORTANT>")
    }

    /** JSON definition of one tool in the format Qwen3.5's template expects inside <tools>. */
    fun definition(name: String, description: String, params: List<ToolParam>): JSONObject {
        val props = JSONObject()
        params.forEach { p ->
            props.put(p.name, JSONObject().put("type", p.type).put("description", p.description).apply {
                p.enum?.let { put("enum", JSONArray(it)) }
            })
        }
        val required = JSONArray(params.filter { it.required }.map { it.name })
        return JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", description)
            .put("parameters", JSONObject().put("type", "object").put("properties", props).put("required", required)))
    }

    /**
     * GBNF grammar (applied lazily from "<tool_call>") that only allows well-formed calls to the
     * listed tools with their listed parameter names. One or more calls, then end of turn.
     */
    fun grammar(tools: List<Pair<String, List<String>>>): String = buildString {
        fun lit(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
        appendLine("root ::= call (\"\\n\" call)*")
        appendLine("call ::= ${lit("<tool_call>\n<function=")} fn ${lit("</function>\n</tool_call>")}")
        appendLine("fn ::= " + tools.indices.joinToString(" | ") { "t$it" })
        tools.forEachIndexed { i, (name, params) ->
            if (params.isEmpty()) appendLine("t$i ::= ${lit("$name>\n")}")
            else {
                appendLine("t$i ::= ${lit("$name>\n")} t${i}p*")
                appendLine("t${i}p ::= ${lit("<parameter=")} (" + params.joinToString(" | ") { lit(it) } + ") ${lit(">\n")} val ${lit("\n</parameter>\n")}")
            }
        }
        appendLine("val ::= vchar*")
        appendLine("vchar ::= [^<] | \"<\" [^/]")
    }
}
