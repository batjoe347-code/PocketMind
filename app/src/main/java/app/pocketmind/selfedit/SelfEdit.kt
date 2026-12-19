package app.pocketmind.selfedit

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One search/replace edit the builder proposed. Empty [search] on a missing file = create it. */
data class Edit(val path: String, val search: String, val replace: String)

data class Proposal(val request: String, val plan: String, val edits: List<Edit>, val newTexts: Map<String, String>, val shas: Map<String, String?>, val base: String, val baseSha: String)

data class BuilderLine(val fromUser: Boolean, val text: String)

/** State of the change after approval: draft PR → merged → CI build → APK offered. */
data class PrState(val number: Int, val url: String, val mergedSha: String? = null, val build: String? = null, val apkUrl: String? = null, val releaseUrl: String? = null)

/**
 * Secret self-edit mode (three-finger touch on the chat). PocketMind's own on-device brain reads
 * files of its GitHub repo (the user's account, signed in with GitHub's Device Flow), proposes a
 * small search/replace change, and — only after the user approves in the app — commits it to a new
 * branch and opens a draft pull request. A second approval merges it; the repo's CI then builds a
 * new APK, which the app offers to install. No AI service is called: the reasoning runs on the phone.
 * A 2B brain writes simple code; every change is shown before anything is written.
 */
