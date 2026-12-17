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

object Scheduler {
    const val NAME = "stem_queue"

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
                val total = ((totalFrames + seg - 1) / seg).toInt()
                t = t.copy(totalChunks = total)
                val raws = model.stems.map { RandomAccessFile(File(dir, "$it.pcm"), "rw") }
                val src = RandomAccessFile(dec, "r")
                try {
                    for (k in t.lastChunk until total) {
                        // Checkpoint: rút sạc / quá nóng -> dừng, lần sau chạy tiếp từ chunk k
                        if (isStopped || tooHot()) {
                            dao.update(t.copy(status = "QUEUED"))
                            return Outcome.PAUSED
                        }
                        val startF = k.toLong() * seg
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
                        require(out.size == model.stems.size) {
                            "Model trả ${out.size} stem nhưng models.json khai báo ${model.stems.size}"
                        }
                        val ob = ByteArray(seg * 4)
                        val bb = ByteBuffer.wrap(ob).order(ByteOrder.LITTLE_ENDIAN)
                        for (s in out.indices) {
                            bb.clear()
                            for (i in 0 until seg) { bb.putShort(toS16(out[s][0][i])); bb.putShort(toS16(out[s][1][i])) }
                            val off = startF * 4
                            raws[s].setLength(off); raws[s].seek(off); raws[s].write(ob)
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
        try { setForeground(info(title, text, pct)) } catch (e: Exception) { /* Android 12+ có thể từ chối khi chạy nền */ }
    }

    private fun info(title: String, text: String, pct: Int): ForegroundInfo {
        val ctx = applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("stem", "Xử lý stem", NotificationManager.IMPORTANCE_LOW))
        val cancel = WorkManager.getInstance(ctx).createCancelPendingIntent(id)
        val n = NotificationCompat.Builder(ctx, "stem")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title).setContentText(text)
            .setProgress(100, pct, false).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng", cancel)
            .build()
        return if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(1001, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(1001, n)
    }
}
