package com.watchpcremote

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 应用内检查更新（5.4.0 新增）。
 *
 * 数据源：优先直连 GitHub 仓库 apk/version.json；GitHub 不可达时回退到分享页托管的同名文件。
 * 更新说明、版本号、下载地址都在 version.json 里，发版时随新 APK 一起更新即可，App 端无需改代码。
 *
 * 覆盖安装：签名与包名不变时，系统覆盖安装会保留原有设置。
 * 注意：Android 8.0 起普通应用无法完全静默安装，最终一步必须由用户在系统安装界面点「安装」确认。
 */
object UpdateManager {
    private const val TAG = "UpdateManager"

    /** 主数据源：GitHub 仓库 apk 目录 */
    const val VERSION_URL = "https://raw.githubusercontent.com/chxmm/watch-pc-remote/master/apk/version.json"

    /** 备用数据源：分享页托管的 version.json（GitHub 访问失败时回退） */
    const val VERSION_URL_BACKUP =
        "https://a70e677790c38e025.app.workbuddy.host/version.json?sharecode=BWX4XINJGZ"

    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val build: Int,
        val notes: String,
        val apkUrls: List<String>,
        val md5: String?
    )

    private val main = Handler(Looper.getMainLooper())

    /**
     * 检查是否有新版本。
     * cb(info, error)：有新版本 → (info, null)；已是最新 → (null, null)；失败 → (null, 错误描述)
     */
    fun checkForUpdate(context: Context, cb: (UpdateInfo?, String?) -> Unit) {
        Thread {
            val localCode = try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionCode
            } catch (e: Throwable) {
                AppInfo.VERSION_CODE
            }
            val errors = mutableListOf<String>()
            val json = tryHttp(VERSION_URL, errors) ?: tryHttp(VERSION_URL_BACKUP, errors)
            if (json == null) {
                main.post { cb(null, errors.joinToString("；")) }
                return@Thread
            }
            val info = try {
                parse(json)
            } catch (e: Throwable) {
                Log.w(TAG, "版本信息解析失败", e)
                main.post { cb(null, "版本信息解析失败：${e.message ?: e.javaClass.simpleName}") }
                return@Thread
            }
            if (info.versionCode <= localCode || info.versionName.isBlank()) {
                main.post { cb(null, null) }
            } else {
                main.post { cb(info, null) }
            }
        }.start()
    }

    private fun parse(json: String): UpdateInfo {
        val jo = JSONObject(json)
        val urls = mutableListOf<String>()
        jo.optJSONArray("apkUrls")?.let { arr ->
            for (i in 0 until arr.length()) {
                val u = arr.optString(i, "")
                if (u.isNotBlank()) urls.add(u)
            }
        }
        val single = jo.optString("apkUrl", "")
        if (single.isNotBlank() && single !in urls) urls.add(0, single)
        return UpdateInfo(
            versionCode = jo.optInt("versionCode", -1),
            versionName = jo.optString("versionName", ""),
            build = jo.optInt("build", -1),
            notes = jo.optString("notes", ""),
            apkUrls = urls,
            md5 = jo.optString("md5", "").ifBlank { null }
        )
    }

    private fun tryHttp(url: String, errors: MutableList<String>): String? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 15000
        conn.requestMethod = "GET"
        conn.inputStream.use { it.bufferedReader(Charsets.UTF_8).readText() }
    } catch (e: Throwable) {
        errors.add(e.javaClass.simpleName + ": " + (e.message ?: ""))
        Log.w(TAG, "请求失败：$url", e)
        null
    }

    /**
     * 下载 APK 到应用缓存目录，按 apkUrls 顺序逐个尝试。
     * progress 回调 0..100；done(file, error) 在主线程回调。
     */
    fun download(
        context: Context,
        info: UpdateInfo,
        progress: (Int) -> Unit,
        done: (File?, String?) -> Unit
    ) {
        Thread {
            val out = File(context.cacheDir, "update.apk")
            var lastError = "没有可用的下载地址"
            for (url in info.apkUrls) {
                try {
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 10000
                    conn.readTimeout = 30000
                    conn.instanceFollowRedirects = true
                    conn.connect()
                    val total = conn.contentLength
                    conn.inputStream.use { input ->
                        FileOutputStream(out).use { fos ->
                            val buf = ByteArray(16 * 1024)
                            var n: Int
                            var sum = 0L
                            while (input.read(buf).also { n = it } > 0) {
                                fos.write(buf, 0, n)
                                sum += n
                                if (total > 0) {
                                    val p = (sum * 100 / total).toInt().coerceIn(0, 100)
                                    main.post { progress(p) }
                                }
                            }
                        }
                    }
                    conn.disconnect()
                    if (out.length() < 100_000L) {
                        lastError = "下载文件过小，可能不是有效安装包"
                        out.delete()
                        continue
                    }
                    if (!info.md5.isNullOrBlank()) {
                        val actual = md5(out)
                        if (!actual.equals(info.md5, ignoreCase = true)) {
                            lastError = "校验失败（$actual）"
                            out.delete()
                            continue
                        }
                    }
                    main.post { done(out, null) }
                    return@Thread
                } catch (e: Throwable) {
                    lastError = e.javaClass.simpleName + ": " + (e.message ?: "")
                    Log.w(TAG, "下载失败：$url", e)
                    out.delete()
                }
            }
            main.post { done(null, lastError) }
        }.start()
    }

    private fun md5(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            var n: Int
            while (input.read(buf).also { n = it } > 0) digest.update(buf, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** 调起系统安装界面。调用方需确保用户已授权「安装未知应用」。 */
    fun install(context: Context, apk: File) {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            apk
        )
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        context.startActivity(intent)
    }
}
