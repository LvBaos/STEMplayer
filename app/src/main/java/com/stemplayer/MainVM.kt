package com.stemplayer

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.*
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainVM(app: Application) : AndroidViewModel(app) {
    private val ctx: Application get() = getApplication()
    private val dao = AppDb.get(app).dao()
    val prefs = Prefs(app)
    val models = ModelRegistry.all(app)

    val folders = dao.folders().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val tracks = dao.tracks().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val queue = dao.queue().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val selected = mutableStateListOf<String>()
    var modelId by mutableStateOf(prefs.modelId)
    var chargeMode by mutableStateOf(prefs.chargeMode)
    var provider by mutableStateOf(prefs.provider)
    val progress = mutableStateMapOf<String, Float>()
    var installedTick by mutableIntStateOf(0)
    var scanning by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)

    // Player
    val player = StemPlayer()
    var current by mutableStateOf<TrackEntity?>(null)
    var stemNames by mutableStateOf<List<String>>(emptyList())
    val gains = mutableStateListOf<Float>()
    var playing by mutableStateOf(false)
    var posMs by mutableLongStateOf(0L)
    var durMs by mutableLongStateOf(0L)

    init {
        viewModelScope.launch {
            while (true) {
                delay(250)
                if (current != null) { posMs = player.framePos * 1000 / StemPlayer.SR; playing = player.isPlaying }
            }
        }
    }

    // ---- Thư viện ----
    fun addFolder(uri: Uri) = viewModelScope.launch {
        try { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        catch (e: Exception) { }
        val name = DocumentFile.fromTreeUri(ctx, uri)?.name ?: "Folder"
        dao.upsertFolder(FolderEntity(uri.toString(), name))
        scan(uri.toString())
    }

    private suspend fun scan(folderUri: String) {
        scanning = true
        try {
            val list = withContext(Dispatchers.IO) { Scanner.scan(ctx, Uri.parse(folderUri)) }
            list.chunked(500).forEach { dao.insertTracks(it) }
            message = "Tìm thấy ${list.size} bài"
        } catch (e: Exception) { message = "Lỗi quét: ${e.message}" }
        finally { scanning = false }
    }

    fun rescan(f: FolderEntity) = viewModelScope.launch { scan(f.uri) }

    fun removeFolder(f: FolderEntity) = viewModelScope.launch {
        dao.deleteTracksOf(f.uri); dao.deleteFolder(f.uri)
        try { ctx.contentResolver.releasePersistableUriPermission(Uri.parse(f.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        catch (e: Exception) { }
    }

    fun toggle(uri: String) { if (!selected.remove(uri)) selected.add(uri) }
    fun clearSel() = selected.clear()
    fun selectFolder(folderUri: String?) {
        tracks.value.filter { folderUri == null || it.folderUri == folderUri }
            .forEach { if (it.uri !in selected) selected.add(it.uri) }
    }

    fun queueSelected() = viewModelScope.launch {
        val m = models.firstOrNull { it.id == modelId } ?: return@launch
        if (!ModelManager.installed(ctx, m)) {
            message = "Model \"${m.name}\" chưa được cài. Vào Cài đặt để tải hoặc nhập file .onnx."
            return@launch
        }
        val n = selected.size
        selected.toList().chunked(500).forEach { dao.enqueue(it, m.id) }
        selected.clear()
        Scheduler.schedule(ctx, false)
        message = "Đã thêm $n bài. Sẽ chạy theo điều kiện trong Cài đặt."
    }

    // ---- Hàng đợi ----
    fun pauseQueue() { WorkManager.getInstance(ctx).cancelUniqueWork(Scheduler.NAME) }
    fun resumeQueue() = viewModelScope.launch { dao.requeueInterrupted(); Scheduler.schedule(ctx, true) }
    fun cancelQueue() { pauseQueue(); viewModelScope.launch { dao.clearQueue() } }

    // ---- Cài đặt / model ----
    fun chooseModel(id: String) { modelId = id; prefs.modelId = id }
    fun setCharge(mode: String) {
        chargeMode = mode; prefs.chargeMode = mode
        viewModelScope.launch { if (queue.value.isNotEmpty()) Scheduler.schedule(ctx, true) }
    }
    fun chooseProvider(p: String) { provider = p; prefs.provider = p }

    fun download(m: StemModel) {
        if (m.url.isBlank()) { message = "Chưa có URL cho model này trong assets/models.json — dùng \"Nhập .onnx\"."; return }
        viewModelScope.launch {
            progress[m.id] = 0f
            try { ModelManager.download(ctx, m) { progress[m.id] = it }; message = "Đã tải ${m.name}" }
            catch (e: Exception) { message = "Tải lỗi: ${e.message}" }
            finally { progress.remove(m.id); installedTick++ }
        }
    }

    fun importModel(m: StemModel, uri: Uri) = viewModelScope.launch {
        try { ModelManager.importFrom(ctx, m, uri); message = "Đã nhập ${m.name}" }
        catch (e: Exception) { message = "Nhập lỗi: ${e.message}" }
        installedTick++
    }

    fun deleteModel(m: StemModel) { ModelManager.delete(ctx, m); installedTick++ }

    fun clearCache() = viewModelScope.launch {
        pauseQueue(); stop()
        withContext(Dispatchers.IO) { StemStore.root(ctx).deleteRecursively() }
        dao.clearQueue(); dao.resetFinished()
        message = "Đã xoá cache stem"
    }

    // ---- Player ----
    fun play(t: TrackEntity) {
        val m = models.firstOrNull { it.id == t.modelId }
        if (m == null || t.status != "DONE") { message = "Bài này chưa được tách stem"; return }
        val dir = File(StemStore.trackDir(ctx, t.uri), m.id)
        if (!StemStore.hasStems(dir, m.stems)) { message = "Thiếu file stem — hãy xử lý lại"; return }
        try {
            player.load(dir, m.stems)
            current = t; stemNames = m.stems
            gains.clear(); gains.addAll(List(m.stems.size) { 1f })
            durMs = player.totalFrames * 1000 / StemPlayer.SR; posMs = 0
            player.play(); playing = true
        } catch (e: Exception) { message = "Lỗi phát: ${e.message}" }
    }

    fun togglePlay() { if (playing) player.pause() else player.play(); playing = !playing }
    fun seek(ms: Long) { player.seekToFrame(ms * StemPlayer.SR / 1000); posMs = ms }
    fun setGain(i: Int, g: Float) { gains[i] = g; player.gains[i] = g }
    fun karaoke() { val i = stemNames.indexOf("vocals"); if (i >= 0) setGain(i, 0f) }
    fun resetGains() { for (i in gains.indices) setGain(i, 1f) }
    private fun stop() { player.release(); current = null; playing = false }

    override fun onCleared() { player.release() }
}
