package app.pocketmind.knowledge

import android.content.Context
import app.pocketmind.knowledge.sources.*
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * All knowledge sources, with per-source on/off switches stored in SharedPreferences.
 * Skipped on purpose: OpenCVE (its API requires an account), and offensive-security training
 * corpora (fine-tuning datasets, not runtime sources).
 */
class KnowledgeRegistry(context: Context) {
    val http = Http(context)
    private val prefs = context.getSharedPreferences("sources", Context.MODE_PRIVATE)

    val all: List<KnowledgeSource> = listOf(
        WikipediaSource(http),
        WikidataSource(http),
        WiktionarySource(http),
        OpenAlexSource(http),
        ArxivSource(http),
        CrossrefSource(http),
        OpenLibrarySource(http),
        NominatimSource(http),
        NvdSource(http),
        CisaKevSource(http),
        OsvSource(http),
        MitreAttackSource(http),
        MitreAtlasSource(http),
        WeatherSource(http),
        StockQuoteSource(http),
        CompanyProfileSource(http),
        SecEdgarSource(http),
        MarketNewsSource(http),
        CryptoSource(http),
        CryptoNewsSource(http),
    )

    private val _enabled = MutableStateFlow(all.filter { isEnabled(it) }.map { it.id }.toSet())
    val enabled: StateFlow<Set<String>> = _enabled

    fun isEnabled(s: KnowledgeSource) = prefs.getBoolean(s.id, s.enabledByDefault)

    fun setEnabled(id: String, on: Boolean) {
        prefs.edit().putBoolean(id, on).apply()
        _enabled.value = all.filter { isEnabled(it) }.map { it.id }.toSet()
    }

    fun enabledSources() = all.filter { it.id in _enabled.value }

    // In-memory answer cache with in-flight de-duplication, on top of Http's on-disk cache, so the
    // router's parallel lookups never ask the same source the same thing twice.
    private val memo = object : LinkedHashMap<String, Pair<Long, String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, String>>?) = size > 200
    }
    private val inflight = HashMap<String, Deferred<String>>()

    suspend fun cachedQuery(src: KnowledgeSource, query: String, lang: String, limit: Int): String = coroutineScope {
        val key = "${src.id}|$lang|$limit|${query.trim().lowercase()}"
        synchronized(memo) { memo[key]?.takeIf { System.currentTimeMillis() - it.first < src.cacheTtlMs }?.let { return@coroutineScope it.second } }
        val job = synchronized(inflight) {
            inflight.getOrPut(key) { async { src.query(query, lang, limit) } }
        }
        try {
            val out = job.await()
            synchronized(memo) { memo[key] = System.currentTimeMillis() to out }
            out
        } finally {
            synchronized(inflight) { if (inflight[key] === job) inflight.remove(key) }
        }
    }
    fun byId(id: String) = all.firstOrNull { it.id == id }
}
