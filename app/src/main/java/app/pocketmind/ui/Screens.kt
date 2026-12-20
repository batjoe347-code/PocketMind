package app.pocketmind.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pocketmind.chat.ChatMessage
import app.pocketmind.chat.MainViewModel
import app.pocketmind.chat.Screen
import app.pocketmind.device.DeviceState
import app.pocketmind.llm.EngineState
import app.pocketmind.models.BrainSetup
import app.pocketmind.models.RuntimeTuning
import app.pocketmind.rag.PmDb
import app.pocketmind.files.Verdict
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PocketMindRoot(vm: MainViewModel) {
    val screen by vm.screen
    val engineState by vm.engineStateFlow.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val notice by vm.notice
    LaunchedEffect(notice) { notice?.let { snackbar.showSnackbar(it); vm.notice.value = null } }
    val setup by vm.brainState.collectAsState()
    if (setup is BrainSetup.Copying || setup is BrainSetup.Failed) {
        BrainSetupScreen(setup, onRetry = { vm.retrySetup() })
        return
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(when (screen) { Screen.Settings -> "Settings"; Screen.Builder -> "Builder"; else -> "PocketMind" }, fontWeight = FontWeight.SemiBold)
                        if (screen == Screen.Chat) { Spacer(Modifier.width(8.dp)); StatusDot(engineState) }
                    }
                },
                navigationIcon = {
                    if (screen != Screen.Chat) IconButton(onClick = { vm.screen.value = Screen.Chat }) { Icon(Icons.Default.ArrowBack, "Back") }
                },
                actions = {
                    if (screen == Screen.Chat) {
                        IconButton(onClick = { vm.newConversation() }) { Icon(Icons.Default.Add, "New chat") }
                        IconButton(onClick = { vm.screen.value = Screen.Settings }) { Icon(Icons.Default.Settings, "Settings") }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (screen) {
                // Secret self-edit mode: a three-finger touch anywhere on the chat opens the builder.
                Screen.Chat -> Box(Modifier.fillMaxSize().threeFingerTouch { vm.screen.value = Screen.Builder }) { ChatScreen(vm, engineState) }
                Screen.Settings -> SettingsScreen(vm)
                Screen.Builder -> BuilderScreen(vm)
            }
        }
    }
    DownloadDialog(vm)
}

/** Fires once when three or more fingers touch at the same time (observes without consuming). */
private fun Modifier.threeFingerTouch(onTrigger: () -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        var fired = false
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (!fired && event.changes.count { it.pressed } >= 3) { fired = true; onTrigger() }
        } while (event.changes.any { it.pressed })
    }
}

/** The safety-scan report for a web download; nothing is saved unless the user picks a place. */
@Composable
private fun DownloadDialog(vm: MainViewModel) {
    val report by vm.downloader.pending.collectAsState()
    val r = report ?: return
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(r.mime.ifBlank { "application/octet-stream" })) { uri ->
        if (uri != null) vm.saveDownload(uri)
    }
    AlertDialog(
        onDismissRequest = { },
        title = { Text(when (r.verdict) { Verdict.Blocked -> "⛔ Unsafe file"; Verdict.Caution -> "⚠ Check before saving"; Verdict.Clean -> "✓ No known threats" }) },
        text = { Text(r.summary() + "\nHash lists only know files already reported, so a clean result isn't a guarantee.", Modifier.verticalScroll(rememberScrollState()), fontSize = 13.sp) },
        confirmButton = {
            TextButton(onClick = { saver.launch(r.fileName) }) { Text(if (r.verdict == Verdict.Blocked) "Save anyway" else "Save…") }
        },
        dismissButton = { TextButton(onClick = { vm.downloader.discard() }) { Text("Discard") } }
    )
}

/** A subtle status dot: green ready, amber busy, red error. Details live in Settings → Developer info. */
@Composable
private fun StatusDot(s: EngineState) {
    val c = when (s) {
        is EngineState.Ready -> Color(0xFF3DBE6B)
        is EngineState.Error -> Color(0xFFE5484D)
        else -> Color(0xFFF5A524)
    }
    Box(Modifier.size(8.dp).clip(CircleShape).background(c))
}

