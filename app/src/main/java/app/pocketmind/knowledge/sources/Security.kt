package app.pocketmind.knowledge.sources

import android.util.JsonReader
import app.pocketmind.knowledge.Http
import app.pocketmind.knowledge.Http.Companion.enc
import app.pocketmind.knowledge.KnowledgeException
import app.pocketmind.knowledge.KnowledgeSource
import app.pocketmind.knowledge.clip
import app.pocketmind.memory.Bm25
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private val CVE_RE = Regex("CVE-\\d{4}-\\d{4,}", RegexOption.IGNORE_CASE)

/** NIST NVD CVE API 2.0 (keyless: ~5 requests per 30 s, so calls are spaced 6 s apart). */
class NvdSource(private val http: Http) : KnowledgeSource {
    override val id = "nvd"
    override val name = "NIST NVD (CVE API 2.0)"
    override val description = "CVE details and CVSS scores. query = a CVE id, or keywords (product, vendor)."
    override val homepage = "https://nvd.nist.gov"
    override val terms = "Public domain (US Gov); this product uses the NVD API but is not endorsed by NVD"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val cve = CVE_RE.find(query)?.value?.uppercase()
        val url = if (cve != null) "https://services.nvd.nist.gov/rest/json/cves/2.0?cveId=$cve"
        else "https://services.nvd.nist.gov/rest/json/cves/2.0?resultsPerPage=${limit.coerceIn(1, 5)}&keywordSearch=${enc(query)}"
        val res = JSONObject(http.get(url, minIntervalMs = 6000))
        val vulns = res.getJSONArray("vulnerabilities")
        if (vulns.length() == 0) throw KnowledgeException("no NVD entries for \"$query\"")
        return buildString {
            if (cve == null) appendLine("${res.optInt("totalResults")} total matches; showing ${vulns.length()}")
            for (i in 0 until vulns.length()) {
                val c = vulns.getJSONObject(i).getJSONObject("cve")
                val descs = c.optJSONArray("descriptions") ?: JSONArray()
                val desc = (0 until descs.length()).map { descs.getJSONObject(it) }
                    .firstOrNull { it.optString("lang") == "en" }?.optString("value") ?: ""
                val metrics = c.optJSONObject("metrics")
                val score = listOf("cvssMetricV40", "cvssMetricV31", "cvssMetricV30", "cvssMetricV2").firstNotNullOfOrNull { k ->
                    metrics?.optJSONArray(k)?.optJSONObject(0)?.optJSONObject("cvssData")?.let { d ->
                        "${d.optDouble("baseScore")} ${d.optString("baseSeverity", "")} ($k)"
                    }
                } ?: "no CVSS yet"
                appendLine("${c.getString("id")} [$score] published ${c.optString("published").take(10)}, status ${c.optString("vulnStatus")}")
                appendLine("  ${desc.clip(500)}")
            }
            append("Source: https://nvd.nist.gov/vuln/detail/${cve ?: ""}")
        }
    }
}

/** CISA Known Exploited Vulnerabilities catalog (JSON feed, cached for a day, searched locally). */
class CisaKevSource(private val http: Http) : KnowledgeSource {
    override val id = "cisa_kev"
    override val name = "CISA KEV"
    override val description = "Is a CVE known to be exploited in the wild? query = CVE id, vendor or product."
    override val homepage = "https://www.cisa.gov/known-exploited-vulnerabilities-catalog"
    override val terms = "Public domain (US Gov)"

    override suspend fun query(query: String, lang: String, limit: Int): String = withContext(Dispatchers.Default) {
        val f = http.dataset("https://www.cisa.gov/sites/default/files/feeds/known_exploited_vulnerabilities.json", "cisa_kev.json", Http.DAY)
        val root = JSONObject(f.readText())
        val arr = root.getJSONArray("vulnerabilities")
        val all = (0 until arr.length()).map { arr.getJSONObject(it) }
        val cve = CVE_RE.find(query)?.value?.uppercase()
        val hits = if (cve != null) all.filter { it.optString("cveID") == cve }
        else Bm25.rank(all, { "${it.optString("vendorProject")} ${it.optString("product")} ${it.optString("vulnerabilityName")} ${it.optString("cveID")}" }, query, limit).map { it.first }
        if (hits.isEmpty()) return@withContext if (cve != null) "$cve is NOT in the CISA KEV catalog (version ${root.optString("catalogVersion")})." else throw KnowledgeException("no KEV entries match \"$query\"")
        hits.take(limit).joinToString("\n") {
            "${it.optString("cveID")}: ${it.optString("vendorProject")} ${it.optString("product")} — ${it.optString("vulnerabilityName")}. Added ${it.optString("dateAdded")}, ransomware use: ${it.optString("knownRansomwareCampaignUse")}. Action: ${it.optString("requiredAction").clip(200)}"
        } + "\nCatalog version ${root.optString("catalogVersion")}"
    }
}

