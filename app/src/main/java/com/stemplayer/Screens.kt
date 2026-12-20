package com.stemplayer

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

@Composable
fun App(vm: MainVM) {
    var showCredits by remember { mutableStateOf(false) }
    UpdateDialogs(vm)
    if (showCredits) CreditsScreen(vm) { showCredits = false }
    else MainScaffold(vm) { showCredits = true }
}

@Composable
fun MainScaffold(vm: MainVM, openCredits: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(vm.message) { vm.message?.let { snack.showSnackbar(it); vm.message = null } }
    val tabs = listOf("🎵" to "Thư viện", "🎛" to "Studio", "⏳" to "Hàng đợi", "🎚" to "Mixer", "⚙" to "Cài đặt")

    Scaffold(
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { i, (icon, label) ->
                    NavigationBarItem(
                        selected = tab == i, onClick = { tab = i },
                        icon = { Text(icon) }, label = { Text(label, maxLines = 1) },
                    )
                }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> Library(vm) { tab = 3 }
                1 -> Studio(vm) { tab = 3 }
                2 -> QueueScreen(vm)
                3 -> Mixer(vm)
                else -> SettingsScreen(vm, openCredits)
            }
        }
    }
}

private fun statusText(t: TrackEntity) = when (t.status) {
    "QUEUED" -> "Đang chờ"
    "REMOTE" -> "PC: ${t.error ?: ""}" + if (t.lastChunk in 1..99) " ${t.lastChunk}%" else ""
    "PROCESSING" -> "Đang tách ${t.lastChunk}/${t.totalChunks}"
    "DONE" -> "✓ Đã tách (${t.modelId})"
    "FAILED" -> "Lỗi: ${t.error}"
    else -> "Chưa tách"
}

@Composable
fun Library(vm: MainVM, openMixer: () -> Unit) {
    val folders by vm.folders.collectAsStateWithLifecycle()
    val allTracks by vm.tracks.collectAsStateWithLifecycle()
    val tracks = allTracks.filter { it.folderUri != IMPORTED }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.addFolder(uri)
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f)) {
            item {
                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { picker.launch(null) }) { Text("＋ Thêm folder") }
                    OutlinedButton(onClick = { vm.selectFolder(null) }) { Text("Chọn tất cả") }
                    if (vm.scanning) CircularProgressIndicator(Modifier.size(24.dp))
                }
            }
            items(folders, key = { it.uri }) { f ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("📁 ${f.name}", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { vm.selectFolder(f.uri) }) { Text("Chọn") }
                    TextButton(onClick = { vm.rescan(f) }) { Text("↻") }
                    TextButton(onClick = { vm.removeFolder(f) }) { Text("✕") }
                }
            }
            item { HorizontalDivider(Modifier.padding(vertical = 6.dp)) }
            if (tracks.isEmpty()) item { Text("Chưa có bài nào. Thêm folder nhạc để bắt đầu.", Modifier.padding(16.dp)) }
            items(tracks, key = { it.uri }) { t ->
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { if (t.status == "DONE") { vm.play(t); openMixer() } else vm.toggle(t.uri) }
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = t.uri in vm.selected, onCheckedChange = { vm.toggle(t.uri) })
                    Column(Modifier.weight(1f)) {
                        Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(statusText(t), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary)
                    }
                    if (t.status == "DONE") TextButton(onClick = { vm.play(t); openMixer() }) { Text("▶") }
                }
            }
        }
        if (vm.selected.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.queueSelected() }, modifier = Modifier.weight(1f)) {
                        Text("Xử lý trên máy (${vm.selected.size})")
                    }
                    if (vm.pcHost.isNotBlank()) {
                        OutlinedButton(onClick = { vm.sendSelectedToPc() }, modifier = Modifier.weight(1f)) {
                            Text("Gửi sang PC")
                        }
                    }
                }
                TextButton(onClick = { vm.clearSel() }) { Text("Bỏ chọn") }
            }
        }
    }
}

