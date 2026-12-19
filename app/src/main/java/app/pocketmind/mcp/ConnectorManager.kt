package app.pocketmind.mcp

import android.content.SharedPreferences
import app.pocketmind.tools.Tool
import app.pocketmind.tools.ToolParam
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** A connected remote MCP server. Its tool list is cached so the system prompt builds offline. */
data class Connector(
    val id: String,
    val title: String,
    val registryName: String,
    val url: String,
    val transport: String,
    val enabled: Boolean,
    val tools: List<McpTool>,
    val status: String,
) {
    fun toJson() = JSONObject().put("id", id).put("title", title).put("registryName", registryName).put("url", url)
        .put("transport", transport).put("enabled", enabled).put("status", status)
        .put("tools", JSONArray().apply { tools.forEach { put(JSONObject().put("name", it.name).put("description", it.description).put("inputSchema", it.inputSchema)) } })

    companion object {
        fun fromJson(o: JSONObject) = Connector(
            o.getString("id"), o.optString("title"), o.optString("registryName"), o.getString("url"), o.optString("transport", "streamable-http"),
            o.optBoolean("enabled", true),
            o.optJSONArray("tools")?.let { a -> (0 until a.length()).map { i -> a.getJSONObject(i).let { McpTool(it.getString("name"), it.optString("description"), it.optJSONObject("inputSchema") ?: JSONObject()) } } } ?: emptyList(),
            o.optString("status"),
        )
    }
}

/**
 * Settings → Connectors. Connectors and their tokens live in EncryptedSharedPreferences.
 * Discovered MCP tools become PocketMind tools named "<connector>__<tool>" and join the
 * grammar-constrained tool loop. No AI API keys are involved; a connector may need the user's
 * own account token for that service.
 *
 * Sign-in: v0.3.0 supports a user-entered access token (Bearer). TODO(v0.4): OAuth 2.1 sign-in
 * (protected-resource metadata → authorization-server metadata → dynamic client registration →
 * PKCE in a Custom Tab with redirect app.pocketmind://oauth → token + refresh).
 */
class ConnectorManager(private val prefs: SharedPreferences) {
    private val _list = MutableStateFlow(load())
    val list: StateFlow<List<Connector>> = _list
    private val clients = HashMap<String, McpClient>()

    private fun load(): List<Connector> = runCatching {
        val a = JSONArray(prefs.getString("connectors", "[]"))
        (0 until a.length()).map { Connector.fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    private fun save(list: List<Connector>) {
        prefs.edit().putString("connectors", JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()).apply()
        _list.value = list
    }

    private fun upsert(c: Connector) = save(_list.value.filterNot { it.id == c.id } + c)

    fun token(id: String): String? = prefs.getString("token.$id", null)?.takeIf { it.isNotBlank() }
    fun setToken(id: String, token: String?) = prefs.edit().putString("token.$id", token ?: "").apply()

    private fun client(c: Connector) = clients.getOrPut(c.id) { McpClient(c.url, c.transport) { token(c.id) } }

    private fun slug(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(24).ifBlank { "mcp" }

    /** Adds (or refreshes) a remote server from the registry and lists its tools. */
    suspend fun connect(server: RegistryServer, token: String? = null): Result<Connector> = runCatching {
        val remote = server.bestRemote ?: error("${server.title} is desktop-only (local stdio server); it cannot run on Android")
        val id = slug(server.title.ifBlank { server.name.substringAfterLast('/') })
        if (token != null) setToken(id, token)
        var c = Connector(id, server.title, server.name, remote.url, remote.type, true, emptyList(), "connecting")
        upsert(c)
        c = refresh(c)
        c
    }

    suspend fun refresh(c: Connector): Connector {
        clients.remove(c.id)?.close()
        val updated = try {
            c.copy(tools = client(c).listTools(), status = "connected")
        } catch (e: McpAuthRequired) {
            c.copy(status = "needs sign-in: paste an access token for this service")
        } catch (e: Exception) {
            c.copy(status = "error: ${e.message}")
        }
        upsert(updated)
        return updated
    }

    fun setEnabled(id: String, on: Boolean) { _list.value.firstOrNull { it.id == id }?.let { upsert(it.copy(enabled = on)) } }

    fun remove(id: String) {
        clients.remove(id)?.close()
        prefs.edit().remove("token.$id").apply()
        save(_list.value.filterNot { it.id == id })
    }

    /** Tools of enabled, connected connectors, as PocketMind tools. */
    fun tools(): List<Tool> = _list.value.filter { it.enabled && it.tools.isNotEmpty() }.flatMap { c ->
        c.tools.take(25).map { t -> McpBackedTool(this, c, t) }
    }

    internal suspend fun call(c: Connector, tool: String, args: JSONObject): String = try {
        client(c).callTool(tool, args)
    } catch (e: McpAuthRequired) {
        "error: ${c.title} needs sign-in (Settings → Connectors)"
    }

    private class McpBackedTool(val mgr: ConnectorManager, val c: Connector, val t: McpTool) : Tool {
        override val name = (mgr.slug(c.id) + "__" + t.name.replace(Regex("[^A-Za-z0-9_\\-]"), "_")).take(64)
        override val description = "[${c.title} connector] ${t.description}".take(400)
        override val isLookup = true
        override val params: List<ToolParam> = run {
            val props = t.inputSchema.optJSONObject("properties") ?: JSONObject()
            val req = t.inputSchema.optJSONArray("required")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet()
            props.keys().asSequence().filter { it.matches(Regex("[A-Za-z0-9_\\-]+")) }.take(12).map { k ->
                val p = props.optJSONObject(k) ?: JSONObject()
                ToolParam(k, p.optString("type", "string").ifBlank { "string" }, p.optString("description").take(200), k in req)
            }.toList()
        }
        override suspend fun run(args: JSONObject) = mgr.call(c, t.name, args)
    }
}
