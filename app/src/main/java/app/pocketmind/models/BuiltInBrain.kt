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

/**
 * PocketMind ships its model inside the APK (assets/model/pocketmind.gguf, stored uncompressed).
 * llama.cpp needs a real file path, so on first launch the asset is copied once to private
 * internal storage (filesDir/brain) and verified by size. Later launches skip the copy.
 * Nothing is ever downloaded.
 */
class BuiltInBrain(private val context: Context) {
    val dir: File = File(context.filesDir, "brain")
    val file: File = File(dir, FILE_NAME)

    private val _state = MutableStateFlow<BrainSetup>(BrainSetup.Checking)
    val state: StateFlow<BrainSetup> = _state

    /** Size of the bundled model. The asset is stored uncompressed, so openFd works. */
    fun assetSize(): Long = context.assets.openFd(ASSET).use { it.length }

    fun isInstalled(): Boolean = runCatching { file.exists() && file.length() == assetSize() }.getOrDefault(false)

    /** Bytes still needed in internal storage for the first-launch copy (0 when already set up). */
    fun bytesNeeded(): Long = if (isInstalled()) 0L else runCatching { assetSize() + SAFETY_MARGIN }.getOrDefault(0L)

    suspend fun ensureInstalled(): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val total = runCatching { assetSize() }.getOrElse {
                error("This copy of PocketMind is missing its built-in brain. Please reinstall the APK from the PocketMind releases page.")
            }
            if (file.exists() && file.length() == total) {
                _state.value = BrainSetup.Ready(file)
                return@runCatching file
            }
            dir.mkdirs()
            val tmp = File(dir, "$FILE_NAME.part")
            tmp.delete()
            file.delete()
            cleanupLegacyDownloads()
            val free = StatFs(dir.absolutePath).availableBytes
            if (free < total + SAFETY_MARGIN) throw LowStorageException(total + SAFETY_MARGIN, free)

            _state.value = BrainSetup.Copying(0, total)
            context.assets.open(ASSET).use { input ->
                tmp.outputStream().use { output ->
                    val buf = ByteArray(1 shl 20)
                    var written = 0L
                    var lastEmit = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        written += n
                        if (written - lastEmit >= 8L * 1024 * 1024) {
                            lastEmit = written
                            _state.value = BrainSetup.Copying(written, total)
                        }
                    }
                    output.fd.sync()
                }
            }
            if (tmp.length() != total) {
                val got = tmp.length()
                tmp.delete()
                error("Setup was interrupted (copied $got of $total bytes). Tap Try again.")
            }
            if (!isGguf(tmp)) {
                tmp.delete()
                error("The built-in brain looks damaged. Please reinstall PocketMind.")
            }
            check(tmp.renameTo(file)) { "Could not finish setting up the brain file" }
            _state.value = BrainSetup.Ready(file)
            file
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
        /** Headroom kept free after the copy (KV cache file, chats, memory). */
        const val SAFETY_MARGIN = 300L * 1024 * 1024
    }
}
