package com.stemplayer

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Client cho server của STEMStudio Desktop (xem desktop/src/server.rs). Chỉ dùng trong mạng nội bộ. */
class PcServer(host: String, private val token: String) {
    private val base = "http://" + host.trim().removePrefix("http://").trimEnd('/')

    private fun conn(path: String, method: String): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 8000; c.readTimeout = 20000
        c.setRequestProperty("Authorization", "Bearer ${token.trim()}")
        c.setRequestProperty("User-Agent", "STEMStudio")
        return c
    }

    private fun failure(code: Int, body: String?): Nothing {
        val msg = try { JSONObject(body ?: "").optString("error") } catch (e: Exception) { "" }
        error(when (code) {
            401 -> "Sai mã ghép đôi"
            403 -> "PC từ chối (chỉ nhận kết nối từ mạng nội bộ)"
            else -> msg.ifBlank { "PC trả lỗi HTTP $code" }
        })
    }

    private fun readJson(c: HttpURLConnection): JSONObject {
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) failure(code, text)
        return JSONObject(text)
    }

    fun info(): JSONObject = readJson(conn("/api/info", "GET"))

    fun upload(ctx: Context, t: TrackEntity): String {
        val uri = Uri.parse(t.uri)
        val fileName = DocumentFile.fromSingleUri(ctx, uri)?.name ?: (t.title + ".mp3")
        val c = conn("/api/jobs", "POST")
        c.doOutput = true
        c.readTimeout = 60000
        c.setRequestProperty("Content-Type", "application/octet-stream")
        c.setRequestProperty("X-Filename", URLEncoder.encode(fileName, "UTF-8").replace("+", "%20"))
        if (t.sizeBytes > 0) c.setFixedLengthStreamingMode(t.sizeBytes) else c.setChunkedStreamingMode(1 shl 16)
        ctx.contentResolver.openInputStream(uri)!!.use { ins -> c.outputStream.use { ins.copyTo(it, 1 shl 16) } }
        return readJson(c).getString("id")
    }

    fun status(id: String): JSONObject = readJson(conn("/api/jobs/$id", "GET"))

    fun download(id: String, dest: File, onProgress: (Float) -> Unit) {
        val c = conn("/api/jobs/$id/result", "GET")
        c.readTimeout = 60000
        val code = c.responseCode
        if (code != 200) failure(code, c.errorStream?.bufferedReader()?.use { it.readText() })
        val total = c.contentLengthLong
        c.inputStream.use { ins ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(1 shl 16); var done = 0L
                while (true) {
                    val n = ins.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                }
            }
        }
    }

    fun delete(id: String) { try { conn("/api/jobs/$id", "DELETE").responseCode } catch (e: Exception) { } }
}

/** Gửi nhạc sang PC → chờ PC tách → tải .stemproj về và đưa vào Studio. */
class RemoteWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val dao by lazy { AppDb.get(applicationContext).dao() }

    override suspend fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        if (prefs.pcHost.isBlank()) {
            while (true) {
                val t = dao.nextRemote() ?: break
                dao.update(t.copy(status = "FAILED", remoteJob = null, error = "Chưa cấu hình máy chủ PC"))
            }
            return Result.success()
        }
        val pc = PcServer(prefs.pcHost, prefs.pcToken)
        foreground("STEMStudio", "Đang làm việc với PC…", 0)
        while (true) {
            if (isStopped) return Result.retry()
            val t = dao.nextRemote() ?: return Result.success()
            if (!processRemote(pc, t)) return Result.retry()
        }
    }

    /** true = bài đã xong hoặc đã thất bại hẳn; false = tạm dừng, thử lại sau. */
    private suspend fun processRemote(pc: PcServer, start: TrackEntity): Boolean {
        val ctx = applicationContext
        var t = start
        try {
            if (t.remoteJob == null) {
                t = t.copy(error = "Đang gửi lên PC…", lastChunk = 0, totalChunks = 100); dao.update(t)
                foreground(t.title, "Đang gửi lên PC…", 0)
                val id = withContext(Dispatchers.IO) { pc.upload(ctx, t) }
                t = t.copy(remoteJob = id, error = "Đang chờ PC xử lý"); dao.update(t)
            }
            val job = t.remoteJob!!
            while (true) {
                if (isStopped) return false
                val st = withContext(Dispatchers.IO) { pc.status(job) }
                val status = st.getString("status")
                if (status == "done") break
                if (status == "error") error("PC báo lỗi: ${st.optString("message")}")
                val pct = (st.optDouble("progress", 0.0) * 100).toInt().coerceIn(0, 99)
                val msg = st.optString("message")
                t = t.copy(lastChunk = pct, totalChunks = 100, error = msg); dao.update(t)
                foreground(t.title, "PC: $msg $pct%", pct)
                delay(1500)
            }
            t = t.copy(error = "Đang tải kết quả về…", lastChunk = 100); dao.update(t)
            foreground(t.title, "Đang tải kết quả về…", 100)
            val tmp = File(ctx.cacheDir, "pc_${System.nanoTime()}.stemproj")
            val dir = StemStore.modelDir(ctx, t.uri, "pc")
            val meta = withContext(Dispatchers.IO) {
                try {
                    pc.download(job, tmp) { }
                    dir.deleteRecursively()
                    tmp.inputStream().use { Project.extractInto(it, dir) }
                } finally { tmp.delete() }
            }
            dao.update(
                t.copy(
                    status = "DONE", remoteJob = null, error = null, modelId = meta.model ?: "pc",
                    stemList = meta.stems.joinToString(","), stemDir = dir.path, gainList = null,
                    lastChunk = 100, totalChunks = 100,
                )
            )
            withContext(Dispatchers.IO) { pc.delete(job) }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // Mất kết nối giữa chừng: giữ nguyên job trên PC và thử lại vài lần
            if (t.remoteJob != null && runAttemptCount < 5) {
                dao.update(t.copy(error = "Mất kết nối với PC, đang thử lại…"))
                return false
            }
            dao.update(t.copy(status = "FAILED", remoteJob = null, error = "Không kết nối được PC: ${e.message}".take(200)))
            return true
        } catch (e: Exception) {
            dao.update(t.copy(status = "FAILED", remoteJob = null, error = e.message?.take(200) ?: e.javaClass.simpleName))
            return true
        }
    }

    private suspend fun foreground(title: String, text: String, pct: Int) {
        try { setForeground(workerForegroundInfo(applicationContext, id, 1002, title, text, pct)) }
        catch (e: Exception) { }
    }
}
