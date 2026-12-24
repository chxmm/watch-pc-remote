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
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用内检查更新(5.4.0 新增，5.6.0 优化)。
 *
 * 数据源：GitHub 仓库 apk/version.json 与分享页托管的同名文件【并行】请求，谁先拿到用谁，
 * 避免某个源慢/超时把整个检查拖住(5.6.0)。
 *
 * 下载：进度携带「已下载字节 / 总字节 / 瞬时速度 / 预计剩余秒」，供界面显示 MB 与速度。
 * 缓存：下载完成后保留 cacheDir/update.apk；下次更新前先校验缓存，命中则跳过下载直接安装
 * (解决三星手表睡眠模式下安装被打断、返回后重复下载的问题)。
 *
 * 覆盖安装：签名与包名不变时，系统覆盖安装会保留原有设置。
 * Android 8.0 起普通应用无法完全静默安装，最终一步必须由用户在系统安装界面点「安装」确认。
 */
object UpdateManager {
    private const val TAG = "UpdateManager"

    const val VERSION_URL = "https://raw.githubusercontent.com/chxmm/watch-pc-remote/master/apk/version.json"
    const val VERSION_URL_BACKUP =
        "https://a70e677790c38e025.app.workbuddy.host/version.json?sharecode=BWX4XINJGZ"

