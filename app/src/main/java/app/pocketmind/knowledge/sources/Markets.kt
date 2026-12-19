package app.pocketmind.knowledge.sources

import app.pocketmind.knowledge.Http
import app.pocketmind.knowledge.Http.Companion.enc
import app.pocketmind.knowledge.KnowledgeException
import app.pocketmind.knowledge.KnowledgeSource
import app.pocketmind.knowledge.clip
import app.pocketmind.knowledge.stripHtml
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/*
 * Money + markets sources (v0.4). All keyless and fetched live per question (answers reused for
 * about a minute at most). Free quotes can be delayed (often ~15 min for stocks); every answer
 * says the as-of time. Information only: PocketMind does not trade, hold wallets or move money.
 *
 * A source may put one "CHART:{json}" line first in its answer; the chat strips it from what the
 * brain reads and draws it as a line chart in the conversation (see ui/Chart.kt).
 */

/** Builds the CHART line the chat renders. Downsamples to at most [maxPoints] points. */
object ChartLine {
    fun build(title: String, unit: String, xs: List<Long>, ys: List<Double>, maxPoints: Int = 60): String? {
        val pts = xs.zip(ys).filter { !it.second.isNaN() }
        if (pts.size < 2) return null
        val step = maxOf(1, (pts.size + maxPoints - 1) / maxPoints)
        val sampled = pts.filterIndexed { i, _ -> i % step == 0 || i == pts.lastIndex }
        val o = JSONObject().put("title", title).put("unit", unit)
            .put("x", JSONArray(sampled.map { it.first }))
            .put("y", JSONArray(sampled.map { "%.6g".format(Locale.US, it.second).toDouble() }))
        return "CHART:$o"
    }
}

internal fun utc(ms: Long, pattern: String = "yyyy-MM-dd HH:mm 'UTC'"): String =
    SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

internal fun fmt(v: Double): String = when {
    v.isNaN() -> "n/a"
    kotlin.math.abs(v) >= 1e12 -> "%.2fT".format(Locale.US, v / 1e12)
    kotlin.math.abs(v) >= 1e9 -> "%.2fB".format(Locale.US, v / 1e9)
    kotlin.math.abs(v) >= 1e6 -> "%.2fM".format(Locale.US, v / 1e6)
    kotlin.math.abs(v) >= 1 -> "%,.2f".format(Locale.US, v)
    else -> "%.6g".format(Locale.US, v)
}

/** Pulls a range like 1d/5d/1mo/6mo/1y/5y/max out of free text. */
internal fun rangeOf(q: String): String {
    val s = q.lowercase()
    return when {
        Regex("\\b(intraday|today|1d|one day)\\b").containsMatchIn(s) -> "1d"
        Regex("\\b(5d|week|5 days)\\b").containsMatchIn(s) -> "5d"
        Regex("\\b(3mo|3 months|quarter)\\b").containsMatchIn(s) -> "3mo"
        Regex("\\b(6mo|6 months|half year)\\b").containsMatchIn(s) -> "6mo"
        Regex("\\b(ytd|year to date)\\b").containsMatchIn(s) -> "ytd"
        Regex("\\b(5y|5 years|five years)\\b").containsMatchIn(s) -> "5y"
        Regex("\\b(max|all time|all-time|history|since ipo)\\b").containsMatchIn(s) -> "max"
        Regex("\\b(1y|year|12 months|52 week)\\b").containsMatchIn(s) -> "1y"
        else -> "1mo"
    }
}

private val STOP = Regex("(?i)\\b(stock|stocks|share|shares|price|prices|quote|quotes|chart|history|historical|today|now|current|latest|of|for|the|in|on|what|is|how|much|does|cost|trading|at|ticker|market|cap|performance|intraday|week|month|months|year|years|ytd|max|1d|5d|1mo|3mo|6mo|1y|5y|profile|company|about|news|earnings|filings?|sec|edgar|10-k|10-q|8-k|revenue|income|eps)\\b")

