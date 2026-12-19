package app.pocketmind.mcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class McpAuthRequired(val wwwAuthenticate: String?) : Exception("This connector needs you to sign in")

/** A tool advertised by an MCP server (tools/list). */
data class McpTool(val name: String, val description: String, val inputSchema: JSONObject)

/**
 * Minimal MCP client over the two remote transports:
 *  - Streamable HTTP (spec 2025-06-18): JSON-RPC POSTs to one endpoint; the reply is JSON or an
 *    SSE stream; the session id travels in the Mcp-Session-Id header.
 *  - Legacy HTTP+SSE (2024-11-05): a GET event stream announces a POST endpoint ("endpoint"
 *    event); replies arrive on the stream.
 * Local stdio servers cannot run on Android and are never connected.
 */
class McpClient(
    private val url: String,
    private val transport: String,
    private val bearer: suspend () -> String?,
) {
    private val ids = AtomicInteger(1)
    private var sessionId: String? = null
    private var initialized = false
    // legacy SSE
    private var postUrl: String? = null
    private var sseConn: HttpURLConnection? = null
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()

    suspend fun listTools(): List<McpTool> {
        ensureInit()
        val out = mutableListOf<McpTool>()
        var cursor: String? = null
        do {
            val res = request("tools/list", JSONObject().apply { cursor?.let { put("cursor", it) } })
            val arr = res.optJSONArray("tools") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val t = arr.getJSONObject(i)
                out += McpTool(t.getString("name"), t.optString("description").take(400), t.optJSONObject("inputSchema") ?: JSONObject())
            }
            cursor = res.optString("nextCursor").ifBlank { null }
        } while (cursor != null && out.size < 200)
        return out
    }

    suspend fun callTool(name: String, args: JSONObject): String {
        ensureInit()
        val res = request("tools/call", JSONObject().put("name", name).put("arguments", args))
        val content = res.optJSONArray("content") ?: JSONArray()
        val text = (0 until content.length()).joinToString("\n") { i ->
            val c = content.getJSONObject(i)
            when (c.optString("type")) {
                "text" -> c.optString("text")
                "resource" -> c.optJSONObject("resource")?.optString("text") ?: ""
                "resource_link" -> "${c.optString("name")} <${c.optString("uri")}>"
                else -> "[${c.optString("type")} content]"
            }
        }.ifBlank { res.optJSONObject("structuredContent")?.toString() ?: "" }
        return (if (res.optBoolean("isError")) "error: " else "") + text
    }

    fun close() {
        runCatching { sseConn?.disconnect() }
        sseConn = null
        if (transport == "streamable-http" && sessionId != null) {
            runCatching {
                (URL(url).openConnection() as HttpURLConnection).apply { requestMethod = "DELETE"; setRequestProperty("Mcp-Session-Id", sessionId); connectTimeout = 5000 }.responseCode
            }
        }
    }

    private suspend fun ensureInit() {
        if (initialized) return
        if (transport == "sse") openLegacyStream()
        request("initialize", JSONObject()
            .put("protocolVersion", PROTOCOL)
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "PocketMind").put("version", "0.3.1")))
        notify("notifications/initialized")
        initialized = true
    }

    private suspend fun request(method: String, params: JSONObject): JSONObject {
        val id = ids.getAndIncrement()
        val msg = JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params)
        val reply = if (transport == "sse") legacyRequest(id, msg) else post(msg, id)
            ?: throw IllegalStateException("no reply to $method")
        reply.optJSONObject("error")?.let { throw IllegalStateException("MCP error ${it.optInt("code")}: ${it.optString("message")}") }
        return reply.optJSONObject("result") ?: JSONObject()
    }

    private suspend fun notify(method: String) {
        val msg = JSONObject().put("jsonrpc", "2.0").put("method", method)
        if (transport == "sse") postRaw(postUrl ?: return, msg) else post(msg, null)
    }

    private suspend fun open(target: String, method: String): HttpURLConnection = (URL(target).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 15_000
        readTimeout = 60_000
        setRequestProperty("User-Agent", "PocketMind/0.3.0 (Android; MCP client)")
        bearer()?.let { setRequestProperty("Authorization", "Bearer $it") }
        sessionId?.let { setRequestProperty("Mcp-Session-Id", it) }
        if (initialized) setRequestProperty("MCP-Protocol-Version", PROTOCOL)
    }

    /** Streamable HTTP POST; returns the JSON-RPC response with [id] (null for notifications). */
    private suspend fun post(msg: JSONObject, id: Int?): JSONObject? = withContext(Dispatchers.IO) {
        val c = open(url, "POST")
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Accept", "application/json, text/event-stream")
            c.outputStream.use { it.write(msg.toString().toByteArray()) }
            val code = c.responseCode
            if (code == 401) throw McpAuthRequired(c.getHeaderField("WWW-Authenticate"))
            if (code == 404 && sessionId != null) { sessionId = null; initialized = false; throw IllegalStateException("MCP session expired; try again") }
            if (code !in 200..299) throw IllegalStateException("MCP server answered HTTP $code")
            c.getHeaderField("Mcp-Session-Id")?.let { sessionId = it }
            if (id == null) return@withContext null
            val type = c.contentType ?: ""
            c.inputStream.bufferedReader().use { r ->
                if (type.startsWith("text/event-stream")) readSseUntil(r, id) else JSONObject(r.readText())
            }
        } finally { c.disconnect() }
    }

    private fun readSseUntil(r: BufferedReader, id: Int): JSONObject? {
        val data = StringBuilder()
        while (true) {
            val line = r.readLine() ?: return null
            if (line.startsWith("data:")) data.append(line.removePrefix("data:").trim())
            else if (line.isEmpty() && data.isNotEmpty()) {
                val o = runCatching { JSONObject(data.toString()) }.getOrNull()
                data.clear()
                if (o != null && o.optInt("id", -1) == id) return o
            }
        }
    }

    // ---------------------------------------------------------------- legacy HTTP+SSE

    private suspend fun openLegacyStream() = withContext(Dispatchers.IO) {
        if (sseConn != null) return@withContext
        val c = open(url, "GET")
        c.readTimeout = 0
        c.setRequestProperty("Accept", "text/event-stream")
        val code = c.responseCode
        if (code == 401) throw McpAuthRequired(c.getHeaderField("WWW-Authenticate"))
        if (code !in 200..299) throw IllegalStateException("MCP server answered HTTP $code")
        sseConn = c
        val endpoint = CompletableDeferred<String>()
        Thread {
            runCatching {
                c.inputStream.bufferedReader().use { r ->
                    var event = "message"
                    val data = StringBuilder()
                    while (true) {
                        val line = r.readLine() ?: break
                        when {
                            line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                            line.startsWith("data:") -> data.append(line.removePrefix("data:").trim())
                            line.isEmpty() -> {
                                if (event == "endpoint") endpoint.complete(URL(URL(url), data.toString()).toString())
                                else runCatching { JSONObject(data.toString()) }.getOrNull()?.let { o ->
                                    pending.remove(o.optInt("id", -1))?.complete(o)
                                }
                                event = "message"; data.clear()
                            }
                        }
                    }
                }
            }
            pending.values.forEach { it.completeExceptionally(IllegalStateException("MCP stream closed")) }
        }.apply { isDaemon = true; name = "mcp-sse" }.start()
        postUrl = withTimeout(15_000) { endpoint.await() }
    }

    private suspend fun legacyRequest(id: Int, msg: JSONObject): JSONObject {
        val d = CompletableDeferred<JSONObject>()
        pending[id] = d
        postRaw(postUrl ?: throw IllegalStateException("no MCP endpoint"), msg)
        return withTimeout(60_000) { d.await() }
    }

    private suspend fun postRaw(target: String, msg: JSONObject) = withContext(Dispatchers.IO) {
        val c = open(target, "POST")
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(msg.toString().toByteArray()) }
            val code = c.responseCode
            if (code == 401) throw McpAuthRequired(c.getHeaderField("WWW-Authenticate"))
            if (code !in 200..299) throw IllegalStateException("MCP server answered HTTP $code")
        } finally { c.disconnect() }
    }

    companion object {
        const val PROTOCOL = "2025-06-18"
    }
}
