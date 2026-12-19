package app.pocketmind.files

import android.content.Context
import android.net.Uri
import app.pocketmind.knowledge.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.zip.ZipInputStream

enum class Verdict { Clean, Caution, Blocked }

/** What the safety scan found for one downloaded file. Nothing is saved until the user confirms. */
data class ScanReport(
    val url: String,
    val fileName: String,
    val mime: String,
    val bytes: Long,
    val sha256: String,
    val md5: String,
    val detectedType: String,
    val verdict: Verdict,
    val findings: List<String>,
    val temp: File,
) {
    fun summary(): String = buildString {
        appendLine("$fileName — ${"%.1f".format(bytes / 1_048_576.0)} MB, $detectedType")
        appendLine("Verdict: ${verdict.name}")
        findings.forEach { appendLine("- $it") }
        appendLine("SHA-256 $sha256")
    }
}

/**
 * Web file retrieval with a safety scan before anything is saved (v0.4):
 *  1. downloads to the app's private cache only (size cap, HTTPS preferred);
 *  2. hashes it (SHA-256, MD5) and looks the hash up in two keyless malware hash lists:
 *     CIRCL hashlookup (its KnownMalicious field) and Team Cymru's Malware Hash Registry (DNS TXT via DoH);
 *  3. checks the real file type from its magic bytes against the name/extension, flags risky types
 *     (Android packages, Windows executables, scripts), double extensions, the EICAR test string,
 *     and risky entries inside ZIP archives;
 *  4. the user sees the report and chooses where to save it (Android's file picker) or discards it.
 * A hash lookup only knows files someone already reported: "Clean" means no known match, not a guarantee.
 */
class SafeDownloader(private val context: Context) {
    private val dir = File(context.cacheDir, "downloads").apply { mkdirs() }
    private val _pending = MutableStateFlow<ScanReport?>(null)
    /** The scanned file waiting for the user's decision (shown as a dialog over the chat). */
    val pending: StateFlow<ScanReport?> = _pending
    val busy = MutableStateFlow(false)

