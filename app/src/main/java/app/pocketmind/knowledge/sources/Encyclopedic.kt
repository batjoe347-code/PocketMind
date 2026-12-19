package app.pocketmind.knowledge.sources

import app.pocketmind.knowledge.Http
import app.pocketmind.knowledge.Http.Companion.enc
import app.pocketmind.knowledge.KnowledgeException
import app.pocketmind.knowledge.KnowledgeSource
import app.pocketmind.knowledge.clip
import app.pocketmind.knowledge.stripHtml
import org.json.JSONArray
import org.json.JSONObject

/** Wikipedia REST summary + MediaWiki search, any language edition (lang = "en", "de", "ja", ...). */
class WikipediaSource(private val http: Http) : KnowledgeSource {
    override val id = "wikipedia"
    override val name = "Wikipedia"
    override val description = "Encyclopedia summaries in any language. query = topic; lang = language code (default en)."
    override val homepage = "https://www.wikipedia.org"
    override val terms = "CC BY-SA 4.0"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val l = lang.ifBlank { "en" }.lowercase().filter { it.isLetter() || it == '-' }
        val search = JSONObject(http.get(
            "https://$l.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=${limit.coerceIn(1, 5)}&srsearch=${enc(query)}"
        )).getJSONObject("query").getJSONArray("search")
        if (search.length() == 0) throw KnowledgeException("no Wikipedia article matches \"$query\"")
        val top = search.getJSONObject(0).getString("title")
        val sum = JSONObject(http.get("https://$l.wikipedia.org/api/rest_v1/page/summary/${enc(top.replace(' ', '_'))}", ttlMs = Http.DAY))
        val url = sum.optJSONObject("content_urls")?.optJSONObject("desktop")?.optString("page") ?: ""
        val others = (1 until search.length()).joinToString(", ") { search.getJSONObject(it).getString("title") }
        return buildString {
            appendLine("${sum.optString("title")} — ${sum.optString("description")}")
            appendLine(sum.optString("extract").clip(1500))
            appendLine("Source: $url")
            if (others.isNotBlank()) appendLine("Other matches: $others")
        }
    }
}

/** Wikidata entity search, or a SPARQL query when the query starts with SELECT/ASK/PREFIX. */
class WikidataSource(private val http: Http) : KnowledgeSource {
    override val id = "wikidata"
    override val name = "Wikidata"
    override val description = "Structured facts. query = a name to find entity ids, or a full SPARQL SELECT query."
    override val homepage = "https://www.wikidata.org"
    override val terms = "CC0"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val q = query.trim()
        if (Regex("^(SELECT|ASK|PREFIX)\\b", RegexOption.IGNORE_CASE).containsMatchIn(q)) {
            val res = JSONObject(http.get("https://query.wikidata.org/sparql?format=json&query=${enc(q)}",
                accept = "application/sparql-results+json", minIntervalMs = 1000))
            val vars = res.getJSONObject("head").getJSONArray("vars")
            val rows = res.getJSONObject("results").getJSONArray("bindings")
            return buildString {
                for (i in 0 until minOf(rows.length(), 20)) {
                    val r = rows.getJSONObject(i)
                    appendLine((0 until vars.length()).joinToString(" | ") { v ->
                        val name = vars.getString(v)
                        "$name=" + (r.optJSONObject(name)?.optString("value") ?: "")
                    })
                }
                if (rows.length() == 0) append("(no results)")
            }.clip(3000)
        }
        val arr = JSONObject(http.get(
            "https://www.wikidata.org/w/api.php?action=wbsearchentities&format=json&limit=$limit&language=${enc(lang)}&uselang=${enc(lang)}&search=${enc(q)}"
        )).getJSONArray("search")
        if (arr.length() == 0) throw KnowledgeException("no Wikidata entity matches \"$q\"")
        return (0 until arr.length()).joinToString("\n") {
            val o = arr.getJSONObject(it)
            "${o.getString("id")}: ${o.optString("label")} — ${o.optString("description")} (https://www.wikidata.org/wiki/${o.getString("id")})"
        }
    }
}

/** Wiktionary definitions via the Wikimedia REST API. */
class WiktionarySource(private val http: Http) : KnowledgeSource {
    override val id = "wiktionary"
    override val name = "Wiktionary"
    override val description = "Word definitions and parts of speech. query = a single word."
    override val homepage = "https://www.wiktionary.org"
    override val terms = "CC BY-SA 4.0"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val word = query.trim()
        val o = JSONObject(http.get("https://en.wiktionary.org/api/rest_v1/page/definition/${enc(word.replace(' ', '_'))}", ttlMs = Http.DAY))
        val langs = o.keys().asSequence().sortedBy { if (it == lang) 0 else if (it == "en") 1 else 2 }.take(3)
        return buildString {
            for (code in langs) {
                val entries: JSONArray = o.getJSONArray(code)
                for (i in 0 until minOf(entries.length(), 3)) {
                    val e = entries.getJSONObject(i)
                    appendLine("[${e.optString("language")}] ${e.optString("partOfSpeech")}")
                    val defs = e.optJSONArray("definitions") ?: JSONArray()
                    for (j in 0 until minOf(defs.length(), limit)) {
                        appendLine("  ${j + 1}. " + defs.getJSONObject(j).optString("definition").stripHtml().trim())
                    }
                }
            }
            append("Source: https://en.wiktionary.org/wiki/${word.replace(' ', '_')}")
        }.clip(2500)
    }
}

/** OpenStreetMap Nominatim geocoding. Usage policy: max 1 request/second, identifying User-Agent. */
class NominatimSource(private val http: Http) : KnowledgeSource {
    override val id = "nominatim"
    override val name = "OpenStreetMap Nominatim"
    override val description = "Find places and addresses (geocoding). query = a place name or address."
    override val homepage = "https://nominatim.openstreetmap.org"
    override val terms = "ODbL; max 1 request/second"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val arr = JSONArray(http.get(
            "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=${limit.coerceIn(1, 5)}&accept-language=${enc(lang)}&q=${enc(query)}",
            ttlMs = Http.DAY, minIntervalMs = 1100))
        if (arr.length() == 0) throw KnowledgeException("no place matches \"$query\"")
        return (0 until arr.length()).joinToString("\n") {
            val o = arr.getJSONObject(it)
            "${o.optString("display_name")} (${o.optString("category", o.optString("class"))}/${o.optString("type")}) lat=${o.optString("lat")} lon=${o.optString("lon")}"
        } + "\nData © OpenStreetMap contributors"
    }
}
