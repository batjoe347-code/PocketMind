package app.pocketmind.rag

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.exp
import kotlin.math.ln

/** One retrieved passage with its combined score. */
data class Passage(
    val id: Long, val source: String, val ref: String, val title: String, val text: String,
    val importance: Double, val createdAt: Long, val score: Double,
)

/**
 * Local hybrid retrieval (CORE §16): SQLite FTS5 (BM25) + sqlite-vec (bge-small-en-v1.5
 * embeddings, 384-d, cosine on L2-normalised vectors), fused with reciprocal-rank fusion and
 * re-scored MemGPT / Generative-Agents style: relevance first, then importance, then recency.
 *
 * Sources ("tiers"): memory (saved facts, archival), persona (MEMORY.md record + Part B of the
 * persona files), chat (recall: past conversations), doc (imported documents), file (indexed folders).
 */
class RagStore(context: Context, private val embed: suspend (String) -> FloatArray?) {
    private val dbFile = File(context.filesDir, "rag.db")
    private val mutex = Mutex()
    private var h: Long = 0L
    var lastError: String? = null
        private set

    val available: Boolean get() = h != 0L

    suspend fun open(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (h != 0L) return@withLock true
            h = runCatching { PmDb.open(dbFile.absolutePath) }.getOrElse { lastError = it.message; 0L }
            if (h == 0L) { lastError = lastError ?: PmDb.lastError(); return@withLock false }
            val ok = listOf(
                "CREATE TABLE IF NOT EXISTS chunks(id INTEGER PRIMARY KEY, source TEXT NOT NULL, ref TEXT NOT NULL, title TEXT, text TEXT NOT NULL, importance REAL DEFAULT 0.3, created INTEGER, accessed INTEGER)",
                "CREATE INDEX IF NOT EXISTS chunks_src ON chunks(source, ref)",
                "CREATE VIRTUAL TABLE IF NOT EXISTS chunks_fts USING fts5(title, text, tokenize='unicode61 remove_diacritics 2')",
                "CREATE VIRTUAL TABLE IF NOT EXISTS chunks_vec USING vec0(embedding float[$DIM])",
            ).all { q(it) != null }
            ok
        }
    }

    fun version(): String = runCatching { PmDb.version() }.getOrDefault("unavailable")

    private fun q(sql: String, vararg args: String, vec: FloatArray? = null): List<List<String>>? {
        if (h == 0L) return null
        val rows = PmDb.query(h, sql, if (args.isEmpty()) null else arrayOf(*args), vec)
        if (rows == null) { lastError = PmDb.lastError(); return null }
        return rows.map { it.split('\u001f') }
    }

    /** Replaces everything indexed under (source, ref) with [chunks]. */
    suspend fun replace(source: String, ref: String, title: String, chunks: List<String>, importance: Double = 0.3, created: Long = System.currentTimeMillis()) {
        if (!open()) return
        val vectors = chunks.map { embed("$title\n$it") }   // embed outside the DB lock
        withContext(Dispatchers.IO) {
            mutex.withLock {
                deleteLocked(source, ref)
                chunks.forEachIndexed { i, c ->
                    val id = q("INSERT INTO chunks(source, ref, title, text, importance, created, accessed) VALUES(?1, ?2, ?3, ?4, CAST(?5 AS REAL), CAST(?6 AS INTEGER), CAST(?6 AS INTEGER)) RETURNING id",
                        source, ref, title, c, importance.toString(), created.toString())?.firstOrNull()?.firstOrNull() ?: return@forEachIndexed
                    q("INSERT INTO chunks_fts(rowid, title, text) VALUES(CAST(?1 AS INTEGER), ?2, ?3)", id, title, c)
                    vectors[i]?.let { v -> q("INSERT INTO chunks_vec(rowid, embedding) VALUES(CAST(?1 AS INTEGER), ?2)", id, vec = v) }
                }
            }
        }
    }

    suspend fun delete(source: String, ref: String) {
        if (!open()) return
        withContext(Dispatchers.IO) { mutex.withLock { deleteLocked(source, ref) } }
    }

    suspend fun deleteSource(source: String) {
        if (!open()) return
        withContext(Dispatchers.IO) {
            mutex.withLock {
                q("SELECT DISTINCT ref FROM chunks WHERE source = ?1", source)?.forEach { deleteLocked(source, it[0]) }
            }
        }
    }

    private fun deleteLocked(source: String, ref: String) {
        val ids = q("SELECT id FROM chunks WHERE source = ?1 AND ref = ?2", source, ref)?.map { it[0] } ?: return
        ids.forEach { id ->
            q("DELETE FROM chunks_fts WHERE rowid = CAST(?1 AS INTEGER)", id)
            q("DELETE FROM chunks_vec WHERE rowid = CAST(?1 AS INTEGER)", id)
        }
        q("DELETE FROM chunks WHERE source = ?1 AND ref = ?2", source, ref)
    }

    suspend fun count(source: String? = null): Int {
        if (!open()) return 0
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                (if (source == null) q("SELECT count(*) FROM chunks") else q("SELECT count(*) FROM chunks WHERE source = ?1", source))
                    ?.firstOrNull()?.firstOrNull()?.toIntOrNull() ?: 0
            }
        }
    }

    /** Adds vectors for chunks indexed before the embedder was available. */
    suspend fun backfillVectors(max: Int = 300): Int {
        if (!open()) return 0
        val todo = withContext(Dispatchers.IO) {
            mutex.withLock { q("SELECT id, title, text FROM chunks WHERE id NOT IN (SELECT rowid FROM chunks_vec) LIMIT $max") } ?: emptyList()
        }
        var n = 0
        for (row in todo) {
            val v = embed("${row[1]}\n${row[2]}") ?: break
            withContext(Dispatchers.IO) { mutex.withLock { q("INSERT INTO chunks_vec(rowid, embedding) VALUES(CAST(?1 AS INTEGER), ?2)", row[0], vec = v) } }
            n++
        }
        return n
    }

    /**
     * Hybrid search. score = relevance (RRF of BM25 + vector ranks, scaled to 0..1)
     * + 0.25 × importance + 0.15 × recency (half-life 30 days since last use).
     */
    suspend fun search(query: String, limit: Int = 5, sources: Set<String>? = null): List<Passage> {
        if (!open() || query.isBlank()) return emptyList()
        val qv = embed(query)
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                val ranks = HashMap<String, Double>()
                val terms = Regex("[\\p{L}\\p{N}]{2,}").findAll(query.lowercase()).map { it.value }.distinct().take(12).toList()
                if (terms.isNotEmpty()) {
                    val match = terms.joinToString(" OR ") { "\"$it\"" }
                    q("SELECT rowid FROM chunks_fts WHERE chunks_fts MATCH ?1 ORDER BY bm25(chunks_fts) LIMIT 30", match)
                        ?.forEachIndexed { i, r -> ranks[r[0]] = (ranks[r[0]] ?: 0.0) + 1.0 / (60 + i) }
                }
                if (qv != null) {
                    q("SELECT rowid, distance FROM chunks_vec WHERE embedding MATCH ?1 AND k = 30 ORDER BY distance", vec = qv)
                        ?.forEachIndexed { i, r ->
                            val dist = r.getOrNull(1)?.toDoubleOrNull() ?: 2.0
                            if (dist < 1.25) ranks[r[0]] = (ranks[r[0]] ?: 0.0) + 1.0 / (60 + i)   // L2 on unit vectors: ignore far matches
                        }
                }
                if (ranks.isEmpty()) return@withLock emptyList()
                val best = 2.0 / 60
                val now = System.currentTimeMillis()
                val out = ranks.keys.mapNotNull { id ->
                    val r = q("SELECT id, source, ref, title, text, importance, created, accessed FROM chunks WHERE id = CAST(?1 AS INTEGER)", id)?.firstOrNull()
                        ?: return@mapNotNull null
                    if (sources != null && r[1] !in sources) return@mapNotNull null
                    val rel = (ranks[id] ?: 0.0) / best
                    val imp = r[5].toDoubleOrNull() ?: 0.3
                    val accessed = r[7].toLongOrNull() ?: now
                    val days = (now - accessed).coerceAtLeast(0) / 86_400_000.0
                    val recency = exp(-ln(2.0) * days / 30.0)
                    Passage(r[0].toLong(), r[1], r[2], r[3], r[4], imp, r[6].toLongOrNull() ?: 0L, rel + 0.25 * imp + 0.15 * recency)
                }.sortedByDescending { it.score }.take(limit)
                out.forEach { q("UPDATE chunks SET accessed = CAST(?2 AS INTEGER) WHERE id = CAST(?1 AS INTEGER)", it.id.toString(), now.toString()) }
                out
            }
        }
    }

    companion object {
        const val DIM = 384

        /** ~800-character chunks with 100 characters of overlap, cut at paragraph or sentence ends. */
        fun chunk(text: String, size: Int = 800, overlap: Int = 100): List<String> {
            val t = text.replace("\r", "").trim()
            if (t.length <= size) return if (t.isEmpty()) emptyList() else listOf(t)
            val out = mutableListOf<String>()
            var start = 0
            while (start < t.length) {
                var end = (start + size).coerceAtMost(t.length)
                if (end < t.length) {
                    val cut = maxOf(t.lastIndexOf("\n\n", end), t.lastIndexOf(". ", end))
                    if (cut > start + size / 2) end = cut + 1
                }
                out += t.substring(start, end).trim()
                if (end >= t.length) break
                start = (end - overlap).coerceAtLeast(start + 1)
            }
            return out.filter { it.isNotBlank() }
        }
    }
}
