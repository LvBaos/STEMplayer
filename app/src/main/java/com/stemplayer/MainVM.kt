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

class PendingStems(val files: List<Pair<Uri, String>>, val title: String)

class MainVM(app: Application) : AndroidViewModel(app) {
    private val ctx: Application get() = getApplication()
    private val dao = AppDb.get(app).dao()
    val prefs = Prefs(app)
    val models = ModelRegistry.all(app)

    val folders = dao.folders().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val tracks = dao.tracks().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val queue = dao.queue().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val done = dao.done().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val selected = mutableStateListOf<String>()
    var modelId by mutableStateOf(prefs.modelId)
    var chargeMode by mutableStateOf(prefs.chargeMode)
    var provider by mutableStateOf(prefs.provider)
    val progress = mutableStateMapOf<String, Float>()
    var installedTick by mutableIntStateOf(0)
    var scanning by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    var pendingStems by mutableStateOf<PendingStems?>(null)

    // Cập nhật
    val isDebug = Updater.isDebuggable(app)
    val versionName = Updater.currentVersion(app)
    var updateInfo by mutableStateOf<UpdateInfo?>(null)
    var showUpdate by mutableStateOf(false)
    var updateStatus by mutableStateOf("")
    var updateProgress by mutableStateOf<Float?>(null)
    var autoCheck by mutableStateOf(prefs.autoUpdate)
    private var downloadedApk: File? = null

    // Player
    val player: StemPlayer get() = Playback.player
    var current by mutableStateOf<TrackEntity?>(null)
    var stemNames by mutableStateOf<List<String>>(emptyList())
    val gains = mutableStateListOf<Float>()
    var playing by mutableStateOf(false)
    var posMs by mutableLongStateOf(0L)
    var durMs by mutableLongStateOf(0L)
    var tempo by mutableFloatStateOf(1f)
    var pitch by mutableFloatStateOf(0f)

    // Máy chủ PC
    var pcHost by mutableStateOf(prefs.pcHost)
    var pcToken by mutableStateOf(prefs.pcToken)
    var pcStatus by mutableStateOf("")

    init {
        // Nhạc có thể vẫn đang phát khi Activity bị huỷ rồi mở lại: khôi phục trạng thái giao diện
        Playback.track?.let { t ->
            current = t; stemNames = Playback.stems
            gains.addAll(player.gains.toList())
            durMs = player.totalFrames * 1000 / StemPlayer.SR
            tempo = player.tempo; pitch = player.pitchSemis; playing = player.isPlaying
        }
        if (!isDebug) viewModelScope.launch(Dispatchers.IO) { File(ctx.cacheDir, "update").deleteRecursively() }
        if (!isDebug && prefs.autoUpdate && System.currentTimeMillis() - prefs.lastCheck > 6 * 3600_000L) checkUpdate(true)
        viewModelScope.launch {
            while (true) {
                delay(250)
                if (current != null) { posMs = player.framePos * 1000 / StemPlayer.SR; playing = player.isPlaying }
            }
        }
    }

