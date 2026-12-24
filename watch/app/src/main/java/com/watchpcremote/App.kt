package com.watchpcremote

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * 两件事：
 *  1. 尽早安装全局崩溃钩子(Application.onCreate 比任何 Activity 都早)；
 *  2. 按「前台 Activity 数量」管理 HID 注册生命周期。
 *
 * v8.2.0 后台驻留修复：
 * BluetoothHidDevice.registerApp 会把回调 binder 交给系统蓝牙服务并维持 SDP 记录，
 * 相当于系统服务长期绑定本应用 —— 表现为清掉后台后进程仍被拉起/保留，
 * 且强杀后蓝牙栈要清理旧注册，新进程注册被推迟，冷启动特别久。
 * 因此只在「至少有一个界面在前台」时保持 HID 注册；最后一个界面 onStop 后
 * 延迟一小段时间注销注册，页面间切换(计数不归零)不影响连接。
 */
class App : Application() {

    private val lifecycleHandler = Handler(Looper.getMainLooper())
    private var foregroundCount = 0

    /** 短暂延迟再释放：容忍系统弹窗，同时让注销尽量赶在系统清后台之前完成(v8.3.0 由 1.5s 缩到 300ms) */
    private val releaseRunnable = Runnable {
        if (foregroundCount == 0) {
            try {
                HidDeviceManager.get(this@App).release()
            } catch (e: Throwable) {
                Log.w("WatchApp", "注销 HID 注册失败(已忽略)", e)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            CrashHandler.init(this)
        } catch (ignored: Throwable) {
            // 钩子安装失败也不能影响启动
        }

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                foregroundCount++
                lifecycleHandler.removeCallbacks(releaseRunnable)
                if (foregroundCount == 1) {
                    try {
                        HidDeviceManager.get(this@App).init()
                    } catch (e: Throwable) {
                        Log.w("WatchApp", "初始化 HID 失败(已忽略，App 仍可用)", e)
                    }
                }
            }

            override fun onActivityStopped(activity: Activity) {
                foregroundCount--
                if (foregroundCount <= 0) {
                    foregroundCount = 0
                    lifecycleHandler.removeCallbacks(releaseRunnable)
                    lifecycleHandler.postDelayed(releaseRunnable, 300L)
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /**
     * v8.3.0 兜底：UI 完全隐藏 / 内存吃紧时系统回调比 300ms 定时器更早、更可靠，
     * 立即注销 HID 注册，减少「用户马上进后台管理器强杀 → 蓝牙服务仍持有注册」的窗口。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (foregroundCount == 0 && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            lifecycleHandler.removeCallbacks(releaseRunnable)
            releaseRunnable.run()
        }
    }
}
