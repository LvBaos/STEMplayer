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
    val stems: List<String>, val sizeMb: Int, val url: String,
)

/** Danh sách model đọc từ assets/models.json — sửa file này để thêm model / điền link tải. */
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
                List(s.length()) { j -> s.getString(j) }, o.optInt("sizeMb"), o.optString("url"),
            )
        }
    }
}

object ModelManager {
    fun file(ctx: Context, m: StemModel) = File(ctx.filesDir, "models/${m.id}.onnx")
    fun installed(ctx: Context, m: StemModel) = file(ctx, m).let { it.exists() && it.length() > 0 }
    fun delete(ctx: Context, m: StemModel) { file(ctx, m).delete() }

    suspend fun download(ctx: Context, m: StemModel, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val f = file(ctx, m); f.parentFile!!.mkdirs()
        val tmp = File(f.path + ".part")
        val c = URL(m.url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = true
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
}