class SelfEditController(
    private val store: SelfEditStore,
    private val scope: CoroutineScope,
    /** Runs the on-device brain on a fresh builder conversation: (system prompt, user prompt) -> reply. */
    private val think: suspend (String, String) -> String,
) {
    val gh = GitHub { store.token }
    val lines = mutableStateListOf<BuilderLine>()
    val busy = mutableStateOf<String?>(null)
    val proposal = mutableStateOf<Proposal?>(null)
    val pr = mutableStateOf<PrState?>(null)
    val deviceCode = mutableStateOf<DeviceCode?>(null)
    val signedInAs = mutableStateOf(store.login)
    private var job: Job? = null

    private fun say(t: String) { lines += BuilderLine(false, t) }

    private fun task(label: String, block: suspend () -> Unit) {
        if (job?.isActive == true) return
        job = scope.launch {
            busy.value = label
            try { block() } catch (e: Exception) { say("⚠ ${e.message}") } finally { busy.value = null }
        }
    }

    // ------------------------------------------------------------ sign-in

    fun signIn() = task("Waiting for GitHub sign-in…") {
        if (!store.canStoreToken) throw GitHubException("This phone's encrypted storage is unavailable, so PocketMind won't keep a GitHub token.")
        val code = gh.startDeviceFlow(store.clientId)
        deviceCode.value = code
        say("Open ${code.verificationUri} and enter the code ${code.userCode}. Waiting for you to approve…")
        val token = try { gh.pollDeviceFlow(store.clientId, code) } finally { deviceCode.value = null }
        store.token = token
        val login = gh.me(); store.login = login; signedInAs.value = login
        say("Signed in to GitHub as $login. Repo: ${store.repo}.")
    }

    /** Fallback when no OAuth App is set up: the user's own fine-grained token (contents + pull requests: read/write). */
    fun useToken(token: String) = task("Checking token…") {
        if (!store.canStoreToken) throw GitHubException("Encrypted storage unavailable; token not saved.")
        store.token = token.trim()
        val login = runCatching { gh.me() }.getOrElse { store.token = null; throw it }
        store.login = login; signedInAs.value = login
        say("Signed in to GitHub as $login.")
    }

    fun signOut() { store.signOut(); signedInAs.value = null; say("Signed out of GitHub; the token was deleted from this phone.") }

    // ------------------------------------------------------------ propose

    fun ask(request: String) {
        val req = request.trim()
        if (req.isEmpty()) return
        lines += BuilderLine(true, req)
        task("Reading the repo…") {
            if (store.token == null) throw GitHubException("Sign in to GitHub first.")
            val repo = store.repo
            val base = gh.defaultBranch(repo)
            val baseSha = gh.headSha(repo, base)
            val paths = gh.tree(repo, baseSha)
            val picked = pickFiles(req, paths)
            say("Reading ${picked.joinToString()}")
            val files = picked.associateWith { gh.file(repo, it, baseSha) }
            busy.value = "PocketMind is writing the change on this phone…"
            val prompt = buildString {
                appendLine("Change request: $req")
                appendLine()
                appendLine("Repository files (full paths). You may only edit these files or create a new file:")
                files.forEach { (p, f) ->
                    appendLine("=== $p ===")
                    appendLine(f.first.take(MAX_FILE_CHARS))
                    if (f.first.length > MAX_FILE_CHARS) appendLine("[file truncated: only edit text shown above]")
                }
                appendLine()
                appendLine("Other files in the repo: " + paths.filter { it.endsWith(".kt") || it.endsWith(".md") }.take(30).joinToString(", "))
            }
            val reply = think(SYSTEM, prompt)
            val edits = parseEdits(reply)
            val plan = reply.substringBefore("FILE:").trim().take(800)
            if (edits.isEmpty()) { say(plan.ifBlank { "I couldn't produce an edit for that. Try naming the file or describing a smaller change." }); return@task }
            val texts = HashMap<String, String>(); val shas = HashMap<String, String?>()
            val problems = mutableListOf<String>()
            for (e in edits) {
                val cur = texts[e.path] ?: files[e.path]?.first ?: if (e.path in paths) gh.file(repo, e.path, baseSha).also { shas[e.path] = it.second }.first else null
                if (files[e.path] != null) shas[e.path] = files[e.path]!!.second
                when {
                    cur == null && e.search.isBlank() -> { texts[e.path] = e.replace; shas.putIfAbsent(e.path, null) }
                    cur == null -> problems += "${e.path} doesn't exist"
                    e.search.isBlank() -> problems += "${e.path}: empty SEARCH on an existing file"
                    !cur!!.contains(e.search) -> problems += "${e.path}: SEARCH text not found exactly"
                    else -> texts[e.path] = cur!!.replaceFirst(e.search, e.replace)
                }
            }
            if (problems.isNotEmpty()) { say("The proposed edit didn't apply cleanly: ${problems.joinToString("; ")}. Nothing was written. Try again or rephrase."); return@task }
            proposal.value = Proposal(req, plan, edits, texts, shas, base, baseSha)
            say((plan.ifBlank { "Proposed change ready." }) + "\n\nReview the change below. Nothing is written to GitHub until you approve.")
        }
    }

    fun discard() { proposal.value = null; say("Discarded. Nothing was written.") }

    /** Approval 1: commit to a new branch and open a draft PR. */
    fun approve() = task("Opening a draft pull request…") {
        val p = proposal.value ?: return@task
        val repo = store.repo
        val branch = "pocketmind/self-edit-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        gh.createBranch(repo, branch, p.baseSha)
        for ((path, text) in p.newTexts) gh.putFile(repo, path, branch, text, "Self-edit: ${p.request.take(60)}", p.shas[path])
        val body = buildString {
            appendLine("Proposed by PocketMind's on-device brain in self-edit mode, approved by the user in the app.")
            appendLine(); appendLine("Request: ${p.request}"); appendLine(); appendLine(p.plan)
            appendLine(); appendLine("Files: ${p.newTexts.keys.joinToString()}")
        }
        val (num, url, _) = gh.draftPr(repo, branch, p.base, "Self-edit: ${p.request.take(60)}", body)
        store.lastPr = num
        pr.value = PrState(num, url)
        proposal.value = null
        say("Draft PR #$num opened: $url\nReview it there if you like. Tap Merge & build when you're happy; CI then builds a new APK.")
    }

    /** Approval 2: merge (main's CI builds and publishes the APK). */
    fun mergeAndBuild() = task("Merging…") {
        val s = pr.value ?: return@task
        val sha = gh.approveAndMerge(store.repo, s.number)
        pr.value = s.copy(mergedSha = sha, build = "queued")
        say("Merged PR #${s.number}. GitHub Actions is building the APK (usually 20–40 minutes). Tap Check build later.")
    }

    fun checkBuild() = task("Checking the build…") {
        val s = pr.value ?: return@task
        val sha = s.mergedSha ?: return@task
        val r = gh.runFor(store.repo, sha)
        when {
            r == null -> { pr.value = s.copy(build = "not started yet"); say("The build hasn't started yet.") }
            r.first != "completed" -> { pr.value = s.copy(build = r.first); say("Build is ${r.first.replace('_', ' ')}: ${r.third}") }
            r.second == "success" -> {
                val apk = gh.latestApk(store.repo)
                pr.value = s.copy(build = "success", apkUrl = apk?.second, releaseUrl = apk?.third)
                say("Build succeeded. " + (apk?.let { "New APK ready (${it.first}). Tap Install new APK." } ?: "No APK found on the releases page yet."))
            }
            else -> { pr.value = s.copy(build = r.second); say("Build finished with ${r.second}: ${r.third}. The installed app is unchanged.") }
        }
    }

    // ------------------------------------------------------------ helpers

    private fun pickFiles(req: String, paths: List<String>): List<String> {
        val named = paths.filter { p -> req.contains(p) || Regex("\\b${Regex.escape(p.substringAfterLast('/'))}\\b").containsMatchIn(req) }
        if (named.isNotEmpty()) return named.take(2)
        val words = Regex("[a-z]{3,}").findAll(req.lowercase()).map { it.value }.toSet()
        fun parts(p: String) = p.replace(Regex("([a-z])([A-Z])"), "$1 $2").lowercase().split(Regex("[^a-z]+")).filter { it.length >= 3 }.toSet()
        val code = paths.filter { it.endsWith(".kt") || it.endsWith(".md") || it.endsWith(".kts") || it.endsWith(".xml") || it.endsWith(".json") }
            .filterNot { it.startsWith("training/") || it.endsWith("catalog.json") || it.endsWith("validation-report.json") }
        val scored = code.map { p -> p to parts(p).count { it in words } + (if (p.startsWith("persona/") && words.any { it in setOf("persona", "personality", "soul", "core", "tone") }) 2 else 0) }
            .filter { it.second > 0 }.sortedByDescending { it.second }
        return scored.take(2).map { it.first }.ifEmpty { listOf("app/src/main/java/app/pocketmind/ui/Screens.kt") }
    }

    companion object {
        const val MAX_FILE_CHARS = 7_000

        val SYSTEM = """
            You are PocketMind's builder: you edit PocketMind's own source code (a Kotlin + Jetpack Compose Android app; native code in C++ via llama.cpp).
            Keep changes small, correct and compilable. Never add API keys, paid services, cloud AI calls, crypto trading, wallets or transactions.
            Reply with a short plan (2-4 sentences), then one or more edits in exactly this format:
            FILE: path/from/repo/root.kt
            <<<<<<< SEARCH
            exact lines copied from the file
            =======
            the new lines
            >>>>>>> REPLACE
            SEARCH must match the file text exactly, including indentation. To create a new file use an empty SEARCH section.
        """.trimIndent()

        private val BLOCK = Regex("FILE:\\s*(\\S+)\\s*\\n<<<<<<< SEARCH\\n(.*?)\\n?=======\\n(.*?)\\n?>>>>>>> REPLACE", RegexOption.DOT_MATCHES_ALL)

        fun parseEdits(reply: String): List<Edit> = BLOCK.findAll(reply.replace("\r\n", "\n")).map {
            Edit(it.groupValues[1].trim().trim('`'), it.groupValues[2], it.groupValues[3])
        }.toList()
    }
}