/** Yahoo Finance public search: resolves a company name or ticker to symbols (+ sector, industry, news). */
internal suspend fun yahooSearch(http: Http, q: String, news: Int = 0): JSONObject =
    JSONObject(http.get("https://query2.finance.yahoo.com/v1/finance/search?q=${enc(q)}&quotesCount=5&newsCount=$news&listsCount=0",
        ttlMs = if (news > 0) 5 * 60_000L else Http.DAY, userAgent = Http.BROWSER_USER_AGENT))

internal suspend fun resolveSymbol(http: Http, query: String): Pair<String, JSONObject?> {
    val cleaned = query.replace(STOP, " ").replace(Regex("[?$,]"), " ").trim().replace(Regex("\\s+"), " ")
    val explicit = Regex("\\b[A-Z]{1,5}(?:[.-][A-Z]{1,2})?\\b|\\^[A-Z]{2,6}").findAll(query.replace(STOP, " "))
        .map { it.value }.firstOrNull { it.length >= 2 }
    val term = cleaned.ifBlank { query }
    val res = runCatching { yahooSearch(http, explicit ?: term) }.getOrNull()
    val quotes = res?.optJSONArray("quotes")
    val best = (0 until (quotes?.length() ?: 0)).map { quotes!!.getJSONObject(it) }
        .sortedByDescending { if (it.optString("quoteType") in setOf("EQUITY", "ETF", "INDEX", "MUTUALFUND", "CRYPTOCURRENCY")) 1 else 0 }
        .firstOrNull()
    val sym = best?.optString("symbol")?.takeIf { it.isNotBlank() } ?: explicit ?: throw KnowledgeException("no ticker found for \"$query\"")
    return sym to best
}

/** Live stock / ETF / index quote + price history (Yahoo Finance public chart endpoint, keyless). */
class StockQuoteSource(private val http: Http) : KnowledgeSource {
    override val id = "stocks"
    override val name = "Stock quotes + price history"
    override val description = "Live (may be ~15 min delayed) quote and price history for a stock, ETF or index, with a chart. query = ticker or company name, optional range (today, 5d, 1mo, 6mo, 1y, 5y, max)."
    override val homepage = "https://finance.yahoo.com"
    override val terms = "Yahoo Finance public data; personal, non-commercial use"
    override val cacheTtlMs = 60_000L

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val (sym, _) = resolveSymbol(http, query)
        val range = rangeOf(query)
        val interval = when (range) { "1d" -> "5m"; "5d" -> "30m"; "1mo", "3mo", "ytd" -> "1d"; "6mo", "1y" -> "1d"; "5y" -> "1wk"; else -> "1mo" }
        val body = http.get("https://query1.finance.yahoo.com/v8/finance/chart/${enc(sym)}?range=$range&interval=$interval&includePrePost=false",
            ttlMs = 60_000L, userAgent = Http.BROWSER_USER_AGENT)
        val r = JSONObject(body).optJSONObject("chart")?.optJSONArray("result")?.optJSONObject(0) ?: throw KnowledgeException("no data for $sym")
        val m = r.getJSONObject("meta")
        val ts = r.optJSONArray("timestamp") ?: JSONArray()
        val closes = r.optJSONObject("indicators")?.optJSONArray("quote")?.optJSONObject(0)?.optJSONArray("close") ?: JSONArray()
        val xs = (0 until ts.length()).map { ts.getLong(it) * 1000 }
        val ys = (0 until closes.length()).map { if (closes.isNull(it)) Double.NaN else closes.getDouble(it) }
        val price = m.optDouble("regularMarketPrice")
        val prev = m.optDouble("chartPreviousClose", m.optDouble("previousClose"))
        val cur = m.optString("currency", "USD")
        val name = m.optString("longName").ifBlank { m.optString("shortName").ifBlank { sym } }
        val first = ys.firstOrNull { !it.isNaN() } ?: Double.NaN
        val asOf = utc(m.optLong("regularMarketTime") * 1000)
        return buildString {
            ChartLine.build("$sym · $range ($cur)", cur, xs, ys)?.let { appendLine(it) }
            appendLine("$name ($sym, ${m.optString("fullExchangeName", m.optString("exchangeName"))}): $price $cur as of $asOf (free quotes can be delayed ~15 min)")
            if (!prev.isNaN() && range == "1d") appendLine("Previous close ${fmt(prev)}; change ${"%+.2f".format(Locale.US, price - prev)} (${"%+.2f".format(Locale.US, (price - prev) / prev * 100)}%)")
            if (!first.isNaN()) appendLine("Over $range: from ${fmt(first)} to ${fmt(price)} (${"%+.2f".format(Locale.US, (price - first) / first * 100)}%); " +
                "high ${fmt(ys.filter { !it.isNaN() }.maxOrNull() ?: Double.NaN)}, low ${fmt(ys.filter { !it.isNaN() }.minOrNull() ?: Double.NaN)}")
            appendLine("Day range ${fmt(m.optDouble("regularMarketDayLow"))}–${fmt(m.optDouble("regularMarketDayHigh"))}; volume ${fmt(m.optDouble("regularMarketVolume"))}; " +
                "52-week ${fmt(m.optDouble("fiftyTwoWeekLow"))}–${fmt(m.optDouble("fiftyTwoWeekHigh"))}")
            appendLine("Source: Yahoo Finance https://finance.yahoo.com/quote/$sym")
        }
    }
}

