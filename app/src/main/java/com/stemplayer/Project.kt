package com.stemplayer

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** File project .stemproj = zip { project.json, <stem>.wav ... } */
object Project {
    const val EXT = "stemproj"
    private val STEM_NAME = Regex("[A-Za-z0-9_\\- ]+")

    fun safeName(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "stem" }

    fun cleanStem(s: String): String =
        s.lowercase().replace(Regex("[^a-z0-9_\\- ]"), "_").trim().ifEmpty { "stem" }

    /** Đoán tên stem từ tên file (kiểu output của Demucs / UVR / StemSplit). */
    fun guessStem(fileName: String): String {
        val n = fileName.substringBeforeLast('.').lowercase()
        val table = listOf(
            "accompaniment" to listOf("accompaniment", "instrumental", "no_vocals", "novocals", "no vocals", "karaoke"),
            "vocals" to listOf("vocals", "vocal", "voice"),
            "drums" to listOf("drums", "drum"),
            "bass" to listOf("bass"),
            "guitar" to listOf("guitar"),
            "piano" to listOf("piano"),
            "other" to listOf("other"),
        )
        for ((stem, keys) in table) if (keys.any { n.contains(it) }) return stem
        return cleanStem(n)
    }

    private fun parseList(s: String?) = s?.split(",")?.filter { it.isNotBlank() } ?: emptyList()

