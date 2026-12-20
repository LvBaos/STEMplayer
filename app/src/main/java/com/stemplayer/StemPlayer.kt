package com.stemplayer

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** FIFO stereo float xen kẽ. */
private class Fifo(initialFrames: Int = 8192) {
    var buf = FloatArray(initialFrames * 2)
    var size = 0 // số khung hình

    fun ensure(extra: Int) { if ((size + extra) * 2 > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, (size + extra) * 2)) }
    fun put(src: FloatArray, frames: Int) { ensure(frames); System.arraycopy(src, 0, buf, size * 2, frames * 2); size += frames }
    fun putAll(o: Fifo) { put(o.buf, o.size) }
    fun drop(frames: Int) {
        val k = minOf(frames, size)
        System.arraycopy(buf, k * 2, buf, 0, (size - k) * 2); size -= k
    }
    fun clear() { size = 0 }
}

/** Đổi tempo không đổi cao độ (WSOLA: ghép các đoạn sóng giống nhau nhất rồi cộng mờ dần). */
private class Wsola {
    private val seq = 1764      // ~40ms @44.1k
    private val ov = 352        // ~8ms chồng lấp
    private val seekLen = 661   // ~15ms vùng tìm
    val inp = Fifo()
    val out = Fifo()
    private val mid = FloatArray(ov * 2)
    private val midMono = FloatArray(ov)
    private var midValid = false
    private var skipFract = 0.0

    fun reset() { inp.clear(); out.clear(); midValid = false; skipFract = 0.0 }

    private fun required(s: Double): Int = maxOf(Math.ceil(s * (seq - ov)).toInt() + ov, seq) + seekLen

    private fun updateMono() { for (i in 0 until ov) midMono[i] = mid[2 * i] + mid[2 * i + 1] }

    /** s = hệ số tốc độ (>1 nhanh hơn). Trả về false nếu chưa đủ dữ liệu đầu vào. */
    fun step(s: Double): Boolean {
        if (inp.size < required(s)) return false
        val b = inp.buf
        if (!midValid) { System.arraycopy(b, 0, mid, 0, ov * 2); updateMono(); midValid = true }

        var energy = 0.0
        for (i in 0 until ov) { val m = b[2 * i] + b[2 * i + 1]; energy += (m * m).toDouble() }
        var best = 0
        var bestScore = -1e30
        for (off in 0 until seekLen) {
            if (off > 0) {
                val r = b[2 * (off - 1)] + b[2 * (off - 1) + 1]
                val a = b[2 * (off + ov - 1)] + b[2 * (off + ov - 1) + 1]
                energy += (a * a - r * r).toDouble()
            }
            var c = 0.0
            val base = 2 * off
            for (i in 0 until ov) c += (midMono[i] * (b[base + 2 * i] + b[base + 2 * i + 1])).toDouble()
            val score = c / Math.sqrt(maxOf(energy, 1.0))
            if (score > bestScore) { bestScore = score; best = off }
        }

        out.ensure(seq - ov)
        val ob = out.buf
        var o = out.size * 2
        val base = 2 * best
        for (i in 0 until ov) {
            val f = i.toFloat() / ov
            ob[o++] = mid[2 * i] * (1 - f) + b[base + 2 * i] * f
            ob[o++] = mid[2 * i + 1] * (1 - f) + b[base + 2 * i + 1] * f
        }
        val midLen = seq - 2 * ov
        System.arraycopy(b, base + 2 * ov, ob, o, midLen * 2)
        out.size += seq - ov
        System.arraycopy(b, base + 2 * (seq - ov), mid, 0, ov * 2)
        updateMono()

        skipFract += s * (seq - ov)
        val skip = skipFract.toInt()
        skipFract -= skip
        inp.drop(skip)
        return true
    }
}

/** Đổi cao độ bằng cách đọc nhanh/chậm (nội suy tuyến tính). */
private class Resampler {
    private var pos = 0.0
    fun reset() { pos = 0.0 }

    fun pull(src: Fifo, ratio: Double, n: Int, dst: FloatArray): Int {
        var k = 0
        val b = src.buf
        while (k < n) {
            val i = pos.toInt()
            if (i + 1 >= src.size) break
            val f = (pos - i).toFloat()
            dst[2 * k] = b[2 * i] * (1 - f) + b[2 * i + 2] * f
            dst[2 * k + 1] = b[2 * i + 1] * (1 - f) + b[2 * i + 3] * f
            pos += ratio; k++
        }
        val used = minOf(pos.toInt(), src.size)
        src.drop(used); pos -= used
        return k
    }
}

/**
 * Mix nhiều stem WAV thành 1 luồng AudioTrack. Gain từng stem chỉnh realtime;
 * tempo (0.5–1.5×) và cao độ (±6 bán cung) áp dụng lên bản mix.
 */
class StemPlayer {
    companion object { const val SR = 44100; const val HDR = 44L; const val OUT_BLOCK = 1024; const val READ_BLOCK = 2048 }