// ------------------------------------------------------------------ Chat

@Composable
fun ChatScreen(vm: MainViewModel, engineState: EngineState) {
    var input by remember { mutableStateOf("") }
    var showHistory by remember { mutableStateOf(false) }
    var attachMenu by remember { mutableStateOf(false) }
    val generating by vm.generating
    val attachment by vm.attachment
    val listState = rememberLazyListState()
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { it?.let { u -> vm.attachImage(u) } }
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { it?.let { u -> vm.attachVideo(u) } }
    val pickPdf = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { it?.let { u -> vm.attachPdf(u) } }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { it?.let { b -> vm.attachCamera(b) } }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) vm.startListening() else vm.notice.value = "PocketMind needs microphone access for voice input."
    }
    val voiceText by vm.voiceText
    LaunchedEffect(voiceText) { voiceText?.let { input = (input + " " + it).trim(); vm.voiceText.value = null } }
    LaunchedEffect(vm.messages.size, vm.messages.lastOrNull()?.text?.length) {
        if (vm.messages.isNotEmpty()) listState.scrollToItem(vm.messages.size - 1)
    }
    Column(Modifier.fillMaxSize()) {
        if (vm.conversations.isNotEmpty()) {
            TextButton(onClick = { showHistory = !showHistory }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(if (showHistory) "Hide past chats" else "Past chats (${vm.conversations.size})")
            }
        }
        if (showHistory) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 240.dp)) {
                items(vm.conversations, key = { it.id }) { c ->
                    Row(Modifier.fillMaxWidth().clickable { vm.openConversation(c.id); showHistory = false }.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(c.title, Modifier.weight(1f), maxLines = 1)
                        IconButton(onClick = { vm.deleteConversation(c.id) }) { Icon(Icons.Default.Delete, "Delete") }
                    }
                }
            }
            HorizontalDivider()
        }
        if (vm.messages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    if (vm.engine.isLoaded()) "Everything runs on this phone. Say hello, or attach a photo, video or PDF."
                    else "PocketMind is waking up on this phone. You can type now: your message is sent the moment it's ready.",
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = PaddingValues(12.dp)) {
                itemsIndexed(vm.messages) { _, m -> MessageBubble(m) }
            }
        }
        StartupBanner(vm, engineState)
        attachment?.let { a ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                AssistChip(onClick = { vm.clearAttachment() }, label = { Text("📎 ${a.label}  ✕") })
            }
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                IconButton(onClick = { attachMenu = true }) { Icon(Icons.Default.AddCircle, "Attach") }
                DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                    DropdownMenuItem(text = { Text("Photo") }, onClick = { attachMenu = false; pickImage.launch("image/*") })
                    DropdownMenuItem(text = { Text("Camera") }, onClick = { attachMenu = false; camera.launch(null) })
                    DropdownMenuItem(text = { Text("Video") }, onClick = { attachMenu = false; pickVideo.launch("video/*") })
                    DropdownMenuItem(text = { Text("PDF document") }, onClick = { attachMenu = false; pickPdf.launch("application/pdf") })
                    DropdownMenuItem(text = { Text(if (vm.thinkNext.value) "Think: on for next message" else "Think it through (next message)") },
                        onClick = { attachMenu = false; vm.thinkNext.value = !vm.thinkNext.value })
                    DropdownMenuItem(text = { Text("Translate to English") }, onClick = { attachMenu = false; vm.send(input, "English"); input = "" })
                }
            }
            OutlinedTextField(value = input, onValueChange = { input = it }, modifier = Modifier.weight(1f),
                placeholder = { Text(when { vm.listening.value -> "Listening… tap ■ to stop"; vm.transcribing.value -> "Transcribing on the phone…"; vm.thinkNext.value -> "Message (thinking on)"; else -> "Message" }) }, maxLines = 5)
            if (vm.stt.bundled()) {
                IconButton(onClick = {
                    if (vm.listening.value) vm.stopListening() else micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                }, enabled = !vm.transcribing.value) { Text(if (vm.listening.value) "■" else "🎤", fontSize = 20.sp) }
            }
            Spacer(Modifier.width(8.dp))
            if (generating) {
                FilledIconButton(onClick = { vm.stop() }) { Icon(Icons.Default.Close, "Stop") }
            } else {
                FilledIconButton(onClick = { vm.send(input); input = "" }, enabled = input.isNotBlank() || attachment != null) { Icon(Icons.Default.Send, "Send") }
            }
        }
    }
}