/** OSV.dev open-source vulnerability database. */
class OsvSource(private val http: Http) : KnowledgeSource {
    override val id = "osv"
    override val name = "OSV.dev"
    override val description = "Vulnerabilities in open-source packages. query = \"ecosystem package [version]\" (e.g. \"PyPI jinja2 2.4.1\", \"npm lodash\") or an id (GHSA-..., CVE-..., PYSEC-...)."
    override val homepage = "https://osv.dev"
    override val terms = "CC BY 4.0 (varies by upstream database)"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val q = query.trim()
        if (Regex("^(GHSA|CVE|PYSEC|RUSTSEC|GO|OSV|DSA|USN|MAL)-", RegexOption.IGNORE_CASE).containsMatchIn(q)) {
            return format(JSONObject(http.get("https://api.osv.dev/v1/vulns/${enc(q.split(" ")[0])}")))
        }
        val parts = q.split(Regex("\\s+"))
        if (parts.size < 2) throw KnowledgeException("use \"<ecosystem> <package> [version]\", e.g. \"PyPI requests 2.19.0\"")
        val body = JSONObject().put("package", JSONObject().put("ecosystem", parts[0]).put("name", parts[1]))
        if (parts.size >= 3) body.put("version", parts[2])
        val vulns = JSONObject(http.postJson("https://api.osv.dev/v1/query", body.toString())).optJSONArray("vulns") ?: JSONArray()
        if (vulns.length() == 0) return "No known OSV vulnerabilities for ${parts.take(3).joinToString(" ")}."
        return "${vulns.length()} known vulnerabilities:\n" + (0 until minOf(vulns.length(), limit)).joinToString("\n") { format(vulns.getJSONObject(it)) }
    }

    private fun format(v: JSONObject): String {
        val aliases = v.optJSONArray("aliases")?.let { a -> (0 until a.length()).joinToString(",") { a.getString(it) } } ?: ""
        return "- ${v.optString("id")} ${if (aliases.isNotBlank()) "($aliases)" else ""}: ${v.optString("summary").ifBlank { v.optString("details").clip(300) }} https://osv.dev/vulnerability/${v.optString("id")}"
    }
}

/** A compact searchable entry built from a large dataset. */
private data class Entry(val id: String, val type: String, val name: String, val text: String, val url: String)

private fun saveIndex(f: File, entries: List<Entry>) {
    val arr = JSONArray()
    entries.forEach { arr.put(JSONObject().put("i", it.id).put("t", it.type).put("n", it.name).put("d", it.text).put("u", it.url)) }
    f.writeText(arr.toString())
}

private fun loadIndex(f: File): List<Entry> {
    val arr = JSONArray(f.readText())
    return (0 until arr.length()).map { arr.getJSONObject(it).let { o -> Entry(o.getString("i"), o.getString("t"), o.getString("n"), o.getString("d"), o.getString("u")) } }
}

private fun searchIndex(entries: List<Entry>, query: String, limit: Int): String {
    val exact = entries.filter { it.id.equals(query.trim(), true) }
    val hits = exact.ifEmpty { Bm25.rank(entries, { "${it.id} ${it.name} ${it.name} ${it.text}" }, query, limit).map { it.first } }
    if (hits.isEmpty()) throw KnowledgeException("no matches for \"$query\"")
    return hits.joinToString("\n") { "${it.id} [${it.type}] ${it.name}: ${it.text.clip(400)} ${it.url}" }
}

/**
 * MITRE ATT&CK Enterprise (STIX 2.1 bundle from github.com/mitre/cti, ~50 MB). Downloaded once a week
 * on first use, stream-parsed into a small local index, then searched offline. Defensive reference only.
 */
class MitreAttackSource(private val http: Http) : KnowledgeSource {
    override val id = "mitre_attack"
    override val name = "MITRE ATT&CK (Enterprise)"
    override val description = "Adversary tactics/techniques, groups, software and mitigations. query = technique id (T1059) or keywords. First use downloads ~50 MB."
    override val homepage = "https://attack.mitre.org"
    override val terms = "MITRE ATT&CK terms of use (royalty-free, attribution)"
    override val enabledByDefault = false
    private val mutex = Mutex()
    private var cache: List<Entry>? = null

    override suspend fun query(query: String, lang: String, limit: Int): String = mutex.withLock {
        withContext(Dispatchers.IO) { searchIndex(index(), query, limit) }
    }

    private suspend fun index(): List<Entry> {
        cache?.let { return it }
        val idx = http.datasetFile("attack_index.json")
        if (!idx.exists() || System.currentTimeMillis() - idx.lastModified() > 7 * Http.DAY) {
            val raw = http.dataset("https://raw.githubusercontent.com/mitre/cti/master/enterprise-attack/enterprise-attack.json", "enterprise-attack.json", 7 * Http.DAY)
            saveIndex(idx, parse(raw))
            raw.delete() // keep only the compact index
        }
        return loadIndex(idx).also { cache = it }
    }

