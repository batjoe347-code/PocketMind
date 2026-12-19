package app.pocketmind.knowledge

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Offline knowledge packs (Kiwix ZIM files from https://library.kiwix.org: Wikipedia, Stack
 * Exchange, Project Gutenberg…). v0.3.0 can import and list ZIM files.
 *
 * TODO(v0.4): search inside ZIM files. Needs a ZIM reader: libzim/libkiwix are GPL, so the plan
 * is a small Kotlin reader for the ZIM title/full-text index plus a permissively licensed zstd/xz
 * decoder, then route offline_search to it. Until then offline_search says plainly that pack
 * search is not available, so the model falls back to online sources or says it cannot check
 * (CORE §13 offline rules).
 */
class OfflinePacks(private val context: Context) {
    val dir: File get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "packs").apply { mkdirs() }

    fun installed(): List<File> = dir.listFiles { f -> f.name.endsWith(".zim", true) }?.sortedBy { it.name } ?: emptyList()

    suspend fun import(uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: "pack-${System.currentTimeMillis()}.zim"
            require(name.endsWith(".zim", true)) { "Not a .zim file" }
            val out = File(dir, name.replace('/', '_'))
            context.contentResolver.openInputStream(uri)!!.use { i -> out.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
            out
        }
    }

    fun remove(f: File) { f.delete() }

    @Suppress("UNUSED_PARAMETER")
    suspend fun search(query: String, pack: String?): String {
        val packs = installed()
        return if (packs.isEmpty()) "no offline packs installed; use a live knowledge source if online, otherwise say it cannot be checked"
        else "offline pack search is not available in this version (installed: ${packs.joinToString { it.nameWithoutExtension }}); use a live knowledge source if online"
    }
}
