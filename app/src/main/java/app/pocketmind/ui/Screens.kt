package app.pocketmind.ui

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pocketmind.chat.MainViewModel
import app.pocketmind.chat.Screen
import app.pocketmind.llm.EngineState
import app.pocketmind.models.BrainSetup
import app.pocketmind.models.RuntimeTuning

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PocketMindRoot(vm: MainViewModel) {
    val screen by vm.screen
    val engineState by vm.engineStateFlow.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val notice by vm.notice
    LaunchedEffect(notice) {
        notice?.let { snackbar.showSnackbar(it); vm.notice.value = null }
    }
    val setup by vm.brainState.collectAsState()
    if (setup is BrainSetup.Copying || setup is BrainSetup.Failed) {
        BrainSetupScreen(setup, onRetry = { vm.retrySetup() })
        return
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("PocketMind", fontWeight = FontWeight.SemiBold)
                        Text(statusLine(engineState), style = MaterialTheme.typography.labelSmall)
                    }
                },
                actions = {
                    if (screen == Screen.Chat) IconButton(onClick = { vm.newConversation() }) { Icon(Icons.Default.Add, "New chat") }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                listOf(
                    Triple(Screen.Chat, Icons.Default.Home, "Chat"),
                    Triple(Screen.Device, Icons.Default.Info, "Device"),
                    Triple(Screen.Sources, Icons.Default.Search, "Sources"),
                    Triple(Screen.Memory, Icons.Default.Star, "Memory"),
                    Triple(Screen.Settings, Icons.Default.Settings, "Settings"),
                ).forEach { (s, icon, label) ->
                    NavigationBarItem(selected = screen == s, onClick = { vm.screen.value = s },
                        icon = { Icon(icon, label) }, label = { Text(label, fontSize = 11.sp) })
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (screen) {
                Screen.Chat -> ChatScreen(vm, engineState)
                Screen.Device -> DeviceScreen(vm)
                Screen.Sources -> SourcesScreen(vm)
                Screen.Memory -> MemoryScreen(vm)
                Screen.Settings -> SettingsScreen(vm)
            }
        }
    }
}

private fun statusLine(s: EngineState) = when (s) {
    EngineState.Uninitialized, EngineState.Idle -> "Waking up…"
    is EngineState.Loading -> s.what
    is EngineState.Ready -> "Ready · on-device"
    EngineState.Generating -> "Thinking on-device…"
    is EngineState.Error -> "Error: ${s.message}"
}

// ------------------------------------------------------------------ Chat

@Composable
fun ChatScreen(vm: MainViewModel, engineState: EngineState) {
    var input by remember { mutableStateOf("") }
    var showHistory by remember { mutableStateOf(false) }
    val generating by vm.generating
    val listState = rememberLazyListState()
    LaunchedEffect(vm.messages.size, vm.messages.lastOrNull()?.text?.length) {
        if (vm.messages.isNotEmpty()) listState.scrollToItem(vm.messages.size - 1)
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { showHistory = !showHistory }) { Text(if (showHistory) "Hide history" else "History (${vm.conversations.size})") }
            Spacer(Modifier.weight(1f))
            Text("ctx ${vm.contextUsed.value}/${vm.settings.nCtx}", style = MaterialTheme.typography.labelSmall)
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
                    if (engineState is EngineState.Ready) "Everything runs on this phone. Say hello."
                    else "PocketMind is waking up. Its brain is built in, so nothing needs downloading.",
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = PaddingValues(12.dp)) {
                itemsIndexed(vm.messages) { _, m -> MessageBubble(m.role, m.text) }
            }
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = input, onValueChange = { input = it }, modifier = Modifier.weight(1f),
                placeholder = { Text("Message") }, maxLines = 5)
            Spacer(Modifier.width(8.dp))
            if (generating) {
                FilledIconButton(onClick = { vm.stop() }) { Icon(Icons.Default.Close, "Stop") }
            } else {
                FilledIconButton(onClick = { vm.send(input); input = "" }, enabled = input.isNotBlank()) { Icon(Icons.Default.Send, "Send") }
            }
        }
    }
}

