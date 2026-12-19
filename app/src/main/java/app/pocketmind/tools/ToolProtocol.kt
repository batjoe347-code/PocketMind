package app.pocketmind.tools

import org.json.JSONObject

data class ToolCall(val name: String, val arguments: JSONObject, val raw: String)

/**
 * The JSON tool protocol from CORE.md §8:
 *   <tool_call>{"name": "...", "arguments": {...}}</tool_call>
 * Results go back to the model as a user turn wrapped in <tool_response>...</tool_response>.
 */
object ToolProtocol {
    private val CALL = Regex("<tool_call>\\s*(\\{.*?\\})\\s*</tool_call>", RegexOption.DOT_MATCHES_ALL)
    private val OPEN_ONLY = Regex("<tool_call>\\s*(\\{.*\\})\\s*$", RegexOption.DOT_MATCHES_ALL)

    fun parse(text: String): List<ToolCall> {
        val found = CALL.findAll(text).mapNotNull { m -> toCall(m.groupValues[1], m.value) }.toList()
        if (found.isNotEmpty()) return found
        // tolerate a missing closing tag when generation stopped right after the JSON
        return OPEN_ONLY.find(text)?.let { m -> listOfNotNull(toCall(m.groupValues[1], m.value)) } ?: emptyList()
    }

    private fun toCall(json: String, raw: String): ToolCall? = runCatching {
        val o = JSONObject(json)
        val args = o.optJSONObject("arguments") ?: o.optJSONObject("parameters") ?: JSONObject()
        ToolCall(o.getString("name"), args, raw)
    }.getOrNull()

    /** Text shown to the user: the reply without tool-call markup. */
    fun visibleText(text: String): String =
        text.replace(CALL, "").replace(Regex("<tool_call>.*$", RegexOption.DOT_MATCHES_ALL), "").trim()

    fun response(name: String, result: String): String =
        "<tool_response>\n" + JSONObject().put("name", name).put("result", result).toString() + "\n</tool_response>"
}
