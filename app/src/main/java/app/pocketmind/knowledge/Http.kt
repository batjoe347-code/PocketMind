package app.pocketmind.knowledge

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/** Tiny HTTP client with an on-disk response cache and per-host politeness delays. */
class Http(private val context: Context) {
    private val cacheDir = File(context.cacheDir, "http").apply { mkdirs() }
    private val dataDir = File(context.filesDir, "datasets").apply { mkdirs() }
    private val hostLocks = mutableMapOf<String, Mutex>()
    private val lastCall = mutableMapOf<String, Long>()

    fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    suspend fun get(
        url: String,
        accept: String = "application/json",
        ttlMs: Long = 6 * HOUR,
        minIntervalMs: Long = 0,
        userAgent: String = USER_AGENT,
    ): String = request(url, accept, null, ttlMs, minIntervalMs, userAgent)

    suspend fun postJson(url: String, body: String, ttlMs: Long = HOUR): String =
        request(url, "application/json", body, ttlMs, 0, USER_AGENT)

    /** Downloads a large file to app storage (kept until older than ttlMs). */
    suspend fun dataset(url: String, name: String, ttlMs: Long): File = withContext(Dispatchers.IO) {
        val f = File(dataDir, name)
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < ttlMs) return@withContext f
        if (!isOnline()) {
            if (f.exists()) return@withContext f
            throw KnowledgeException("offline and $name is not downloaded yet")
        }
        val tmp = File(dataDir, "$name.tmp")
        val c = open(url, "*/*")
        try {
            if (c.responseCode != 200) throw KnowledgeException("HTTP ${c.responseCode} for $url")
            c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        } finally { c.disconnect() }
        tmp.renameTo(f)
        f
    }

    fun datasetFile(name: String) = File(dataDir, name)

    private suspend fun request(url: String, accept: String, body: String?, ttlMs: Long, minIntervalMs: Long, userAgent: String): String =
        withContext(Dispatchers.IO) {
            val key = sha1((body ?: "") + url)
            val cached = File(cacheDir, key)
            if (cached.exists() && System.currentTimeMillis() - cached.lastModified() < ttlMs) return@withContext cached.readText()
            if (!isOnline()) {
                if (cached.exists()) return@withContext cached.readText() + "\n(cached, offline)"
                throw KnowledgeException("offline: knowledge sources need an internet connection")
            }
            val host = URL(url).host
            val mutex = synchronized(hostLocks) { hostLocks.getOrPut(host) { Mutex() } }
            mutex.withLock {
                val wait = (lastCall[host] ?: 0L) + minIntervalMs - System.currentTimeMillis()
                if (wait > 0) delay(wait)
                val c = open(url, accept, userAgent)
                try {
                    if (body != null) {
                        c.requestMethod = "POST"; c.doOutput = true
                        c.setRequestProperty("Content-Type", "application/json")
                        c.outputStream.use { it.write(body.toByteArray()) }
                    }
                    val code = c.responseCode
                    lastCall[host] = System.currentTimeMillis()
                    if (code == 404) throw KnowledgeException("not found")
                    if (code == 429) throw KnowledgeException("rate limited by $host; try again later")
                    if (code !in 200..299) throw KnowledgeException("HTTP $code from $host")
                    val text = c.inputStream.bufferedReader().use { it.readText() }
                    cached.writeText(text)
                    text
                } finally { c.disconnect() }
            }
        }

    private fun open(url: String, accept: String, userAgent: String = USER_AGENT) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", userAgent)
        setRequestProperty("Accept", accept)
    }

    fun clearCache() { cacheDir.listFiles()?.forEach { it.delete() } }

    companion object {
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        // Wikimedia, Nominatim, Crossref and OpenAlex ask for an identifying User-Agent.
        const val USER_AGENT = "PocketMind/0.4 (on-device assistant; +https://github.com/batjoe347-code/PocketMind)"
        /** SEC EDGAR requires a declared app name + contact address in the User-Agent. */
        const val SEC_USER_AGENT = "PocketMind/0.4 pocketmind-app@users.noreply.github.com"
        /** Yahoo's public chart/search endpoints reject unknown agents. */
        const val BROWSER_USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Mobile Safari/537.36 PocketMind/0.4"
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
        private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

internal fun String.clip(n: Int) = if (length <= n) this else take(n).trimEnd() + "…"
internal fun String.stripHtml() = replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&quot;", "\"")
    .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