/** While the brain wakes up: the real step and its progress, a queued message, or a clear error with Retry. */
@Composable
private fun StartupBanner(vm: MainViewModel, engineState: EngineState) {
    val problem by vm.startupProblem
    val queued by vm.queued
    val ready = vm.engine.isLoaded()
    if (ready && queued == null && problem == null) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        queued?.let { q ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.widthIn(max = 300.dp)) {
                    Column(Modifier.padding(10.dp)) {
                        Text(q.ifBlank { "(attachment)" }, fontSize = 15.sp)
                        Text("Waiting: sends as soon as PocketMind is awake · tap to cancel", style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.clickable { vm.cancelQueued() })
                    }
                }
            }
        }
        if (problem != null) {
            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(problem ?: "", Modifier.weight(1f), fontSize = 13.sp, color = MaterialTheme.colorScheme.onErrorContainer)
                    TextButton(onClick = { vm.retryStartup() }) { Text("Retry") }
                }
            }
        }
        if (!ready) {
            val st = engineState as? EngineState.Loading
            val label = when {
                st != null && st.steps > 0 -> "Waking up · step ${st.step} of ${st.steps}: ${st.what}" +
                    if (st.progress >= 0f) " · ${(st.progress * 100).toInt()}%" else ""
                st != null -> st.what
                engineState is EngineState.Error -> "PocketMind's brain did not start."
                else -> "Checking PocketMind's brain…"
            }
            Text(label, style = MaterialTheme.typography.bodySmall)
            if (engineState !is EngineState.Error) {
                if (st != null && st.progress >= 0f) LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun MessageBubble(m: ChatMessage) {
    if (m.role == "chart") { ChartCard(m.raw); return }
    val isUser = m.role == "user"
    val isTool = m.role == "tool" || m.role == "toolview"
    var showThought by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = when {
                isUser -> MaterialTheme.colorScheme.primaryContainer
                isTool -> MaterialTheme.colorScheme.tertiaryContainer
                else -> MaterialTheme.colorScheme.surfaceVariant
            },
            modifier = Modifier.widthIn(max = 320.dp)
        ) {
            Column(Modifier.padding(10.dp)) {
                m.thought?.let { t ->
                    Text(if (showThought) "Hide thinking" else "Show thinking", style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.clickable { showThought = !showThought })
                    if (showThought) Text(t, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    if (isTool) "🔧 ${m.text}" else m.text.ifEmpty { "…" },
                    fontFamily = if (isTool) FontFamily.Monospace else FontFamily.Default,
                    fontSize = if (isTool) 12.sp else 15.sp
                )
            }
        }
    }
}

// ------------------------------------------------------------------ First-launch setup

@Composable
fun BrainSetupScreen(state: BrainSetup, onRetry: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("PocketMind", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(24.dp))
        when (state) {
            is BrainSetup.Copying -> {
                Text("Setting up PocketMind's brain…", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(16.dp))
                LinearProgressIndicator(progress = { state.fraction }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text("${Formatter.formatFileSize(context, state.bytes)} / ${Formatter.formatFileSize(context, state.total)}", style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.height(16.dp))
                Text("This happens once, on first launch. Nothing is downloaded: the brain ships inside the app.", style = MaterialTheme.typography.bodySmall)
            }
            is BrainSetup.Failed -> {
                Text(if (state.lowStorage) "Not enough storage" else "Setup didn't finish", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                Text(state.message, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(20.dp))
                Button(onClick = onRetry) { Text("Try again") }
            }
            else -> CircularProgressIndicator()
        }
    }
}

// ------------------------------------------------------------------ Settings

private enum class Section(val title: String, val subtitle: String) {
    Brain("Brain", "Threads, context, thinking, custom model"),
    Memory("Memory", "What PocketMind remembers, documents, encrypted export"),
    Connectors("Connectors", "Add MCP connectors to other services"),
    Files("Files", "Download a file safely, index a folder for search"),
    Voice("Voice", "Speech-to-text on the phone; spoken replies coming"),
    Device("Device", "This phone and how PocketMind is tuned for it"),
    Developer("Developer info", "Working memory, speed, model, cache, sources, logs"),
    About("About", "Licences and privacy"),
}

@Composable
fun SettingsScreen(vm: MainViewModel) {
    var section by remember { mutableStateOf<Section?>(null) }
    BackHandler { if (section != null) section = null else vm.screen.value = Screen.Chat }
    when (section) {
        null -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(8.dp)) {
            items(Section.values().toList()) { s ->
                ListItem(headlineContent = { Text(s.title) }, supportingContent = { Text(s.subtitle) },
                    modifier = Modifier.clickable { section = s })
                HorizontalDivider()
            }
        }
        Section.Brain -> BrainSettings(vm)
        Section.Memory -> MemorySettings(vm)
        Section.Connectors -> ConnectorSettings(vm)
        Section.Files -> FileSettings(vm)
        Section.Voice -> VoiceSettings(vm.stt.bundled())
        Section.Device -> DeviceSettings(vm)
        Section.Developer -> DeveloperInfo(vm)
        Section.About -> AboutSettings()
    }
}

@Composable
private fun BrainSettings(vm: MainViewModel) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importCustomModel(it) } }
    var threads by remember { mutableIntStateOf(vm.settings.threads) }
    var nCtx by remember { mutableIntStateOf(vm.settings.nCtx.coerceAtLeast(RuntimeTuning.MIN_CTX)) }
    var thinking by remember { mutableStateOf(vm.settings.thinking) }
    var spec by remember { mutableStateOf(vm.settings.draftMax > 0) }
    var verify by remember { mutableStateOf(vm.settings.verifyAnswers) }
    var useCustom by remember { mutableStateOf(vm.settings.useCustomModel) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Built into the app and runs entirely on this phone. Tuned automatically for this device.", style = MaterialTheme.typography.bodySmall)
            Text("Threads: $threads")
            Slider(value = threads.toFloat(), onValueChange = { threads = it.toInt(); vm.setThreads(threads) }, valueRange = 1f..8f, steps = 6)
            Text("Working memory (context): ${nCtx / 1024}k tokens")
            Slider(value = nCtx.toFloat(), onValueChange = { nCtx = (it.toInt() / 1024) * 1024; vm.setContext(nCtx) }, valueRange = 8192f..32768f, steps = 23)
        }
        item { Toggle("Think before every answer", "Slower, better on hard problems. Off: only when you tap Think or ask.", thinking) { thinking = it; vm.settings.thinking = it } }
        item { Toggle("Speculative decoding", "Faster replies by reusing text patterns (n-gram lookup). Applies after Apply.", spec) { spec = it; vm.settings.draftMax = if (it) 4 else 0 } }
        item { Toggle("Double-check sourced answers", "Off by default: one extra verification pass after lookups (slower answers; skipped on light phones, when hot or on low battery).", verify) { verify = it; vm.settings.verifyAnswers = it } }
        item {
            Toggle("Two-brain mode (coming later)", "Uses a small 0.8B brain for quick turns. Not bundled yet: it would push the APK past GitHub's 2 GB limit; it will arrive as a brain pack.", false, enabled = false) {}
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.useDeviceTuning(); threads = vm.settings.threads; nCtx = vm.settings.nCtx }) { Text("Use device tuning") }
                Button(onClick = { vm.reloadModel() }) { Text("Apply") }
            }
        }
        item {
            HorizontalDivider()
            Toggle("Use a custom .gguf file", "Advanced. Must use the ChatML template (Qwen family). Vision only with the built-in brain.", useCustom) { useCustom = it; vm.setUseCustomModel(it) }
        }
        if (useCustom) {
            item { OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("Import a local .gguf file") } }
            items(vm.customModels) { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val active = vm.settings.customModelPath == f.absolutePath
                    Text("${f.name} (${Formatter.formatFileSize(context, f.length())})" + if (active) " · active" else "", Modifier.weight(1f))
                    TextButton(onClick = { vm.selectCustomModel(f) }) { Text("Use") }
                    TextButton(onClick = { vm.deleteCustomModel(f) }) { Text("Delete") }
                }
            }
        }
    }
}