    suspend fun fetchAndScan(rawUrl: String): ScanReport = withContext(Dispatchers.IO) {
        busy.value = true
        try {
            val url = rawUrl.trim()
            require(url.startsWith("https://") || url.startsWith("http://")) { "not a web address: $url" }
            discard()
            val tmp = File(dir, "dl-${System.currentTimeMillis()}.part")
            val sha = MessageDigest.getInstance("SHA-256"); val md5 = MessageDigest.getInstance("MD5")
            var name = URLDecoder.decode(URL(url).path.substringAfterLast('/').ifBlank { "download" }, "UTF-8")
            var mime = "application/octet-stream"
            var finalUrl = url
            val head = ByteArray(4096); var headLen = 0
            var total = 0L
            var conn = URL(url).openConnection() as HttpURLConnection
            var redirects = 0
            while (true) {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15_000; conn.readTimeout = 60_000
                conn.setRequestProperty("User-Agent", Http.USER_AGENT)
                val code = conn.responseCode
                if (code in 300..399 && redirects < 5) {
                    val loc = conn.getHeaderField("Location") ?: break
                    finalUrl = URL(URL(finalUrl), loc).toString(); conn.disconnect(); redirects++
                    conn = URL(finalUrl).openConnection() as HttpURLConnection
                    continue
                }
                if (code !in 200..299) throw IllegalStateException("HTTP $code from ${URL(finalUrl).host}")
                break
            }
            try {
                conn.contentType?.let { mime = it.substringBefore(';').trim() }
                conn.getHeaderField("Content-Disposition")?.let { cd ->
                    Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)?.let { name = URLDecoder.decode(it, "UTF-8") }
                }
                val declared = conn.contentLengthLong
                if (declared > MAX_BYTES) throw IllegalStateException("file is ${declared / 1_048_576} MB; the limit is ${MAX_BYTES / 1_048_576} MB")
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            total += n
                            if (total > MAX_BYTES) throw IllegalStateException("file is larger than ${MAX_BYTES / 1_048_576} MB")
                            if (headLen < head.size) { val k = minOf(n, head.size - headLen); System.arraycopy(buf, 0, head, headLen, k); headLen += k }
                            sha.update(buf, 0, n); md5.update(buf, 0, n); out.write(buf, 0, n)
                        }
                    }
                }
            } finally { conn.disconnect() }
            name = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(120)
            val sha256 = sha.digest().hex(); val md5hex = md5.digest().hex()
            val findings = mutableListOf<String>()
            var verdict = Verdict.Clean
            fun caution(s: String) { findings += s; if (verdict == Verdict.Clean) verdict = Verdict.Caution }
            fun block(s: String) { findings += s; verdict = Verdict.Blocked }

            if (!finalUrl.startsWith("https://")) caution("Downloaded over plain HTTP (not encrypted); it could have been altered on the way.")
            if (redirects > 0) findings += "Redirected to ${URL(finalUrl).host}."
            val type = sniff(head, headLen)
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext in RISKY_EXT || type.risky) caution("Risky type (${type.label}${if (ext.isNotBlank()) ", .$ext" else ""}): it can run code. Only open it if you trust the source.")
            if (Regex("\\.(pdf|jpe?g|png|docx?|xlsx?|txt|mp[34])\\.(exe|scr|bat|cmd|js|vbs|apk|jar|ps1)$", RegexOption.IGNORE_CASE).containsMatchIn(name))
                block("Double extension ($name) — a classic way to disguise a program as a document.")
            type.expectedExt?.let { exp -> if (ext.isNotBlank() && ext !in exp && type.risky) block("The name says .$ext but the content is ${type.label}.") }
            if (String(head, 0, headLen, Charsets.ISO_8859_1).contains("EICAR-STANDARD-ANTIVIRUS-TEST-FILE")) block("Contains the EICAR antivirus test signature.")
            if (type.label == "ZIP archive" || type.label.startsWith("Android") || type.label.startsWith("Office")) zipFindings(tmp).forEach { caution(it) }

            // Hash lookups (keyless). Network problems are reported, never treated as clean.
            runCatching { circl(sha256) }.onSuccess { r ->
                when {
                    r == null -> findings += "CIRCL hashlookup: no record (not a known file)."
                    r.optString("KnownMalicious").isNotBlank() -> block("CIRCL hashlookup lists this file as known malicious (${r.optString("KnownMalicious")}).")
                    else -> findings += "CIRCL hashlookup: known file${r.optString("FileName").takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""}, no malware flag."
                }
            }.onFailure { caution("CIRCL hashlookup unreachable (${it.message}); not checked.") }
            runCatching { cymru(md5hex) }.onSuccess { pct ->
                if (pct == null) findings += "Team Cymru Malware Hash Registry: no match."
                else if (pct >= 5) block("Team Cymru Malware Hash Registry: flagged by about $pct% of antivirus engines.")
                else caution("Team Cymru Malware Hash Registry: low detection rate ($pct%).")
            }.onFailure { caution("Team Cymru Malware Hash Registry unreachable; not checked.") }

            val f = File(dir, "scan-${System.currentTimeMillis()}")
            tmp.renameTo(f)
            ScanReport(finalUrl, name, mime, total, sha256, md5hex, type.label, verdict, findings, f).also { _pending.value = it }
        } finally { busy.value = false }
    }

    /** Copies the scanned file to where the user chose; then forgets it. */
    suspend fun saveTo(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val r = _pending.value ?: error("nothing to save")
            context.contentResolver.openOutputStream(uri)!!.use { out -> r.temp.inputStream().use { it.copyTo(out, 1 shl 16) } }
            discard()
        }
    }

    fun discard() {
        _pending.value?.temp?.delete()
        _pending.value = null
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun circl(sha256: String): JSONObject? {
        val c = URL("https://hashlookup.circl.lu/lookup/sha256/$sha256").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", Http.USER_AGENT); c.setRequestProperty("Accept", "application/json")
        return try {
            when (c.responseCode) {
                200 -> JSONObject(c.inputStream.bufferedReader().readText())
                404 -> null
                else -> error("HTTP ${c.responseCode}")
            }
        } finally { c.disconnect() }
    }

    /** Team Cymru MHR: TXT "<last-seen-epoch> <detection%>" for known malware, NXDOMAIN otherwise. */
    private fun cymru(md5: String): Int? {
        val c = URL("https://dns.google/resolve?name=$md5.hash.cymru.com&type=TXT").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        c.setRequestProperty("Accept", "application/dns-json")
        return try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            val o = JSONObject(c.inputStream.bufferedReader().readText())
            val ans = o.optJSONArray("Answer") ?: return null
            val data = ans.optJSONObject(0)?.optString("data")?.trim('"') ?: return null
            data.split(' ').getOrNull(1)?.toIntOrNull()
        } finally { c.disconnect() }
    }

    private fun zipFindings(f: File): List<String> = runCatching {
        val out = mutableListOf<String>()
        var entries = 0
        ZipInputStream(f.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                entries++
                val n = e.name.lowercase()
                if (n.contains("../")) out += "Archive entry tries to escape its folder: ${e.name}"
                if (n.substringAfterLast('.') in RISKY_EXT) out += "Archive contains a program or script: ${e.name}"
                if (out.size >= 6 || entries > 5000) break
            }
        }
        if (entries > 5000) out += "Archive has more than 5,000 entries (possible zip bomb)."
        out.distinct()
    }.getOrElse { listOf("Archive could not be read (${it.message}).") }

    private class FileType(val label: String, val risky: Boolean, val expectedExt: Set<String>? = null)

    private fun sniff(b: ByteArray, n: Int): FileType {
        fun starts(vararg sig: Int) = n >= sig.size && sig.indices.all { (b[it].toInt() and 0xFF) == sig[it] }
        val text = String(b, 0, minOf(n, 512), Charsets.ISO_8859_1)
        val all = String(b, 0, n, Charsets.ISO_8859_1)
        return when {
            starts(0x4D, 0x5A) -> FileType("Windows executable", true, setOf("exe", "dll", "scr", "sys", "msi", "com"))
            starts(0x7F, 0x45, 0x4C, 0x46) -> FileType("Linux/Android native binary (ELF)", true, setOf("so", "elf", "bin", ""))
            starts(0x64, 0x65, 0x78, 0x0A) -> FileType("Android DEX code", true, setOf("dex"))
            starts(0x50, 0x4B, 0x03, 0x04) && all.contains("AndroidManifest.xml") -> FileType("Android app package", true, setOf("apk", "aab", "xapk", "zip"))
            starts(0x50, 0x4B, 0x03, 0x04) && all.contains("[Content_Types].xml") -> FileType("Office document", false)
            starts(0x50, 0x4B, 0x03, 0x04) -> FileType("ZIP archive", false)
            starts(0x25, 0x50, 0x44, 0x46) -> FileType("PDF document", false)
            starts(0x89, 0x50, 0x4E, 0x47) -> FileType("PNG image", false)
            starts(0xFF, 0xD8, 0xFF) -> FileType("JPEG image", false)
            starts(0x47, 0x49, 0x46, 0x38) -> FileType("GIF image", false)
            starts(0x1F, 0x8B) -> FileType("gzip archive", false)
            starts(0x37, 0x7A, 0xBC, 0xAF) -> FileType("7-Zip archive", false)
            starts(0x52, 0x61, 0x72, 0x21) -> FileType("RAR archive", false)
            starts(0x47, 0x47, 0x55, 0x46) -> FileType("GGUF model file", false)
            starts(0xCA, 0xFE, 0xBA, 0xBE) -> FileType("Java class / Mach-O", true)
            text.startsWith("#!") -> FileType("script (${text.lineSequence().first().take(40)})", true, setOf("sh", "py", "pl", "rb", ""))
            text.trimStart().startsWith("<") -> FileType("HTML/XML text", false)
            text.all { it == '\n' || it == '\r' || it == '\t' || it.code in 32..126 || it.code >= 160 } -> FileType("text", false)
            else -> FileType("binary data", false)
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    companion object {
        const val MAX_BYTES = 512L * 1024 * 1024
        val RISKY_EXT = setOf("apk", "aab", "xapk", "dex", "exe", "dll", "scr", "msi", "com", "bat", "cmd", "ps1", "vbs", "vbe", "js", "jse", "wsf",
            "hta", "jar", "sh", "bin", "elf", "so", "lnk", "reg", "app", "dmg", "pkg", "iso", "docm", "xlsm", "pptm")
    }
}