/** Company profile: Yahoo search (sector, industry, exchange) + SEC EDGAR registrant facts for US filers. */
class CompanyProfileSource(private val http: Http) : KnowledgeSource {
    override val id = "company_profile"
    override val name = "Company profiles"
    override val description = "Who a listed company is: name, ticker, exchange, sector, industry, and for US filers the SEC registrant record (SIC, state, fiscal year end, website). query = company or ticker."
    override val homepage = "https://www.sec.gov/edgar/search/"
    override val terms = "SEC EDGAR is public domain (US government); Yahoo Finance public data"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val (sym, q) = resolveSymbol(http, query)
        val sec = runCatching { Edgar.submissions(http, sym) }.getOrNull()
        return buildString {
            appendLine("${q?.optString("longname")?.ifBlank { null } ?: q?.optString("shortname") ?: sym} ($sym)")
            q?.let { appendLine("Type ${it.optString("typeDisp")}, exchange ${it.optString("exchDisp")}, sector ${it.optString("sectorDisp", "n/a")}, industry ${it.optString("industryDisp", "n/a")}") }
            sec?.let { s ->
                appendLine("SEC registrant: ${s.optString("name")} (CIK ${s.optString("cik")}), SIC ${s.optString("sic")} ${s.optString("sicDescription")}, " +
                    "incorporated in ${s.optString("stateOfIncorporation").ifBlank { "n/a" }}, fiscal year ends ${s.optString("fiscalYearEnd")}, " +
                    "exchanges ${s.optJSONArray("exchanges")?.join(", ")?.replace("\"", "") ?: "n/a"}" +
                    (s.optString("website").takeIf { it.isNotBlank() }?.let { ", website $it" } ?: ""))
                s.optJSONObject("addresses")?.optJSONObject("business")?.let { a ->
                    appendLine("Business address: ${a.optString("street1")}, ${a.optString("city")}, ${a.optString("stateOrCountry")} ${a.optString("zipCode")}")
                }
                appendLine("Source: SEC EDGAR https://www.sec.gov/cgi-bin/browse-edgar?action=getcompany&CIK=${s.optString("cik")}")
            } ?: appendLine("(No SEC record: not a US filer, or EDGAR unreachable.)")
            appendLine("Source: Yahoo Finance https://finance.yahoo.com/quote/$sym/profile")
        }
    }
}

/** SEC EDGAR helpers (keyless; SEC asks for a declared User-Agent and ≤10 requests/second). */
internal object Edgar {
    suspend fun cik(http: Http, ticker: String): String {
        val t = ticker.uppercase().substringBefore('.')
        val map = JSONObject(http.get("https://www.sec.gov/files/company_tickers.json", ttlMs = Http.DAY, minIntervalMs = 150, userAgent = Http.SEC_USER_AGENT))
        for (k in map.keys()) {
            val o = map.getJSONObject(k)
            if (o.optString("ticker").equals(t, true)) return "%010d".format(o.getLong("cik_str"))
        }
        throw KnowledgeException("$ticker is not an SEC filer")
    }

