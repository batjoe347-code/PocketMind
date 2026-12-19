package app.pocketmind.selfedit

import android.content.SharedPreferences
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Self-edit settings. The GitHub token lives only in Keystore-encrypted SharedPreferences
 * ([secure]); if those are unavailable on this phone, sign-in is refused rather than stored in plain text.
 */
class SelfEditStore(private val secure: SharedPreferences?, private val plain: SharedPreferences) {
    val canStoreToken get() = secure != null
    var token: String?
        get() = secure?.getString("token", null)?.takeIf { it.isNotBlank() }
        set(v) { secure?.edit()?.putString("token", v ?: "")?.apply() }
    var login: String?
        get() = plain.getString("login", null)
        set(v) = plain.edit().putString("login", v).apply()
    /** The user's own GitHub OAuth App client ID (Device Flow enabled). A client ID is public, not a secret. */
    var clientId: String
        get() = plain.getString("client_id", "") ?: ""
        set(v) = plain.edit().putString("client_id", v.trim()).apply()
    var repo: String
        get() = plain.getString("repo", DEFAULT_REPO) ?: DEFAULT_REPO
        set(v) = plain.edit().putString("repo", v.trim().removePrefix("https://github.com/").trimEnd('/')).apply()
    var lastPr: Int
        get() = plain.getInt("last_pr", 0)
        set(v) = plain.edit().putInt("last_pr", v).apply()

    fun signOut() { token = null; login = null }

    companion object { const val DEFAULT_REPO = "batjoe347-code/PocketMind" }
}

class GitHubException(msg: String) : Exception(msg)

data class DeviceCode(val deviceCode: String, val userCode: String, val verificationUri: String, val interval: Int, val expiresIn: Int)

/** Minimal GitHub client: OAuth Device Flow, contents, refs, pull requests, Actions runs, releases. */
class GitHub(private val tokenProvider: () -> String?) {

    // ------------------------------------------------------------ Device Flow (no client secret)

    suspend fun startDeviceFlow(clientId: String, scope: String = "repo workflow"): DeviceCode = withContext(Dispatchers.IO) {
        if (clientId.isBlank()) throw GitHubException("Add your GitHub OAuth App client ID first (Settings → Self-edit).")
        val o = form("https://github.com/login/device/code", "client_id=${enc(clientId)}&scope=${enc(scope)}")
        if (o.has("error")) throw GitHubException(o.optString("error_description", o.optString("error")))
        DeviceCode(o.getString("device_code"), o.getString("user_code"), o.optString("verification_uri", "https://github.com/login/device"),
            o.optInt("interval", 5), o.optInt("expires_in", 900))
    }

    /** Polls until the user approves in the browser; returns the access token. */
    suspend fun pollDeviceFlow(clientId: String, code: DeviceCode): String {
        var interval = code.interval.coerceAtLeast(5)
        val deadline = System.currentTimeMillis() + code.expiresIn * 1000L
        while (System.currentTimeMillis() < deadline) {
            delay(interval * 1000L)
            val o = withContext(Dispatchers.IO) {
                form("https://github.com/login/oauth/access_token",
                    "client_id=${enc(clientId)}&device_code=${enc(code.deviceCode)}&grant_type=urn:ietf:params:oauth:grant-type:device_code")
            }
            when (o.optString("error")) {
                "" -> return o.getString("access_token")
                "authorization_pending" -> {}
                "slow_down" -> interval = o.optInt("interval", interval + 5)
                "expired_token" -> throw GitHubException("The code expired. Start sign-in again.")
                "access_denied" -> throw GitHubException("Sign-in was cancelled on GitHub.")
                else -> throw GitHubException(o.optString("error_description", o.optString("error")))
            }
        }
        throw GitHubException("The code expired. Start sign-in again.")
    }

    private fun form(url: String, body: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("Accept", "application/json")
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { it.write(body.toByteArray()) }
        return try {
            JSONObject((if (c.responseCode in 200..299) c.inputStream else c.errorStream).bufferedReader().readText())
        } finally { c.disconnect() }
    }

    // ------------------------------------------------------------ REST

