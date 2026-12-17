package com.stemplayer

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun Studio(vm: MainVM, openMixer: () -> Unit) {
    val done by vm.done.collectAsStateWithLifecycle()
    var pending by remember { mutableStateOf<TrackEntity?>(null) }
    var delTarget by remember { mutableStateOf<TrackEntity?>(null) }

    val projOut = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { u ->
        val t = pending; if (u != null && t != null) vm.exportProject(t, u)
    }
    val mixOut = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/x-wav")) { u ->
        val t = pending; if (u != null && t != null) vm.exportMix(t, u)
    }
    val stemsOut = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        val t = pending; if (u != null && t != null) vm.exportStems(t, u)
    }
    val projIn = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us ->
        if (us.isNotEmpty()) vm.importProjects(us)
    }
    val stemsIn = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us ->
        vm.pickStems(us)
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { projIn.launch(arrayOf("*/*")) }) { Text("📥 Nhập project") }
            OutlinedButton(onClick = { stemsIn.launch(arrayOf("*/*")) }) { Text("📥 Nhập stem rời") }
        }
        if (vm.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (done.isEmpty()) {
            Text(
                "Chưa có bài nào. Tách stem trong Thư viện, hoặc nhập file .stemproj / stem rời (WAV, FLAC, MP3...).",
                Modifier.padding(16.dp),
            )
        }
        LazyColumn(Modifier.weight(1f)) {
            items(done, key = { it.uri }) { t ->
                var menu by remember { mutableStateOf(false) }
                val n = t.stemList?.split(",")?.size ?: 0
                val play = { vm.play(t); openMixer() }
                Row(
                    Modifier.fillMaxWidth().clickable(onClick = play).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "$n stem · ${t.modelId ?: "nhập"}" + if (t.folderUri == IMPORTED) " · đã nhập" else "",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                    TextButton(onClick = play) { Text("▶") }
                    Box {
                        TextButton(onClick = { menu = true }) { Text("⋮") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Xuất project (.stemproj)") }, onClick = {
                                menu = false; pending = t; projOut.launch("${Project.safeName(t.title)}.${Project.EXT}")
                            })
                            DropdownMenuItem(text = { Text("Xuất stem rời (WAV)") }, onClick = {
                                menu = false; pending = t; stemsOut.launch(null)
                            })
                            DropdownMenuItem(text = { Text("Xuất bản mix (theo slider)") }, onClick = {
                                menu = false; pending = t; mixOut.launch("${Project.safeName(t.title)} (mix).wav")
                            })
                            DropdownMenuItem(text = { Text("Tách lại bằng model đang chọn") }, onClick = {
                                menu = false; vm.reprocess(t)
                            })
                            DropdownMenuItem(text = { Text("Xoá stem") }, onClick = { menu = false; delTarget = t })
                        }
                    }
                }
            }
        }
    }

    delTarget?.let { t ->
        AlertDialog(
            onDismissRequest = { delTarget = null },
            title = { Text("Xoá stem?") },
            text = { Text("Xoá các file stem của \"${t.title}\". Bài nhập từ project sẽ biến mất khỏi Studio.") },
            confirmButton = { TextButton(onClick = { vm.deleteStems(t); delTarget = null }) { Text("Xoá") } },
            dismissButton = { TextButton(onClick = { delTarget = null }) { Text("Huỷ") } },
        )
    }

    vm.pendingStems?.let { p ->
        var title by remember(p) { mutableStateOf(p.title) }
        AlertDialog(
            onDismissRequest = { vm.pendingStems = null },
            title = { Text("Nhập stem rời") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Tên bài") }, singleLine = true)
                    Text("Stem nhận diện: " + p.files.joinToString { it.second })
                }
            },
            confirmButton = { TextButton(onClick = { vm.confirmStems(title) }) { Text("Nhập") } },
            dismissButton = { TextButton(onClick = { vm.pendingStems = null }) { Text("Huỷ") } },
        )
    }
}
