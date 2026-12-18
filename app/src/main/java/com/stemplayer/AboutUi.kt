package com.stemplayer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp

private class Credit(val name: String, val by: String, val license: String, val what: String, val url: String)

private val MODEL_CREDITS = listOf(
    Credit(
        "HT-Demucs (Demucs v4)", "Rouard, Massa, Défossez · Meta AI Research", "MIT",
        "Kiến trúc và trọng số gốc của mô hình tách stem. Bài báo: \"Hybrid Transformers for Music Source Separation\" (ICASSP 2023).",
        "https://github.com/facebookresearch/demucs",
    ),
    Credit(
        "htdemucs-onnx · 4 stem", "StemSplit (StemSplitio)", "MIT",
        "Bản xuất ONNX một file của htdemucs: htdemucs.onnx và htdemucs_fp16weights.onnx.",
        "https://huggingface.co/StemSplitio/htdemucs-onnx",
    ),
    Credit(
        "htdemucs-6s-onnx · 6 stem", "StemSplit (StemSplitio)", "MIT",
        "Bản ONNX của htdemucs_6s, thêm stem guitar và piano.",
        "https://huggingface.co/StemSplitio/htdemucs-6s-onnx",
    ),
    Credit(
        "demucs-onnx", "StemSplit", "xem trên GitHub",
        "Bộ công cụ xuất và chạy Demucs bằng ONNX, dùng để tạo các bản model ở trên.",
        "https://github.com/StemSplit/demucs-onnx",
    ),
)

private val LIB_CREDITS = listOf(
    Credit("ONNX Runtime", "Microsoft", "MIT", "Engine chạy model AI trên Android.", "https://github.com/microsoft/onnxruntime"),
    Credit(
        "Jetpack Compose & AndroidX", "Google", "Apache 2.0",
        "Giao diện (Compose, Material 3), lưu trữ (Room), chạy nền (WorkManager), Activity, Lifecycle, DocumentFile, Core.",
        "https://developer.android.com/jetpack",
    ),
    Credit("Kotlin", "JetBrains", "Apache 2.0", "Ngôn ngữ lập trình của app.", "https://kotlinlang.org"),
    Credit("kotlinx.coroutines", "JetBrains", "Apache 2.0", "Xử lý bất đồng bộ.", "https://github.com/Kotlin/kotlinx.coroutines"),
)

@Composable
private fun CreditCard(c: Credit) {
    val uri = LocalUriHandler.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(c.name, style = MaterialTheme.typography.titleSmall)
            Text(c.by, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            Text("Giấy phép: ${c.license}", style = MaterialTheme.typography.bodySmall)
            Text(c.what, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { uri.openUri(c.url) }) { Text("Mở liên kết ↗") }
        }
    }
}

@Composable
fun CreditsScreen(vm: MainVM, onBack: () -> Unit) {
    var showLicense by remember { mutableStateOf(false) }
    if (showLicense) { LicenseScreen { showLicense = false }; return }
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val uri = LocalUriHandler.current
    Scaffold { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TextButton(onClick = onBack) { Text("‹ Quay lại") }
            Text("STEMStudio", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Phiên bản ${vm.versionName}" + if (vm.isDebug) " (Dev)" else "",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text("Package: ${ctx.packageName}", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { uri.openUri(Updater.REPO_URL) }) { Text("Mã nguồn & bản phát hành trên GitHub ↗") }
            Text(
                "Giấy phép: GNU GPL v3.0. Bạn được dùng, sửa và chia sẻ lại; bản sửa đổi khi phát hành phải giữ cùng " +
                    "giấy phép và kèm mã nguồn (liên kết GitHub ở trên là nơi có mã nguồn).",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = { showLicense = true }) { Text("Đọc toàn văn giấy phép GPL v3.0") }

            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("Model tách stem", style = MaterialTheme.typography.titleMedium)
            MODEL_CREDITS.forEach { CreditCard(it) }

            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("Phần mềm mã nguồn mở", style = MaterialTheme.typography.titleMedium)
            LIB_CREDITS.forEach { CreditCard(it) }

            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("Lưu ý", style = MaterialTheme.typography.titleMedium)
            Text(
                "• Model không được đóng gói sẵn trong app. Chúng được tải từ máy chủ bên thứ ba (Hugging Face) " +
                    "khi bạn yêu cầu, hoặc do bạn tự nhập. Mỗi model có giấy phép riêng ghi trên trang của nó.\n\n" +
                    "• Chất lượng tách stem phụ thuộc vào bài hát và model, không phải lúc nào cũng hoàn hảo.\n\n" +
                    "• Chỉ dùng với nhạc bạn có quyền sử dụng. Stem tách ra từ bản ghi âm vẫn thuộc quyền của chủ sở hữu " +
                    "bản quyền; chia sẻ, đăng tải hoặc làm remix công khai cần được phép của họ.\n\n" +
                    "• Mọi xử lý diễn ra ngay trên máy. App chỉ kết nối mạng để tải model và để kiểm tra, tải bản cập nhật từ GitHub.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
fun UpdateDialogs(vm: MainVM) {
    val u = vm.updateInfo
    if (vm.showUpdate && u != null) {
        AlertDialog(
            onDismissRequest = { vm.showUpdate = false },
            title = { Text("Có bản mới ${u.tag}") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Đang dùng ${vm.versionName} · dung lượng ~${u.sizeBytes / 1_000_000} MB")
                    if (u.notes.isNotBlank()) Text(u.notes.take(800), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { vm.skipThisVersion() }) { Text("Bỏ qua bản này") }
                }
            },
            confirmButton = { TextButton(onClick = { vm.startUpdate() }) { Text("Cập nhật") } },
            dismissButton = { TextButton(onClick = { vm.showUpdate = false }) { Text("Để sau") } },
        )
    }
    vm.updateProgress?.let { p ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Đang tải bản cập nhật…") },
            text = { LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {},
        )
    }
}

@Composable
fun LicenseScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val paras = remember {
        ctx.assets.open("licenses/GPL-3.0.txt").bufferedReader().use { it.readText() }
            .lines().map { it.trim() }.filter { it.isNotEmpty() }
    }
    Scaffold { pad ->
        LazyColumn(
            Modifier.padding(pad).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                TextButton(onClick = onBack) { Text("‹ Quay lại") }
                Text("GNU General Public License v3.0", style = MaterialTheme.typography.titleMedium)
            }
            items(paras) { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
