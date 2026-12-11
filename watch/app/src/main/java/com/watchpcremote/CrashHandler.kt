package com.watchpcremote

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃现场记录器。
 *
 * 背景：之前几版在三星 W7 上"一打开就闪退"，但闪退发生在 onCreate 之前/之中，
 * 任何 try-catch 都拦不住，也拿不到 logcat。这里用全局未捕获异常钩子把堆栈落盘，
 * 下次启动时由 LauncherActivity 直接显示在手表屏幕上，用户截图即可反馈。
 */
object CrashHandler {

    private const val TAG = "WatchCrash"
    private const val FILE_NAME = "last_crash.txt"

    @Volatile
    private var appContext: Context? = null

    /** 在 Application.onCreate 里调用一次，安装全局未捕获异常钩子 */
    fun init(context: Context) {
        appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                record("未捕获异常（线程 " + thread.name + "）", error)
            } catch (ignored: Throwable) {
                // 记录本身失败也不能再抛，否则会掩盖原始崩溃
            }
            // 交回系统默认处理，保持正常崩溃行为（进程会被回收）
            previous?.uncaughtException(thread, error)
        }
    }

    /** 手动记录某个阶段的异常，例如主页布局、HID 初始化等 */
    fun record(phase: String, error: Throwable) {
        val ctx = appContext ?: return
        try {
            val body = buildString {
                append("时间: ")
                append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date()))
                append('\n')
                append("阶段: ").append(phase).append('\n')
                append("机型: ").append(android.os.Build.MANUFACTURER).append(' ')
                append(android.os.Build.MODEL)
                append(" / Android API ").append(android.os.Build.VERSION.SDK_INT).append('\n')
                append("版本: ").append(appVersion(ctx)).append('\n')
                append("Build: ").append(AppInfo.BUILD).append('\n')
                append("---- 堆栈 ----\n")
                append(Log.getStackTraceString(error))
            }
            Log.e(TAG, body)

            // 写两份：应用内私有目录（一定能写）+ 外部目录（方便通过文件管理导出）
            File(ctx.filesDir, FILE_NAME).writeText(body)
            try {
                val ext = ctx.getExternalFilesDir(null)
                if (ext != null) {
                    ext.mkdirs()
                    File(ext, FILE_NAME).writeText(body)
                }
            } catch (ignored: Throwable) {
                // 外部目录不可用就算了，私有目录那份已经够用
            }
        } catch (e: Throwable) {
            Log.e(TAG, "写入崩溃日志失败", e)
        }
    }

    /** 读取上一次崩溃内容，没有则返回 null */
    fun readLast(context: Context): String? {
        return try {
            val f = File(context.filesDir, FILE_NAME)
            if (f.exists() && f.length() > 0) f.readText() else null
        } catch (e: Throwable) {
            null
        }
    }

    /** 清除崩溃记录（主页正常跑起来后调用） */
    fun clear(context: Context) {
        try {
            File(context.filesDir, FILE_NAME).delete()
        } catch (ignored: Throwable) {
        }
        try {
            context.getExternalFilesDir(null)?.let { File(it, FILE_NAME).delete() }
        } catch (ignored: Throwable) {
        }
    }

    private fun appVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (e: Throwable) {
        "?"
    }
}
