package app.pocketmind.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pocketmind.chat.MainViewModel
import app.pocketmind.chat.Screen

/** The hidden builder chat (self-edit mode), opened with a three-finger touch on the chat. */
@Composable
fun BuilderScreen(vm: MainViewModel) {
    val se = vm.selfEdit
    val store = remember { (vm.getApplication<app.pocketmind.PocketMindApp>()).selfEdit }
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    var showSetup by remember { mutableStateOf(se.signedInAs.value == null) }
    var clientId by remember { mutableStateOf(store.clientId) }
    var repo by remember { mutableStateOf(store.repo) }
    var pat by remember { mutableStateOf("") }
    val busy by se.busy
    val proposal by se.proposal
    val pr by se.pr
    val code by se.deviceCode
    val listState = rememberLazyListState()
    BackHandler { vm.screen.value = Screen.Chat }
    LaunchedEffect(se.lines.size) { if (se.lines.isNotEmpty()) listState.animateScrollToItem(se.lines.size - 1) }

    fun open(url: String) = runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(se.signedInAs.value?.let { "GitHub: $it · ${store.repo}" } ?: "Not signed in to GitHub", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            TextButton(onClick = { showSetup = !showSetup }) { Text(if (showSetup) "Hide setup" else "Setup") }
        }
        if (showSetup) {
            Column(Modifier.fillMaxWidth().heightIn(max = 340.dp).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("PocketMind edits its own code in your GitHub repo, with your account. Its brain runs on this phone; no AI service is used. " +
                    "Every change is shown first, goes to a new branch as a draft pull request, and is merged only when you approve.", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(repo, { repo = it; store.repo = it }, Modifier.fillMaxWidth(), label = { Text("Repository (owner/name)") }, singleLine = true)
                if (se.signedInAs.value == null) {
                    Text("Sign in with GitHub (Device Flow): create a free OAuth App at github.com/settings/developers, tick \"Enable Device Flow\", and paste its Client ID here (it isn't a secret).",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(clientId, { clientId = it; store.clientId = it }, Modifier.fillMaxWidth(), label = { Text("OAuth App client ID") }, singleLine = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { se.signIn() }, enabled = busy == null && clientId.isNotBlank()) { Text("Sign in with GitHub") }
                        OutlinedButton(onClick = { open("https://github.com/settings/applications/new") }) { Text("Create OAuth App") }
                    }
                    code?.let { c ->
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                Text("Your code", style = MaterialTheme.typography.labelMedium)
                                SelectionContainer { Text(c.userCode, fontSize = 26.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace) }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("GitHub code", c.userCode))
                                        open(c.verificationUri)
                                    }) { Text("Copy code + open GitHub") }
                                }
                            }
                        }
                    }
                    Text("Or use your own fine-grained token (Contents + Pull requests: read and write on this repo):", style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(pat, { pat = it }, Modifier.weight(1f), placeholder = { Text("github_pat_…") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                        TextButton(onClick = { se.useToken(pat); pat = "" }, enabled = pat.isNotBlank()) { Text("Use") }
                    }
                } else {
                    TextButton(onClick = { se.signOut() }) { Text("Sign out (deletes the token from this phone)") }
                }
                HorizontalDivider()
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = PaddingValues(12.dp)) {
            if (se.lines.isEmpty()) item {
                Text("Builder mode. Describe a change to PocketMind, e.g. \"Make the chat font a little bigger\" or \"Add a Settings switch that hides tool steps\". " +
                    "Name a file for best results.", style = MaterialTheme.typography.bodyMedium)
            }
            items(se.lines) { l ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = if (l.fromUser) Arrangement.End else Arrangement.Start) {
                    Surface(shape = RoundedCornerShape(12.dp), color = if (l.fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.widthIn(max = 330.dp)) {
                        SelectionContainer { Text(l.text, Modifier.padding(10.dp), fontSize = 14.sp) }
                    }
                }
            }
            proposal?.let { p ->
                item {
                    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Proposed change", fontWeight = FontWeight.SemiBold)
                            p.edits.forEach { e ->
                                Text(e.path, style = MaterialTheme.typography.labelMedium)
                                Text(e.search.lines().joinToString("\n") { "- $it" } + "\n" + e.replace.lines().joinToString("\n") { "+ $it" },
                                    fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { se.approve() }, enabled = busy == null) { Text("Approve → draft PR") }
                                OutlinedButton(onClick = { se.discard() }) { Text("Discard") }
                            }
                        }
                    }
                }
            }
            pr?.let { s ->
                item {
                    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Pull request #${s.number}" + (s.build?.let { " · build: $it" } ?: ""), fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { open(s.url) }) { Text("View PR") }
                                if (s.mergedSha == null) Button(onClick = { se.mergeAndBuild() }, enabled = busy == null) { Text("Merge & build") }
                                else Button(onClick = { se.checkBuild() }, enabled = busy == null) { Text("Check build") }
                            }
                            s.apkUrl?.let { url ->
                                Button(onClick = { open(url) }) { Text("Install new APK") }
                                Text("Opens the APK from your repo's releases; Android asks before installing.", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
        busy?.let { b ->
            Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp))
                Text(b, style = MaterialTheme.typography.labelMedium)
            }
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(input, { input = it }, Modifier.weight(1f), placeholder = { Text("Describe a change to PocketMind") }, maxLines = 4)
            Spacer(Modifier.width(8.dp))
            FilledIconButton(onClick = { se.ask(input); input = "" }, enabled = input.isNotBlank() && busy == null && se.signedInAs.value != null) {
                Icon(Icons.Default.Send, "Send")
            }
        }
    }
}

