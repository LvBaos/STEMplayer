package com.stemplayer

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest

/** Nơi lưu cache: filesDir/stems/<md5(uri)>/{decoded.pcm, <modelId>/<stem>.wav} */
object StemStore {
    private fun key(uri: String) =
        MessageDigest.getInstance("MD5").digest(uri.toByteArray()).joinToString("") { "%02x".format(it) }

    fun root(ctx: Context) = File(ctx.filesDir, "stems")
    fun trackDir(ctx: Context, uri: String) = File(root(ctx), key(uri))
    fun modelDir(ctx: Context, uri: String, modelId: String) = File(trackDir(ctx, uri), modelId).apply { mkdirs() }
    fun decoded(ctx: Context, uri: String) = File(trackDir(ctx, uri), "decoded.pcm")
    fun hasStems(dir: File, stems: List<String>) = stems.all { File(dir, "$it.wav").exists() }
}

object Wav {
    fun header(dataBytes: Long): ByteArray {
        val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt((36 + dataBytes).toInt())
        b.put("WAVE".toByteArray()); b.put("fmt ".toByteArray()); b.putInt(16)
        b.putShort(1); b.putShort(2); b.putInt(44100); b.putInt(44100 * 4); b.putShort(4); b.putShort(16)
        b.put("data".toByteArray()); b.putInt(dataBytes.toInt())
        return b.array()
    }

    /** raw PCM s16le stereo 44.1k -> WAV (cắt phần padding ở chunk cuối). */
    fun fromRaw(raw: File, wav: File, frames: Long) {
        val tmp = File(wav.path + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(header(frames * 4))
            FileInputStream(raw).use { ins ->
                val buf = ByteArray(1 shl 16); var left = frames * 4
                while (left > 0) {
                    val n = ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n); left -= n
                }
                // raw ngắn hơn `frames` (stem rời có độ dài khác nhau) -> chèn im lặng
                java.util.Arrays.fill(buf, 0)
                while (left > 0) {
                    val z = minOf(buf.size.toLong(), left).toInt()
                    out.write(buf, 0, z); left -= z
                }
            }
        }
        wav.delete(); tmp.renameTo(wav); raw.delete()
    }
}

class LinearResampler(private val step: Double) {
    private var pos = 0.0
    private var pl = 0f
    private var pr = 0f

    /** inp: stereo xen kẽ, n = số frame. */
    fun feed(inp: FloatArray, n: Int, sink: (Float, Float) -> Unit) {
        if (n <= 0) return
        while (pos < n - 1) {
            val i = Math.floor(pos).toInt()
            val f = (pos - i).toFloat()
            val al = if (i < 0) pl else inp[2 * i]
            val ar = if (i < 0) pr else inp[2 * i + 1]
            val bl = inp[2 * (i + 1)]
            val br = inp[2 * (i + 1) + 1]
            sink(al + (bl - al) * f, ar + (br - ar) * f)
            pos += step
        }
        pos -= n
        pl = inp[2 * (n - 1)]; pr = inp[2 * (n - 1) + 1]
    }
}

/** Giải mã bất kỳ file nhạc nào (MP3/FLAC/WAV/M4A/OGG...) về PCM s16le stereo 44.1kHz. */
object AudioDecoder {
    const val SR = 44100

    fun decodeToPcm(ctx: Context, uri: Uri, out: File): Long {
        out.parentFile?.mkdirs()
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        var codec: MediaCodec? = null
        try {
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { ex.selectTrack(i); fmt = f; break }
            }
            if (fmt == null) error("Không tìm thấy audio track")
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(fmt, null, null, 0); c.start()

            var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var rs = LinearResampler(fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).toDouble() / SR)
            val info = MediaCodec.BufferInfo()
            var inDone = false; var outDone = false; var frames = 0L
            val tmp = File(out.path + ".tmp")
            val b4 = ByteArray(4)

            BufferedOutputStream(FileOutputStream(tmp), 1 shl 16).use { os ->
                while (!outDone) {
                    if (!inDone) {
                        val i = c.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val buf = c.getInputBuffer(i)!!
                            val n = ex.readSampleData(buf, 0)
                            if (n < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { c.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                        }
                    }
                    val o = c.dequeueOutputBuffer(info, 10_000)
                    when {
                        o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val nf = c.outputFormat
                            ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            rs = LinearResampler(nf.getInteger(MediaFormat.KEY_SAMPLE_RATE).toDouble() / SR)
                        }
                        o >= 0 -> {
                            if (info.size > 0) {
                                val ob = c.getOutputBuffer(o)!!
                                ob.position(info.offset); ob.limit(info.offset + info.size)
                                val sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer()
                                val nFrames = sb.remaining() / ch
                                val inp = FloatArray(nFrames * 2)
                                for (f in 0 until nFrames) {
                                    val l = sb.get(); var r = l
                                    if (ch >= 2) r = sb.get()
                                    for (k in 2 until ch) sb.get()
                                    inp[2 * f] = l / 32768f; inp[2 * f + 1] = r / 32768f
                                }
                                rs.feed(inp, nFrames) { l, r ->
                                    val sl = (l.coerceIn(-1f, 1f) * 32767f).toInt()
                                    val sr = (r.coerceIn(-1f, 1f) * 32767f).toInt()
                                    b4[0] = sl.toByte(); b4[1] = (sl shr 8).toByte()
                                    b4[2] = sr.toByte(); b4[3] = (sr shr 8).toByte()
                                    os.write(b4, 0, 4); frames++
                                }
                            }
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                            c.releaseOutputBuffer(o, false)
                        }
                    }
                }
            }
            out.delete(); tmp.renameTo(out)
            return frames
        } finally {
            try { codec?.stop() } catch (e: Exception) {}
            codec?.release()
            ex.release()
        }
    }
}

/**
 * Chạy model ONNX tách stem. Giả định model nhận 1 input waveform [1,2,N] (float, 44.1kHz)
 * và trả [1,S,2,N]. Xem README nếu model của cậu có I/O khác.
 */
class OnnxSeparator(modelFile: File, provider: String) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inName: String
    val segment: Int

    init {
        val o = OrtSession.SessionOptions()
        o.setIntraOpNumThreads(4)
        try {
            when (provider) {
                "NNAPI" -> o.addNnapi()
                "XNNPACK" -> o.addXnnpack(emptyMap())
                else -> {}
            }
        } catch (e: Exception) { /* thiết bị không hỗ trợ -> rơi về CPU */ }
        session = env.createSession(modelFile.path, o)
        inName = session.inputNames.first()
        val shape = (session.inputInfo[inName]!!.info as TensorInfo).shape
        segment = shape.lastOrNull()?.takeIf { it > 0 }?.toInt() ?: 343980
    }

    /** planar[2][segment] -> [stem][2][segment] */
    @Suppress("UNCHECKED_CAST")
    fun run(planar: Array<FloatArray>): Array<Array<FloatArray>> {
        val buf = FloatBuffer.allocate(2 * segment)
        buf.put(planar[0], 0, segment); buf.put(planar[1], 0, segment); buf.rewind()
        return OnnxTensor.createTensor(env, buf, longArrayOf(1, 2, segment.toLong())).use { t ->
            session.run(mapOf(inName to t)).use { r ->
                (r[0].value as Array<Array<Array<FloatArray>>>)[0]
            }
        }
    }

    override fun close() { session.close() }
}
