package app.pocketmind.packs

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Split "packs" for files larger than GitHub's 2 GB release-asset limit (future: the 0.8B second
 * brain, offline knowledge packs, an image-generation pack). A pack is published as
 *   <name>.manifest.json  {"name","file","size","sha256","parts":[{"file","size","sha256"}…]}
 *   <name>.part1, <name>.part2, …   (each < 2 GB; made by scripts/packs/split_pack.py)
 * The user downloads them (e.g. to Downloads) and picks them with the system file picker (SAF);
 * PocketMind verifies every part's SHA-256, joins them into filesDir/packs/<file>, verifies the
 * whole file, and runs offline from then on. v0.3.0's brain still fits in the APK, so no pack is
 * needed yet; this is the mechanism the next packs use.
 */
class PackInstaller(private val context: Context) {
    val dir: File get() = File(context.filesDir, "packs").apply { mkdirs() }

    fun installed(): List<File> = dir.listFiles { f -> f.isFile && !f.name.endsWith(".part") }?.toList() ?: emptyList()

    private fun name(uri: Uri): String = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: uri.lastPathSegment ?: "file"

    /** [uris] = the manifest plus all part files, in any order. */
    suspend fun install(uris: List<Uri>, onProgress: (Long, Long) -> Unit = { _, _ -> }): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val named = uris.associateBy { name(it) }
            val manifestUri = named.entries.firstOrNull { it.key.endsWith(".manifest.json") }?.value
                ?: error("Pick the pack's .manifest.json together with its part files")
            val m = JSONObject(context.contentResolver.openInputStream(manifestUri)!!.bufferedReader().use { it.readText() })
            val parts = m.getJSONArray("parts")
            val total = m.getLong("size")
            val out = File(dir, m.getString("file").replace('/', '_'))
            val tmp = File(dir, out.name + ".part")
            tmp.delete()
            val whole = MessageDigest.getInstance("SHA-256")
            var done = 0L
            tmp.outputStream().use { o ->
                for (i in 0 until parts.length()) {
                    val p = parts.getJSONObject(i)
                    val uri = named[p.getString("file")] ?: error("Missing part ${p.getString("file")}")
                    val md = MessageDigest.getInstance("SHA-256")
                    var n = 0L
                    context.contentResolver.openInputStream(uri)!!.use { input ->
                        val buf = ByteArray(1 shl 20)
                        while (true) {
                            val r = input.read(buf); if (r < 0) break
                            md.update(buf, 0, r); whole.update(buf, 0, r); o.write(buf, 0, r)
                            n += r; done += r
                            if (done % (64L shl 20) < r) onProgress(done, total)
                        }
                    }
                    check(n == p.getLong("size")) { "${p.getString("file")}: wrong size" }
                    check(hex(md.digest()) == p.getString("sha256").lowercase()) { "${p.getString("file")}: checksum mismatch (re-download it)" }
                }
            }
            check(tmp.length() == total && hex(whole.digest()) == m.getString("sha256").lowercase()) { tmp.delete(); "Joined file failed verification" }
            check(tmp.renameTo(out)) { "Could not finish installing ${out.name}" }
            out
        }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}