/** Settings → Files: safe web downloads and the personal folder index. */
@Composable
fun FileSettings(vm: MainViewModel) {
    var url by remember { mutableStateOf("") }
    val busy by vm.downloader.busy.collectAsState()
    val folderBusy by vm.folderBusy
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let { u -> vm.indexFolder(u) } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("Download a file", style = MaterialTheme.typography.titleMedium)
            Text("PocketMind downloads it to private storage, checks it against malware hash lists (CIRCL hashlookup, Team Cymru), its real file type and risky extensions, " +
                "then shows you the report. Nothing is saved unless you choose where. You can also just ask in the chat.", style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(url, { url = it }, Modifier.weight(1f), placeholder = { Text("https://…") }, singleLine = true)
                TextButton(onClick = { vm.scanUrl(url) }, enabled = url.isNotBlank() && !busy) { Text("Scan") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        item {
            HorizontalDivider()
            Text("Folder index", style = MaterialTheme.typography.titleMedium)
            Text("Pick a folder; PocketMind reads its text files (notes, code, CSV, Markdown…) into the on-phone search index so it can answer from them. Re-index to refresh.",
                style = MaterialTheme.typography.bodySmall)
            Button(onClick = { picker.launch(null) }, enabled = folderBusy == null) { Text("Index a folder") }
            folderBusy?.let { Text("Indexed $it files…", style = MaterialTheme.typography.labelMedium) }
        }
        items(vm.folders) { f ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(Uri.decode(f.substringAfterLast("/tree/")), Modifier.weight(1f), fontSize = 13.sp)
                TextButton(onClick = { vm.indexFolder(Uri.parse(f)) }) { Text("Re-index") }
                TextButton(onClick = { vm.forgetFolder(f) }) { Text("Forget") }
            }
        }
    }
}

/** Settings → Voice: what is real (speech-to-text) and what is still coming (spoken replies, hands-free). */
@Composable
fun VoiceSettings(sttBundled: Boolean) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (sttBundled) "Voice input: on" else "Voice input: not in this build", fontWeight = FontWeight.Medium)
        Text("Tap 🎤 next to the message box, speak, tap ■. Whisper base (int8, multilingual) runs on this phone with sherpa-onnx (Apache-2.0); " +
            "the audio never leaves the phone and nothing is downloaded.", style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        Text("Spoken replies + hands-free: coming", fontWeight = FontWeight.Medium)
        Text("Planned: Piper voices run by sherpa-onnx, never the GPL Piper engine. Piper voices need an English phonemizer; the usual one (espeak-ng) is GPL, " +
            "so this waits for a licence-clean lexicon setup. Hands-free (voice detection + spoken replies) comes with it.", style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Hands-free mode", fontWeight = FontWeight.Medium)
                Text("Needs spoken replies", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = false, onCheckedChange = {}, enabled = false)
        }
    }
}