    private suspend fun api(method: String, path: String, body: JSONObject? = null, accept: String = "application/vnd.github+json"): String = withContext(Dispatchers.IO) {
        val token = tokenProvider() ?: throw GitHubException("Not signed in to GitHub")
        val url = if (path.startsWith("https://")) path else "https://api.github.com$path"
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15_000; c.readTimeout = 60_000
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Accept", accept)
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        c.setRequestProperty("User-Agent", "PocketMind-self-edit")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        try {
            val code = c.responseCode
            val text = ((if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText()) ?: ""
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).optString("message") }.getOrDefault(text.take(200))
                throw GitHubException("GitHub $code: $msg")
            }
            text
        } finally { c.disconnect() }
    }

    suspend fun me(): String = JSONObject(api("GET", "/user")).getString("login")

    suspend fun defaultBranch(repo: String): String = JSONObject(api("GET", "/repos/$repo")).getString("default_branch")

    suspend fun headSha(repo: String, branch: String): String =
        JSONObject(api("GET", "/repos/$repo/git/ref/heads/${enc(branch)}")).getJSONObject("object").getString("sha")

    /** All file paths in the repo (submodules and big binaries left out). */
    suspend fun tree(repo: String, sha: String): List<String> {
        val o = JSONObject(api("GET", "/repos/$repo/git/trees/$sha?recursive=1"))
        val arr = o.getJSONArray("tree")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optString("type") == "blob" && it.optLong("size") < 200_000 }
            .map { it.getString("path") }
            .filterNot { it.startsWith("third_party/") || it.endsWith(".jar") || it.endsWith(".png") || it.endsWith(".pyc") }
    }

    /** Returns (text, blob sha) of a file on a branch. */
    suspend fun file(repo: String, path: String, ref: String): Pair<String, String> {
        val o = JSONObject(api("GET", "/repos/$repo/contents/${path.split('/').joinToString("/") { enc(it) }}?ref=${enc(ref)}"))
        val text = String(Base64.decode(o.getString("content").replace("\n", ""), Base64.DEFAULT), Charsets.UTF_8)
        return text to o.getString("sha")
    }

    suspend fun createBranch(repo: String, branch: String, fromSha: String) {
        api("POST", "/repos/$repo/git/refs", JSONObject().put("ref", "refs/heads/$branch").put("sha", fromSha))
    }

    suspend fun putFile(repo: String, path: String, branch: String, text: String, message: String, sha: String?) {
        val body = JSONObject().put("message", message).put("branch", branch)
            .put("content", Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        if (sha != null) body.put("sha", sha)
        api("PUT", "/repos/$repo/contents/${path.split('/').joinToString("/") { enc(it) }}", body)
    }

    /** Opens a draft pull request; returns (number, html url, node id). */
    suspend fun draftPr(repo: String, head: String, base: String, title: String, body: String): Triple<Int, String, String> {
        val o = JSONObject(api("POST", "/repos/$repo/pulls", JSONObject().put("title", title).put("head", head).put("base", base).put("body", body).put("draft", true)))
        return Triple(o.getInt("number"), o.getString("html_url"), o.getString("node_id"))
    }

    suspend fun pr(repo: String, number: Int): JSONObject = JSONObject(api("GET", "/repos/$repo/pulls/$number"))

    /** The user approved in the app: mark the draft ready, then merge it (main's CI then builds the APK). */
    suspend fun approveAndMerge(repo: String, number: Int): String {
        val p = pr(repo, number)
        if (p.optBoolean("draft")) {
            val q = JSONObject().put("query", "mutation(\$id:ID!){markPullRequestReadyForReview(input:{pullRequestId:\$id}){pullRequest{isDraft}}}")
                .put("variables", JSONObject().put("id", p.getString("node_id")))
            val r = JSONObject(api("POST", "/graphql", q))
            r.optJSONArray("errors")?.let { if (it.length() > 0) throw GitHubException(it.getJSONObject(0).optString("message")) }
        }
        val m = JSONObject(api("PUT", "/repos/$repo/pulls/$number/merge", JSONObject().put("merge_method", "squash")))
        return m.optString("sha")
    }

    /** Latest Actions run for a commit: (status, conclusion, html url) or null when none started yet. */
    suspend fun runFor(repo: String, sha: String): Triple<String, String, String>? {
        val arr = JSONObject(api("GET", "/repos/$repo/actions/runs?head_sha=$sha&per_page=5")).optJSONArray("workflow_runs") ?: JSONArray()
        val r = (0 until arr.length()).map { arr.getJSONObject(it) }.firstOrNull { it.optString("name") == "Build APK" } ?: return null
        return Triple(r.optString("status"), r.optString("conclusion"), r.optString("html_url"))
    }

    /** Newest release's APK: (tag, apk download url, release page url) or null. */
    suspend fun latestApk(repo: String): Triple<String, String, String>? {
        val arr = JSONArray(api("GET", "/repos/$repo/releases?per_page=5"))
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            val assets = r.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                if (a.optString("name").endsWith(".apk")) return Triple(r.optString("tag_name"), a.optString("browser_download_url"), r.optString("html_url"))
            }
        }
        return null
    }

    companion object { fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20") }
}
