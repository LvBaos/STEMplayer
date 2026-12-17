package com.stemplayer

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Mix nhiều stem WAV thành 1 luồng AudioTrack, gain từng stem chỉnh realtime. Các stem luôn đồng pha vì cùng 1 luồng. */
class StemPlayer {
    companion object { const val SR = 44100; const val HDR = 44L; const val BLOCK = 4096 }

    private var files = emptyList<RandomAccessFile>()
    private var audio: AudioTrack? = null
    private var thread: Thread? = null

    var gains = FloatArray(0)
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
            .setBufferSizeInBytes(maxOf(minBuf, BLOCK * 16))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        alive = true
        thread = Thread { loop() }.also { it.start() }
    }

    fun play() { playing = true }
    fun pause() { playing = false }
    fun seekToFrame(f: Long) { seekTo = f.coerceIn(0, totalFrames) }

    private fun loop() {
        val a = audio ?: return
        val bufs = files.map { ByteArray(BLOCK * 4) }
        val acc = FloatArray(BLOCK * 2)
        val mix = ShortArray(BLOCK * 2)
        var started = false
        try {
            while (alive) {
                val s = seekTo
                if (s >= 0) {
                    seekTo = -1; framePos = s
                    files.forEach { it.seek(HDR + framePos * 4) }
                    a.pause(); a.flush(); started = false
                }
                if (!playing) {
                    if (started) { a.pause(); started = false }
                    Thread.sleep(30); continue
                }
                if (!started) { a.play(); started = true }
                val frames = minOf(BLOCK.toLong(), totalFrames - framePos).toInt()
                if (frames <= 0) { playing = false; seekTo = 0; continue }
                java.util.Arrays.fill(acc, 0f)
                for (i in files.indices) {
                    files[i].readFully(bufs[i], 0, frames * 4)
                    val g = gains[i]
                    if (g == 0f) continue
                    val sb = ByteBuffer.wrap(bufs[i], 0, frames * 4).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    var j = 0
                    while (sb.hasRemaining()) { acc[j++] += sb.get() * g }
                }
                for (j in 0 until frames * 2) mix[j] = acc[j].coerceIn(-32768f, 32767f).toInt().toShort()
                a.write(mix, 0, frames * 2)   // blocking
                framePos += frames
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
