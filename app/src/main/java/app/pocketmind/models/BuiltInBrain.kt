package app.pocketmind.models

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File

/** State of the one-time setup that unpacks PocketMind's built-in brain. */
sealed interface BrainSetup {
    data object Checking : BrainSetup
    data class Copying(val bytes: Long, val total: Long) : BrainSetup {
        val fraction: Float get() = if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else 0f
    }
    data class Ready(val file: File) : BrainSetup
    data class Failed(val message: String, val lowStorage: Boolean = false) : BrainSetup
}

class LowStorageException(val neededBytes: Long, val freeBytes: Long) :
    IllegalStateException("Not enough free storage")

/** The unpacked brain: text weights, vision projector and the RAG embedder. */
data class BrainFiles(val model: File, val mmproj: File?, val embedder: File?)

/**
 * PocketMind ships its brain inside the APK (assets/model/ (*.gguf files), stored uncompressed):
 * the Qwen3.5-2B text weights, its vision projector (mmproj) and the bge-small embedder.
 * llama.cpp needs real file paths, so on first launch each asset is copied once to private
 * internal storage (filesDir/brain) and verified by size. Later launches skip the copy.
 * Nothing is ever downloaded.
 */
class BuiltInBrain(private val context: Context) {
    val dir: File = File(context.filesDir, "brain")
    val file: File = File(dir, FILE_NAME)
    val mmprojFile: File = File(dir, MMPROJ_NAME)
    val embedderFile: File = File(dir, EMBED_NAME)

    private val assets = listOf(ASSET to file, MMPROJ_ASSET to mmprojFile, EMBED_ASSET to embedderFile)

    private val _state = MutableStateFlow<BrainSetup>(BrainSetup.Checking)
    val state: StateFlow<BrainSetup> = _state

    private fun sizeOf(asset: String): Long? = runCatching { context.assets.openFd(asset).use { it.length } }.getOrNull()

    /** Size of the bundled model. The asset is stored uncompressed, so openFd works. */
    fun assetSize(): Long = context.assets.openFd(ASSET).use { it.length }

    private val stampFile = File(dir, ".installed-stamp")

    /** Identifies this APK install: changes on every update, so the unpacked files are re-checked once after an update. */
    private fun apkStamp(): String = runCatching {
        @Suppress("DEPRECATION")
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        "${pi.versionCode}|${pi.lastUpdateTime}"
    }.getOrDefault("unknown")

    /**
     * Files that still need copying. A file with the right size is kept (never recopied on launch).
     * Right after an app update the stamp differs, so the first and last MiB are also compared with
     * the asset (a cheap check that catches a new brain of the same size) before the copy is skipped.
     */
    private fun pending(): List<Triple<String, File, Long>> {
        val stampOk = runCatching { stampFile.readText() == apkStamp() }.getOrDefault(false)
        return assets.mapNotNull { (a, f) ->
            val size = sizeOf(a) ?: return@mapNotNull null
            val same = f.exists() && f.length() == size && (stampOk || sameEnds(a, f, size))
            if (same) null else Triple(a, f, size)
        }
    }

    private fun writeStamp() { runCatching { dir.mkdirs(); stampFile.writeText(apkStamp()) } }

    private fun sameEnds(asset: String, f: File, size: Long): Boolean = runCatching {
        val n = minOf(size, 1L shl 20).toInt()
        fun assetBytes(offset: Long): ByteArray = context.assets.openFd(asset).use { afd ->
            afd.createInputStream().use { inp ->
                var toSkip = offset
                while (toSkip > 0) { val k = inp.skip(toSkip); if (k <= 0) break; toSkip -= k }
                val b = ByteArray(n); var off = 0
                while (off < n) { val r = inp.read(b, off, n - off); if (r < 0) break; off += r }
                b
            }
        }
        fun fileBytes(offset: Long): ByteArray = java.io.RandomAccessFile(f, "r").use { raf ->
            raf.seek(offset); val b = ByteArray(n); raf.readFully(b); b
        }
        assetBytes(0).contentEquals(fileBytes(0)) && assetBytes(size - n).contentEquals(fileBytes(size - n))
    }.getOrDefault(false)

    fun isInstalled(): Boolean = runCatching { file.exists() && pending().isEmpty() }.getOrDefault(false)