@Composable
private fun Toggle(title: String, sub: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(sub, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun MemorySettings(vm: MainViewModel) {
    var query by remember { mutableStateOf("") }
    var newText by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<String?>(null) }
    var editText by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val shown = remember(query, vm.memories.toList()) { vm.searchMemories(query) }
    val docPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { it?.let { u -> vm.importDocument(u) } }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { it?.let { u -> vm.exportMemory(u, password) } }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { u -> vm.importMemory(u, password) } }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("Saved on this phone only, encrypted with a key in Android's Keystore.", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(top = 8.dp), placeholder = { Text("Search") }, singleLine = true)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(newText, { newText = it }, Modifier.weight(1f), placeholder = { Text("Add a memory") })
            TextButton(onClick = { vm.addMemory(newText, "general"); newText = "" }) { Text("Save") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { docPicker.launch("text/*") }) { Text("Add document") }
            OutlinedTextField(password, { password = it }, Modifier.weight(1f), placeholder = { Text("Export password") },
                singleLine = true, visualTransformation = PasswordVisualTransformation())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { if (password.length >= 8) exporter.launch("pocketmind-memory.pmx") else vm.notice.value = "Use a password of 8+ characters" }) { Text("Export (encrypted)") }
            TextButton(onClick = { if (password.isNotEmpty()) importer.launch(arrayOf("*/*")) else vm.notice.value = "Enter the export's password first" }) { Text("Import") }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(shown, key = { it.id }) { m ->
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)).padding(8.dp)) {
                    if (editing == m.id) {
                        OutlinedTextField(editText, { editText = it }, Modifier.fillMaxWidth())
                        Row {
                            TextButton(onClick = { vm.updateMemory(m.id, editText); editing = null }) { Text("Update") }
                            TextButton(onClick = { editing = null }) { Text("Cancel") }
                        }
                    } else {
                        Text((if (m.importance >= 3) "!! " else if (m.importance == 2) "! " else "") + (if (m.assumption) "ASSUMPTION: " else "") + m.text)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${m.category} · ${m.source} · [${m.id}]", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                            TextButton(onClick = { editing = m.id; editText = m.text }) { Text("Edit") }
                            TextButton(onClick = { vm.forgetMemory(m.id) }) { Text("Forget") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectorSettings(vm: MainViewModel) {
    var q by remember { mutableStateOf("") }
    var tokenFor by remember { mutableStateOf<String?>(null) }
    var token by remember { mutableStateOf("") }
    val connected by vm.connectors.list.collectAsState()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("Connectors let PocketMind use other services through the Model Context Protocol (MCP). No AI API keys are involved; " +
                "some services need your own account token.", style = MaterialTheme.typography.bodySmall)
        }
        if (connected.isNotEmpty()) item { Text("Connected", style = MaterialTheme.typography.titleMedium) }
        items(connected, key = { it.id }) { c ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(c.title, fontWeight = FontWeight.SemiBold)
                            Text("${c.status} · ${c.tools.size} tools", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = c.enabled, onCheckedChange = { vm.setConnectorEnabled(c.id, it) })
                    }
                    Row {
                        TextButton(onClick = { tokenFor = c.id; token = "" }) { Text("Sign in with token") }
                        TextButton(onClick = { vm.removeConnector(c.id) }) { Text("Remove") }
                    }
                    if (tokenFor == c.id) {
                        OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), placeholder = { Text("Access token for ${c.title}") },
                            singleLine = true, visualTransformation = PasswordVisualTransformation())
                        TextButton(onClick = { vm.setConnectorToken(c.id, token); tokenFor = null }) { Text("Save token") }
                    }
                }
            }
        }
        item {
            Text("Find connectors", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(q, { q = it }, Modifier.weight(1f), placeholder = { Text("Search the MCP Registry") }, singleLine = true)
                IconButton(onClick = { vm.searchRegistry(q) }) { Icon(Icons.Default.Search, "Search") }
            }
            if (vm.registryBusy.value) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        items(vm.registryResults, key = { it.name }) { s ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(s.title, fontWeight = FontWeight.SemiBold)
                    Text(s.description, style = MaterialTheme.typography.bodySmall, maxLines = 3)
                    Text(s.name + (s.bestRemote?.let { " · ${it.type}" } ?: ""), style = MaterialTheme.typography.labelSmall)
                    when {
                        s.desktopOnly -> Text("Desktop-only (runs as a local program); can't run on Android", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                        s.bestRemote == null -> Text("No remote endpoint published", style = MaterialTheme.typography.labelMedium)
                        connected.any { it.registryName == s.name } -> Text("Connected", style = MaterialTheme.typography.labelMedium)
                        else -> TextButton(onClick = { vm.connect(s, null) }) { Text("Connect") }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceSettings(vm: MainViewModel) {
    val context = LocalContext.current
    val p = vm.device.value
    val rec = vm.tuning.value
    val s = remember { DeviceState.read(context) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (p == null) { CircularProgressIndicator(); return@Column }
        Spec("Phone", "${p.manufacturer} ${p.model}")
        Spec("Android", "${p.androidVersion} (API ${p.sdkInt})")
        Spec("RAM", "${Formatter.formatFileSize(context, p.totalRamBytes)} total · ${Formatter.formatFileSize(context, s.availRamBytes)} available")
        Spec("CPU", "${p.cpuCores} cores · ${p.bigCores} performance cores")
        Spec("GPU", "${p.gpuRenderer} (${p.gpuVendor})")
        Spec("Storage", "${Formatter.formatFileSize(context, s.freeStorageBytes)} free")
        Spec("Battery", "${s.batteryPct}%" + if (s.charging) " · charging" else "")
        Spec("Heat", s.thermalName)
        Spec("Network", s.network)
        HorizontalDivider()
        if (rec != null) {
            Text("How PocketMind runs here", style = MaterialTheme.typography.titleMedium)
            Text(rec.reason)
            Text("Hot phone or battery under 20%: fewer threads, no thinking unless asked, fewer video frames.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { vm.useDeviceTuning(); vm.reloadModel() }) { Text("Use device tuning") }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeveloperInfo(vm: MainViewModel) {
    val context = LocalContext.current
    val used = vm.contextUsed.value
    val total = vm.settings.nCtx
    var exact by remember { mutableStateOf(false) }
    val pct = if (total > 0) used * 100 / total else 0
    val files = remember { vm.brain.files() }
    val health = remember { vm.router.allHealth() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Working memory $pct%", fontWeight = FontWeight.SemiBold,
            modifier = Modifier.combinedClickable(onClick = { exact = !exact }, onLongClick = { exact = !exact }))
        Text(if (exact) "$used of $total tokens in the context window" else "Tap or long-press for exact token counts", style = MaterialTheme.typography.bodySmall)
        LinearProgressIndicator(progress = { (pct / 100f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        Spec("Speed", "%.1f tokens/s decode (last reply)".format(vm.tokensPerSec.value) +
            vm.engine.lastPerf.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty())
        Spec("Threads", "${vm.settings.threads} · batch ${vm.settings.nBatch}")
        Spec("Model", "${files.model.name} — Qwen3.5-2B Q4_K_M (${Formatter.formatFileSize(context, files.model.length())})")
        Spec("Vision", files.mmproj?.let { "${it.name} — mmproj Q8_0 (${Formatter.formatFileSize(context, it.length())}) · ${if (vm.engine.visionReady) "on" else "loads in the background / on first image"}" } ?: "missing")
        Spec("Embedder", files.embedder?.let { "${it.name} — bge-small-en-v1.5 Q8_0 · ${if (vm.engine.embedderReady) "on" else "off"}" } ?: "missing")
        Spec("KV cache", "${if (vm.settings.kvQuant) "q8_0" else "f16"} · flash attention · persona state saved on disk + kept in RAM" +
            (vm.engine.activeConfig?.let { if (it.nCtx != vm.settings.nCtx) " · running at ${it.nCtx} context (low memory fallback)" else "" } ?: ""))
        Spec("Speculation", if (vm.settings.draftMax > 0) "n-gram, ${vm.settings.draftMax} draft tokens" else "off")
        Spec("Thinking", "budget ${vm.settings.thinkBudget} tokens; ${if (vm.settings.thinking) "always" else "on request"}")
        Spec("RAG", runCatching { PmDb.version() }.getOrDefault("unavailable"))
        Spec("Knowledge", "${vm.router.catalog.size} catalog entries (${vm.router.catalog.count { it.queryable }} queryable); " +
            "${health.count { it.disabledUntil > System.currentTimeMillis() }} paused after failures")
        Spec("Startup", vm.engine.lastLoadReport.ifBlank { "not finished yet" })
        if (vm.engine.systemInfo.isNotBlank()) Spec("llama.cpp", vm.engine.systemInfo)
        HorizontalDivider()
        Text("Source health (ok / failed)", style = MaterialTheme.typography.titleSmall)
        health.filter { it.ok + it.fail > 0 }.forEach { h ->
            Text("${h.id}: ${h.ok} / ${h.fail}" + if (h.disabledUntil > System.currentTimeMillis()) " · paused" else "", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
        TextButton(onClick = { vm.router.resetHealth() }) { Text("Reset source health") }
        HorizontalDivider()
        Text("Log", style = MaterialTheme.typography.titleSmall)
        vm.log.all().takeLast(80).reversed().forEach { Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
    }
}

@Composable
private fun AboutSettings() {
    val context = LocalContext.current
    var showLicense by remember { mutableStateOf(false) }
    val versionName = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "" }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("PocketMind $versionName", fontWeight = FontWeight.Medium)
        Text("PocketMind uses no credits and no API keys: its brain runs fully on this phone.", fontWeight = FontWeight.Medium)
        Text(
            "Built-in brain: Qwen3.5-2B (Q4_K_M GGUF) with its vision projector (Q8_0 GGUF), by the Qwen team, Alibaba Cloud, Apache License 2.0. " +
                "Embedder: bge-small-en-v1.5 (BAAI, MIT). Inference: llama.cpp (MIT). Local search: SQLite (public domain) and sqlite-vec (MIT/Apache-2.0). " +
                "PocketMind's own code is MIT licensed. Full notices: THIRD_PARTY_NOTICES.md at github.com/batjoe347-code/PocketMind.",
            style = MaterialTheme.typography.bodySmall
        )
        Text("Online lookups (PocketMind Knowledge, connectors) only happen when the brain decides it needs them; they send just the search words to that public source.",
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { showLicense = true }) { Text("View Qwen3.5 licence (Apache-2.0)") }
    }
    if (showLicense) {
        val text = remember {
            runCatching { context.assets.open("licenses/Qwen3.5-LICENSE.txt").bufferedReader().use { it.readText() } }
                .getOrDefault("Apache License 2.0: https://www.apache.org/licenses/LICENSE-2.0")
        }
        AlertDialog(
            onDismissRequest = { showLicense = false },
            confirmButton = { TextButton(onClick = { showLicense = false }) { Text("Close") } },
            title = { Text("Qwen3.5 licence") },
            text = { Text(text, Modifier.verticalScroll(rememberScrollState()), fontSize = 11.sp) }
        )
    }
}

@Composable
private fun Spec(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, Modifier.width(110.dp), fontWeight = FontWeight.Medium)
        Text(value, Modifier.weight(1f))
    }
}
