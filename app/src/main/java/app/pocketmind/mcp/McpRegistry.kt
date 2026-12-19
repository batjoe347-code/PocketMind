package app.pocketmind.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class McpRemote(val type: String, val url: String)

/** One server from the official MCP Registry. */
data class RegistryServer(
    val name: String,
    val title: String,
    val description: String,
    val version: String,
    val websiteUrl: String?,
    val remotes: List<McpRemote>,
    /** Has only local packages (npm/pypi/docker with stdio): cannot run on Android. */
    val desktopOnly: Boolean,
) {
    /** The remote PocketMind connects to: Streamable HTTP preferred, then legacy SSE. */
    val bestRemote: McpRemote? get() = remotes.firstOrNull { it.type == "streamable-http" } ?: remotes.firstOrNull { it.type == "sse" }
}

/**
 * Searches the official MCP Registry (https://registry.modelcontextprotocol.io).
 * Endpoint verified 2026-12-19: GET /v0.1/servers?search=<substring>&limit=<n>&version=latest
 * → {"servers":[{"server":{name,title,description,version,websiteUrl,remotes[],packages[]},"_meta":{…}}],"metadata":{nextCursor,count}}.
 */
object McpRegistry {
    const val BASE = "https://registry.modelcontextprotocol.io"

    suspend fun search(query: String, limit: Int = 30): List<RegistryServer> = withContext(Dispatchers.IO) {
        val url = "$BASE/v0.1/servers?limit=$limit&version=latest" + if (query.isNotBlank()) "&search=" + URLEncoder.encode(query.trim(), "UTF-8") else ""
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 30_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "PocketMind/0.3.0 (Android; MCP client)")
        }
        try {
            check(c.responseCode == 200) { "MCP Registry answered HTTP ${c.responseCode}" }
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val arr = o.optJSONArray("servers") ?: return@withContext emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val s = arr.getJSONObject(i).optJSONObject("server") ?: return@mapNotNull null
                val remotes = s.optJSONArray("remotes")?.let { r ->
                    (0 until r.length()).mapNotNull { j -> r.optJSONObject(j)?.let { McpRemote(it.optString("type"), it.optString("url")) } }
                        .filter { it.url.startsWith("https://") && (it.type == "streamable-http" || it.type == "sse") }
                } ?: emptyList()
                val hasPackages = (s.optJSONArray("packages")?.length() ?: 0) > 0
                RegistryServer(
                    name = s.optString("name"),
                    title = s.optString("title").ifBlank { s.optString("name").substringAfterLast('/') },
                    description = s.optString("description"),
                    version = s.optString("version"),
                    websiteUrl = s.optString("websiteUrl").ifBlank { null },
                    remotes = remotes,
                    desktopOnly = remotes.isEmpty() && hasPackages,
                )
            }.distinctBy { it.name }
        } finally { c.disconnect() }
    }
}
