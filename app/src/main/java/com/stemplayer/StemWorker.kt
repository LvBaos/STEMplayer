package com.stemplayer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

object Scheduler {
    const val NAME = "stem_queue"
    const val REMOTE_NAME = "remote_queue"

    fun schedule(ctx: Context, replace: Boolean) {
        val b = Constraints.Builder()
        when (Prefs(ctx).chargeMode) {
            "CHARGING" -> b.setRequiresCharging(true).setRequiresBatteryNotLow(true)
            "CHARGING_IDLE" -> b.setRequiresCharging(true).setRequiresDeviceIdle(true).setRequiresBatteryNotLow(true)
            else -> b.setRequiresBatteryNotLow(true)
        }
        val req = OneTimeWorkRequestBuilder<StemWorker>().setConstraints(b.build()).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            NAME, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, req,
        )
    }

    /** Gửi sang PC: chỉ cần có mạng, không phụ thuộc điều kiện sạc. */
    fun scheduleRemote(ctx: Context, replace: Boolean) {
        val c = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val req = OneTimeWorkRequestBuilder<RemoteWorker>().setConstraints(c).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            REMOTE_NAME, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, req,
        )
    }

    fun cancelAll(ctx: Context) {
        WorkManager.getInstance(ctx).cancelUniqueWork(NAME)
        WorkManager.getInstance(ctx).cancelUniqueWork(REMOTE_NAME)
    }
}