    fun exportProject(t: TrackEntity, gains: List<Float>?, out: OutputStream) {
        val dir = File(t.stemDir!!)
        val stems = parseList(t.stemList)
        val meta = JSONObject().apply {
            put("format", "stemstudio-project"); put("version", 1)
            put("title", t.title)
            put("model", t.modelId ?: JSONObject.NULL)
            put("sampleRate", 44100)
            put("stems", JSONArray(stems))
            put("gains", JSONArray((gains ?: List(stems.size) { 1f }).map { it.toDouble() }))
            put("created", java.time.Instant.now().toString())
        }
        ZipOutputStream(BufferedOutputStream(out)).use { z ->
            z.setLevel(1)
            z.putNextEntry(ZipEntry("project.json")); z.write(meta.toString(2).toByteArray()); z.closeEntry()
            for (s in stems) {
                z.putNextEntry(ZipEntry("$s.wav"))
                File(dir, "$s.wav").inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
    }

    fun exportStems(ctx: Context, t: TrackEntity, tree: Uri) {
        val root = DocumentFile.fromTreeUri(ctx, tree) ?: error("Không mở được folder")
        val dir = File(t.stemDir!!)
        val base = safeName(t.title)
        for (s in parseList(t.stemList)) {
            val f = root.createFile("audio/x-wav", "$base - $s.wav") ?: error("Không tạo được file trong folder")
            ctx.contentResolver.openOutputStream(f.uri)!!.use { o -> File(dir, "$s.wav").inputStream().use { it.copyTo(o) } }
        }
    }

    /** Render bản mix theo gain hiện tại ra WAV. */
    fun exportMix(t: TrackEntity, gains: List<Float>?, out: OutputStream) {
        val dir = File(t.stemDir!!)
        val stems = parseList(t.stemList)
        val files = stems.map { RandomAccessFile(File(dir, "$it.wav"), "r") }
        try {
            val total = (files[0].length() - 44) / 4
            val os = BufferedOutputStream(out, 1 shl 16)
            os.write(Wav.header(total * 4))
            files.forEach { it.seek(44) }
            val block = 8192
            val bufs = files.map { ByteArray(block * 4) }
            val acc = FloatArray(block * 2)
            val ob = ByteArray(block * 4)
            var left = total
            while (left > 0) {
                val n = minOf(block.toLong(), left).toInt()
                java.util.Arrays.fill(acc, 0f)
                for (i in files.indices) {
                    files[i].readFully(bufs[i], 0, n * 4)
                    val g = gains?.getOrNull(i) ?: 1f
                    if (g == 0f) continue
                    val sb = ByteBuffer.wrap(bufs[i], 0, n * 4).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    var j = 0
                    while (sb.hasRemaining()) { acc[j++] += sb.get() * g }
                }
                val bb = ByteBuffer.wrap(ob).order(ByteOrder.LITTLE_ENDIAN)
                for (j in 0 until n * 2) bb.putShort(acc[j].coerceIn(-32768f, 32767f).toInt().toShort())
                os.write(ob, 0, n * 4)
                left -= n
            }
            os.flush()
        } finally {
            files.forEach { it.close() }
        }
    }

    class ProjMeta(val title: String, val model: String?, val stems: List<String>, val gains: String?)

    /** Giải nén .stemproj vào [dir] và kiểm tra hợp lệ. Ném lỗi nếu file hỏng (người gọi tự dọn [dir]). */
    fun extractInto(input: InputStream, dir: File): ProjMeta {
        dir.mkdirs()
        ZipInputStream(BufferedInputStream(input)).use { z ->
            var e = z.nextEntry
            while (e != null) {
                val name = File(e.name).name   // chặn zip-slip
                if (!e.isDirectory && (name == "project.json" || name.endsWith(".wav", ignoreCase = true))) {
                    File(dir, name).outputStream().use { z.copyTo(it) }
                }
                e = z.nextEntry
            }
        }
        val metaFile = File(dir, "project.json")
        require(metaFile.exists()) { "Không phải file .stemproj hợp lệ" }
        val m = JSONObject(metaFile.readText())
        val sa = m.getJSONArray("stems")
        val stems = List(sa.length()) { sa.getString(it) }
        require(stems.isNotEmpty() && stems.all { STEM_NAME.matches(it) && File(dir, "$it.wav").exists() }) {
            "Thiếu hoặc sai tên file stem trong project"
        }
        val ga = m.optJSONArray("gains")
        val model = m.optString("model").takeIf { it.isNotEmpty() && it != "null" }
        return ProjMeta(
            title = m.optString("title", "Imported").ifBlank { "Imported" }, model = model, stems = stems,
            gains = ga?.let { g -> (0 until g.length()).joinToString(",") { g.getDouble(it).toString() } },
        )
    }

    fun importProject(ctx: Context, input: InputStream): TrackEntity {
        val id = UUID.randomUUID().toString().take(12)
        val dir = File(StemStore.root(ctx), "imp_$id")
        try {
            val m = extractInto(input, dir)
            return TrackEntity(
                uri = "stemstudio://$id", folderUri = IMPORTED, title = m.title,
                status = "DONE", modelId = m.model,
                stemList = m.stems.joinToString(","), stemDir = dir.path, gainList = m.gains,
            )
        } catch (e: Throwable) {
            dir.deleteRecursively(); throw e
        }
    }

    /** Nhập stem rời (WAV/FLAC/MP3...): giải mã về WAV 44.1kHz stereo, căn cho bằng độ dài. */
    fun importStems(ctx: Context, files: List<Pair<Uri, String>>, title: String): TrackEntity {
        val id = UUID.randomUUID().toString().take(12)
        val dir = File(StemStore.root(ctx), "imp_$id").apply { mkdirs() }
        try {
            val raws = files.map { (uri, name) ->
                val raw = File(dir, "$name.pcm")
                Triple(name, raw, AudioDecoder.decodeToPcm(ctx, uri, raw))
            }
            val max = raws.maxOf { it.third }
            require(max > 0) { "Không đọc được dữ liệu âm thanh" }
            raws.forEach { (name, raw, _) -> Wav.fromRaw(raw, File(dir, "$name.wav"), max) }
            return TrackEntity(
                uri = "stemstudio://$id", folderUri = IMPORTED, title = title, status = "DONE",
                stemList = raws.joinToString(",") { it.first }, stemDir = dir.path,
            )
        } catch (e: Throwable) {
            dir.deleteRecursively(); throw e
        }
    }
}