@Composable
private fun MessageBubble(role: String, text: String) {
    val isUser = role == "user"
    val isTool = role == "tool"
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
            Text(
                if (isTool) "🔧 $text" else text.ifEmpty { "…" },
                Modifier.padding(10.dp),
                fontFamily = if (isTool) FontFamily.Monospace else FontFamily.Default,
                fontSize = if (isTool) 12.sp else 15.sp
            )
        }
    }
}

// ------------------------------------------------------------------ First-launch setup

@Composable
fun BrainSetupScreen(state: BrainSetup, onRetry: () -> Unit) {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("PocketMind", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(24.dp))
        when (state) {
            is BrainSetup.Copying -> {
                Text("Setting up PocketMind's brain…", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(16.dp))
                LinearProgressIndicator(progress = { state.fraction }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text(
                    "${Formatter.formatFileSize(context, state.bytes)} / ${Formatter.formatFileSize(context, state.total)}",
                    style = MaterialTheme.typography.labelMedium
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    "This happens once, on first launch. Nothing is downloaded: the brain ships inside the app.",
                    style = MaterialTheme.typography.bodySmall
                )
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

@Composable
fun SettingsScreen(vm: MainViewModel) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importCustomModel(it) } }
    var threads by remember { mutableIntStateOf(vm.settings.threads) }
    var nCtx by remember { mutableIntStateOf(vm.settings.nCtx.coerceAtLeast(RuntimeTuning.MIN_CTX)) }
    var advanced by remember { mutableStateOf(vm.settings.useCustomModel) }
    var useCustom by remember { mutableStateOf(vm.settings.useCustomModel) }
    var showLicense by remember { mutableStateOf(false) }
    val versionName = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("PocketMind's brain", style = MaterialTheme.typography.titleLarge)
            Text("Built into the app and runs entirely on this phone. Tuned automatically for this device.", style = MaterialTheme.typography.bodySmall)
        }
        item {
            Text("Threads: $threads")
            Slider(value = threads.toFloat(), onValueChange = { threads = it.toInt(); vm.setThreads(threads) }, valueRange = 1f..8f, steps = 6)
            Text("Context window: $nCtx tokens (the persona uses ~6k)")
            Slider(value = nCtx.toFloat(), onValueChange = { nCtx = (it.toInt() / 1024) * 1024; vm.setContext(nCtx) }, valueRange = 8192f..32768f, steps = 23)
            Text("Batch size: ${vm.settings.nBatch}", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.useDeviceTuning(); threads = vm.settings.threads; nCtx = vm.settings.nCtx }) { Text("Use device tuning") }
                Button(onClick = { vm.reloadModel() }) { Text("Apply") }
            }
        }
        item {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().clickable { advanced = !advanced }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Advanced", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(if (advanced) "Hide" else "Show", style = MaterialTheme.typography.labelLarge)
            }
        }
        if (advanced) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Use a custom .gguf file", fontWeight = FontWeight.Medium)
                        Text("Off by default. Runs a model file already on your phone instead of the built-in brain.", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = useCustom, onCheckedChange = { useCustom = it; vm.setUseCustomModel(it) })
                }
            }
            if (useCustom) {
                item {
                    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("Import a local .gguf file") }
                }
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
        item {
            HorizontalDivider()
            Text("About", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
            Text("PocketMind $versionName", fontWeight = FontWeight.Medium)
            Text(
                "PocketMind's built-in brain is based on Qwen2.5-1.5B-Instruct (Q4_K_M GGUF) by the Qwen team, Alibaba Cloud, " +
                    "used under the Apache License 2.0. Inference runs with llama.cpp (MIT License). " +
                    "PocketMind's own code is MIT licensed. Full notices: THIRD_PARTY_NOTICES.md at github.com/batjoe347-code/PocketMind.",
                style = MaterialTheme.typography.bodySmall
            )
            TextButton(onClick = { showLicense = true }) { Text("View Qwen2.5 license (Apache-2.0)") }
        }
    }
    if (showLicense) {
        val text = remember {
            runCatching { context.assets.open("licenses/Qwen2.5-LICENSE.txt").bufferedReader().use { it.readText() } }
                .getOrDefault("Apache License 2.0: https://www.apache.org/licenses/LICENSE-2.0")
        }
        AlertDialog(
            onDismissRequest = { showLicense = false },
            confirmButton = { TextButton(onClick = { showLicense = false }) { Text("Close") } },
            title = { Text("Qwen2.5 license") },
            text = { Text(text, Modifier.verticalScroll(rememberScrollState()), fontSize = 11.sp) }
        )
    }
}