    suspend fun submissions(http: Http, ticker: String): JSONObject {
        val cik = cik(http, ticker)
        return JSONObject(http.get("https://data.sec.gov/submissions/CIK$cik.json", ttlMs = 6 * Http.HOUR, minIntervalMs = 150, userAgent = Http.SEC_USER_AGENT))
            .put("cik", cik)
    }

    suspend fun facts(http: Http, cik: String): JSONObject =
        JSONObject(http.get("https://data.sec.gov/api/xbrl/companyfacts/CIK$cik.json", ttlMs = 12 * Http.HOUR, minIntervalMs = 150, userAgent = Http.SEC_USER_AGENT))
}

/** SEC EDGAR: recent filings (10-K, 10-Q, 8-K…) and reported earnings figures from XBRL company facts. */
class SecEdgarSource(private val http: Http) : KnowledgeSource {
    override val id = "sec_edgar"
    override val name = "SEC EDGAR filings + earnings"
    override val description = "US company filings (10-K, 10-Q, 8-K, S-1, 13F…) with links, and reported quarterly revenue, net income and diluted EPS. query = ticker or company, optionally 'earnings' or a form type."
    override val homepage = "https://www.sec.gov/edgar"
    override val terms = "Public domain (US government work)"

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val (sym, _) = resolveSymbol(http, query)
        val s = Edgar.submissions(http, sym)
        val cik = s.getString("cik")
        val recent = s.optJSONObject("filings")?.optJSONObject("recent")
        val wantForm = Regex("(?i)\\b(10-K|10-Q|8-K|S-1|DEF 14A|13F-HR|20-F|6-K|4)\\b").find(query)?.value?.uppercase()
        return buildString {
            appendLine("${s.optString("name")} ($sym, CIK $cik) — SEC EDGAR")
            if (Regex("(?i)earning|revenue|income|eps|profit|results|quarter").containsMatchIn(query)) {
                runCatching { appendEarnings(this, Edgar.facts(http, cik)) }.onFailure { appendLine("(company facts unavailable: ${it.message})") }
            }
            if (recent != null) {
                val forms = recent.getJSONArray("form"); val dates = recent.getJSONArray("filingDate")
                val acc = recent.getJSONArray("accessionNumber"); val docs = recent.getJSONArray("primaryDocument")
                val desc = recent.optJSONArray("primaryDocDescription")
                appendLine("Recent filings:")
                var n = 0
                for (i in 0 until forms.length()) {
                    val f = forms.getString(i)
                    if (wantForm != null && f != wantForm) continue
                    if (wantForm == null && f !in setOf("10-K", "10-Q", "8-K", "20-F", "6-K", "S-1", "DEF 14A", "10-K/A", "10-Q/A")) continue
                    val a = acc.getString(i).replace("-", "")
                    appendLine("- ${dates.getString(i)} $f ${desc?.optString(i).orEmpty().clip(60)} https://www.sec.gov/Archives/edgar/data/${cik.trimStart('0')}/$a/${docs.getString(i)}")
                    if (++n >= limit.coerceIn(3, 8)) break
                }
            }
            appendLine("Source: SEC EDGAR (public domain)")
        }
    }

    private fun appendEarnings(sb: StringBuilder, facts: JSONObject) {
        val gaap = facts.optJSONObject("facts")?.optJSONObject("us-gaap") ?: return
        fun series(vararg names: String): List<Triple<String, String, Double>> {
            for (n in names) {
                val units = gaap.optJSONObject(n)?.optJSONObject("units") ?: continue
                val arr = units.optJSONArray("USD") ?: units.optJSONArray("USD/shares") ?: continue
                val rows = (0 until arr.length()).map { arr.getJSONObject(it) }
                    .filter { it.optString("form") in setOf("10-Q", "10-K") && it.has("frame") }
                    .map { Triple(it.optString("frame"), it.optString("end"), it.optDouble("val")) }
                    .distinctBy { it.first }.sortedBy { it.second }
                if (rows.isNotEmpty()) return rows.takeLast(5)
            }
            return emptyList()
        }
        val rev = series("Revenues", "RevenueFromContractWithCustomerExcludingAssessedTax", "SalesRevenueNet")
        val ni = series("NetIncomeLoss")
        val eps = series("EarningsPerShareDiluted", "EarningsPerShareBasic")
        sb.appendLine("Reported figures (XBRL frames; CYxxxxQn = calendar quarter, CYxxxx = full year):")
        if (rev.isNotEmpty()) sb.appendLine("Revenue: " + rev.joinToString("; ") { "${it.first} ${fmt(it.third)}" })
        if (ni.isNotEmpty()) sb.appendLine("Net income: " + ni.joinToString("; ") { "${it.first} ${fmt(it.third)}" })
        if (eps.isNotEmpty()) sb.appendLine("Diluted EPS: " + eps.joinToString("; ") { "${it.first} ${"%.2f".format(Locale.US, it.third)}" })
    }
}

