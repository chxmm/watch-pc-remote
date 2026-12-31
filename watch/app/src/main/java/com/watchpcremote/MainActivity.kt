package com.watchpcremote

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.WindowManager
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 主界面，四种模式循环切换(7.2.0 起加入触摸板)：
 *  0 = 不操控(默认，进应用先不动鼠标)
 *  1 = 触摸板模式：点「触摸板」入口 → 确认 → 全屏手指滑动控制光标
 *  2 = 刷视频模式：方向键 / W·S / 滚轮(设置里切换)+ 表冠翻页
 *  3 = 鼠标模式：抬手左右摆动手腕控制鼠标
 * - 键盘/快捷键、锁屏(二次确认)、设置、蓝牙管理入口
 * - 表冠旋转(ACTION_SCROLL)在鼠标模式=滚轮，在刷视频模式=上下翻页；触摸板模式停用
 */
class MainActivity : Activity() {

    private lateinit var hid: HidDeviceManager
    private lateinit var gesture: GestureEngine
    private lateinit var settings: Settings
    private val vibrator: Vibrator? by lazy { getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator }

    // 手表常亮：FLAG_KEEP_SCREEN_ON + 熄屏倒计时(无操作到达设定时间后熄屏)
    private val screenHandler = Handler(Looper.getMainLooper())
    private val screenOffRunnable = Runnable { applyScreenOff() }

    private lateinit var statusText: TextView
    private lateinit var modeText: TextView
    private lateinit var mainScroll: ScrollView
    // 6.0.0 顶部时间浮层(点击穿透)；6.2.0 起常驻显示，不随滑动/表冠隐藏
    private var topClock: TextView? = null
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockTickRunnable = object : Runnable {
        override fun run() {
            updateClockText()
            clockHandler.postDelayed(this, 1000L)
        }
    }
    // v8.2.0：自动检查更新延后到首帧之后，避免与蓝牙 profile 注册抢手表 CPU/网络拖慢冷启动
    private val autoCheckRunnable = Runnable { maybeAutoCheckUpdate() }
    /** 10.0.0：自动连蓝牙（默认关），延后到首帧稳定后回连上次主机 */
    private val autoConnectRunnable = Runnable { tryAutoConnectBluetooth() }

    // 懒初始化：对象构造期间不做任何可能抛异常的事(构造期崩溃没有任何 try-catch 拦得住)
    private val lockHandler: android.os.Handler by lazy { android.os.Handler(mainLooper) }
    private lateinit var btnMode: Button
    private lateinit var btnTouchpad: Button   // 7.2.0 触摸板入口(仅触摸板模式可见，位于切模式按钮上方)
    private lateinit var btnPrev: Button
    private lateinit var btnNext: Button
    private lateinit var btnKeyboard: Button
    private lateinit var btnHide: Button
    private lateinit var btnSettings: Button
    private lateinit var btnBluetooth: Button
    private lateinit var btnLeft: Button
    private lateinit var btnRight: Button
    private lateinit var btnMiddle: Button
    private lateinit var btnRecenter: Button

    // 7.2.0 四模式：0=不操控 1=触摸板 2=刷视频 3=手势鼠标
    private var mode = MODE_IDLE

    companion object {
        private const val MODE_IDLE = 0
        private const val MODE_TOUCHPAD = 1
        private const val MODE_VIDEO = 2
        private const val MODE_MOUSE = 3
        private const val REQ_TOUCHPAD = 2001
        // 6.1.0：首页表冠滚动步幅改为读「表冠滑动幅度」设置(settings.crownStepDp)，不再写死 56dp
        // 5.8.0：进程级「本次打开已自动检查」标志——冷启动检查一次后，本次使用期间
        // 切页面/回前台都不再重复检查；只有下次真正重新打开应用(进程重启)才再查一次。
        private var autoCheckDone = false
        /** 9.6.11：主页真正进入前台后置 true，供启动页判断是否需要走恢复入口 */
        @Volatile
        var entered = false
            private set
    }

    private val videoMode: Boolean get() = mode == MODE_VIDEO

    // 表冠节流（震动统一交给 CrownHaptics）
    private var lastCrownTime = 0L
    // 不操控模式的页面滚动用平滑跟随(震动仍走首页 crownVibration 统一节流)
    private var idleScroll: CrownScrollHelper? = null

    // ===== 5.7.0 首页自动检测更新 =====
    private var updateDlg: AlertDialog? = null       // 发现新版本弹窗
    private var homeProgressDlg: AlertDialog? = null // 下载进度弹窗
    private var homeInstallDlg: AlertDialog? = null  // 下载完成安装弹窗
    private var pendingUpdateInfo: UpdateManager.UpdateInfo? = null
    private var pendingUpdateApk: File? = null
    private val updatePermissionCode = 1002