// ------------------------------------------------------------------ Device

@Composable
fun DeviceScreen(vm: MainViewModel) {
    val context = LocalContext.current
    val p = vm.device.value
    val rec = vm.tuning.value
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("This device", style = MaterialTheme.typography.titleLarge)
        if (p == null) { CircularProgressIndicator(); return@Column }
        Spec("Phone", "${p.manufacturer} ${p.model}")
        Spec("Android", "${p.androidVersion} (API ${p.sdkInt})")
        Spec("ABI", p.abis.joinToString(", "))
        Spec("RAM", "${Formatter.formatFileSize(context, p.totalRamBytes)} total · ${Formatter.formatFileSize(context, p.availRamBytes)} available")
        Spec("CPU", "${p.cpuCores} cores · ${p.bigCores} performance cores")
        if (p.maxFreqsKHz.isNotEmpty()) Spec("Max clocks", p.maxFreqsKHz.joinToString(" ") { "%.1f".format(it / 1_000_000.0) } + " GHz")
        Spec("GPU", "${p.gpuRenderer} (${p.gpuVendor})")
        Spec("Free storage", "${Formatter.formatFileSize(context, p.freeStorageBytes)} of ${Formatter.formatFileSize(context, p.totalStorageBytes)}")
        if (vm.engine.systemInfo.isNotBlank()) Spec("llama.cpp", vm.engine.systemInfo)
        HorizontalDivider()
        if (rec != null) {
            Text("How PocketMind runs here", style = MaterialTheme.typography.titleMedium)
            Text(rec.reason)
            Text("Threads ${rec.threads} · context ${rec.nCtx} tokens · batch ${rec.nBatch}")
            Text("In use now: threads ${vm.settings.threads} · context ${vm.settings.nCtx} · batch ${vm.settings.nBatch}", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.useDeviceTuning(); vm.reloadModel() }) { Text("Use device tuning") }
                OutlinedButton(onClick = { vm.screen.value = Screen.Settings }) { Text("Adjust") }
            }
        }
        Text("Inference runs on the CPU (arm64 NEON/dotprod/i8mm variants picked at runtime). GPU offload is planned.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Spec(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, Modifier.width(110.dp), fontWeight = FontWeight.Medium)
        Text(value, Modifier.weight(1f))
    }
}

// ------------------------------------------------------------------ Sources

@Composable
fun SourcesScreen(vm: MainViewModel) {
    val enabled by vm.knowledge.enabled.collectAsState()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("Knowledge sources", style = MaterialTheme.typography.titleLarge)
            Text(
                (if (vm.knowledge.http.isOnline()) "Online. " else "Offline: sources are unavailable (cached answers still work). ") +
                    "All are free public APIs with no keys. Answers are cached on the phone.",
                style = MaterialTheme.typography.bodySmall
            )
        }
        items(vm.knowledge.all, key = { it.id }) { s ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.name, fontWeight = FontWeight.SemiBold)
                        Text(s.description, style = MaterialTheme.typography.bodySmall)
                        Text("${s.homepage} · ${s.terms}", style = MaterialTheme.typography.labelSmall)
                    }
                    Switch(checked = s.id in enabled, onCheckedChange = { vm.setSourceEnabled(s.id, it) })
                }
            }
        }
        item { OutlinedButton(onClick = { vm.clearSourceCache() }) { Text("Clear cached answers") } }
    }
}

// ------------------------------------------------------------------ Memory

@Composable
fun MemoryScreen(vm: MainViewModel) {
    var query by remember { mutableStateOf("") }
    var newText by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<String?>(null) }
    var editText by remember { mutableStateOf("") }
    val shown = remember(query, vm.memories.toList()) { vm.searchMemories(query) }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("Memory", style = MaterialTheme.typography.titleLarge)
        Text("Saved on this phone only. PocketMind can search, save, update and forget these.", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(top = 8.dp), placeholder = { Text("Search (BM25)") }, singleLine = true)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(newText, { newText = it }, Modifier.weight(1f), placeholder = { Text("Add a memory") })
            TextButton(onClick = { vm.addMemory(newText, "general"); newText = "" }) { Text("Save") }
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
                        Text((if (m.assumption) "ASSUMPTION: " else "") + m.text)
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
