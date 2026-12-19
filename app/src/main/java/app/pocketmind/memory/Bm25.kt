package app.pocketmind.memory

import kotlin.math.ln

/** Small Okapi BM25 ranker with a keyword-match boost. Good enough for a few thousand memories. */
object Bm25 {
    private val splitter = Regex("[^\\p{L}\\p{N}]+")
    private val stop = setOf("the", "a", "an", "and", "or", "of", "to", "in", "on", "for", "is", "are", "was", "be", "it", "i", "my", "me", "with", "at", "by", "that", "this")

    fun tokenize(s: String): List<String> =
        s.lowercase().split(splitter).filter { it.length > 1 && it !in stop }

    fun <T> rank(docs: List<T>, text: (T) -> String, query: String, limit: Int = 5, k1: Double = 1.2, b: Double = 0.75): List<Pair<T, Double>> {
        val q = tokenize(query).distinct()
        if (q.isEmpty() || docs.isEmpty()) return emptyList()
        val toks = docs.map { tokenize(text(it)) }
        val avg = toks.map { it.size }.average().coerceAtLeast(1.0)
        val df = q.associateWith { term -> toks.count { term in it } }
        val n = docs.size.toDouble()
        return docs.indices.map { i ->
            val tf = toks[i].groupingBy { it }.eachCount()
            val len = toks[i].size
            var score = 0.0
            for (term in q) {
                val f = tf[term] ?: continue
                val idf = ln(1 + (n - df[term]!! + 0.5) / (df[term]!! + 0.5))
                score += idf * (f * (k1 + 1)) / (f + k1 * (1 - b + b * len / avg))
            }
            // keyword boost: exact phrase present
            if (text(docs[i]).contains(query, ignoreCase = true)) score += 2.0
            docs[i] to score
        }.filter { it.second > 0 }.sortedByDescending { it.second }.take(limit)
    }
}
