package app.pocketmind.knowledge

import android.content.Context
import app.pocketmind.knowledge.Http.Companion.enc
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.sqrt

/** One catalog entry (assets/knowledge/catalog.json). */
data class CatalogEntry(
    val id: String, val name: String, val kind: String, val topics: List<String>,
    val url: String, val items: String, val title: String, val snippet: String, val link: String, val date: String,
    val ratePerMin: Int, val license: String, val needsQuery: Boolean, val verified: Boolean,
    val description: String, val homepage: String,
) {
    val queryable: Boolean get() = kind == "template" || kind == "builtin"
    val text: String get() = "$name: ${topics.joinToString(", ")} $description"
}

data class SourceHealth(val id: String, val ok: Int, val fail: Int, val consecutiveFails: Int, val disabledUntil: Long)

private data class Hit(val source: String, val title: String, val snippet: String, val url: String, val date: String, val sourceRank: Int, val chart: String? = null)

/**
 * PocketMind Knowledge: ONE source the model calls through knowledge_search. Behind it, a bundled
 * catalog of keyless public databases/APIs plus the built-in sources and offline packs. Per query
 * the router picks the 3–6 most relevant entries (topic/keyword match + bge-small similarity),
 * fetches them in parallel with timeouts (Http caches on disk; the registry de-duplicates
 * in-flight calls), merges, de-duplicates and ranks results, and returns them with
 * [n] source, date citations. Entries that fail 3 times in a row are disabled for 24 hours.
 */
