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
import app.pocketmind.models.ModelCatalog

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
                    Triple(Screen.Models, Icons.Default.List, "Models"),
                    Triple(Screen.Device, Icons.Default.Info, "Device"),
                    Triple(Screen.Sources, Icons.Default.Search, "Sources"),
                    Triple(Screen.Memory, Icons.Default.Star, "Memory"),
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
                Screen.Models -> ModelsScreen(vm)
                Screen.Device -> DeviceScreen(vm)
                Screen.Sources -> SourcesScreen(vm)
                Screen.Memory -> MemoryScreen(vm)
            }
        }
    }
}

private fun statusLine(s: EngineState) = when (s) {
    EngineState.Uninitialized, EngineState.Idle -> "No model loaded"
    is EngineState.Loading -> s.what
    is EngineState.Ready -> "Ready · ${s.modelName}"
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
                    else "Download or import a model in Models to start.",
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

// ------------------------------------------------------------------ Models

@Composable
fun ModelsScreen(vm: MainViewModel) {
    val context = LocalContext.current
    val progress by vm.models.progress.collectAsState()
    val rec = vm.recommendation.value
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importModel(it) } }
    var threads by remember { mutableIntStateOf(vm.settings.threads) }
    var nCtx by remember { mutableIntStateOf(vm.settings.nCtx) }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Models", style = MaterialTheme.typography.titleLarge)
            Text("Downloads resume where they stopped. Files are public GGUF builds from Hugging Face.", style = MaterialTheme.typography.bodySmall)
        }
        items(ModelCatalog.all) { spec ->
            val installed = vm.models.isInstalled(spec)
            val p = progress?.takeIf { it.modelId == spec.id }
            val partial = vm.models.partialBytes(spec)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(spec.displayName, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        if (rec?.model?.id == spec.id) AssistChip(onClick = {}, label = { Text("Recommended") })
                    }
                    Text("${Formatter.formatFileSize(context, spec.approxBytes)} · ${spec.tier.name.lowercase()} tier · ${spec.license}", style = MaterialTheme.typography.bodySmall)
                    if (p != null && !p.done && p.error == null) {
                        LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                        Text("${Formatter.formatFileSize(context, p.bytes)} / ${Formatter.formatFileSize(context, p.total)}", style = MaterialTheme.typography.labelSmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (installed) {
                            Button(onClick = { vm.selectModel(vm.models.fileFor(spec)) }) { Text(if (vm.settings.modelPath == vm.models.fileFor(spec).absolutePath) "Reload" else "Use") }
                            OutlinedButton(onClick = { vm.deleteModel(vm.models.fileFor(spec)) }) { Text("Delete") }
                        } else if (p != null && !p.done && p.error == null) {
                            OutlinedButton(onClick = { vm.cancelDownload() }) { Text("Pause") }
                        } else {
                            Button(onClick = { vm.download(spec) }) { Text(if (partial > 0) "Resume (${Formatter.formatFileSize(context, partial)})" else "Download") }
                        }
                    }
                }
            }
        }
        item {
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("Import a local .gguf file") }
        }
        val catalogNames = ModelCatalog.all.map { it.fileName }.toSet()
        val others = vm.installed.filter { it.name !in catalogNames }
        if (others.isNotEmpty()) {
            item { Text("Imported models", style = MaterialTheme.typography.titleMedium) }
            items(others) { f ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${f.name} (${Formatter.formatFileSize(context, f.length())})", Modifier.weight(1f))
                    TextButton(onClick = { vm.selectModel(f) }) { Text("Use") }
                    TextButton(onClick = { vm.deleteModel(f) }) { Text("Delete") }
                }
            }
        }
        item {
            HorizontalDivider()
            Text("Runtime", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
            Text("Threads: $threads")
            Slider(value = threads.toFloat(), onValueChange = { threads = it.toInt(); vm.setThreads(threads) }, valueRange = 1f..8f, steps = 6)
            Text("Context window: $nCtx tokens (the persona uses ~6k)")
            Slider(value = nCtx.toFloat(), onValueChange = { nCtx = (it.toInt() / 1024) * 1024; vm.setContext(nCtx) }, valueRange = 8192f..32768f, steps = 23)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.useRecommended(); threads = vm.settings.threads; nCtx = vm.settings.nCtx }) { Text("Use recommended") }
                Button(onClick = { vm.reloadModel() }) { Text("Reload model") }
            }
        }
    }
}

// ------------------------------------------------------------------ Device

@Composable
fun DeviceScreen(vm: MainViewModel) {
    val context = LocalContext.current
    val p = vm.device.value
    val rec = vm.recommendation.value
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
            Text("Recommendation", style = MaterialTheme.typography.titleMedium)
            Text(rec.model.displayName, fontWeight = FontWeight.SemiBold)
            Text(rec.reason)
            Text("Threads ${rec.threads} · context ${rec.nCtx} tokens")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.useRecommended(); vm.screen.value = Screen.Models }) { Text("Get this model") }
                OutlinedButton(onClick = { vm.screen.value = Screen.Models }) { Text("Choose another") }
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