    private var files = emptyList<RandomAccessFile>()
    private var audio: AudioTrack? = null
    private var thread: Thread? = null

    var gains = FloatArray(0)
    @Volatile var tempo = 1f
    @Volatile var pitchSemis = 0f
    /** Gọi (từ luồng âm thanh) khi phát hết bài. */
    @Volatile var onEnded: (() -> Unit)? = null
    @Volatile var framePos = 0L; private set
    var totalFrames = 0L; private set
    @Volatile private var playing = false
    @Volatile private var alive = false
    @Volatile private var seekTo = -1L
    val isPlaying get() = playing

    fun load(dir: File, stems: List<String>) {
        release()
        files = stems.map { RandomAccessFile(File(dir, "$it.wav"), "r") }
        totalFrames = (files[0].length() - HDR) / 4
        gains = FloatArray(stems.size) { 1f }
        framePos = 0; seekTo = 0
        val minBuf = AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        audio = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(SR)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(maxOf(minBuf, 32768))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        alive = true
        thread = Thread { loop() }.also { it.start() }
    }

    fun play() { playing = true }
    fun pause() { playing = false }
    fun seekToFrame(f: Long) { seekTo = f.coerceIn(0, totalFrames) }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val a = audio ?: return
        val bufs = files.map { ByteArray(READ_BLOCK * 4) }
        val acc = FloatArray(READ_BLOCK * 2)
        val readTmp = FloatArray(READ_BLOCK * 2)
        val outBlock = FloatArray(OUT_BLOCK * 2)
        val outShort = ShortArray(OUT_BLOCK * 2)
        val plain = Fifo()
        val wsola = Wsola()
        val rs = Resampler()
        var wActive = false
        var readPos = 0L
        var eof = false
        var started = false

        // Đọc một khối từ các stem, mix theo gain hiện tại, đẩy vào [dst]
        fun readSource(dst: Fifo) {
            val n = minOf(READ_BLOCK.toLong(), totalFrames - readPos).toInt()
            if (n <= 0) { eof = true; return }
            java.util.Arrays.fill(acc, 0, n * 2, 0f)
            for (i in files.indices) {
                files[i].readFully(bufs[i], 0, n * 4)
                val g = gains[i]
                if (g == 0f) continue
                val sb = ByteBuffer.wrap(bufs[i], 0, n * 4).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                var j = 0
                while (sb.hasRemaining()) { acc[j++] += sb.get() * g }
            }
            for (j in 0 until n * 2) readTmp[j] = acc[j] / 32768f
            dst.put(readTmp, n)
            readPos += n
        }

        try {
            while (alive) {
                val sk = seekTo
                if (sk >= 0) {
                    seekTo = -1; readPos = sk; framePos = sk; eof = false
                    files.forEach { it.seek(HDR + sk * 4) }
                    plain.clear(); wsola.reset(); rs.reset()
                    a.pause(); a.flush(); started = false
                }
                if (!playing) {
                    if (started) { a.pause(); started = false }
                    Thread.sleep(30); continue
                }
                if (!started) { a.play(); started = true }

                val ratio = Math.pow(2.0, pitchSemis / 12.0)
                val speed = tempo / ratio            // hệ số tốc độ mà WSOLA phải đạt
                val needW = Math.abs(speed - 1.0) > 0.002
                if (needW != wActive) {              // đổi chế độ: giữ nguyên phần đang đệm
                    if (needW) { wsola.inp.putAll(plain); plain.clear() }
                    else { plain.putAll(wsola.out); plain.putAll(wsola.inp); wsola.reset() }
                    rs.reset()
                    wActive = needW
                }
                val need = Math.ceil(OUT_BLOCK * ratio).toInt() + 2
                val src: Fifo
                if (!wActive) {
                    while (plain.size < need && !eof) readSource(plain)
                    src = plain
                } else {
                    while (wsola.out.size < need) {
                        if (!wsola.step(speed)) { if (eof) break; readSource(wsola.inp) }
                    }
                    src = wsola.out
                }
                val produced = rs.pull(src, ratio, OUT_BLOCK, outBlock)
                if (produced == 0) {
                    if (eof) { playing = false; seekTo = 0; onEnded?.invoke() }
                    else Thread.sleep(2)
                    continue
                }
                for (j in 0 until produced * 2) outShort[j] = (outBlock[j] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
                a.write(outShort, 0, produced * 2)   // blocking
                framePos = (readPos - (if (wActive) wsola.inp.size else plain.size)).coerceAtLeast(0)
            }
        } catch (e: Exception) { playing = false }
    }

    fun release() {
        alive = false; playing = false
        thread?.join(500); thread = null
        try { audio?.stop() } catch (e: Exception) {}
        audio?.release(); audio = null
        files.forEach { try { it.close() } catch (e: Exception) {} }
        files = emptyList()
    }
}