    private fun parse(f: File): List<Entry> {
        val keep = setOf("attack-pattern", "intrusion-set", "malware", "tool", "course-of-action", "x-mitre-tactic", "campaign")
        val out = mutableListOf<Entry>()
        JsonReader(f.bufferedReader()).use { r ->
            r.beginObject()
            while (r.hasNext()) {
                if (r.nextName() != "objects") { r.skipValue(); continue }
                r.beginArray()
                while (r.hasNext()) {
                    var type = ""; var name = ""; var desc = ""; var extId = ""; var url = ""; var revoked = false; var deprecated = false
                    r.beginObject()
                    while (r.hasNext()) {
                        when (r.nextName()) {
                            "type" -> type = r.nextString()
                            "name" -> name = r.nextString()
                            "description" -> desc = r.nextString()
                            "revoked" -> revoked = r.nextBoolean()
                            "x_mitre_deprecated" -> deprecated = r.nextBoolean()
                            "external_references" -> {
                                r.beginArray()
                                while (r.hasNext()) {
                                    var src = ""; var eid = ""; var u = ""
                                    r.beginObject()
                                    while (r.hasNext()) when (r.nextName()) {
                                        "source_name" -> src = r.nextString()
                                        "external_id" -> eid = r.nextString()
                                        "url" -> u = r.nextString()
                                        else -> r.skipValue()
                                    }
                                    r.endObject()
                                    if (src == "mitre-attack" && extId.isEmpty()) { extId = eid; url = u }
                                }
                                r.endArray()
                            }
                            else -> r.skipValue()
                        }
                    }
                    r.endObject()
                    if (type in keep && !revoked && !deprecated && extId.isNotEmpty()) {
                        out += Entry(extId, type, name, desc.replace(Regex("\\(Citation:[^)]*\\)"), "").clip(700), url)
                    }
                }
                r.endArray()
            }
            r.endObject()
        }
        return out
    }
}

/**
 * MITRE ATLAS (adversarial threats to AI systems), from github.com/mitre-atlas/atlas-data dist/v6.
 * The YAML is parsed with a small line scanner for tactics, techniques and mitigations.
 */
class MitreAtlasSource(private val http: Http) : KnowledgeSource {
    override val id = "mitre_atlas"
    override val name = "MITRE ATLAS"
    override val description = "Threats to AI/ML systems: tactics, techniques, mitigations. query = AML.T id or keywords."
    override val homepage = "https://atlas.mitre.org"
    override val terms = "Apache-2.0 (atlas-data)"
    private val mutex = Mutex()
    private var cache: List<Entry>? = null
    private val base = "https://raw.githubusercontent.com/mitre-atlas/atlas-data/main/dist/v6/"

    override suspend fun query(query: String, lang: String, limit: Int): String = mutex.withLock {
        withContext(Dispatchers.IO) { searchIndex(index(), query, limit) }
    }

    private suspend fun index(): List<Entry> {
        cache?.let { return it }
        val idx = http.datasetFile("atlas_index.json")
        if (!idx.exists() || System.currentTimeMillis() - idx.lastModified() > 7 * Http.DAY) {
            // ATLAS-latest.yaml contains the name of the newest release file, e.g. "ATLAS-2026.11.yaml"
            val latest = http.get(base + "ATLAS-latest.yaml", accept = "text/plain", ttlMs = Http.DAY).trim().lines().first().trim()
            val name = if (latest.startsWith("ATLAS-") && latest.endsWith(".yaml")) latest else "ATLAS-latest.yaml"
            val raw = http.dataset(base + name, "atlas.yaml", 7 * Http.DAY)
            saveIndex(idx, parse(raw.readLines()))
        }
        return loadIndex(idx).also { cache = it }
    }

    private fun parse(lines: List<String>): List<Entry> {
        val sections = mapOf("tactics:" to "tactic", "techniques:" to "technique", "mitigations:" to "mitigation")
        val out = mutableListOf<Entry>()
        var section: String? = null
        var id = ""; var name = ""; val desc = StringBuilder(); var inDesc = false
        fun flush() {
            if (section != null && id.isNotEmpty()) {
                val d = desc.toString().trim().removePrefix("'").removeSuffix("'").replace("''", "'").replace(Regex("\\s+"), " ")
                val path = when (section) { "tactic" -> "tactics"; "mitigation" -> "mitigations"; else -> "techniques" }
                out += Entry(id, section!!, name, d.clip(700), "https://atlas.mitre.org/$path/$id")
            }
            id = ""; name = ""; desc.clear(); inDesc = false
        }
        for (line in lines) {
            if (line.isNotEmpty() && !line.startsWith(" ")) { flush(); section = sections[line.trim()]; continue }
            if (section == null) continue
            val indent = line.length - line.trimStart().length
            if (indent == 2 && line.trim().endsWith(":")) { flush(); id = line.trim().removeSuffix(":"); continue }
            if (indent == 4) {
                inDesc = false
                val t = line.trim()
                when {
                    t.startsWith("name:") -> name = t.removePrefix("name:").trim().trim('\'', '"')
                    t.startsWith("description:") -> { desc.append(t.removePrefix("description:").trim()); inDesc = true }
                }
                continue
            }
            if (inDesc && indent >= 6) desc.append(' ').append(line.trim())
        }
        flush()
        return out
    }
}