class KnowledgeRouter(
    private val context: Context,
    private val registry: KnowledgeRegistry,
    private val packs: OfflinePacks,
    private val embed: suspend (String) -> FloatArray?,
) {
    private val prefs = context.getSharedPreferences("knowledge_health", Context.MODE_PRIVATE)
    private val entryVecs = HashMap<String, FloatArray>()

    val catalog: List<CatalogEntry> by lazy { loadCatalog() }

    private fun loadCatalog(): List<CatalogEntry> = runCatching {
        val o = JSONObject(context.assets.open("knowledge/catalog.json").bufferedReader().use { it.readText() })
        val arr = o.getJSONArray("entries")
        (0 until arr.length()).map { i ->
            val e = arr.getJSONObject(i)
            val topics = e.optJSONArray("topics")?.let { t -> (0 until t.length()).map { t.getString(it) } } ?: emptyList()
            CatalogEntry(
                e.getString("id"), e.optString("name"), e.optString("kind"), topics,
                e.optString("url"), e.optString("items"), e.optString("title"), e.optString("snippet"), e.optString("link"), e.optString("date"),
                e.optInt("rate_per_min", 30), e.optString("license"), e.optBoolean("needs_query", true), e.optBoolean("verified", false),
                e.optString("description"), e.optString("homepage"),
            )
        }
    }.getOrDefault(emptyList())

    // ------------------------------------------------------------------ health

    fun health(id: String) = SourceHealth(id, prefs.getInt("$id.ok", 0), prefs.getInt("$id.fail", 0),
        prefs.getInt("$id.cf", 0), prefs.getLong("$id.until", 0L))

    fun allHealth(): List<SourceHealth> = catalog.filter { it.queryable }.map { health(it.id) }

    private fun usable(id: String) = prefs.getLong("$id.until", 0L) < System.currentTimeMillis()

    private fun record(id: String, ok: Boolean) {
        val e = prefs.edit()
        if (ok) {
            e.putInt("$id.ok", prefs.getInt("$id.ok", 0) + 1).putInt("$id.cf", 0).putLong("$id.until", 0L)
        } else {
            val cf = prefs.getInt("$id.cf", 0) + 1
            e.putInt("$id.fail", prefs.getInt("$id.fail", 0) + 1).putInt("$id.cf", cf)
            if (cf >= 3) e.putLong("$id.until", System.currentTimeMillis() + 24 * 3_600_000L).putInt("$id.cf", 0)
        }
        e.apply()
    }

    fun resetHealth() = prefs.edit().clear().apply()

    // ------------------------------------------------------------------ routing

    private fun tokens(s: String) = Regex("[\\p{L}\\p{N}]{3,}").findAll(s.lowercase()).map { it.value }.toSet()

    private fun cos(a: FloatArray, b: FloatArray): Double {
        var d = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        return if (na == 0.0 || nb == 0.0) 0.0 else d / sqrt(na * nb)
    }

    /** Picks the most relevant queryable entries for a query (topic hint optional). */
    suspend fun route(query: String, topic: String?, max: Int = 5): List<CatalogEntry> {
        val q = tokens(query + " " + (topic ?: ""))
        val qv = embed(query + (topic?.let { " ($it)" } ?: ""))
        val scored = catalog.filter { it.queryable && usable(it.id) }.map { e ->
            val words = tokens(e.text)
            var s = q.count { it in words }.toDouble() * 0.6
            if (topic != null && e.topics.any { it.contains(topic, true) || topic.contains(it, true) }) s += 1.0
            if (qv != null) {
                val ev = entryVecs[e.id] ?: embed(e.text)?.also { entryVecs[e.id] = it }
                if (ev != null) s += 2.0 * cos(qv, ev)
            }
            if (e.kind == "builtin") s += 0.15          // tested, structured sources first on ties
            if (!e.needsQuery) s -= 0.4                 // feeds without a query only when clearly on topic
            e to s
        }.sortedByDescending { it.second }
        val top = scored.take(max.coerceIn(3, 6)).map { it.first }.toMutableList()
        // Money questions always reach the live market sources first (fetched per question, ~1 min cache).
        val forced = forcedSources(query, topic).mapNotNull { id -> catalog.firstOrNull { it.id == id && usable(it.id) } }
        if (forced.isNotEmpty()) {
            top.removeAll(forced.toSet())
            top.addAll(0, forced)
            while (top.size > 6) top.removeAt(top.lastIndex)
            return top
        }
        if (top.none { it.id == "wikipedia" } && top.size < 6) catalog.firstOrNull { it.id == "wikipedia" && usable(it.id) }?.let { top += it }
        return top
    }

    private val cryptoRe = Regex("(?i)\\b(crypto|bitcoin|btc|ethereum|eth|solana|dogecoin|doge|xrp|cardano|litecoin|bnb|usdt|usdc|stablecoin|altcoin|defi|nft|blockchain)\\b")
    private val stockRe = Regex("(?i)\\b(stock|stocks|share price|shares|ticker|nasdaq|nyse|s&p|dow jones|index fund|etf|market cap|quote|dividend|ipo|\\$[A-Z]{1,5})\\b|\\$[A-Z]{1,5}\\b")
    private val filingRe = Regex("(?i)\\b(earnings|revenue|net income|eps|10-k|10-q|8-k|sec filing|filings|annual report|quarterly report|edgar)\\b")
    private val profileRe = Regex("(?i)\\b(company profile|what does .+ do|ceo of|headquarters|sector|industry)\\b")

    /** Live market sources a question must reach, in order (empty for non-money questions). */
    private fun forcedSources(query: String, topic: String?): List<String> {
        val t = (topic ?: "").lowercase()
        val q = "$query ${topic ?: ""}"
        val news = Regex("(?i)\\bnews|headlines?\\b").containsMatchIn(q)
        return when {
            cryptoRe.containsMatchIn(q) || t.contains("crypto") -> if (news) listOf("crypto_news", "crypto") else listOf("crypto", "crypto_news")
            filingRe.containsMatchIn(q) -> listOf("sec_edgar", "stocks", "market_news")
            stockRe.containsMatchIn(q) || t in setOf("stocks", "finance", "markets", "money", "investing") ->
                if (news) listOf("market_news", "stocks") else if (profileRe.containsMatchIn(q)) listOf("company_profile", "stocks") else listOf("stocks", "company_profile", "market_news")
            else -> emptyList()
        }
    }

    /** knowledge_search: routed, parallel, merged, cited. */
    suspend fun search(query: String, topic: String?, lang: String, maxSources: Int = 5): String = coroutineScope {
        if (query.isBlank()) return@coroutineScope "error: empty query"
        val packNote = packs.search(query, null).takeIf { packs.installed().isNotEmpty() }
        val online = registry.http.isOnline()
        if (!online) {
            return@coroutineScope "offline: live sources unreachable. " + (packNote ?: "No offline packs installed.") +
                " Say what could not be checked (CORE §13 offline rules)."
        }
        val chosen = route(query, topic, maxSources)
        val results = chosen.mapIndexed { rank, e ->
            async {
                val r = withTimeoutOrNull(12_000) { runCatching { fetch(e, query, lang, rank) }.getOrNull() }
                record(e.id, r != null && r.isNotEmpty())
                r ?: emptyList()
            }
        }.awaitAll().flatten()

        val seen = HashSet<String>()
        val qt = tokens(query)
        val merged = results.filter { h -> seen.add((h.url.ifBlank { h.title }).lowercase().trimEnd('/')) }
            .sortedByDescending { h -> qt.count { it in tokens(h.title + " " + h.snippet) } * 1.0 - h.sourceRank * 0.3 }
            .take(8)
        val refs = catalog.filter { it.kind == "reference" }
            .map { it to qt.count { t -> t in tokens(it.text) } }.filter { it.second > 0 }
            .sortedByDescending { it.second }.take(2).map { it.first }
        if (merged.isEmpty()) {
            return@coroutineScope buildString {
                append("no results from ${chosen.joinToString { it.name }}.")
                if (refs.isNotEmpty()) append(" Related public APIs (not queried): " + refs.joinToString { "${it.name} <${it.homepage}>" })
                packNote?.let { append(" $it") }
            }
        }
        buildString {
            // CHART lines go first so they survive truncation; the chat strips them and draws them.
            results.mapNotNull { it.chart }.distinct().take(2).forEach { appendLine(it) }
            appendLine("PocketMind Knowledge — searched: ${chosen.joinToString { it.name }}")
            merged.forEachIndexed { i, h ->
                appendLine("[${i + 1}] ${h.title}" + (if (h.snippet.isNotBlank()) " — ${h.snippet}" else ""))
            }
            appendLine("Citations:")
            merged.forEachIndexed { i, h ->
                appendLine("[${i + 1}] ${h.source}" + (if (h.date.isNotBlank()) ", ${h.date}" else "") + (if (h.url.isNotBlank()) " — ${h.url}" else ""))
            }
            packNote?.let { appendLine(it) }
        }.take(5500)
    }

    // ------------------------------------------------------------------ fetching + parsing

    private suspend fun fetch(e: CatalogEntry, query: String, lang: String, rank: Int): List<Hit> {
        if (e.kind == "builtin") {
            val src = registry.byId(e.id) ?: return emptyList()
            val full = registry.cachedQuery(src, query, lang, 4)
            val chart = full.lineSequence().firstOrNull { it.startsWith("CHART:") }
            val text = full.lineSequence().filterNot { it.startsWith("CHART:") }.joinToString("\n")
            val firstUrl = Regex("https?://\\S+").find(text)?.value ?: ""
            return listOf(Hit(e.name, text.lines().firstOrNull()?.take(160) ?: e.name, text.take(1200), firstUrl, "", rank, chart))
        }
        val url = fill(e.url, query, lang)
        val body = registry.http.get(url, ttlMs = 6 * Http.HOUR, minIntervalMs = (60_000L / e.ratePerMin.coerceAtLeast(1)).coerceAtMost(4_000L))
        val root: Any = body.trim().let { if (it.startsWith("[")) JSONArray(it) else JSONObject(it) }
        val items = when (val v = path(root, e.items)) {
            is JSONArray -> (0 until v.length()).map { v.get(it) }
            null -> emptyList()
            else -> listOf(v)
        }
        return items.take(5).mapNotNull { item ->
            val title = str(path(item, e.title.ifBlank { "." })).take(200)
            if (title.isBlank()) return@mapNotNull null
            Hit(e.name, title, str(path(item, e.snippet)).replace(Regex("<[^>]+>"), "").take(400),
                link(e.link, item, lang), str(path(item, e.date)).take(25), rank)
        }
    }

    private fun fill(t: String, q: String, lang: String): String {
        val c = Calendar.getInstance()
        return t.replace("{q}", enc(q.trim())).replace("{lang}", lang.ifBlank { "en" }.lowercase().filter { it.isLetter() || it == '-' })
            .replace("{MM}", "%02d".format(c.get(Calendar.MONTH) + 1)).replace("{DD}", "%02d".format(c.get(Calendar.DAY_OF_MONTH)))
    }

    private fun link(spec: String, item: Any, lang: String): String = when {
        spec.isBlank() -> ""
        spec.startsWith("http") -> Regex("\\{([^}]+)\\}").replace(spec) { m ->
            if (m.groupValues[1] == "lang") lang.ifBlank { "en" } else str(path(item, m.groupValues[1])).replace(' ', '_')
        }
        else -> str(path(item, spec))
    }

    private fun str(v: Any?): String = when (v) {
        null, JSONObject.NULL -> ""
        is JSONArray -> (0 until minOf(v.length(), 5)).joinToString(", ") { str(v.get(it)) }
        is JSONObject -> v.toString().take(300)
        else -> v.toString()
    }

    /** Dot path with numeric indices; "a|b" = first non-empty alternative; "" or "." = the value itself. */
    private fun path(v: Any?, p: String): Any? {
        if (p.contains('|')) return p.split('|').asSequence().map { path(v, it) }.firstOrNull { it != null && str(it).isNotBlank() }
        if (p.isEmpty() || p == ".") return v
        var cur: Any? = v
        for (part in p.split('.')) {
            val node = cur
            cur = when (node) {
                is JSONObject -> if (node.has(part)) node.get(part) else return null
                is JSONArray -> {
                    val i = part.toIntOrNull() ?: return null
                    if (i < node.length()) node.get(i) else return null
                }
                else -> return null
            }
        }
        return cur
    }
}