    private fun io(okMsg: String, block: () -> Unit) = viewModelScope.launch {
        busy = true
        try { withContext(Dispatchers.IO) { block() }; message = okMsg }
        catch (e: Exception) { message = "Lỗi: ${e.message}" }
        finally { busy = false }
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
        tracks.value.filter { it.folderUri != IMPORTED && (folderUri == null || it.folderUri == folderUri) }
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
    fun pauseQueue() { Scheduler.cancelAll(ctx) }
    fun resumeQueue() = viewModelScope.launch {
        dao.requeueInterrupted()
        if (dao.queuedCount() > 0) Scheduler.schedule(ctx, true)
        if (dao.remoteCount() > 0) Scheduler.scheduleRemote(ctx, true)
    }
    fun cancelQueue() { pauseQueue(); viewModelScope.launch { dao.clearQueue() } }

    // ---- Cài đặt / model ----
    fun chooseModel(id: String) { modelId = id; prefs.modelId = id }
    fun setCharge(mode: String) {
        chargeMode = mode; prefs.chargeMode = mode
        viewModelScope.launch { if (queue.value.isNotEmpty()) Scheduler.schedule(ctx, true) }
    }
    fun chooseProvider(p: String) { provider = p; prefs.provider = p }

    fun download(m: StemModel, url: String = m.url) {
        if (url.isBlank()) {
            message = "Model này chưa có link tải. Mở trang model, tải file .onnx rồi bấm \"Nhập .onnx\", hoặc dán link vào ô bên dưới."
            return
        }
        viewModelScope.launch {
            progress[m.id] = 0f
            try { ModelManager.download(ctx, m, url) { progress[m.id] = it }; message = "Đã tải ${m.name}" }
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

    /** Xoá cache của bài tách từ file nhạc; GIỮ lại bài nhập từ project / stem rời. */
    fun clearCache() = viewModelScope.launch {
        pauseQueue()
        if (current?.folderUri != IMPORTED) stop()
        withContext(Dispatchers.IO) {
            StemStore.root(ctx).listFiles()?.filter { !it.name.startsWith("imp_") }?.forEach { it.deleteRecursively() }
        }
        dao.clearQueue(); dao.resetFinished()
        message = "Đã xoá cache stem (bài nhập được giữ lại)"
    }

    // ---- Studio: xuất / nhập ----
    private fun gainsFor(t: TrackEntity): List<Float>? =
        if (current?.uri == t.uri) gains.toList()
        else t.gainList?.split(",")?.mapNotNull { it.toFloatOrNull() }

    fun exportProject(t: TrackEntity, uri: Uri) = io("Đã xuất project \"${t.title}\"") {
        ctx.contentResolver.openOutputStream(uri)!!.use { Project.exportProject(t, gainsFor(t), it) }
    }

    fun exportStems(t: TrackEntity, tree: Uri) = io("Đã xuất stem rời") { Project.exportStems(ctx, t, tree) }

    fun exportMix(t: TrackEntity, uri: Uri) = io("Đã xuất bản mix") {
        ctx.contentResolver.openOutputStream(uri)!!.use { Project.exportMix(t, gainsFor(t), it) }
    }

    fun exportAll(tree: Uri) = io("Đã xuất tất cả project") {
        val root = DocumentFile.fromTreeUri(ctx, tree) ?: error("Không mở được folder")
        for (t in done.value) {
            val f = root.createFile("application/octet-stream", "${Project.safeName(t.title)}.${Project.EXT}") ?: continue
            ctx.contentResolver.openOutputStream(f.uri)!!.use { Project.exportProject(t, gainsFor(t), it) }
        }
    }

    fun importProjects(uris: List<Uri>) = viewModelScope.launch {
        busy = true
        var ok = 0; var firstErr: String? = null; var errs = 0
        for (u in uris) {
            try {
                val t = withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(u)!!.use { Project.importProject(ctx, it) } }
                dao.insertTracks(listOf(t)); ok++
            } catch (e: Exception) { errs++; if (firstErr == null) firstErr = e.message }
        }
        busy = false
        message = "Đã nhập $ok project" + if (errs > 0) " · $errs lỗi: $firstErr" else ""
    }

    fun pickStems(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val used = mutableSetOf<String>()
        val named = uris.map { u ->
            val fn = DocumentFile.fromSingleUri(ctx, u)?.name ?: "stem"
            val base = Project.guessStem(fn)
            var n = base; var k = 2
            while (!used.add(n)) { n = "${base}_$k"; k++ }
            u to n
        }
        val names = uris.map { (DocumentFile.fromSingleUri(ctx, it)?.name ?: "stem").substringBeforeLast('.') }
        var p = names.first()
        for (b in names.drop(1)) p = p.commonPrefixWith(b)
        p = p.trim(' ', '-', '_', '(', '[', '.')
        pendingStems = PendingStems(named, if (p.length >= 2) p else "Imported")
    }

    fun confirmStems(title: String) {
        val p = pendingStems ?: return
        pendingStems = null
        viewModelScope.launch {
            busy = true
            try {
                val t = withContext(Dispatchers.IO) { Project.importStems(ctx, p.files, title.ifBlank { "Imported" }) }
                dao.insertTracks(listOf(t))
                message = "Đã nhập ${p.files.size} stem"
            } catch (e: Exception) { message = "Lỗi nhập stem: ${e.message}" }
            finally { busy = false }
        }
    }

    fun deleteStems(t: TrackEntity) = viewModelScope.launch {
        if (current?.uri == t.uri) stop()
        withContext(Dispatchers.IO) { t.stemDir?.let { File(it).deleteRecursively() } }
        if (t.folderUri == IMPORTED) dao.deleteTrack(t.uri) else dao.forgetStems(t.uri)
        message = "Đã xoá stem của \"${t.title}\""
    }

    fun reprocess(t: TrackEntity) = viewModelScope.launch {
        if (t.folderUri == IMPORTED) { message = "Bài nhập không có file nhạc gốc nên không tách lại được"; return@launch }
        val m = models.firstOrNull { it.id == modelId } ?: return@launch
        if (t.modelId == m.id) { message = "Bài này đã tách bằng ${m.name}. Chọn model khác ở Cài đặt rồi thử lại."; return@launch }
        if (!ModelManager.installed(ctx, m)) { message = "Model ${m.name} chưa được cài"; return@launch }
        dao.enqueue(listOf(t.uri), m.id)
        Scheduler.schedule(ctx, false)
        message = "Đã đưa vào hàng đợi với ${m.name}"
    }

    // ---- Cập nhật ----
    fun checkUpdate(silent: Boolean) = viewModelScope.launch {
        if (isDebug) {
            if (!silent) message = "Bản Dev không tự cập nhật. Hãy dùng bản release."
            return@launch
        }
        updateStatus = "Đang kiểm tra…"
        try {
            val info = Updater.fetchLatest()
            prefs.lastCheck = System.currentTimeMillis()
            if (Updater.newer(info.version, versionName)) {
                updateInfo = info
                updateStatus = "Có bản mới ${info.tag}"
                if (!silent || prefs.skippedTag != info.tag) showUpdate = true
            } else {
                updateInfo = null
                updateStatus = "Đang dùng bản mới nhất ($versionName)"
            }
        } catch (e: Exception) {
            updateStatus = "Không kiểm tra được: ${e.message}"
            if (!silent) message = updateStatus
        }
    }

    fun startUpdate() {
        val info = updateInfo ?: return
        showUpdate = false
        viewModelScope.launch {
            updateProgress = 0f
            try {
                val cached = downloadedApk?.takeIf { it.exists() && it.name.contains(info.version) }
                val f = cached ?: Updater.download(ctx, info) { updateProgress = it }.also { downloadedApk = it }
                updateProgress = null
                if (!Updater.install(ctx, f)) {
                    message = "Hãy bật \"Cho phép cài ứng dụng\" cho STEMStudio, quay lại và bấm Cập nhật lần nữa."
                }
            } catch (e: Exception) {
                updateProgress = null
                message = "Tải bản cập nhật lỗi: ${e.message}"
            }
        }
    }

    fun skipThisVersion() { updateInfo?.let { prefs.skippedTag = it.tag }; showUpdate = false }
    fun chooseAutoCheck(b: Boolean) { autoCheck = b; prefs.autoUpdate = b }

    // ---- Máy chủ PC ----
    fun savePcServer(host: String, token: String) {
        pcHost = host.trim(); pcToken = token.trim()
        prefs.pcHost = pcHost; prefs.pcToken = pcToken
    }

    fun testPc() = viewModelScope.launch {
        if (pcHost.isBlank()) { pcStatus = "Chưa nhập địa chỉ PC"; return@launch }
        pcStatus = "Đang kết nối…"
        try {
            val o = withContext(Dispatchers.IO) { PcServer(pcHost, pcToken).info() }
            pcStatus = if (o.optBoolean("modelReady")) "✓ ${o.optString("app")} ${o.optString("version")} · model: ${o.optString("model")}"
            else "⚠ Kết nối được nhưng PC chưa có model"
        } catch (e: Exception) { pcStatus = "✗ " + (e.message ?: e.javaClass.simpleName) }
    }

    fun sendSelectedToPc() = viewModelScope.launch {
        if (pcHost.isBlank()) { message = "Chưa cấu hình máy chủ PC (Cài đặt → Máy chủ PC)"; return@launch }
        val n = selected.size
        selected.toList().chunked(500).forEach { dao.queueRemote(it) }
        selected.clear()
        Scheduler.scheduleRemote(ctx, false)
        message = "Đã đưa $n bài vào hàng đợi gửi sang PC"
    }

    // ---- Tempo / cao độ ----
    fun chooseTempo(v: Float) { tempo = v; player.tempo = v }
    fun choosePitch(v: Float) { pitch = v; player.pitchSemis = v }
    fun resetTempoPitch() { chooseTempo(1f); choosePitch(0f) }

    // ---- Player ----
    fun play(t: TrackEntity) {
        val dir = t.stemDir?.let { File(it) }
        val stems = t.stemList?.split(",")?.filter { it.isNotBlank() }
        if (t.status != "DONE" || dir == null || stems.isNullOrEmpty() || !StemStore.hasStems(dir, stems)) {
            message = "Bài này chưa có stem"; return
        }
        try {
            player.load(dir, stems)
            current = t; stemNames = stems
            gains.clear(); gains.addAll(List(stems.size) { 1f })
            val g = t.gainList?.split(",")?.mapNotNull { it.toFloatOrNull() }
            if (g != null && g.size == stems.size) g.forEachIndexed { i, v -> gains[i] = v; player.gains[i] = v }
            durMs = player.totalFrames * 1000 / StemPlayer.SR; posMs = 0
            tempo = 1f; pitch = 0f; player.tempo = 1f; player.pitchSemis = 0f
            Playback.init(ctx)
            Playback.track = t; Playback.stems = stems; Playback.title = t.title
            Playback.play(); playing = true
            PlaybackService.sync(ctx)
        } catch (e: Exception) { message = "Lỗi phát: ${e.message}" }
    }

    fun togglePlay() { if (playing) Playback.pause() else Playback.play(); playing = !playing; PlaybackService.sync(ctx) }
    fun seek(ms: Long) { Playback.seekMs(ms); posMs = ms; PlaybackService.sync(ctx) }
    fun setGain(i: Int, g: Float) { gains[i] = g; player.gains[i] = g }
    fun karaoke() { val i = stemNames.indexOf("vocals"); if (i >= 0) setGain(i, 0f) }
    fun resetGains() { for (i in gains.indices) setGain(i, 1f) }
    private fun stop() { Playback.clear(); PlaybackService.stop(ctx); current = null; playing = false }

    // Không giải phóng player ở đây: nhạc tiếp tục phát qua PlaybackService khi thoát giao diện.
    override fun onCleared() { }
}
