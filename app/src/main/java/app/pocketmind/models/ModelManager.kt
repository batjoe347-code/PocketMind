package app.pocketmind.models

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

data class DownloadProgress(
    val modelId: String,
    val bytes: Long,
    val total: Long,
    val done: Boolean = false,
    val error: String? = null,
) {
    val fraction: Float get() = if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * Downloads GGUF models with HTTP Range resume (partial data is kept in <name>.part),
 * imports local .gguf files picked through the system file picker, and lists installed models.
 */
class ModelManager(private val context: Context) {
    val dir: File = File(context.getExternalFilesDir(null) ?: context.filesDir, "models").apply { mkdirs() }

    private val _progress = MutableStateFlow<DownloadProgress?>(null)
    val progress: StateFlow<DownloadProgress?> = _progress

    fun installed(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", ignoreCase = true) }?.sortedBy { it.name } ?: emptyList()

    fun fileFor(spec: ModelSpec) = File(dir, spec.fileName)
    fun isInstalled(spec: ModelSpec) = fileFor(spec).let { it.exists() && it.length() > 0 }
    fun partialBytes(spec: ModelSpec) = File(dir, spec.fileName + ".part").length()

    suspend fun download(spec: ModelSpec): Result<File> = withContext(Dispatchers.IO) {
        val target = fileFor(spec)
        val part = File(dir, spec.fileName + ".part")
        runCatching {
            val conn = openFollowingRedirects(URL(spec.url), part.length())
            val code = conn.responseCode
            val resumed = code == HttpURLConnection.HTTP_PARTIAL
            if (code == 416) { // already complete
                part.renameTo(target); return@runCatching target
            }
            check(code == 200 || resumed) { "HTTP $code" }
            if (!resumed) part.delete()
            val offset = if (resumed) part.length() else 0L
            val total = offset + conn.contentLengthLong.coerceAtLeast(0)
            RandomAccessFile(part, "rw").use { raf ->
                raf.seek(offset)
                conn.inputStream.use { input ->
                    val buf = ByteArray(256 * 1024)
                    var written = offset
                    var lastEmit = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        written += n
                        if (written - lastEmit > 2_000_000) {
                            lastEmit = written
                            _progress.value = DownloadProgress(spec.id, written, total)
                        }
                    }
                }
            }
            conn.disconnect()
            check(part.renameTo(target)) { "Could not finalize file" }
            _progress.value = DownloadProgress(spec.id, target.length(), target.length(), done = true)
            target
        }.onFailure {
            _progress.value = DownloadProgress(spec.id, part.length(), spec.approxBytes, error = it.message ?: "download failed")
        }
    }

    /** Copies a user-picked .gguf (Storage Access Framework URI) into the models folder. */
    suspend fun import(uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val name = queryName(uri)?.takeIf { it.endsWith(".gguf", true) } ?: "imported-${System.currentTimeMillis()}.gguf"
            val out = File(dir, name)
            context.contentResolver.openInputStream(uri)!!.use { input ->
                out.outputStream().use { output ->
                    val header = ByteArray(4)
                    val n = input.read(header)
                    check(n == 4 && String(header) == "GGUF") { "Not a GGUF file" }
                    output.write(header)
                    input.copyTo(output, 1 shl 20)
                }
            }
            out
        }
    }

    /** Follows redirects manually so the Range header survives cross-host hops (HF -> CDN). */
    private fun openFollowingRedirects(start: URL, resumeFrom: Long): HttpURLConnection {
        var url = start
        repeat(8) {
            val c = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", USER_AGENT)
                if (resumeFrom > 0) setRequestProperty("Range", "bytes=$resumeFrom-")
            }
            val code = c.responseCode
            if (code !in 300..399) return c
            url = URL(url, c.getHeaderField("Location"))
            c.disconnect()
        }
        error("Too many redirects")
    }

    fun delete(file: File) { file.delete(); File(file.path + ".part").delete() }

    private fun queryName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    companion object {
        const val USER_AGENT = "PocketMind/0.1 (+https://github.com/batjoe347-code/PocketMind)"
    }
}