    /**
     * 启动兜底：任何一步初始化异常都曾导致一打开就闪退。
     * 这里把每个环节单独 try-catch，单点失败只记录日志 + 落盘崩溃原因，绝不整个 Activity 崩溃。
     * 返回 true 表示这一步成功，调用方可据此决定是否走降级路径。
     */
    private inline fun safeStep(tag: String, block: () -> Unit): Boolean {
        return try {
            block()
            true
        } catch (e: Throwable) {
            Log.e("WatchStartup", "[$tag] 初始化失败(已降级，不会闪退)", e)
            CrashHandler.record("主界面-$tag", e)
            false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        try {
            super.onCreate(savedInstanceState)
        } catch (e: Throwable) {
            // super 阶段失败无法恢复，但要把原因落盘，下次启动能看到
            CrashHandler.record("主界面-super.onCreate", e)
        }

        // 1) 布局与设置
        val inflateOk = safeStep("布局") { setContentView(R.layout.activity_main) }
        safeStep("设置") { settings = Settings(this); CrownHaptics.bind(this) }
        // 不操控模式表冠平滑滚动(震动交给首页统一节流，故这里关闭辅助类自带震动)
        safeStep("平滑滚动") {
            if (::settings.isInitialized) idleScroll = CrownScrollHelper(this, settings, enableVibration = false)
        }

        // 2) 权限、HID、手势引擎：各自独立，任何一个失败不影响其它
        // 9.6.24：权限弹窗延后到首帧后，避免与冷启动窗口事务叠加卡在第一屏
        safeStep("HID单例") { hid = HidDeviceManager.get(this) }
        // 首页也静默注册 HID 服务(只注册 SDP，不连接任何设备)：
        // 这样不进蓝牙管理页、直接在电脑上添加设备时也能发现本手表。
        // init() 幂等，且注册成功不会再自动连接，符合「不要一进软件自动连接」的要求。
        // v8.3.0：HID 注册统一由 App 的前台 Activity 计数在 onStart 时触发，
        // 不再在 onCreate 里抢先注册，减少被系统拉起后立刻重新挂上 SDP 的几率
        safeStep("手势引擎") {
            gesture = GestureEngine(this) { dx, dy ->
                try {
                    // 9.1.0：传感器单时基直接发报告(四舍五入+残差累加，与 WearMouse 一致)，
                    // 不再叠加第二个节拍器，避免双时钟拍频导致「一顿一顿」
                    hid.sendGestureMove(dx, dy)
                } catch (e: Throwable) {
                    // 连接已断开，忽略
                }
            }
        }
        // 连接状态：用普通回调，不再用协程。
        // 协程主调度器初始化发生在对象构造期，任何 try-catch 都拦不住，是目前唯一的裸奔风险点。
        safeStep("连接回调") { hid.onConnectionChanged = { c, n -> onHidStateChanged(c, n) } }
        // 不再在启动时自动注册 HID / 自动连接电脑。
        // 注册与连接全部放到「蓝牙设备管理」页，由用户手动点击后才进行，
        // 避免 App 一打开就自动连上、干扰电脑端输入配对码。
        // hid 单例仍在此创建，保证主页的连接状态监听可用。

        // 3) 控件绑定：XML 布局不可用时，改用纯代码界面兜底(不依赖任何资源)
        val boundOk = if (inflateOk) safeStep("绑定控件") { bindViews() } else false
        if (!boundOk) {
            safeStep("降级界面") {
                buildFallbackUi()
                bindViews()
            }
        }

        safeStep("按钮监听") { setupListeners() }
        safeStep("刷新状态") { refreshStatus() }
        safeStep("模式界面") { updateModeUI() }
        safeStep("控件状态") { updateControls() }
        safeStep("圆屏留白") { applyRoundPadding() }
        // v8.2.0：自动检测更新改到 onResume 延后执行，先让界面与蓝牙注册完成
        // 8.0.1 本地测试版：首次启动显示一次使用引导。
        // 放在所有初始化之后，且 HID 单例基于 applicationContext，本页跳转不影响首页的静默 HID 注册。
        safeStep("使用引导") {
            if (::settings.isInitialized && !settings.guideShown) {
                startActivity(Intent(this, GuideActivity::class.java))
            }
        }
    }

    /** 主动刷新一次连接状态(进页面/回前台时调用) */
    private fun refreshStatus() {
        val connected = hid.connected.value
        statusText.text = if (connected) {
            "已连接：" + hid.deviceName.value
        } else {
            "未连接 · 请到「蓝牙设备管理」手动连接"
        }
        updateControls()
    }

    /** HID 连接状态变化回调(主线程) */
    private fun onHidStateChanged(connected: Boolean, name: String?) {
        try {
            statusText.text = if (connected) {
                "已连接：" + (name ?: "")
            } else {
                "未连接 · 请到「蓝牙设备管理」手动连接"
            }
            updateControls()
            if (connected) feedback(45L)
        } catch (e: Throwable) {
            CrashHandler.record("主界面-连接状态回调", e)
        }
    }

    private fun bindViews() {
        statusText = findViewById(R.id.status)
        modeText = findViewById(R.id.mode)
        mainScroll = findViewById(R.id.main_scroll)
        topClock = try { findViewById<TextView>(R.id.top_clock) } catch (e: Throwable) { null }
        btnMode = findViewById(R.id.btn_mode)
        btnTouchpad = findViewById(R.id.btn_touchpad)
        btnPrev = findViewById(R.id.btn_prev)
        btnNext = findViewById(R.id.btn_next)
        btnKeyboard = findViewById(R.id.btn_keyboard)
        btnHide = findViewById(R.id.btn_hide)
        btnSettings = findViewById(R.id.btn_settings)
        btnBluetooth = findViewById(R.id.btn_bluetooth)
        btnLeft = findViewById(R.id.btn_left)
        btnRight = findViewById(R.id.btn_right)
        btnMiddle = findViewById(R.id.btn_middle)
        btnRecenter = findViewById(R.id.btn_recenter)
    }

    /**
     * 纯代码主屏。XML 布局在任何机型上 inflate 失败时，用这一套顶上：
     * 不引用任何 layout / drawable / string 资源，只用 Color 和 Shape，
     * 保证"最坏情况下 App 至少能打开、能看到状态和按钮"。
     */
    private fun buildFallbackUi() {
        val scroll = ScrollView(this).apply {
            id = R.id.main_scroll
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            id = R.id.content_root
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        statusText = TextView(this).apply {
            id = R.id.status
            text = "未连接 · 请到蓝牙设备管理连接"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
        }
        modeText = TextView(this).apply {
            id = R.id.mode
            text = "不操控"
            setTextColor(Color.parseColor("#FF6B6B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(6))
        }
        root.addView(statusText)
        root.addView(modeText)

        btnTouchpad = addFallbackButton(root, R.id.btn_touchpad, "触摸板", "#2F6FED")
        btnMode = addFallbackButton(root, R.id.btn_mode, "切到鼠标", "#2F6FED")
        btnPrev = addFallbackButton(root, R.id.btn_prev, "上一个", "#333338")
        btnNext = addFallbackButton(root, R.id.btn_next, "下一个", "#333338")
        btnLeft = addFallbackButton(root, R.id.btn_left, "左键", "#333338")
        btnRight = addFallbackButton(root, R.id.btn_right, "右键", "#333338")
        btnMiddle = addFallbackButton(root, R.id.btn_middle, "中键", "#333338")
        btnRecenter = addFallbackButton(root, R.id.btn_recenter, "回中", "#333338")
        btnKeyboard = addFallbackButton(root, R.id.btn_keyboard, "键盘/快捷键", "#333338")
        btnHide = addFallbackButton(root, R.id.btn_hide, "锁屏", "#A31824")
        btnBluetooth = addFallbackButton(root, R.id.btn_bluetooth, "蓝牙设备管理", "#333338")
        btnSettings = addFallbackButton(root, R.id.btn_settings, "设置", "#333338")

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun addFallbackButton(
        parent: LinearLayout,
        id: Int,
        label: String,
        color: String
    ): Button {
        val b = Button(this)
        b.id = id
        b.text = label
        b.setTextColor(Color.WHITE)
        b.textSize = 17f
        b.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 18f * resources.displayMetrics.density
            setColor(Color.parseColor(color))
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60))
        lp.topMargin = dp(6)
        parent.addView(b, lp)
        return b
    }

    private fun setupListeners() {
        // 7.5.0 模式循环：触摸板开关打开时四模式(不操控→触摸板→刷视频→手势鼠标)，
        // 关闭时跳过触摸板，只循环三模式(不操控→刷视频→手势鼠标)
        btnMode.setOnClickListener {
            mode = nextMode()
            updateModeUI()
            feedback(25L)
        }

        // 7.2.0 触摸板入口：仅触摸板模式可见，点击弹确认框，确认后进入全屏触摸板
        btnTouchpad.setOnClickListener { confirmTouchpad() }

        // 刷视频：上/下一个(具体发方向键 / W·S / 滚轮，由设置里的"刷视频翻页"决定)
        btnPrev.setOnClickListener { scrollPage(-1) }
        btnNext.setOnClickListener { scrollPage(1) }

        btnLeft.setOnClickListener {
            if (!requireConnected()) return@setOnClickListener
            hid.sendMouse(true, false, false, 0, 0, 0)
            android.os.Handler(mainLooper).postDelayed({ hid.sendMouse(false, false, false, 0, 0, 0) }, 60)
            crownVibration() // 左右键点击也给反馈，并受「震动间隔」控制
        }
        btnRight.setOnClickListener {
            if (!requireConnected()) return@setOnClickListener
            hid.sendMouse(false, true, false, 0, 0, 0)
            android.os.Handler(mainLooper).postDelayed({ hid.sendMouse(false, false, false, 0, 0, 0) }, 60)
            crownVibration() // 左右键点击也给反馈，并受「震动间隔」控制
        }

        // 4.5.0「中键」：鼠标中键(滚轮按下)，buttons 位 2
        btnMiddle.setOnClickListener {
            if (!requireConnected()) return@setOnClickListener
            hid.sendMouse(false, false, true, 0, 0, 0)
            android.os.Handler(mainLooper).postDelayed({ hid.sendMouse(false, false, false, 0, 0, 0) }, 60)
            crownVibration()
        }

        // 4.5.0「回中」：把光标送回屏幕正中间；9.6.8 按回中实际耗时暂停手势，避免回中未结束就被摆腕打断
        btnRecenter.setOnClickListener {
            if (!requireConnected()) return@setOnClickListener
            val (w, h) = settings.recenterScreen
            val duration = hid.recenter(w, h)
            if (duration < 0) {
                Toast.makeText(this, "回中失败，请检查连接", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            gesture.enabled = false
            android.os.Handler(mainLooper).postDelayed({
                if (mode == MODE_MOUSE && hid.connected.value) gesture.enabled = true
            }, duration)
            crownVibration()
            Toast.makeText(this, "正在回到屏幕正中间…", Toast.LENGTH_SHORT).show()
        }

        btnKeyboard.setOnClickListener {
            startActivity(Intent(this, KeyboardActivity::class.java))
        }
        btnHide.setOnClickListener { confirmLock() }
        // 长按锁屏按钮也可直接触发(需按住 1.2 秒，防误触)
        btnHide.setOnLongClickListener {
            Toast.makeText(this, "长按锁屏", Toast.LENGTH_SHORT).show()
            doLock()
            true
        }
        btnSettings.setOnClickListener {
            // 先进入设置分类首页，再选具体分类，避免所有设置一口气铺出来太乱
            startActivity(Intent(this, SettingsHomeActivity::class.java))
        }
        btnBluetooth.setOnClickListener {
            startActivity(Intent(this, BluetoothActivity::class.java))
        }
    }

    private fun requireConnected(): Boolean {
        if (!hid.connected.value) {
            Toast.makeText(this, "请先在蓝牙设备管理里连接电脑", Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    /**
     * 刷视频翻页：按设置选三种方式之一发送指令。
     * 0=方向键 ↑↓(KeyMap.UP / DOWN)
     * 1=W / S 键(KeyMap.W / S)
     * 2=鼠标滚轮(保留旧版行为)
     * direction: -1=上一个，1=下一个；"翻页方向反转"对三种方式统一生效。
     */
    private fun scrollPage(direction: Int) {
        if (!requireConnected()) return
        val dir = if (settings.invertScroll) -direction else direction
        when (settings.videoScrollIndex) {
            0 -> hid.tapKeys(KeyMap.MOD_NONE, if (dir < 0) KeyMap.UP else KeyMap.DOWN)
            1 -> hid.tapKeys(KeyMap.MOD_NONE, if (dir < 0) KeyMap.W else KeyMap.S)
            else -> hid.scroll(settings.scrollStep * dir)
        }
        crownVibration()
    }

    /** 锁屏二次确认：弹窗问"确定锁屏吗？"，确认后才执行，避免误触 */
    private fun confirmLock() {
        if (!requireConnected()) return
        AlertDialog.Builder(this)
            .setTitle("锁屏")
            .setMessage("确定要锁屏吗？")
            .setPositiveButton("锁屏") { _, _ -> doLock() }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 执行锁屏，四种方式：
     * 0 = Win+L 直接锁屏；1 = Win+D 显示桌面；
     * 2 = 先 Win+D 显示桌面，等自定义秒数后再 Win+L 锁屏；
     * 3 = 关当前应用(Alt+F4) → 桌面(Win+D) → 睡眠熄屏(Win+X→U→S)。
     */
    private fun doLock() {
        if (!requireConnected()) return
        when (settings.hideAction) {
            0 -> {
                hid.tapKeys(KeyMap.MOD_LGUI, 0x0F) // Win+L
                feedback(90L)
            }
            1 -> {
                hid.tapKeys(KeyMap.MOD_LGUI, 0x07) // Win+D
                feedback(90L)
            }
            2 -> {
                hid.tapKeys(KeyMap.MOD_LGUI, 0x07) // 先显示桌面
                feedback(45L)
                lockHandler.postDelayed({
                    try {
                        if (hid.connected.value) {
                            hid.tapKeys(KeyMap.MOD_LGUI, 0x0F) // 再锁屏
                            feedback(90L)
                        }
                    } catch (e: Throwable) {
                        // 延迟期间连接断开则跳过，不影响主流程
                    }
                }, settings.lockDelayMs.toLong())
            }
            else -> doLockAndSleep()
        }
    }

    /**
     * 关应用 + 睡眠熄屏流程(2.9.0 改进)：
     * Alt+F4 关闭当前最上层应用 → Win+D 桌面 → Win+X → U → S 让电脑真正睡眠熄屏。
     *
     * 关键改动：旧版在锁屏(Win+L)之后才发 Consumer Sleep 报告，
     * 但①锁屏界面打不开 Win+X 菜单、②Consumer Sleep 报告很多电脑不认，
     * 结果屏幕停在登录界面亮着。现在改为用微软推荐的 Win+X→U→S 键盘序列真正睡眠，
     * 且放在锁屏之前执行(睡眠后屏幕直接熄灭，比锁屏更彻底)。
     * 每一步之间留短间隔，让电脑依次处理；只关当前一个应用，不影响其它窗口。
     */
    private fun doLockAndSleep() {
        val step = settings.lockDelayMs.toLong().coerceAtLeast(100L)
        // 1) 关闭当前最上面的应用程序(Alt+F4)
        hid.tapKeys(KeyMap.MOD_LALT, KeyMap.F4)
        feedback(30L)
        // 2) 回到桌面(确保 Win+X 菜单能在桌面环境下打开)
        lockHandler.postDelayed({
            guardedHid { hid.tapKeys(KeyMap.MOD_LGUI, 0x07); feedback(30L) }
        }, step)
        // 3) 真正睡眠熄屏：Win+X → U → S(末尾附带 Consumer Sleep 报告兜底)
        lockHandler.postDelayed({
            guardedHid { hid.sleepByKeys(settings.sleepStepMs); feedback(120L) }
        }, step * 2)
    }

    /** 延迟执行时若已断连则跳过，避免异常 */
    private inline fun guardedHid(block: () -> Unit) {
        try {
            if (hid.connected.value) block()
        } catch (e: Throwable) {
            // 休眠流程中连接断开属正常，忽略
        }
    }

    /** 当前模式名 */
    private fun modeName(m: Int): String = when (m) {
        MODE_IDLE -> "不操控"
        MODE_TOUCHPAD -> "触摸板"
        MODE_VIDEO -> "刷视频"
        else -> "手势鼠标"
    }

    /** 7.5.0 下一个模式：触摸板开关关闭时跳过触摸板；当前正处于触摸板但开关被关掉则退回不操控 */
    private fun nextMode(): Int {
        val tp = settings.touchpadEnabled
        if (!tp && mode == MODE_TOUCHPAD) return MODE_IDLE
        return when (mode) {
            MODE_IDLE -> if (tp) MODE_TOUCHPAD else MODE_VIDEO
            MODE_TOUCHPAD -> MODE_VIDEO
            MODE_VIDEO -> MODE_MOUSE
            else -> MODE_IDLE
        }
    }

    private fun updateModeUI() {
        // 7.5.0 当前正处触摸板模式但触摸板功能被关闭 → 退回不操控
        if (!settings.touchpadEnabled && mode == MODE_TOUCHPAD) mode = MODE_IDLE
        // 切模式按钮文案描述「下一模式」
        btnMode.text = "切到 ${modeName(nextMode())}"
        // 7.5.0 触摸板入口仅「开关打开 且 当前是触摸板模式」时显示；
        // 其它模式一律 GONE 隐藏，修掉之前所有模式都常驻、不消失的 bug
        btnTouchpad.visibility =
            if (settings.touchpadEnabled && mode == MODE_TOUCHPAD) View.VISIBLE else View.GONE

        // 7.4.0 mode 文案统一压到单行短词，避免旧文案(如「触摸板 · 点上方按钮进入」)
        // 在窄屏换行导致高度变化、把下方所有按钮顶上顶下——这是切模式跳动的真正根因。
        modeText.text = modeName(mode)
        when (mode) {
            MODE_IDLE -> {
                btnPrev.visibility = View.GONE
                btnNext.visibility = View.GONE
                btnLeft.visibility = View.GONE
                btnRight.visibility = View.GONE
                gesture.enabled = false
            }
            MODE_TOUCHPAD -> {
                btnPrev.visibility = View.GONE
                btnNext.visibility = View.GONE
                btnLeft.visibility = View.GONE
                btnRight.visibility = View.GONE
                gesture.enabled = false
            }
            MODE_VIDEO -> {
                btnPrev.visibility = View.VISIBLE
                btnNext.visibility = View.VISIBLE
                btnLeft.visibility = View.GONE
                btnRight.visibility = View.GONE
                gesture.enabled = false
            }
            else -> { // MODE_MOUSE 手势鼠标
                btnPrev.visibility = View.GONE
                btnNext.visibility = View.GONE
                btnLeft.visibility = View.VISIBLE
                btnRight.visibility = View.VISIBLE
                gesture.enabled = hid.connected.value
            }
        }
        // 4.5.0：中键 / 回中只属于手势鼠标模式
        val mouseButtons = mode == MODE_MOUSE
        btnMiddle.visibility = if (mouseButtons) View.VISIBLE else View.GONE
        btnRecenter.visibility = if (mouseButtons) View.VISIBLE else View.GONE
        applyBigButtonLayout()
        // 模式变了，同步手势使能与防熄屏心跳
        updateControls()
    }

    /**
     * 7.2.0 触摸板入口确认：进全屏触摸板前先说明操作方式与「长按退出 / 不可侧滑返回」，
     * 避免用户误入后不知道怎么退出。
     */
    private fun confirmTouchpad() {
        if (!settings.touchpadEnabled) return
        if (!requireConnected()) return
        // 7.4.0 勾选过「不再显示」则跳过确认页直接进入
        if (settings.touchpadSkipGuide) {
            openTouchpad()
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_touchpad_guide, null)
        val cb = view.findViewById<android.widget.CheckBox>(R.id.tp_guide_checkbox)
        AlertDialog.Builder(this)
            .setTitle("启用触摸板")
            .setView(view)
            .setPositiveButton("确认启用") { _, _ ->
                if (cb.isChecked) settings.touchpadSkipGuide = true
                openTouchpad()
            }
            .setNegativeButton("取消", null)
            .show()
        // 7.6.0：Wear 圆形屏首次 show 时 dialog 宽度/inset 尚未收敛，ScrollView 会按错误
        // 宽度测量导致文字首次错乱(滑动触发重测后恢复正常)。下一帧强制重排一次彻底消除。
        view.post { view.requestLayout() }
    }

    /** 打开全屏触摸板界面 */
    private fun openTouchpad() {
        startActivityForResult(Intent(this, TouchpadActivity::class.java), REQ_TOUCHPAD)
    }

    /**
     * 大按键模式：只把当前模式的一对主按键(上一个/下一个、左键/右键)放到很大，
     * 其余按钮(切模式/键盘/锁屏/蓝牙/设置)一律保持原样——不隐藏、也不缩小。
     * 主按键可放到接近占满一屏，辅助按钮被自然挤到下方，可上下滑动查看。
     * 关闭时一切尺寸/字体恢复默认。
     */
    private fun applyBigButtonLayout() {
        val big = settings.bigButtons
        val screenH = resources.displayMetrics.heightPixels
        val normalH = dp(60)   // 翻页按钮(上一个/下一个)
        val clickH = dp(30)    // 4.5.0 左键/右键缩短一半
        // 主按键尽量大：两个加起来接近占满一屏(ScrollView 可下滑看到下面的按钮)
        val bigH = (screenH * 0.46).toInt().coerceAtLeast(dp(220))

        // 所有控件始终可见，不做隐藏
        statusText.visibility = View.VISIBLE
        btnMode.visibility = View.VISIBLE
        btnKeyboard.visibility = View.VISIBLE
        btnHide.visibility = View.VISIBLE
        btnBluetooth.visibility = View.VISIBLE
        btnSettings.visibility = View.VISIBLE

        // 只放大一对主按键(各模式当前生效的那对可见，另一对由 updateModeUI 设为 GONE)
        // 左键/右键关闭大按键模式时恢复到 30dp，不能被翻页按钮的 60dp 带回去
        listOf(btnPrev, btnNext).forEach { b ->
            val lp = b.layoutParams
            lp.height = if (big) bigH else normalH
            b.setLayoutParams(lp)
            b.textSize = if (big) 34f else 17f
        }
        listOf(btnLeft, btnRight).forEach { b ->
            val lp = b.layoutParams
            lp.height = if (big) bigH else clickH
            b.setLayoutParams(lp)
            b.textSize = if (big) 34f else 15f
        }

        // 辅助按钮：始终保持原样，既不隐藏也不缩小
        listOf(btnMode, btnTouchpad, btnMiddle, btnRecenter, btnKeyboard, btnHide, btnBluetooth, btnSettings).forEach { b ->
            val lp = b.layoutParams
            lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
            b.setLayoutParams(lp)
            b.textSize = 13f
        }
    }

    private fun updateControls() {
        val c = hid.connected.value
        val mouseMode = mode == MODE_MOUSE
        gesture.enabled = c && mouseMode
        // 电脑防熄屏心跳：仅"鼠标模式 + 已连接 + 开关打开 + 间隔>0"时运行。
        // 间隔 0 秒 = 关闭(这是发给电脑的，默认关闭)。
        if (c && mouseMode && settings.keepAwake && settings.keepAwakeIntervalMs > 0) {
            hid.startKeepAwake(settings.keepAwakeIntervalMs)
        } else {
            hid.stopKeepAwake()
        }
        // 手表常亮：与电脑心跳无关，仅作用于手表自身屏幕
        refreshScreenOn()
    }

    // ---------------- 手表常亮：FLAG_KEEP_SCREEN_ON + 无操作熄屏倒计时 ----------------

    /** 应用手表常亮设置：开则点亮并计时，关则交还给系统 */
    private fun refreshScreenOn() {
        try {
            screenHandler.removeCallbacks(screenOffRunnable)
            if (!settings.watchKeepAwake) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                return
            }
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val timeout = settings.screenOffTimeoutMs
            if (timeout > 0) {
                screenHandler.postDelayed(screenOffRunnable, timeout)
            }
        } catch (e: Throwable) {
            Log.w("WatchStartup", "[手表常亮] 刷新失败(已忽略)", e)
        }
    }

    /** 到点熄屏：清除常亮标志，让手表按系统策略熄灭 */
    private fun applyScreenOff() {
        try {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (e: Throwable) {
            Log.w("WatchStartup", "[手表常亮] 熄屏失败(已忽略)", e)
        }
    }

    /** 用户有任何操作时：若开关开着，重新点亮并重置倒计时 */
    private fun noteUserInteraction() {
        if (settings.watchKeepAwake) refreshScreenOn()
    }

    /** 圆屏模式：上下留出间距，避免内容被圆形屏幕边缘裁切 */
    private fun applyRoundPadding() {
        try {
            val root = findViewById<View>(R.id.content_root) ?: return
            val padH = (12 * resources.displayMetrics.density).toInt()
            val padV = if (settings.roundMode) (44 * resources.displayMetrics.density).toInt() else padH
            root.setPadding(padH, padV, padH, padV)
        } catch (e: Throwable) {
            // 忽略，不影响主流程
        }
    }

    /** 6.0.0 顶部时间：进入前台开始刷新并显示 */
    private fun startTopClock() {
        val tv = topClock ?: return
        tv.visibility = View.VISIBLE
        updateClockText()
        clockHandler.removeCallbacks(clockTickRunnable)
        clockHandler.post(clockTickRunnable)
    }

    /** 6.0.0 顶部时间：离开前台停止刷新 */
    private fun stopTopClock() {
        clockHandler.removeCallbacks(clockTickRunnable)
    }

    /** 6.0.0 顶部时间：刷新当前 HH:mm */
    private fun updateClockText() {
        try {
            val tv = topClock ?: return
            val cal = java.util.Calendar.getInstance()
            tv.text = String.format(Locale.US, "%02d:%02d",
                cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE))
        } catch (e: Throwable) { }
    }

    /** 表冠/旋转表圈事件：手势鼠标模式=滚轮；刷视频模式=翻页；不操控/触摸板模式忽略 */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            noteUserInteraction()
            if (event.action == MotionEvent.ACTION_SCROLL) {
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) {
                    handleCrown(axis > 0)
                }
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            Log.e("WatchStartup", "[表冠事件] 处理失败(已忽略)", e)
            false
        }
    }

    /** 触摸屏幕也算用户操作，重置熄屏倒计时 */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        try { noteUserInteraction() } catch (e: Throwable) { }
        return super.dispatchTouchEvent(ev)
    }

    /** 部分手表表冠上报为按键事件 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            noteUserInteraction()
            dispatchKeyEventInner(event)
        } catch (e: Throwable) {
            Log.e("WatchStartup", "[按键事件] 处理失败(已忽略)", e)
            false
        }
    }

    private fun dispatchKeyEventInner(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1 -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    // 统一走 handleCrown：所有表冠/上下键输入都会应用"表冠方向反转"
                    handleCrown(false)
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    handleCrown(true)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleCrown(forward: Boolean) {
        var dir = if (forward) 1 else -1
        if (settings.invertCrownEffective) dir = -dir

        // 7.2.0 触摸板模式：表冠停用(避免与手表表冠手势冲突)，不滚动、不向电脑发指令
        if (mode == MODE_TOUCHPAD) return

        // 不操控模式：只滚动本页功能项，不向电脑发指令。
        // 3.2.0 起改为平滑跟随：表冠只累加目标位置，动画逐帧逼近，连续跟手、不再一顿一顿。
        if (mode == MODE_IDLE) {
            val moved = idleScroll?.scroll(
                mainScroll, forward, settings.crownStepDp, resources.displayMetrics.density
            ) ?: false
            if (moved) crownVibration()
            return
        }

        // 10.1.0：刷视频 / 手势鼠标模式下，表冠控制上下翻页可单独关闭（默认开）
        if (!settings.crownScrollControl) return

        if (!requireConnected()) return

        if (videoMode) {
            // 刷视频翻页：统一节流，方向只由 handleCrown 的 dir 决定(含表冠反转)
            val now = System.currentTimeMillis()
            if (now - lastCrownTime < settings.scrollIntervalMs) return
            lastCrownTime = now
            scrollPage(dir)
        } else if (mode == MODE_MOUSE) {
            val now = System.currentTimeMillis()
            if (now - lastCrownTime < settings.scrollIntervalMs) return
            lastCrownTime = now
            hid.scroll(dir * settings.scrollStep)
            crownVibration()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun crownVibration() = CrownHaptics.tick(settings)

    private fun feedback(ms: Long) {
        if (ms <= 0) return
        val v = vibrator ?: return
        try {
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
            @Suppress("DEPRECATION")
            v.vibrate(ms)
        }
    }

    // 屏幕触摸滑动翻页(刷视频模式)：自己实现，避免 GestureDetector 兼容问题
    private var touchStartY = 0f
    private var touchStartTime = 0L

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!videoMode) return super.onTouchEvent(event)
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                touchStartY = event.y
                touchStartTime = System.currentTimeMillis()
            }
            MotionEvent.ACTION_UP -> {
                val dy = event.y - touchStartY
                val dt = System.currentTimeMillis() - touchStartTime
                if (kotlin.math.abs(dy) > 40 && dt < 800) {
                    scrollPage(if (dy > 0) -1 else 1) // 下滑=上一个，上滑=下一个
                }
            }
        }
        return true
    }

    /** 10.0.0：自动连蓝牙 —— 开关开且已连接过主机时，进 App 自动回连上次电脑 */
    private fun tryAutoConnectBluetooth() {
        if (isFinishing || isDestroyed) return
        try {
            if (!settings.autoConnectBluetooth || hid.connected.value) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) return
            val ad = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return
            if (!ad.isEnabled) return
            val bonded = try { ad.bondedDevices ?: emptySet() } catch (e: SecurityException) { emptySet() }
            val last = settings.lastConnectedAddress
            // 优先上次成功连接的主机；从未连过时挑一台已配对电脑，绝不自动连手机
            val target = bonded.firstOrNull {
                try { last.isNotBlank() && it.address == last } catch (e: SecurityException) { false }
            } ?: bonded.firstOrNull {
                try { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER }
                catch (e: SecurityException) { false }
            } ?: return
            hid.connectAfterRegistered(target)
            Log.d("MainActivity", "自动连蓝牙：发起连接 ${target.name}")
        } catch (e: Throwable) {
            Log.w("MainActivity", "自动连蓝牙失败(已忽略)", e)
        }
    }

    override fun onResume() {
        super.onResume()
        entered = true
        safeStep("onResume-手势") { gesture.start() }
        safeStep("onResume-模式") { updateModeUI() }
        safeStep("onResume-控件") { updateControls() }
        safeStep("onResume-留白") { applyRoundPadding() }
        safeStep("onResume-状态") { refreshStatus() }
        safeStep("onResume-手表常亮") { refreshScreenOn() }
        // 9.6.24：首帧稳定后再申请蓝牙权限，杜绝权限弹窗与启动事务竞态卡图标页
        safeStep("onResume-权限") {
            screenHandler.postDelayed({
                if (!isFinishing && !isDestroyed) requestPermissionsIfNeeded()
            }, 1_800L)
        }
        // v8.2.0：回前台时重新挂上首页连接回调(App 退出到后台注销 HID 后可能已失效)
        safeStep("onResume-连接回调") { hid.onConnectionChanged = { c, n -> onHidStateChanged(c, n) } }
        // 5.8.0：回前台兜底，本次进程未检测过则补一次；v8.2.0 延后 1.2s 避开启动关键路径
        safeStep("onResume-自动检测更新") {
            screenHandler.removeCallbacks(autoCheckRunnable)
            screenHandler.postDelayed(autoCheckRunnable, 1200L)
        }
        // 10.0.0：自动连蓝牙，延后 2.6s 避开冷启动与权限弹窗事务
        safeStep("onResume-自动连蓝牙") {
            screenHandler.removeCallbacks(autoConnectRunnable)
            screenHandler.postDelayed(autoConnectRunnable, 2600L)
        }
        // 5.7.0：安装界面被系统覆盖(如三星睡眠模式)返回后，恢复安装弹窗
        safeStep("onResume-恢复安装界面") { restoreHomeInstall() }
        // 6.0.0：顶部时间显示与刷新
        safeStep("onResume-顶部时间") { startTopClock() }
        // 能走到这里说明主页跑起来了，清掉历史崩溃记录，避免下次启动又弹诊断页
        safeStep("onResume-清除崩溃记录") { CrashHandler.clear(this) }
    }

    override fun onPause() {
        super.onPause()
        safeStep("onPause-取消延后更新检查") { screenHandler.removeCallbacks(autoCheckRunnable) }
        safeStep("onPause-取消自动连蓝牙") { screenHandler.removeCallbacks(autoConnectRunnable) }
        safeStep("onPause-手势禁用") { gesture.enabled = false }
        safeStep("onPause-手势停止") { gesture.stop() }
        safeStep("onPause-停心跳") { hid.stopKeepAwake() }
        safeStep("onPause-取消熄屏计时") { screenHandler.removeCallbacks(screenOffRunnable) }
        safeStep("onPause-停顶部时间") { stopTopClock() }
    }

    override fun onDestroy() {
        super.onDestroy()
        safeStep("onDestroy-取消延后更新检查") { screenHandler.removeCallbacks(autoCheckRunnable) }
        safeStep("onDestroy-取消自动连蓝牙") { screenHandler.removeCallbacks(autoConnectRunnable) }
        safeStep("onDestroy-手势") { gesture.stop() }
        safeStep("onDestroy-停心跳") { hid.stopKeepAwake() }
        safeStep("onDestroy-取消熄屏计时") { screenHandler.removeCallbacks(screenOffRunnable) }
        safeStep("onDestroy-停顶部时间") { stopTopClock() }
        // 注销本页连接回调，避免单例持有已销毁的 Activity
        safeStep("onDestroy-注销连接回调") { hid.onConnectionChanged = null }
        try { updateDlg?.dismiss() } catch (e: Throwable) {}
        try { homeProgressDlg?.dismiss() } catch (e: Throwable) {}
        try { homeInstallDlg?.dismiss() } catch (e: Throwable) {}
        // HID 注册不再由单个页面管理：App 按前台界面计数统一 init/release，
        // 页面切换时保持注册与连接，只有完全退到后台才注销。
    }

    // ===== 5.7.0 首页自动检测更新 =====

    /** 5.8.0：打开应用时检查一次——开关开、本次进程未检测过即可，不再有 30 分钟节流 */
    private fun maybeAutoCheckUpdate() {
        if (autoCheckDone) return
        if (!settings.autoCheckUpdate) return
        autoCheckDone = true
        settings.lastAutoCheckMs = System.currentTimeMillis()
        UpdateManager.checkForUpdate(this) { info, error ->
            // 自动检测静默进行：失败/已是最新不打扰用户，仅有新版本才弹窗
            if (error == null && info != null && info.versionCode != settings.ignoredUpdateCode) {
                showHomeUpdateDialog(info)
            }
        }
    }

    /** 首页可滚动更新弹窗：下载并安装 / 稍后 / 本次不更新 / 关闭自动更新 */
    private fun showHomeUpdateDialog(info: UpdateManager.UpdateInfo) {
        try {
            if (updateDlg?.isShowing == true) return
            pendingUpdateInfo = info
            // 6.0.0：更新弹窗弹出时后台测两个下载源延迟，选最快的供稍后下载使用
            UpdateManager.probeFastestUrl(info)
            val view = layoutInflater.inflate(R.layout.dialog_update_home, null)
            view.findViewById<TextView>(R.id.du_title).text = "发现新版本 v${info.versionName}"
            if (info.notes.isNotBlank()) {
                view.findViewById<TextView>(R.id.du_notes).text = info.notes
            }
            // 8.7.0：查看本更新日志入口——从当前版本逐版往下看，只有一个版本时自动隐藏
            val showLog = ChangeLogData.shouldShowEntry(this)
            view.findViewById<Button>(R.id.du_changelog).apply {
                visibility = if (showLog) View.VISIBLE else View.GONE
                setOnClickListener {
                    try { updateDlg?.dismiss() } catch (e: Throwable) {}
                    try { startActivity(Intent(this@MainActivity, ChangeLogActivity::class.java)) } catch (e: Throwable) {}
                }
            }
            view.findViewById<Button>(R.id.du_install).setOnClickListener {
                try { updateDlg?.dismiss() } catch (e: Throwable) {}
                startHomeDownload(info)
            }
            view.findViewById<Button>(R.id.du_later).setOnClickListener {
                try { updateDlg?.dismiss() } catch (e: Throwable) {}
            }
            view.findViewById<Button>(R.id.du_skip).setOnClickListener {
                settings.ignoredUpdateCode = info.versionCode  // 该版本不再提示，出更高版本仍提示
                try { updateDlg?.dismiss() } catch (e: Throwable) {}
                Toast.makeText(this, "已跳过本版本，发现更新版本时会再次提示", Toast.LENGTH_SHORT).show()
            }
            view.findViewById<Button>(R.id.du_disable).setOnClickListener {
                settings.autoCheckUpdate = false
                try { updateDlg?.dismiss() } catch (e: Throwable) {}
                Toast.makeText(this, "自动检测更新 已关闭", Toast.LENGTH_SHORT).show()
            }
            updateDlg = AlertDialog.Builder(this).setView(view).setCancelable(true).show()
        } catch (e: Throwable) {
            Log.w("MainActivity", "显示首页更新弹窗失败", e)
        }
    }

    /** 首页下载：先查安装权限，再扫缓存，否则显示进度弹窗下载 */
    private fun startHomeDownload(info: UpdateManager.UpdateInfo) {
        if (!canInstallHome()) {
            Toast.makeText(this, "请先允许本应用安装未知应用", Toast.LENGTH_LONG).show()
            try {
                startActivityForResult(
                    Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")),
                    updatePermissionCode
                )
            } catch (e: Throwable) {
                try { startActivityForResult(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS), updatePermissionCode) } catch (e2: Throwable) {}
            }
            return
        }
        val cached = UpdateManager.cachedApk(this, info)
        if (cached != null) {
            pendingUpdateApk = cached
            showHomeInstallDialog(info)
            return
        }
        try {
            val view = layoutInflater.inflate(R.layout.dialog_download, null)
            val bar = view.findViewById<ProgressBar>(R.id.dl_bar)
            val sizeTv = view.findViewById<TextView>(R.id.dl_size)
            val speedTv = view.findViewById<TextView>(R.id.dl_speed)
            val percentTv = view.findViewById<TextView>(R.id.dl_percent)
            val sourceTv = view.findViewById<TextView>(R.id.dl_source)
            view.findViewById<TextView>(R.id.dl_title).text = "下载中 v${info.versionName}"
            bar.max = 100
            homeProgressDlg = AlertDialog.Builder(this).setView(view).setCancelable(false).show()
            UpdateManager.download(this, info,
                progress = { p ->
                    try {
                        val pct = if (p.total > 0) (p.downloaded * 100f / p.total).roundToInt().coerceIn(0, 100) else 0
                        bar.progress = pct
                        percentTv.text = "$pct%"
                        sizeTv.text = String.format(Locale.US, "%.1f / %.1f MB",
                            p.downloaded / 1048576f, p.total / 1048576f)
                        speedTv.text = formatHomeSpeedEta(p.speedBps, p.etaSec)
                        if (p.source.isNotBlank()) sourceTv.text = "下载线路：${p.source}"
                    } catch (e: Throwable) {}
                },
                done = { file, error ->
                    try { homeProgressDlg?.dismiss() } catch (e: Throwable) {}
                    homeProgressDlg = null
                    if (error != null || file == null) {
                        Toast.makeText(this, "下载失败：$error", Toast.LENGTH_LONG).show()
                        return@download
                    }
                    pendingUpdateApk = file
                    showHomeInstallDialog(info)
                }
            )
        } catch (e: Throwable) {
            Log.e("MainActivity", "首页显示下载框失败", e)
            Toast.makeText(this, "显示下载框失败", Toast.LENGTH_LONG).show()
        }
    }

    /** 首页下载完成安装弹窗：圆形按钮可反复调起安装 */
    private fun showHomeInstallDialog(info: UpdateManager.UpdateInfo) {
        try {
            if (homeInstallDlg?.isShowing == true) return
            pendingUpdateInfo = info
            val view = layoutInflater.inflate(R.layout.dialog_install, null)
            view.findViewById<TextView>(R.id.in_title).text = "v${info.versionName} 已下载完成"
            view.findViewById<View>(R.id.in_retry).setOnClickListener {
                val apk = pendingUpdateApk ?: return@setOnClickListener
                try { UpdateManager.install(this, apk) }
                catch (e: Throwable) { Toast.makeText(this, "调起安装失败：${e.message}", Toast.LENGTH_LONG).show() }
            }
            // 5.9.0：「稍后」放进布局内底部，取消系统按钮栏，避免把居中的圆圈挤出正中
            view.findViewById<View>(R.id.in_later).setOnClickListener { homeInstallDlg = null; pendingUpdateApk = null }
            homeInstallDlg = AlertDialog.Builder(this)
                .setView(view)
                .setCancelable(true)
                .setOnCancelListener { homeInstallDlg = null; pendingUpdateApk = null }
                .show()
        } catch (e: Throwable) {
            Log.e("MainActivity", "首页显示安装框失败", e)
        }
    }

    private fun restoreHomeInstall() {
        try {
            if (pendingUpdateApk != null && pendingUpdateApk!!.exists() && homeInstallDlg?.isShowing != true) {
                pendingUpdateInfo?.let { showHomeInstallDialog(it) }
            }
        } catch (e: Throwable) {
            Log.w("MainActivity", "恢复安装界面失败", e)
        }
    }

    private fun canInstallHome(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return true
        return try { packageManager.canRequestPackageInstalls() } catch (e: Throwable) { false }
    }

    private fun formatHomeSpeedEta(speed: Long, etaSec: Long): String {
        val speedText = when {
            speed >= 1048576L -> String.format(Locale.US, "%.1f MB/s", speed / 1048576f)
            speed >= 1024L -> String.format(Locale.US, "%.0f KB/s", speed / 1024f)
            speed > 0 -> "$speed B/s"
            else -> "计算中…"
        }
        val etaText = when {
            etaSec < 0 -> "预计剩余 --"
            etaSec >= 60 -> "预计剩余 ${etaSec / 60}分${etaSec % 60}秒"
            else -> "预计剩余 ${etaSec}秒"
        }
        return "$speedText · $etaText"
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != updatePermissionCode) return
        val info = pendingUpdateInfo ?: return
        if (canInstallHome()) startHomeDownload(info)
    }

    private fun requestPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 100)
        }
    }
}
