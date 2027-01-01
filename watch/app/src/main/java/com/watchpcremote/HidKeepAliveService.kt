package com.watchpcremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * 10.2.1：配对/连接窗口内的轻量后台保活前台服务。
 *
 * 背景（AOSP HidDeviceService.registerApp 判定）：
 *  - 调用 registerApp 时，若调用方 UID 的 process importance > IMPORTANCE_VISIBLE(200)，
 *    系统直接返回 false ("registerApp(): failed because the app is not foreground")；
 *  - 系统还注册了 OnUidImportanceListener(阈值 200)，App 退到后台越过该阈值时会自动 unregisterApp()。
 *  - 前台服务运行期间进程 importance = IMPORTANCE_FOREGROUND_SERVICE(125) ≤ 200，
 *    所以即使界面被系统配对页挤掉，也能保持/重新注册 HID 键盘鼠标。
 *
 * 因此只在「配对/发现/连接窗口」内、App 退到后台时短暂启动（最长 MAX_ALIVE_MS），
 * 窗口结束或回到前台立即停止；未处于配对窗口的正常退后台、划掉后台行为完全不变。
 */
class HidKeepAliveService : Service() {

    companion object {
        private const val TAG = "HidKeepAlive"
        private const val CHANNEL_ID = "hid_keep_alive"
        private const val NOTIFICATION_ID = 0x574B
        /** 单次最长保活时间，避免广播异常时长期驻留 */
        private const val MAX_ALIVE_MS = 5 * 60 * 1000L
        private const val RETRY_INTERVAL_MS = 2_500L

        @Volatile
        private var running = false

        /** 后台配对窗口内拉起前台服务；已在运行时只重置状态、不重复建通知 */
        fun start(context: Context) {
            try {
                val app = context.applicationContext
                val intent = Intent(app, HidKeepAliveService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "启动保活服务失败(已忽略)", e)
            }
        }

        fun stop(context: Context) {
            running = false
            try {
                val app = context.applicationContext
                app.stopService(Intent(app, HidKeepAliveService::class.java))
            } catch (e: Throwable) {
                Log.w(TAG, "停止保活服务失败(已忽略)", e)
            }
        }

        fun isRunning(): Boolean = running
    }

    private val handler = Handler(Looper.getMainLooper())
    private var startedAt = 0L
    private var ticking = false
    private val keepRunnable = object : Runnable {
        override fun run() {
            if (!ticking || !running) return
            try {
                if (SystemClock.elapsedRealtime() - startedAt >= MAX_ALIVE_MS) {
                    Log.d(TAG, "保活超时，自动停止")
                    stopSelf()
                    return
                }
                // 后台也持续尝试保持/恢复 HID 注册：前台服务期间系统允许 registerApp
                HidDeviceManager.get(this@HidKeepAliveService).ensureRegistered()
            } catch (e: Throwable) {
                Log.w(TAG, "后台保活重试注册失败(已忽略)", e)
            }
            handler.postDelayed(this, RETRY_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "配对时保持键鼠连接",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "配对/连接期间保持蓝牙键鼠注册"
                    setShowBadge(false)
                    enableVibration(false)
                    enableLights(false)
                }
                nm.createNotificationChannel(ch)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "创建通知渠道失败", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = true
        try {
            val n = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_mouse)
                .setContentTitle("腕上鼠标 · 正在保持连接")
                .setContentText("配对/连接期间保持蓝牙键鼠可用")
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, n)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "启动前台通知失败", e)
        }
        // 10.2.4：每次 onStartCommand 都重置计时并重启轮询链。
        // 原先只在 !ticking 时才启动：stop() 直接置 running=false 后，轮询下一次执行会直接 return 断链，
        // 若服务还没销毁就再次 start（例如窗口到期后马上又来配对广播），ticking 仍为 true，
        // 轮询与“最长保活”都不会恢复，变成只挂通知不重试注册的空壳。
        startedAt = SystemClock.elapsedRealtime()
        ticking = true
        handler.removeCallbacks(keepRunnable)
        handler.post(keepRunnable)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ticking = false
        running = false
        handler.removeCallbacks(keepRunnable)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (ignored: Throwable) {
        }
        super.onDestroy()
    }

    /** 用户从最近任务划掉：后台必须一起结束，交由 App 统一清理 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            App.markTaskCleared()
        } catch (ignored: Throwable) {
        }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }
}