@Composable
fun QueueScreen(vm: MainVM) {
    val queue by vm.queue.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.resumeQueue() }) { Text("▶ Chạy") }
            OutlinedButton(onClick = { vm.pauseQueue() }) { Text("⏸ Dừng") }
            TextButton(onClick = { vm.cancelQueue() }) { Text("Huỷ hết") }
        }
        val mode = when (vm.chargeMode) {
            "CHARGING" -> "chỉ khi đang sạc"; "CHARGING_IDLE" -> "khi sạc + máy rảnh"; else -> "bất cứ lúc nào"
        }
        Text("Điều kiện chạy: $mode", Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
        if (queue.isEmpty()) Text("Hàng đợi trống.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(queue, key = { it.uri }) { t ->
                Column {
                    Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val p = if (t.totalChunks > 0) t.lastChunk.toFloat() / t.totalChunks else 0f
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                    Text(statusText(t), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private fun fmt(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

@Composable
fun Mixer(vm: MainVM) {
    val t = vm.current
    if (t == null) { Box(Modifier.fillMaxSize(), Alignment.Center) { Text("Chọn một bài đã tách stem trong Thư viện") }; return }
    var drag by remember { mutableStateOf<Float?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(t.title, style = MaterialTheme.typography.titleLarge, maxLines = 2)
        Slider(
            value = drag ?: vm.posMs.toFloat(),
            onValueChange = { drag = it },
            onValueChangeFinished = { drag?.let { vm.seek(it.toLong()) }; drag = null },
            valueRange = 0f..maxOf(vm.durMs, 1L).toFloat(),
        )
        Text("${fmt((drag ?: vm.posMs.toFloat()).toLong())} / ${fmt(vm.durMs)}", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.togglePlay() }) { Text(if (vm.playing) "⏸ Tạm dừng" else "▶ Phát") }
            OutlinedButton(onClick = { vm.karaoke() }) { Text("🎤 Karaoke") }
            TextButton(onClick = { vm.resetGains() }) { Text("Reset") }
        }
        HorizontalDivider()
        vm.stemNames.forEachIndexed { i, name ->
            Text(name.replaceFirstChar { it.uppercase() })
            Slider(value = vm.gains.getOrElse(i) { 1f }, onValueChange = { vm.setGain(i, it) }, valueRange = 0f..1.5f)
        }
        HorizontalDivider()
        Text("Tempo: ${"%.2f".format(vm.tempo)}×")
        Slider(value = vm.tempo, onValueChange = { vm.chooseTempo(it) }, valueRange = 0.5f..1.5f)
        val p = vm.pitch.roundToInt()
        Text("Cao độ: " + (if (p > 0) "+$p" else "$p") + " bán cung")
        Slider(
            value = vm.pitch, onValueChange = { vm.choosePitch(it.roundToInt().toFloat()) },
            valueRange = -6f..6f, steps = 11,
        )
        TextButton(onClick = { vm.resetTempoPitch() }) { Text("Reset tempo & cao độ") }
    }
}

@Composable
private fun Choice(selected: Boolean, label: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick); Text(label)
    }
}

@Composable
fun SettingsScreen(vm: MainVM, openCredits: () -> Unit) {
    val ctx = LocalContext.current
    val uriHandler = LocalUriHandler.current
    var customUrl by remember { mutableStateOf("") }
    val exportAllPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u != null) vm.exportAll(u)
    }
    val importAllPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us ->
        if (us.isNotEmpty()) vm.importProjects(us)
    }
    var importFor by remember { mutableStateOf<StemModel?>(null) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val m = importFor
        if (uri != null && m != null) vm.importModel(m, uri)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Model tách stem", style = MaterialTheme.typography.titleMedium)
        vm.models.forEach { m ->
            val installed = remember(vm.installedTick) { ModelManager.installed(ctx, m) }
            val prog = vm.progress[m.id]
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = vm.modelId == m.id, onClick = { vm.chooseModel(m.id) })
                        Column {
                            Text(m.name, style = MaterialTheme.typography.titleSmall)
                            Text("${m.stems.size} stem · ~${m.sizeMb}MB · " + if (installed) "✓ đã cài" else "chưa cài",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (m.note.isNotBlank()) Text(m.note, style = MaterialTheme.typography.bodySmall)
                    when {
                        prog != null -> LinearProgressIndicator(progress = { prog }, modifier = Modifier.fillMaxWidth())
                        installed -> TextButton(onClick = { vm.deleteModel(m) }) { Text("Xoá model") }
                        else -> Column {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { vm.download(m) }, enabled = m.url.isNotBlank()) { Text("Tải về") }
                                OutlinedButton(onClick = { importFor = m; importer.launch(arrayOf("*/*")) }) { Text("Nhập .onnx") }
                            }
                            if (m.pageUrl.isNotBlank()) {
                                TextButton(onClick = { uriHandler.openUri(m.pageUrl) }) { Text("Mở trang model ↗") }
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("Tải model từ link khác", style = MaterialTheme.typography.titleMedium)
        Text("Dán link trực tiếp tới file .onnx; file sẽ được lưu vào model đang chọn ở trên. " +
            "Số stem của model phải khớp với file.", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(
            value = customUrl, onValueChange = { customUrl = it },
            label = { Text("https://…/model.onnx") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { vm.models.firstOrNull { it.id == vm.modelId }?.let { vm.download(it, customUrl) } },
            enabled = customUrl.isNotBlank() && vm.progress.isEmpty(),
        ) { Text("Tải về model đang chọn") }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("Khi nào xử lý hàng đợi", style = MaterialTheme.typography.titleMedium)
        Choice(vm.chargeMode == "CHARGING", "Chỉ khi đang sạc") { vm.setCharge("CHARGING") }
        Choice(vm.chargeMode == "CHARGING_IDLE", "Sạc + máy rảnh (ban đêm)") { vm.setCharge("CHARGING_IDLE") }
        Choice(vm.chargeMode == "ANY", "Bất cứ lúc nào") { vm.setCharge("ANY") }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("Bộ tăng tốc (ONNX)", style = MaterialTheme.typography.titleMedium)
        Choice(vm.provider == "CPU", "CPU (ổn định nhất)") { vm.chooseProvider("CPU") }
        Choice(vm.provider == "XNNPACK", "XNNPACK (CPU tối ưu)") { vm.chooseProvider("XNNPACK") }
        Choice(vm.provider == "NNAPI", "NNAPI (GPU/NPU, tuỳ máy)") { vm.chooseProvider("NNAPI") }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        OutlinedButton(onClick = { vm.clearCache() }) { Text("Xoá cache stem (giữ bài đã nhập)") }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("Chuyển dữ liệu giữa các bản (debug ↔ release)", style = MaterialTheme.typography.titleMedium)
        Text("Android không cho app này đọc dữ liệu của bản khác. Ở bản cũ: xuất tất cả bài đã tách ra một folder. " +
            "Ở bản mới: nhập các file .stemproj đó. Model ONNX không nằm trong project, hãy tải hoặc nhập lại.",
            style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { exportAllPicker.launch(null) }) { Text("📤 Xuất tất cả") }
            OutlinedButton(onClick = { importAllPicker.launch(arrayOf("*/*")) }) { Text("📥 Nhập nhiều project") }
        }
        if (vm.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("Máy chủ PC (xử lý nhanh hơn)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Mở STEMStudio Desktop trên PC → tab Server → Bật server, rồi nhập địa chỉ và mã hiển thị ở đó. " +
                "Điện thoại và PC phải cùng mạng Wi-Fi.",
            style = MaterialTheme.typography.bodySmall,
        )
        var hostText by remember { mutableStateOf(vm.pcHost) }
        var tokenText by remember { mutableStateOf(vm.pcToken) }
        OutlinedTextField(
            value = hostText, onValueChange = { hostText = it }, singleLine = true,
            label = { Text("Địa chỉ PC, ví dụ 192.168.1.5:8765") }, modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = tokenText, onValueChange = { tokenText = it }, singleLine = true,
            label = { Text("Mã ghép đôi") }, modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { vm.savePcServer(hostText, tokenText); vm.testPc() }) { Text("Lưu & kiểm tra kết nối") }
        if (vm.pcStatus.isNotBlank()) Text(vm.pcStatus, style = MaterialTheme.typography.bodySmall)

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("Cập nhật", style = MaterialTheme.typography.titleMedium)
        Text(
            "Phiên bản hiện tại: ${vm.versionName}" + if (vm.isDebug) " (bản Dev, không tự cập nhật)" else "",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = vm.autoCheck, onCheckedChange = { vm.chooseAutoCheck(it) })
            Spacer(Modifier.width(8.dp))
            Text("Tự kiểm tra khi mở app")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.checkUpdate(false) }, enabled = !vm.isDebug) { Text("Kiểm tra ngay") }
            if (vm.updateInfo != null) {
                OutlinedButton(onClick = { vm.startUpdate() }) { Text("Cập nhật ${vm.updateInfo?.tag}") }
            }
        }
        if (vm.updateStatus.isNotBlank()) Text(vm.updateStatus, style = MaterialTheme.typography.bodySmall)

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        OutlinedButton(onClick = openCredits, modifier = Modifier.fillMaxWidth()) {
            Text("ℹ️ Giới thiệu, bản quyền & credits")
        }
    }
}
