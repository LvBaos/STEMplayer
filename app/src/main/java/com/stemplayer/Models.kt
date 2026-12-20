package com.stemplayer

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class StemModel(
    val id: String, val name: String, val note: String,
    val stems: List<String>, val sizeMb: Int, val url: String, val pageUrl: String,
)

/** Danh sách model đọc từ assets/models.json. */
object ModelRegistry {
    private var cache: List<StemModel>? = null

    fun all(ctx: Context): List<StemModel> = cache ?: load(ctx).also { cache = it }
    fun byId(ctx: Context, id: String?): StemModel? = all(ctx).firstOrNull { it.id == id }

    private fun load(ctx: Context): List<StemModel> {
        val txt = ctx.assets.open("models.json").bufferedReader().use { it.readText() }
        val arr = JSONArray(txt)
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val s = o.getJSONArray("stems")
            StemModel(
                o.getString("id"), o.getString("name"), o.optString("note"),
                List(s.length()) { j -> s.getString(j) }, o.optInt("sizeMb"),
                o.optString("url"), o.optString("pageUrl"),
            )
        }
    }
}

object ModelManager {
    fun file(ctx: Context, m: StemModel) = File(ctx.filesDir, "models/${m.id}.onnx")
    fun installed(ctx: Context, m: StemModel) = file(ctx, m).let { it.exists() && it.length() > 0 }
    fun delete(ctx: Context, m: StemModel) { file(ctx, m).delete() }

    /** Tải [url] (mặc định link trong models.json) vào chỗ của model [m]. */
    suspend fun download(
        ctx: Context, m: StemModel, url: String = m.url, onProgress: (Float) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val f = file(ctx, m); f.parentFile!!.mkdirs()
        val tmp = File(f.path + ".part")
        val c = URL(url.trim()).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "STEMStudio")
        if (c.responseCode !in 200..299) error("Máy chủ trả lỗi HTTP ${c.responseCode}")
        val total = c.contentLengthLong
        c.inputStream.use { ins ->
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(1 shl 16); var done = 0L
                while (true) {
                    val n = ins.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (total > 0) onProgress(done.toFloat() / total)
                }
            }
        }
        if (tmp.length() < 1_000_000) { tmp.delete(); error("File tải về quá nhỏ — link có thể không phải file .onnx") }
        f.delete(); tmp.renameTo(f)
    }

    suspend fun importFrom(ctx: Context, m: StemModel, uri: Uri) = withContext(Dispatchers.IO) {
        val f = file(ctx, m); f.parentFile!!.mkdirs()
        ctx.contentResolver.openInputStream(uri)!!.use { ins -> FileOutputStream(f).use { ins.copyTo(it) } }
    }
}

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("stemplayer", Context.MODE_PRIVATE)
    private fun s(k: String, d: String): String = sp.getString(k, d) ?: d
    private fun put(k: String, v: String) { sp.edit().putString(k, v).apply() }

    var modelId: String
        get() = s("model", "htdemucs")
        set(v) { put("model", v) }

    /** CHARGING | CHARGING_IDLE | ANY */
    var chargeMode: String
        get() = s("charge", "CHARGING")
        set(v) { put("charge", v) }

    /** CPU | NNAPI | XNNPACK */
    var provider: String
        get() = s("provider", "CPU")
        set(v) { put("provider", v) }

    var autoUpdate: Boolean
        get() = sp.getBoolean("autoUpdate", true)
        set(v) { sp.edit().putBoolean("autoUpdate", v).apply() }

    var lastCheck: Long
        get() = sp.getLong("lastCheck", 0L)
        set(v) { sp.edit().putLong("lastCheck", v).apply() }

    var skippedTag: String
        get() = s("skippedTag", "")
        set(v) { put("skippedTag", v) }

    /** Máy chủ PC (STEMStudio Desktop ở chế độ server). */
    var pcHost: String
        get() = s("pcHost", "")
        set(v) { put("pcHost", v) }

    var pcToken: String
        get() = s("pcToken", "")
        set(v) { put("pcToken", v) }
}