    /** Bytes still needed in internal storage for the first-launch copy (0 when already set up). */
    fun bytesNeeded(): Long = runCatching { pending().sumOf { it.third }.let { if (it == 0L) 0L else it + SAFETY_MARGIN } }.getOrDefault(0L)

    fun files(): BrainFiles = BrainFiles(file, mmprojFile.takeIf { it.exists() }, embedderFile.takeIf { it.exists() })

    suspend fun ensureInstalled(): Result<BrainFiles> = withContext(Dispatchers.IO) {
        runCatching {
            runCatching { assetSize() }.getOrElse {
                error("This copy of PocketMind is missing its built-in brain. Please reinstall the APK from the PocketMind releases page.")
            }
            val todo = pending()
            if (todo.isEmpty()) {
                writeStamp()
                _state.value = BrainSetup.Ready(file)
                return@runCatching files()
            }
            dir.mkdirs()
            cleanupLegacyDownloads()
            todo.forEach { (_, f, _) -> f.delete() }
            val total = todo.sumOf { it.third }
            val free = StatFs(dir.absolutePath).availableBytes
            if (free < total + SAFETY_MARGIN) throw LowStorageException(total + SAFETY_MARGIN, free)

            var done = 0L
            _state.value = BrainSetup.Copying(0, total)
            for ((asset, target, size) in todo) {
                val tmp = File(dir, "${target.name}.part")
                tmp.delete()
                context.assets.open(asset).use { input ->
                    tmp.outputStream().use { output ->
                        val buf = ByteArray(1 shl 20)
                        var lastEmit = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            done += n
                            if (done - lastEmit >= 8L * 1024 * 1024) {
                                lastEmit = done
                                _state.value = BrainSetup.Copying(done, total)
                            }
                        }
                        output.fd.sync()
                    }
                }
                if (tmp.length() != size) {
                    val got = tmp.length()
                    tmp.delete()
                    error("Setup was interrupted (copied $got of $size bytes of ${target.name}). Tap Try again.")
                }
                if (!isGguf(tmp)) {
                    tmp.delete()
                    error("The built-in brain looks damaged. Please reinstall PocketMind.")
                }
                check(tmp.renameTo(target)) { "Could not finish setting up ${target.name}" }
            }
            writeStamp()
            _state.value = BrainSetup.Ready(file)
            files()
        }.onFailure { e ->
            _state.value = when (e) {
                is LowStorageException -> BrainSetup.Failed(
                    "PocketMind needs %.1f GB of free space to set up its brain, but only %.1f GB is free. Free up some space, then tap Try again."
                        .format(e.neededBytes / 1e9, e.freeBytes / 1e9),
                    lowStorage = true
                )
                else -> BrainSetup.Failed(e.message ?: "Setup failed")
            }
        }
    }

    /** v0.1.0 downloaded models to external app storage. They are no longer used, so free that space. */
    private fun cleanupLegacyDownloads() {
        runCatching { context.getExternalFilesDir(null)?.let { File(it, "models").deleteRecursively() } }
    }

    // ------------------------------------------------------------ advanced: custom model (off by default)

    val customDir: File get() = File(context.filesDir, "custom").apply { mkdirs() }

    fun customModels(): List<File> =
        customDir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", true) }?.sortedBy { it.name } ?: emptyList()

    /** Copies a user-picked .gguf (Storage Access Framework) into private storage. */
    suspend fun importCustom(uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val name = queryName(uri)?.takeIf { it.endsWith(".gguf", true) } ?: "custom-${System.currentTimeMillis()}.gguf"
            val out = File(customDir, name.replace('/', '_'))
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

    fun deleteCustom(f: File) { f.delete() }

    private fun queryName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun isGguf(f: File): Boolean = runCatching {
        f.inputStream().use { val h = ByteArray(4); it.read(h) == 4 && String(h) == "GGUF" }
    }.getOrDefault(false)

    companion object {
        const val ASSET = "model/pocketmind.gguf"
        const val FILE_NAME = "pocketmind.gguf"
        const val MMPROJ_ASSET = "model/pocketmind-vision.gguf"
        const val MMPROJ_NAME = "pocketmind-vision.gguf"
        const val EMBED_ASSET = "model/embedder.gguf"
        const val EMBED_NAME = "embedder.gguf"
        /** Headroom kept free after the copy (KV cache file, chats, memory). */
        const val SAFETY_MARGIN = 300L * 1024 * 1024
    }
}
