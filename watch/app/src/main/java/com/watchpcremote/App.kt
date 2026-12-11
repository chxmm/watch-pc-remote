package com.watchpcremote

import android.app.Application

/**
 * 只做一件事：尽早安装全局崩溃钩子。
 * Application.onCreate 比任何 Activity 都早，能覆盖到 Activity 创建之前的崩溃。
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            CrashHandler.init(this)
        } catch (ignored: Throwable) {
            // 钩子安装失败也不能影响启动
        }
    }
}