/** Market headlines for a company or topic (Yahoo Finance public search news). */
class MarketNewsSource(private val http: Http) : KnowledgeSource {
    override val id = "market_news"
    override val name = "Market news"
    override val description = "Latest finance headlines for a company, ticker or market topic, with publisher and time. query = company, ticker or topic."
    override val homepage = "https://finance.yahoo.com/news"
    override val terms = "Headlines link to the publishers; Yahoo Finance public data"
    override val cacheTtlMs = 5 * 60_000L

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val res = yahooSearch(http, query.replace(Regex("(?i)\\bnews\\b"), "").trim().ifBlank { query }, news = limit.coerceIn(3, 8))
        val news = res.optJSONArray("news") ?: JSONArray()
        if (news.length() == 0) throw KnowledgeException("no headlines")
        return buildString {
            for (i in 0 until news.length()) {
                val n = news.getJSONObject(i)
                appendLine("- ${n.optString("title")} — ${n.optString("publisher")}, ${utc(n.optLong("providerPublishTime") * 1000)} ${n.optString("link")}")
            }
            appendLine("Source: Yahoo Finance news search")
        }
    }
}

/** Crypto prices + charts (CoinGecko public API, keyless). No trading, wallets or transactions. */
class CryptoSource(private val http: Http) : KnowledgeSource {
    override val id = "crypto"
    override val name = "Crypto prices + charts"
    override val description = "Live crypto price, market cap, 24 h volume and change, plus a price chart. query = coin name or symbol, optional range (today, week, month, year, max). Information only."
    override val homepage = "https://www.coingecko.com"
    override val terms = "CoinGecko public API (attribution: data by CoinGecko)"
    override val cacheTtlMs = 60_000L

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val term = query.replace(Regex("(?i)\\b(price|prices|chart|crypto|coin|token|of|the|today|now|current|in|usd|market|cap|history|week|month|year|max|how much|is|what)\\b"), " ")
            .trim().replace(Regex("\\s+"), " ").ifBlank { "bitcoin" }
        val search = JSONObject(http.get("https://api.coingecko.com/api/v3/search?query=${enc(term)}", ttlMs = Http.DAY, minIntervalMs = 2_500))
        val coin = search.optJSONArray("coins")?.optJSONObject(0) ?: throw KnowledgeException("no coin matching \"$term\"")
        val id = coin.getString("id")
        val p = JSONObject(http.get("https://api.coingecko.com/api/v3/simple/price?ids=${enc(id)}&vs_currencies=usd&include_market_cap=true" +
            "&include_24hr_vol=true&include_24hr_change=true&include_last_updated_at=true", ttlMs = 60_000L, minIntervalMs = 2_500)).getJSONObject(id)
        val r = rangeOf(query)
        val days = when (r) { "1d" -> "1"; "5d" -> "7"; "3mo" -> "90"; "6mo" -> "180"; "1y", "ytd" -> "365"; "5y", "max" -> "max"; else -> "30" }
        val chart = runCatching {
            val c = JSONObject(http.get("https://api.coingecko.com/api/v3/coins/${enc(id)}/market_chart?vs_currency=usd&days=$days", ttlMs = 5 * 60_000L, minIntervalMs = 2_500))
            val prices = c.getJSONArray("prices")
            val xs = (0 until prices.length()).map { prices.getJSONArray(it).getLong(0) }
            val ys = (0 until prices.length()).map { prices.getJSONArray(it).getDouble(1) }
            xs to ys
        }.getOrNull()
        return buildString {
            chart?.let { (xs, ys) -> ChartLine.build("${coin.optString("symbol")} · ${if (days == "max") "all time" else "$days d"} (USD)", "USD", xs, ys)?.let { appendLine(it) } }
            appendLine("${coin.optString("name")} (${coin.optString("symbol")}): ${fmt(p.optDouble("usd"))} USD as of ${utc(p.optLong("last_updated_at") * 1000)}")
            appendLine("24 h change ${"%+.2f".format(Locale.US, p.optDouble("usd_24h_change"))}%, market cap ${fmt(p.optDouble("usd_market_cap"))} USD, 24 h volume ${fmt(p.optDouble("usd_24h_vol"))} USD, rank #${coin.optInt("market_cap_rank")}")
            chart?.let { (_, ys) -> if (ys.size > 1) appendLine("Over ${if (days == "max") "all time" else "$days days"}: ${fmt(ys.first())} → ${fmt(ys.last())} (${"%+.2f".format(Locale.US, (ys.last() - ys.first()) / ys.first() * 100)}%), high ${fmt(ys.max())}, low ${fmt(ys.min())}") }
            appendLine("Source: data by CoinGecko https://www.coingecko.com/en/coins/$id")
        }
    }
}

