package com.watchpcremote

import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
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
    /** 9.6.24：冷启动关键路径不做任何 AMS/蓝牙 binder 调用，全部推迟 2 秒后初始化 */
    private var deferredInitDone = false
    private val deferredInitRunnable = Runnable { initDeferred() }
    /** 9.6.26：异步补拉轻量待命守护，绝不在生命周期回调中同步 startService */
    private val startGuardRunnable = Runnable {
        if (foregroundCount == 0 && !userClearedTask && keepHidInBackground()) {
            ScreenOffLockService.start(this@App)
        }
    }
    /** 9.6.13：进程级熄屏/亮屏监听，只在熄屏倒计时期间启停前台守护 */
    private val screenOffReceiver = ScreenOffReceiver()
    /** 9.6.17：系统权限弹窗展示期间暂停 HID 注销，避免同步蓝牙 binder 与权限事务竞态 */
    @Volatile
    private var permissionRequesting = false
    private val permissionResetRunnable = Runnable { permissionRequesting = false }
    /**
     * 9.6.18：蓝牙配对/发现窗口内不注销 HID 注册。
     * App 退到系统蓝牙设置或电脑端发起配对时，300ms 后 release() 会 unregisterApp 清掉 SDP 记录，
     * 电脑端做 HID 服务发现时只看得到普通蓝牙设备、识别不出鼠标/键盘。
     */
    @Volatile
    private var pairingWindowUntil = 0L
    private fun inPairingWindow(): Boolean = System.currentTimeMillis() < pairingWindowUntil
    private val pairingWindowReleaseRunnable = Runnable {
        // 10.2.1：先停掉配对保活前台服务；10.2.3：窗口到期时前台也一并停（现在点扫描/配对前台就会保活，不再只在后台）
        HidKeepAliveService.stop(this@App)
        if (foregroundCount == 0) requestReleaseIfBackground()
    }
    private val pairingReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val now = System.currentTimeMillis()
            val bondState = if (action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            } else -1
            val scanMode = if (action == BluetoothAdapter.ACTION_SCAN_MODE_CHANGED) {
                intent.getIntExtra(BluetoothAdapter.EXTRA_SCAN_MODE, BluetoothAdapter.SCAN_MODE_NONE)
            } else -1
            val adapterState = if (action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF)
            } else -1
            val starting = action == BluetoothAdapter.ACTION_DISCOVERY_STARTED ||
                action == BluetoothDevice.ACTION_ACL_CONNECTED ||
                action == BluetoothDevice.ACTION_PAIRING_REQUEST ||
                bondState == BluetoothDevice.BOND_BONDING ||
                scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE ||
                adapterState == BluetoothAdapter.STATE_ON
            // 配对/发现开始保活 3 分钟；配对成功/取消后收敛为 60 秒给电脑端完成 HID 服务发现，
            // 避免用户点了扫描/配对后保活通知白白挂满 3 分钟（10.2.3）
            val pairFinished = bondState == BluetoothDevice.BOND_BONDED || bondState == BluetoothDevice.BOND_NONE
            pairingWindowUntil = when {
                starting -> now + 180_000L
                pairFinished -> now + 60_000L
                else -> maxOf(pairingWindowUntil, now + 60_000L)
            }
            // 绝不在 onReceive 中同步调用蓝牙 binder，避免与系统配对/启动事务竞态卡图标页
            lifecycleHandler.post {
                try {
                    HidDeviceManager.get(this@App).ensureRegistered()
                } catch (e: Throwable) {
                    Log.w("WatchApp", "配对期间确保 HID 注册失败(已忽略)", e)
                }
            }
            // 10.2.1：配对/连接窗口内如果 App 已被系统配对页挤到后台，立刻拉起轻量前台服务。
            // 前台服务期间进程 importance=125 ≤ 系统 200 门槛，系统不再自动注销 HID，后台也能重新 registerApp；
            // 没有前台服务时系统会在退后台瞬间 unregisterApp，之后再注册直接返回 false（not foreground）。
            if (foregroundCount == 0 && !userClearedTask) {
                lifecycleHandler.post {
                    if (foregroundCount == 0 && !userClearedTask && inPairingWindow()) {
                        HidKeepAliveService.start(this@App)
                    }
                }
            }
            // 10.2.1：统一按窗口到期时间排一次收尾（原先只在 BONDED/BOND_NONE/DISCOVERY_FINISHED 时才排，
            // 只收到 BOND_BONDING 后无后续事件时窗口过期也没人清理）
            lifecycleHandler.removeCallbacks(pairingWindowReleaseRunnable)
            lifecycleHandler.postDelayed(
                pairingWindowReleaseRunnable,
                (pairingWindowUntil - now).coerceAtLeast(1_000L)
            )
        }
    }

    /** 9.6.5：仅在「开关开 + 已连接电脑」时后台保留 HID 注册；未连电脑照原逻辑注销，不占后台不耗电 */
    /** 9.7.1：用户划掉最近任务后强制返回 false，让延迟 releaseRunnable 真正断开 HID 连接与注册 */
    private fun keepHidInBackground(): Boolean = try {
        !userClearedTask && Settings(this).screenOffAutoLock && HidDeviceManager.get(this).connected.value
    } catch (e: Throwable) {
        false
    }

    /** 短暂延迟再释放：容忍系统弹窗，同时让注销尽量赶在系统清后台之前完成(v8.3.0 由 1.5s 缩到 300ms) */
    private val releaseRunnable = Runnable {
        // 10.2.1：划掉后台时即使仍在配对窗口内也必须注销，避免残留
        if (foregroundCount == 0 && (userClearedTask ||
                (!keepHidInBackground() && !permissionRequesting && !inPairingWindow()))
        ) {
            HidKeepAliveService.stop(this@App)
            try {
                HidDeviceManager.get(this@App).release()
            } catch (e: Throwable) {
                Log.w("WatchApp", "注销 HID 注册失败(已忽略)", e)
            }
        }
    }

    /** 9.6.17：权限弹窗期间调用，60 秒后自动复位，防止回调丢失导致永不注销 HID */
    fun setPermissionRequesting(active: Boolean) {
        permissionRequesting = active
        lifecycleHandler.removeCallbacks(permissionResetRunnable)
        if (active) lifecycleHandler.postDelayed(permissionResetRunnable, 60_000L)
    }

    /** 9.6.9：后台已确认断连时，由守护服务调用，统一走 releaseRunnable 注销 HID 注册 */
    fun requestReleaseIfBackground() {
        if (foregroundCount == 0) {
            lifecycleHandler.removeCallbacks(releaseRunnable)
            lifecycleHandler.postDelayed(releaseRunnable, 300L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        try {
            CrashHandler.init(this)
        } catch (ignored: Throwable) {
            // 钩子安装失败也不能影响启动
        }
        // 9.6.24：冷启动只做崩溃钩子与生命周期回调，所有 AMS/蓝牙 binder 全部推迟 2 秒，
        // 彻底避开 Wear OS 启动窗口事务，杜绝「一直卡在系统图标第一屏」。
        lifecycleHandler.removeCallbacks(deferredInitRunnable)
        lifecycleHandler.postDelayed(deferredInitRunnable, 2_000L)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                foregroundCount++
                lifecycleHandler.removeCallbacks(releaseRunnable)
                if (foregroundCount == 1) {
                    // 10.2.1：回到前台后不再需要配对保活前台服务
                    // 10.2.3：用户点「扫描附近设备 / 配对」后前台也会保活，窗口内回前台不能停，
                    // 只在窗口已过（异常残留）时才清掉。
                    if (!inPairingWindow()) HidKeepAliveService.stop(this@App)
                    // 9.7.1：用户主动重新打开应用，解除「划掉后台」闸门，恢复正常连接与守护逻辑
                    clearTaskCleared()
                    // 9.6.24：HID getProfileProxy 也是蓝牙 binder，冷启动期间延后 1.5 秒，
                    // 避免与 LauncherActivity 窗口事务竞态卡在第一屏
                    lifecycleHandler.postDelayed({
                        if (foregroundCount > 0) {
                            try {
                                HidDeviceManager.get(this@App).ensureRegistered()
                            } catch (e: Throwable) {
                                Log.w("WatchApp", "初始化 HID 失败(已忽略，App 仍可用)", e)
                            }
                        }
                    }, 1_500L)
                    // 9.6.13：亮屏进前台不再启动守护服务；只在熄屏广播时由 ScreenOffReceiver 拉起
                }
            }

            override fun onActivityStopped(activity: Activity) {
                foregroundCount--
                if (foregroundCount <= 0) {
                    foregroundCount = 0
                    lifecycleHandler.removeCallbacks(releaseRunnable)
                    lifecycleHandler.postDelayed(releaseRunnable, 300L)
                    // 10.2.1：处于配对/连接窗口内退到后台（如被系统配对页挤掉），
                    // 立刻拉起轻量前台服务保住进程 importance，让 HID 注册得以保持/后台重试；
                    // 已连电脑且开着熄屏守护时由 ScreenOffLockService 负责留存，不重复启动。
                    if (!userClearedTask && !keepHidInBackground() && inPairingWindow()) {
                        HidKeepAliveService.start(this@App)
                    }
                    // 9.6.26：开关开 + 已连电脑时，退到后台补上轻量待命通知，让「查看后台活动」可见
                    // 9.7.1：用户划掉后台后不得再补拉，否则 onTaskRemoved 刚停的服务会被重新拉起
                    lifecycleHandler.removeCallbacks(startGuardRunnable)
                    if (!userClearedTask && keepHidInBackground()) {
                        lifecycleHandler.postDelayed(startGuardRunnable, 1_200L)
                    }
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** 9.6.24：冷启动 2 秒后再注册广播与 HID 连接监听，避开系统启动事务 */
    private fun initDeferred() {
        if (deferredInitDone) return
        deferredInitDone = true
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, filter)
            }
        } catch (e: Throwable) {
            Log.w("WatchApp", "注册熄屏监听失败(已忽略)", e)
        }
        try {
            val btFilter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                // 10.2.1：补充配对/可发现/蓝牙重开三类信号，用于配对窗口判定与后台保活
                addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
                addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(pairingReceiver, btFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(pairingReceiver, btFilter)
            }
        } catch (e: Throwable) {
            Log.w("WatchApp", "注册配对窗口监听失败(已忽略)", e)
        }
        try {
            // 全局监听 HID 连接变化：断连时停守护，不主动注销 HID 注册(v9.6.19)
            HidDeviceManager.get(this).addConnectionListener { connected, _ ->
                Log.d("WatchApp", "HID 连接变化 connected=$connected，同步熄屏守护")
                // 9.6.25：测试模式不依赖电脑连接，蓝牙波动不得中断测试
                if (!connected && !ScreenOffLockService.testMode) {
                    ScreenOffLockService.stop(this@App)
                } else if (connected) {
                    // 9.6.26：连上电脑且开关开时自动拉起轻量后台待命（延迟 1.5 秒，避开连接回调事务）
                    // 9.7.1：划掉后台后不再拉起
                    lifecycleHandler.removeCallbacks(startGuardRunnable)
                    lifecycleHandler.postDelayed({
                        try {
                            if (!userClearedTask && Settings(this@App).screenOffAutoLock &&
                                HidDeviceManager.get(this@App).connected.value
                            ) {
                                ScreenOffLockService.start(this@App)
                            }
                        } catch (e: Throwable) {
                            Log.w("WatchApp", "连上电脑后启动后台待命失败(已忽略)", e)
                        }
                    }, 1_500L)
                }
            }
        } catch (e: Throwable) {
            Log.w("WatchApp", "注册连接监听失败(已忽略)", e)
        }
        // 若这 2 秒内已经熄屏，补一次守护检查，避免延迟注册漏掉首次熄屏
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            if (!userClearedTask && pm?.isScreenOn == false) ScreenOffLockService.start(this)
        } catch (e: Throwable) {
            Log.w("WatchApp", "延迟熄屏补检失败(已忽略)", e)
        }
        // 9.6.26：冷启动后若已连上电脑且开关开，异步补拉轻量后台待命
        // 9.7.1：须有界面在前台且未被划掉后台，避免冷启动无端拉起常驻服务
        lifecycleHandler.postDelayed({
            try {
                if (!userClearedTask && foregroundCount > 0 &&
                    Settings(this@App).screenOffAutoLock &&
                    HidDeviceManager.get(this@App).connected.value
                ) {
                    ScreenOffLockService.start(this@App)
                }
            } catch (e: Throwable) {
                Log.w("WatchApp", "冷启动后补拉后台待命失败(已忽略)", e)
            }
        }, 1_200L)
        // 10.2.2：启动 6 秒后（2 秒延迟后 + 再 4 秒）后台合并旧的「腕上PC」备份文件夹到「腕控PC」，
        // 不占冷启动关键路径；失败静默，进备份页时也会再触发一次
        lifecycleHandler.postDelayed({
            try {
                BackupDirMigrator.migrateAsync(this)
            } catch (e: Throwable) {
                Log.w("WatchApp", "启动后台迁移旧备份文件夹失败(已忽略)", e)
            }
        }, 4_000L)
    }

    /**
     * v8.3.0 兜底：UI 完全隐藏 / 内存吃紧时系统回调比 300ms 定时器更早、更可靠，
     * 立即注销 HID 注册，减少「用户马上进后台管理器强杀 → 蓝牙服务仍持有注册」的窗口。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (foregroundCount == 0 && !keepHidInBackground() && !permissionRequesting && !inPairingWindow() &&
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            lifecycleHandler.removeCallbacks(releaseRunnable)
            releaseRunnable.run()
        }
    }

    companion object {
        @Volatile
        private var instance: App? = null

        /** 9.6.9：当前是否有界面在前台，供熄屏守护服务判断能否注销 HID */
        fun hasForegroundActivity(): Boolean = instance?.let { it.foregroundCount > 0 } ?: false

        /**
         * 9.7.1：用户把前台任务从最近任务划掉后置位。
         * 作用：① 阻断所有自动拉起熄屏守护的路径（onActivityStopped 补拉、连接回调、冷启动补拉、熄屏广播）；
         * ② 让 keepHidInBackground() 返回 false，使已排队的延迟 releaseRunnable 真正断开 HID 连接与 SDP 注册。
         * 只在进程内有效；用户再次主动点击图标打开应用时由 onActivityStarted 清除。
         */
        @Volatile
        private var userClearedTask = false

        fun isTaskCleared(): Boolean = userClearedTask

        fun clearTaskCleared() {
            userClearedTask = false
        }

        /**
         * 10.2.3：用户在蓝牙页点「扫描附近设备」「配对 / 连接设备」时立刻调用 ——
         * 不再等 App 退到后台或被系统配对页挤掉，当场进入配对保活窗口并启动轻量前台服务：
         * 进程 importance 立刻变为 125(≤ 系统 200 门槛)，三星等设备上系统弹配对框的瞬间
         * HID 也不会被注销，配对页退出后电脑端能直接识别出鼠标/键盘。
         * 窗口默认 3 分钟，到期（pairingWindowReleaseRunnable）或划掉后台即停。
         */
        fun beginPairingKeepAlive(context: Context, durationMs: Long = 3 * 60 * 1000L) {
            val app = instance ?: return
            if (userClearedTask) return
            try {
                val now = System.currentTimeMillis()
                app.pairingWindowUntil = maxOf(app.pairingWindowUntil, now + durationMs)
                app.lifecycleHandler.removeCallbacks(app.pairingWindowReleaseRunnable)
                app.lifecycleHandler.postDelayed(
                    app.pairingWindowReleaseRunnable,
                    (app.pairingWindowUntil - now).coerceAtLeast(1_000L)
                )
                // 不在调用方(点击回调)里同步碰蓝牙 binder，统一丢到主线程队列异步执行
                app.lifecycleHandler.post {
                    try {
                        HidDeviceManager.get(app).ensureRegistered()
                    } catch (e: Throwable) {
                        Log.w("WatchApp", "配对保活: 确保 HID 注册失败(已忽略)", e)
                    }
                    if (!userClearedTask) HidKeepAliveService.start(app)
                }
            } catch (e: Throwable) {
                Log.w("WatchApp", "开启配对保活失败(已忽略)", e)
            }
        }

        /** 10.2.4：取消「等待手机/电脑连入」或提前结束配对保活窗口 */
        fun endPairingKeepAlive() {
            val app = instance ?: return
            app.lifecycleHandler.apply {
                removeCallbacks(app.pairingWindowReleaseRunnable)
                post {
                    app.pairingWindowUntil = 0L
                    HidKeepAliveService.stop(app)
                    if (app.foregroundCount == 0) app.requestReleaseIfBackground()
                }
            }
        }

        /** 不在此处同步调用任何蓝牙/AMS binder，只置位并异步排一次延迟释放 */
        fun markTaskCleared() {
            userClearedTask = true
            instance?.let { app ->
                // 10.2.1：划掉后台时连配对保活服务一并停止
                HidKeepAliveService.stop(app)
                app.lifecycleHandler.apply {
                    removeCallbacks(app.startGuardRunnable)
                    removeCallbacks(app.releaseRunnable)
                    postDelayed(app.releaseRunnable, 600L)
                }
            }
        }
    }
}
