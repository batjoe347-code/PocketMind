package app.pocketmind.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import app.pocketmind.rag.RagStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Personal folder index (v0.4): the user picks a folder with Android's folder picker (Storage Access
 * Framework); PocketMind reads the text files in it (and its subfolders) and adds them to the local
 * search index used by docs_search. Everything stays on the phone. Re-run to refresh.
 */
class FolderIndexer(private val context: Context, private val rag: RagStore) {
    private val prefs = context.getSharedPreferences("folders", Context.MODE_PRIVATE)

    fun folders(): List<String> = prefs.getStringSet("uris", emptySet())!!.sorted()

    fun forget(uri: String) {
        prefs.edit().putStringSet("uris", folders().toSet() - uri).apply()
        runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    /** Indexes a folder tree; returns (files indexed, files skipped). */
    suspend fun index(tree: Uri, onProgress: (Int) -> Unit = {}): Pair<Int, Int> = withContext(Dispatchers.IO) {
        runCatching { context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        prefs.edit().putStringSet("uris", folders().toSet() + tree.toString()).apply()
        var done = 0; var skipped = 0
        val stack = ArrayDeque<String>().apply { add(DocumentsContract.getTreeDocumentId(tree)) }
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_FILES) {
            val parent = stack.removeLast()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            val c = context.contentResolver.query(children, arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE), null, null, null) ?: continue
            try {
                while (c.moveToNext() && visited < MAX_FILES) {
                    val id = c.getString(0); val name = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""; val size = c.getLong(3)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) { if (!name.startsWith(".")) stack.add(id); continue }
                    visited++
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if ((ext !in TEXT_EXT && !mime.startsWith("text/")) || size > MAX_BYTES) { skipped++; continue }
                    val doc = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    val text = runCatching { context.contentResolver.openInputStream(doc)!!.bufferedReader().use { it.readText() } }.getOrNull()
                    if (text.isNullOrBlank()) { skipped++; continue }
                    rag.replace("doc", doc.toString(), name, RagStore.chunk(text), importance = 0.3)
                    done++
                    onProgress(done)
                }
            } finally { c.close() }
        }
        done to skipped
    }

    companion object {
        const val MAX_FILES = 2000
        const val MAX_BYTES = 2L * 1024 * 1024
        val TEXT_EXT = setOf("txt", "md", "markdown", "csv", "tsv", "json", "xml", "html", "htm", "log", "ini", "yaml", "yml", "toml",
            "kt", "kts", "java", "py", "js", "ts", "c", "h", "cpp", "hpp", "rs", "go", "rb", "php", "swift", "sh", "sql", "gradle", "tex", "srt", "org", "rst")
    }
}
