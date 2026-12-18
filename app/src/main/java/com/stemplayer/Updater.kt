package com.stemplayer

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val tag: String, val version: String, val notes: String,
    val apkUrl: String, val sizeBytes: Long, val pageUrl: String,
)

/** Kiểm tra bản mới ở GitHub Releases (repo phải để public), tải APK và gọi trình cài đặt của Android. */
object Updater {
    const val REPO = "LvBaos/STEMplayer"
    const val REPO_URL = "https://github.com/$REPO"

    fun currentVersion(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"

    fun isDebuggable(ctx: Context): Boolean =
        (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** So sánh kiểu 0.2.10 > 0.2.9. */
    fun newer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V").substringBefore('-')
            .split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(remote); val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    suspend fun fetchLatest(): UpdateInfo = withContext(Dispatchers.IO) {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 15000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "STEMStudio")
        val code = c.responseCode
        if (code == 404) error("Chưa có bản phát hành nào, hoặc repo đang để riêng tư (private)")
        if (code != 200) error("GitHub trả lỗi HTTP $code")
        val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        val assets = o.optJSONArray("assets") ?: JSONArray()
        var apk: JSONObject? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name").endsWith(".apk", ignoreCase = true)) { apk = a; break }
        }
        if (apk == null) error("Bản phát hành không đính kèm file APK")
        val tag = o.getString("tag_name")
        UpdateInfo(
            tag = tag, version = tag.removePrefix("v").removePrefix("V"), notes = o.optString("body"),
            apkUrl = apk.getString("browser_download_url"), sizeBytes = apk.optLong("size"),
            pageUrl = o.optString("html_url"),
        )
    }

    suspend fun download(ctx: Context, info: UpdateInfo, onProgress: (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            val dir = File(ctx.cacheDir, "update").apply { deleteRecursively(); mkdirs() }
            val f = File(dir, "STEMStudio-${info.version}.apk")
            val c = URL(info.apkUrl).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "STEMStudio")
            if (c.responseCode !in 200..299) error("Tải APK lỗi HTTP ${c.responseCode}")
            val total = if (info.sizeBytes > 0) info.sizeBytes else c.contentLengthLong
            c.inputStream.use { ins ->
                FileOutputStream(f).use { out ->
                    val buf = ByteArray(1 shl 16); var done = 0L
                    while (true) {
                        val n = ins.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
            if (f.length() < 100_000) { f.delete(); error("File APK tải về không hợp lệ") }
            f
        }

    /** true = đã mở trình cài đặt; false = cần cấp quyền "cài ứng dụng không rõ nguồn" cho app trước. */
    fun install(ctx: Context, apk: File): Boolean {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        return true
    }
}