/** Thông báo tiến độ dùng chung cho các worker chạy nền. */
fun workerForegroundInfo(ctx: Context, workId: UUID, notifId: Int, title: String, text: String, pct: Int): ForegroundInfo {
    val nm = ctx.getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(NotificationChannel("stem", "Xử lý stem", NotificationManager.IMPORTANCE_LOW))
    val cancel = WorkManager.getInstance(ctx).createCancelPendingIntent(workId)
    val n = NotificationCompat.Builder(ctx, "stem")
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setContentTitle(title).setContentText(text)
        .setProgress(100, pct, false).setOngoing(true).setOnlyAlertOnce(true)
        .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng", cancel)
        .build()
    return if (Build.VERSION.SDK_INT >= 29)
        ForegroundInfo(notifId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    else ForegroundInfo(notifId, n)
}

class StemWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private enum class Outcome { DONE, FAILED, PAUSED }

    private val dao by lazy { AppDb.get(applicationContext).dao() }

    override suspend fun doWork(): Result {
        dao.requeueInterrupted()
        foreground("STEMStudio", "Đang chuẩn bị…", 0)
        while (true) {
            if (isStopped) return Result.retry()
            val t = dao.nextQueued() ?: return Result.success()
            if (process(t) == Outcome.PAUSED) return Result.retry()
        }
    }

    private suspend fun process(start: TrackEntity): Outcome {
        val ctx = applicationContext
        val model = ModelRegistry.byId(ctx, start.modelId)
        if (model == null || !ModelManager.installed(ctx, model)) {
            dao.update(start.copy(status = "FAILED", error = "Chưa cài model"))
            return Outcome.FAILED
        }
        var t = start.copy(status = "PROCESSING")
        dao.update(t)
        try {
            val dir = StemStore.modelDir(ctx, t.uri, model.id)
            val dec = StemStore.decoded(ctx, t.uri)
            if (!dec.exists()) {
                foreground(t.title, "Đang giải mã…", 0)
                AudioDecoder.decodeToPcm(ctx, Uri.parse(t.uri), dec)
            }
            val totalFrames = dec.length() / 4

            OnnxSeparator(ModelManager.file(ctx, model), Prefs(ctx).provider).use { sep ->
                val seg = sep.segment
                val ov = seg / 4                 // chồng lấp 25% giữa các đoạn
                val hop = seg - ov
                val total = if (totalFrames <= seg) 1 else (((totalFrames - seg + hop - 1) / hop).toInt() + 1)
                val nStems = model.stems.size
                // Tiến độ cũ chỉ dùng lại nếu cùng cách chia đoạn (tránh lệch với bản trước khi có overlap)
                val resume = if (t.totalChunks == total) t.lastChunk else 0
                t = t.copy(totalChunks = total, lastChunk = resume)

                val fadeIn = FloatArray(ov) { it.toFloat() / ov }
                val fadeOut = FloatArray(ov) { 1f - it.toFloat() / ov }
                val tail = Array(nStems) { Array(2) { FloatArray(ov) } }
                val raws = model.stems.map { RandomAccessFile(File(dir, "$it.pcm"), "rw") }
                val src = RandomAccessFile(dec, "r")

                fun runChunk(k: Int): Array<Array<FloatArray>> {
                    val startF = k.toLong() * hop
                    val frames = minOf(seg.toLong(), totalFrames - startF).toInt()
                    val bytes = ByteArray(frames * 4)
                    src.seek(startF * 4); src.readFully(bytes)
                    val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val planar = Array(2) { FloatArray(seg) }
                    for (i in 0 until frames) {
                        planar[0][i] = sb.get() / 32768f
                        planar[1][i] = sb.get() / 32768f
                    }
                    val out = sep.run(planar)
                    require(out.size == nStems) { "Model trả ${out.size} stem nhưng models.json khai báo $nStems" }
                    return out
                }

                try {
                    if (resume == 0) raws.forEach { it.setLength(0) }
                    else {
                        // Dựng lại phần đuôi của đoạn trước để nối mượt khi tiếp tục
                        val prev = runChunk(resume - 1)
                        for (s in 0 until nStems) for (i in 0 until ov) {
                            tail[s][0][i] = prev[s][0][hop + i] * fadeOut[i]
                            tail[s][1][i] = prev[s][1][hop + i] * fadeOut[i]
                        }
                    }
                    for (k in resume until total) {
                        if (isStopped || tooHot()) {
                            dao.update(t.copy(status = "QUEUED"))
                            return Outcome.PAUSED
                        }
                        val last = k == total - 1
                        val out = runChunk(k)
                        val emit = if (last) seg else hop
                        val ob = ByteArray(emit * 4)
                        val bb = ByteBuffer.wrap(ob).order(ByteOrder.LITTLE_ENDIAN)
                        val off = k.toLong() * hop * 4
                        for (s in 0 until nStems) {
                            val l = out[s][0]; val r = out[s][1]
                            bb.clear()
                            for (i in 0 until emit) {
                                var vl = l[i]; var vr = r[i]
                                if (k > 0 && i < ov) {
                                    vl = vl * fadeIn[i] + tail[s][0][i]
                                    vr = vr * fadeIn[i] + tail[s][1][i]
                                }
                                bb.putShort(toS16(vl)); bb.putShort(toS16(vr))
                            }
                            raws[s].setLength(off); raws[s].seek(off); raws[s].write(ob, 0, emit * 4)
                            if (!last) for (i in 0 until ov) {
                                tail[s][0][i] = l[hop + i] * fadeOut[i]
                                tail[s][1][i] = r[hop + i] * fadeOut[i]
                            }
                        }
                        t = t.copy(lastChunk = k + 1)
                        dao.update(t)
                        foreground(t.title, "${k + 1}/$total", (k + 1) * 100 / total)
                    }
                } finally {
                    raws.forEach { it.close() }; src.close()
                }
                model.stems.forEach { Wav.fromRaw(File(dir, "$it.pcm"), File(dir, "$it.wav"), totalFrames) }
            }
            dec.delete()
            dao.update(t.copy(status = "DONE", error = null, stemList = model.stems.joinToString(","), stemDir = dir.path))
            return Outcome.DONE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            dao.update(t.copy(status = "FAILED", error = e.message?.take(200) ?: e.javaClass.simpleName))
            return Outcome.FAILED
        }
    }

    private fun toS16(x: Float): Short = (x.coerceIn(-1f, 1f) * 32767f).toInt().toShort()

    private fun tooHot(): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private suspend fun foreground(title: String, text: String, pct: Int) {
        try { setForeground(workerForegroundInfo(applicationContext, id, 1001, title, text, pct)) }
        catch (e: Exception) { /* Android 12+ có thể từ chối khi chạy nền */ }
    }
}