/** Crypto news headlines from public RSS feeds (CoinDesk, Cointelegraph), filtered by the query. */
class CryptoNewsSource(private val http: Http) : KnowledgeSource {
    override val id = "crypto_news"
    override val name = "Crypto news"
    override val description = "Latest crypto headlines (CoinDesk, Cointelegraph RSS), filtered to the query words. query = coin or topic."
    override val homepage = "https://www.coindesk.com"
    override val terms = "Headlines and links from the publishers' public RSS feeds"
    override val cacheTtlMs = 5 * 60_000L

    private val feeds = listOf("CoinDesk" to "https://www.coindesk.com/arc/outboundfeeds/rss/", "Cointelegraph" to "https://cointelegraph.com/rss")

    override suspend fun query(query: String, lang: String, limit: Int): String {
        val words = Regex("[\\p{L}\\p{N}]{3,}").findAll(query.lowercase()).map { it.value }
            .filterNot { it in setOf("news", "crypto", "latest", "today", "the", "and", "about", "what", "headlines") }.toList()
        val items = feeds.flatMap { (pub, url) ->
            runCatching {
                val xml = http.get(url, accept = "application/rss+xml, application/xml, text/xml", ttlMs = 5 * 60_000L)
                Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { m ->
                    val it = m.groupValues[1]
                    fun tag(t: String) = Regex("<$t[^>]*>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</$t>", RegexOption.DOT_MATCHES_ALL).find(it)?.groupValues?.get(1)?.stripHtml()?.trim().orEmpty()
                    listOf(tag("title"), tag("link"), tag("pubDate"), pub, tag("description").clip(160))
                }.toList()
            }.getOrDefault(emptyList())
        }
        if (items.isEmpty()) throw KnowledgeException("crypto news feeds unreachable")
        val hits = if (words.isEmpty()) items else items.filter { i -> words.any { w -> (i[0] + " " + i[4]).lowercase().contains(w) } }
        val shown = hits.ifEmpty { items }.take(limit.coerceIn(3, 8))
        return buildString {
            if (hits.isEmpty()) appendLine("(no headline mentions ${words.joinToString(" ")}; latest headlines instead)")
            shown.forEach { appendLine("- ${it[0]} — ${it[3]}, ${it[2]} ${it[1]}") }
        }
    }
}
