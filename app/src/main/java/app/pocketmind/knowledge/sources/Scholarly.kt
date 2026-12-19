package app.pocketmind.knowledge.sources

import android.util.Xml
import app.pocketmind.knowledge.Http
import app.pocketmind.knowledge.Http.Companion.enc
import app.pocketmind.knowledge.KnowledgeException
import app.pocketmind.knowledge.KnowledgeSource
import app.pocketmind.knowledge.clip
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

/** OpenAlex scholarly works (keyless; polite pool via User-Agent). */
class OpenAlexSource(private val http: Http) : KnowledgeSource {
    override val id = "openalex"
    override val name = "OpenAlex"
    override val description = "Scholarly papers across all fields, with citation counts. query = keywords."
    override val homepage = "https://openalex.org"
    override val terms = "CC0"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val res = JSONObject(http.get(
            "https://api.openalex.org/works?per-page=${limit.coerceIn(1, 8)}&select=display_name,publication_year,doi,cited_by_count,authorships&search=${enc(query)}"
        )).getJSONArray("results")
        if (res.length() == 0) throw KnowledgeException("no OpenAlex works match \"$query\"")
        return (0 until res.length()).joinToString("\n") {
            val w = res.getJSONObject(it)
            val auth = w.optJSONArray("authorships")
            val authors = if (auth == null) "" else (0 until minOf(auth.length(), 3)).joinToString(", ") { a ->
                auth.getJSONObject(a).optJSONObject("author")?.optString("display_name") ?: ""
            }
            "- ${w.optString("display_name")} (${w.optString("publication_year")}) $authors; cited ${w.optInt("cited_by_count")}x; ${w.optString("doi")}"
        }
    }
}

/** arXiv Atom API. Terms ask for at most one request every 3 seconds. */
class ArxivSource(private val http: Http) : KnowledgeSource {
    override val id = "arxiv"
    override val name = "arXiv"
    override val description = "Preprints in physics, maths, CS, AI. query = keywords."
    override val homepage = "https://arxiv.org"
    override val terms = "Metadata CC0; 1 request / 3 s"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val xml = http.get(
            "https://export.arxiv.org/api/query?search_query=all:${enc(query)}&start=0&max_results=${limit.coerceIn(1, 8)}",
            accept = "application/atom+xml", minIntervalMs = 3000)
        val p = Xml.newPullParser().apply { setInput(xml.reader()) }
        val out = StringBuilder()
        var inEntry = false
        var title = ""; var summary = ""; var id = ""; var published = ""
        var tag = ""
        while (p.eventType != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> {
                    tag = p.name
                    if (tag == "entry") { inEntry = true; title = ""; summary = ""; id = ""; published = "" }
                }
                XmlPullParser.TEXT -> if (inEntry) when (tag) {
                    "title" -> title += p.text
                    "summary" -> summary += p.text
                    "id" -> id += p.text
                    "published" -> published += p.text
                }
                XmlPullParser.END_TAG -> {
                    if (p.name == "entry") {
                        inEntry = false
                        out.appendLine("- ${title.trim().replace(Regex("\\s+"), " ")} (${published.take(10)}) ${id.trim()}")
                        out.appendLine("  ${summary.trim().replace(Regex("\\s+"), " ").clip(300)}")
                    }
                    tag = ""
                }
            }
            p.next()
        }
        if (out.isEmpty()) throw KnowledgeException("no arXiv results for \"$query\"")
        return out.toString()
    }
}

/** Crossref works metadata (DOIs, journals). */
class CrossrefSource(private val http: Http) : KnowledgeSource {
    override val id = "crossref"
    override val name = "Crossref"
    override val description = "Journal article and DOI metadata. query = keywords, or a DOI."
    override val homepage = "https://www.crossref.org"
    override val terms = "Metadata facts are free to reuse"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val doi = Regex("10\\.\\d{4,9}/\\S+").find(query)?.value
        val items = if (doi != null) {
            org.json.JSONArray().put(JSONObject(http.get("https://api.crossref.org/works/${enc(doi)}")).getJSONObject("message"))
        } else {
            JSONObject(http.get("https://api.crossref.org/works?rows=${limit.coerceIn(1, 8)}&select=DOI,title,author,issued,container-title&query=${enc(query)}"))
                .getJSONObject("message").getJSONArray("items")
        }
        if (items.length() == 0) throw KnowledgeException("no Crossref works match \"$query\"")
        return (0 until items.length()).joinToString("\n") {
            val w = items.getJSONObject(it)
            val t = w.optJSONArray("title")?.optString(0) ?: ""
            val venue = w.optJSONArray("container-title")?.optString(0) ?: ""
            val year = w.optJSONObject("issued")?.optJSONArray("date-parts")?.optJSONArray(0)?.optInt(0) ?: 0
            val au = w.optJSONArray("author")
            val authors = if (au == null) "" else (0 until minOf(au.length(), 3)).joinToString(", ") { a ->
                au.getJSONObject(a).let { "${it.optString("given")} ${it.optString("family")}".trim() }
            }
            "- $t ($year) $authors. $venue https://doi.org/${w.optString("DOI")}"
        }
    }
}

/** Open Library book search. */
class OpenLibrarySource(private val http: Http) : KnowledgeSource {
    override val id = "openlibrary"
    override val name = "Open Library"
    override val description = "Books and authors. query = title, author or subject."
    override val homepage = "https://openlibrary.org"
    override val terms = "CC0 metadata"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val docs = JSONObject(http.get(
            "https://openlibrary.org/search.json?limit=${limit.coerceIn(1, 8)}&fields=title,author_name,first_publish_year,key&q=${enc(query)}"
        )).getJSONArray("docs")
        if (docs.length() == 0) throw KnowledgeException("no books match \"$query\"")
        return (0 until docs.length()).joinToString("\n") {
            val d = docs.getJSONObject(it)
            val a = d.optJSONArray("author_name")
            val authors = if (a == null) "" else (0 until minOf(a.length(), 3)).joinToString(", ") { i -> a.getString(i) }
            "- ${d.optString("title")} by $authors (${d.optString("first_publish_year")}) https://openlibrary.org${d.optString("key")}"
        }
    }
}