    /** 缓存的 APK 文件名(固定，便于复用；版本一致性由 MD5 / 大小校验保证) */
    const val CACHE_APK_NAME = "update.apk"

    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val build: Int,
        val notes: String,
        val apkUrls: List<String>,
        val md5: String?
    )

    /** 5.6.0 下载进度：字节级，界面自行换算 MB / 速度 / 剩余时间；6.7.0 增加当前线路名 */
    data class Progress(
        val downloaded: Long,
        val total: Long,
        val speedBps: Long,
        val etaSec: Long,
        val source: String = ""
    )

    /** 6.7.0：把下载地址映射成给用户看的线路名 */
    fun sourceLabel(url: String): String = when {
        url.contains("githubusercontent", true) || url.contains("github.com", true) -> "GitHub"
        url.contains("workbuddy.host", true) || url.contains("sharecode", true) -> "分享页"
        else -> "其他线路"
    }

    private val main = Handler(Looper.getMainLooper())

    // ===== 6.0.0 下载源测速：更新弹窗出现时并发测两个 APK 地址的延迟，优先用最快的 =====
    @Volatile private var fastestUrl: String? = null
    @Volatile private var fastestForVersion: Int = -1

    /**
     * 并发探测 info.apkUrls 中各下载地址的延迟(连接+首字节耗时)，记录最快的源。
     * 在更新弹窗弹出时(用户看更新日志的空档)后台调用，下载时优先用评测结果。
     * 任何异常都静默忽略，测速失败时下载仍按原地址顺序回退。
     */
    fun probeFastestUrl(info: UpdateInfo) {
        val urls = info.apkUrls
        if (urls.size < 2) return
        Thread {
            try {
                val n = urls.size
                val latencies = LongArray(n) { Long.MAX_VALUE }
                val threads = arrayOfNulls<Thread>(n)
                for (i in 0 until n) {
                    val idx = i
                    threads[i] = Thread {
                        latencies[idx] = measureLatencyMs(urls[idx])
                    }.apply { start() }
                }
                // 最多等 3 秒，未返回的视为不可用
                val deadline = System.currentTimeMillis() + 3000
                for (t in threads) {
                    val remain = deadline - System.currentTimeMillis()
                    if (remain > 0) {
                        try { t?.join(remain) } catch (e: InterruptedException) { }
                    }
                }
                var bestIdx = -1
                var best = Long.MAX_VALUE
                for (i in 0 until n) {
                    if (latencies[i] < best) {
                        best = latencies[i]
                        bestIdx = i
                    }
                }
                if (bestIdx >= 0 && best < Long.MAX_VALUE) {
                    fastestUrl = urls[bestIdx]
                    fastestForVersion = info.versionCode
                    Log.i(TAG, "下载源测速：最快 ${urls[bestIdx]} (${best}ms)")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "下载源测速失败(忽略)", e)
            }
        }.start()
    }

    /** 测一个地址的延迟(毫秒)：建立连接并拿到响应头/首字节即断开，失败返回 Long.MAX_VALUE */
    private fun measureLatencyMs(url: String): Long {
        var conn: HttpURLConnection? = null
        return try {
            val start = System.nanoTime()
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 2500
                requestMethod = "GET"
                instanceFollowRedirects = true
                // 只要 1 个字节，拿到响应即算通
                setRequestProperty("Range", "bytes=0-0")
            }
            conn.connect()
            conn.inputStream.use { it.read() }
            val ms = (System.nanoTime() - start) / 1_000_000L
            if (ms <= 0) 1L else ms
        } catch (e: Throwable) {
            Long.MAX_VALUE
        } finally {
            try { conn?.disconnect() } catch (e: Throwable) { }
        }
    }

    /**
     * 检查是否有新版本(5.6.0：两个源并行，谁先成功用谁；都失败才回报错误)。
     * cb(info, error)：有新版本 → (info, null)；已是最新 → (null, null)；失败 → (null, 错误描述)
     */
    fun checkForUpdate(context: Context, cb: (UpdateInfo?, String?) -> Unit) {
        Thread {
            val localCode = try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionCode
            } catch (e: Throwable) {
                AppInfo.VERSION_CODE
            }
            val fired = AtomicBoolean(false)
            val errors = Collections.synchronizedList(mutableListOf<String>())
            val urls = listOf(VERSION_URL, VERSION_URL_BACKUP)

            val workers = urls.map { url ->
                Thread {
                    val json = tryHttp(url, errors, 4500, 7000)
                    if (json.isNullOrBlank() || !fired.compareAndSet(false, true)) return@Thread
                    val info = try {
                        parse(json)
                    } catch (e: Throwable) {
                        Log.w(TAG, "版本信息解析失败", e)
                        main.post { cb(null, "版本信息解析失败：${e.message ?: e.javaClass.simpleName}") }
                        return@Thread
                    }
                    main.post {
                        if (info.versionCode <= localCode || info.versionName.isBlank()) cb(null, null)
                        else cb(info, null)
                    }
                }
            }
            workers.forEach { it.start() }

            // 兜底：两个源在 9 秒内都没成功，回报聚合错误(避免进度圈无限转)
            val deadline = System.currentTimeMillis() + 9000
            while (!fired.get() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(100) } catch (e: InterruptedException) { break }
            }
            if (!fired.get() && fired.compareAndSet(false, true)) {
                val msg = errors.joinToString("；").ifBlank { "网络超时" }
                main.post { cb(null, msg) }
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

    private fun tryHttp(
        url: String,
        errors: MutableList<String>,
        connectMs: Int = 8000,
        readMs: Int = 15000
    ): String? = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = connectMs
        conn.readTimeout = readMs
        conn.requestMethod = "GET"
        conn.inputStream.use { it.bufferedReader(Charsets.UTF_8).readText() }
    } catch (e: Throwable) {
        errors.add(e.javaClass.simpleName + ": " + (e.message ?: ""))
        Log.w(TAG, "请求失败：$url", e)
        null
    }

    /**
     * 扫描已缓存的安装包：存在、大小合理、且(有 md5 时)校验通过才返回。
     * 用于「之前下过就直接安装，不重复下载」。
     */
    fun cachedApk(context: Context, info: UpdateInfo): File? {
        val f = File(context.cacheDir, "update.apk")
        if (!f.exists() || !f.isFile || f.length() < 100_000L) return null
        if (!info.md5.isNullOrBlank()) {
            val actual = md5(f)
            if (!actual.equals(info.md5, ignoreCase = true)) return null
        }
        return f
    }

    /**
     * 下载 APK 到应用缓存目录，按 apkUrls 顺序逐个尝试。
     * progress 回调携带已下载/总字节、瞬时速度、预估剩余秒；done 在主线程回调。
     */
    fun download(
        context: Context,
        info: UpdateInfo,
        progress: (Progress) -> Unit,
        done: (File?, String?) -> Unit
    ) {
        Thread {
            val out = File(context.cacheDir, "update.apk")
            var lastError = "没有可用的下载地址"
            // 6.0.0：若已对当前版本完成测速，把最快的源排到最前，其余保持原顺序兜底
            val orderedUrls = buildList {
                val pref = fastestUrl
                if (fastestForVersion == info.versionCode && pref != null && pref in info.apkUrls) {
                    add(pref)
                }
                info.apkUrls.forEach { if (!contains(it)) add(it) }
            }
            for (url in orderedUrls) {
                val sourceName = sourceLabel(url)
                try {
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 8000
                    conn.readTimeout = 30000
                    conn.instanceFollowRedirects = true
                    conn.connect()
                    val total = conn.contentLength.toLong()
                    // 6.7.0：一连上就先把线路名报给界面，不必等第一个 400ms 进度包
                    main.post { progress(Progress(0L, total, 0L, -1L, sourceName)) }
                    var lastTick = System.currentTimeMillis()
                    var tickBytes = 0L
                    var speed = 0L
                    conn.inputStream.use { input ->
                        FileOutputStream(out).use { fos ->
                            val buf = ByteArray(16 * 1024)
                            var n: Int
                            var sum = 0L
                            while (input.read(buf).also { n = it } > 0) {
                                fos.write(buf, 0, n)
                                sum += n
                                tickBytes += n
                                val now = System.currentTimeMillis()
                                if (now - lastTick >= 400L) {
                                    speed = tickBytes * 1000L / (now - lastTick)
                                    tickBytes = 0L
                                    lastTick = now
                                    val eta = if (speed > 0 && total > sum) (total - sum) / speed else -1L
                                    main.post { progress(Progress(sum, total, speed, eta, sourceName)) }
                                }
                            }
                            val eta = if (speed > 0 && total > sum) (total - sum) / speed else 0L
                            main.post { progress(Progress(sum, total, speed, eta, sourceName)) }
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
                            lastError = "校验失败($actual)"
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
