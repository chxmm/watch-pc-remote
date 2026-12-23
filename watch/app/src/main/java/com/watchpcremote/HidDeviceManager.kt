package com.watchpcremote

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executor

/**
 * 管理 BluetoothHidDevice：注册 SDP、连接电脑、发送鼠标/键盘报告。
 * 手表 = HID 设备（Peripheral），电脑 = HID 主机（Host），电脑端无需装任何软件。
 */
class HidDeviceManager(private val context: Context) {

    companion object {
        private const val TAG = "HidDeviceManager"
        /** 连续发报告时的间隔，避免一次堆积堵住蓝牙 HID 通道 */
        private const val REPORT_GAP_MS = 12L

        @Volatile
        private var singleton: HidDeviceManager? = null

        /** 全局单例：所有界面共享同一个 HID 注册与连接，避免重复注册冲突 */
        fun get(context: Context): HidDeviceManager {
            return singleton ?: synchronized(this) {
                singleton ?: HidDeviceManager(context.applicationContext).also { singleton = it }
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    @Volatile
    private var hidDevice: BluetoothHidDevice? = null
    @Volatile
    private var connectedDevice: BluetoothDevice? = null

    private val _registered = MutableStateFlow(false)
    val registered: StateFlow<Boolean> = _registered

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    private val _deviceName = MutableStateFlow("")
    val deviceName: StateFlow<String> = _deviceName

    /** 连接状态变化回调，供首页 UI 显示（保留，兼容原有震动逻辑） */
    var onConnectionChanged: ((Boolean, String?) -> Unit)? = null

    /**
     * 连接状态变化监听器列表：允许蓝牙管理页等多个界面同时监听，互不覆盖。
     * 因为 HidDeviceManager 是单例，onConnectionChanged 只能挂一个，
     * 蓝牙页 registering 会冲掉首页回调，故新增此列表。
     */
    private val connectionListeners = mutableListOf<(Boolean, String?) -> Unit>()

    /** 注册连接状态监听器（重复注册同一对象会被忽略） */
    fun addConnectionListener(listener: (Boolean, String?) -> Unit) {
        synchronized(connectionListeners) {
            if (!connectionListeners.contains(listener)) connectionListeners.add(listener)
        }
    }

    /** 注销连接状态监听器（界面销毁时调用，避免持有 Activity 泄漏） */
    fun removeConnectionListener(listener: (Boolean, String?) -> Unit) {
        synchronized(connectionListeners) { connectionListeners.remove(listener) }
    }

    /** 统一分发连接状态：首页回调 + 所有监听器，全部切回主线程 */
    private fun notifyConnection(connected: Boolean, name: String?) {
        mainHandler.post {
            try { onConnectionChanged?.invoke(connected, name) } catch (e: Throwable) { Log.w(TAG, "首页连接回调异常", e) }
            val listeners = synchronized(connectionListeners) { connectionListeners.toList() }
            listeners.forEach {
                try { it.invoke(connected, name) } catch (e: Throwable) { Log.w(TAG, "连接监听器异常", e) }
            }
        }
    }

    /** 当前已连接设备的 MAC 地址；未连接或无权限时为 null */
    fun connectedAddress(): String? = try {
        connectedDevice?.address
    } catch (e: SecurityException) {
        null
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile == BluetoothProfile.HID_DEVICE && proxy is BluetoothHidDevice) {
                // v8.2.0：release 之后才姗姗来迟的异步回调不能再注册，
                // 否则刚注销完又被蓝牙服务重新挂上，后台驻留问题依旧。
                if (!active) {
                    try { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy) } catch (ignored: Throwable) {}
                    return
                }
                hidDevice = proxy
                registerApp()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hidDevice = null
                connectedDevice = null
                _registered.value = false
                _connected.value = false
                _deviceName.value = ""
                // v8.2.0：蓝牙服务断开后必须能重新拿代理，否则 initialized 永远为 true，
                // 同进程内蓝牙栈重启后 HID 再也注册不上，只能靠杀进程重来。
                initialized = false
            }
        }
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            super.onAppStatusChanged(pluggedDevice, registered)
            Log.d(TAG, "onAppStatusChanged registered=$registered")
            _registered.value = registered
            // 注册成功不再自动把系统 pluggedDevice 当作"已连接"。
            // 连接必须由用户在设备管理页手动点击触发，避免 App 一打开就自动连上、
            // 干扰电脑端配对码输入。真正连接建立仍由 onConnectionStateChanged 处理。
            if (!registered) {
                _connected.value = false
                connectedDevice = null
                clearQueuedMove()
                notifyConnection(false, null)
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            super.onConnectionStateChanged(device, state)
            Log.d(TAG, "onConnectionStateChanged state=$state")
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> device?.let { setConnectedDevice(it) }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    _connected.value = false
                    connectedDevice = null
                    clearQueuedMove()
                    notifyConnection(false, null)
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            super.onGetReport(device, type, id, bufferSize)
            // 主机请求读取当前报告时，回一个空报告即可（我们不需要复杂状态）
            if (device != null) {
                val report = when (id) {
                    HidDescriptor.ID_MOUSE -> byteArrayOf(0, 0, 0, 0)
                    HidDescriptor.ID_KEYBOARD -> ByteArray(8)
                    HidDescriptor.ID_CONSUMER -> byteArrayOf(0, 0)
                    else -> null
                }
                if (report != null) {
                    try {
                        @Suppress("MissingPermission")
                        hidDevice?.replyReport(device, type, id, report)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "replyReport 缺少权限", e)
                    }
                }
            }
        }
    }

    private var initialized = false
    /** 是否处于「应用在前台、允许持有 HID 注册」状态；release 后置 false */
    @Volatile
    private var active = false

    /** 初始化：拿到 HID profile 代理（幂等，重复调用无副作用） */
    fun init() {
        if (initialized) return
        initialized = true
        active = true
        try {
            adapter?.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
        } catch (e: Throwable) {
            // 部分设备在没有蓝牙权限/蓝牙被禁用时会抛异常，绝不能让它冲垮启动页
            Log.e(TAG, "getProfileProxy 失败（已忽略，App 仍可用）", e)
        }
    }

    private fun registerApp() {
        val device = hidDevice ?: return
        val name = "WPC-" + Settings(context).deviceName
        try {
            val executor = Executor { runnable -> mainHandler.post(runnable) }
            device.registerApp(
                HidDescriptor.sdpSettings(name),
                null,
                HidDescriptor.qosSettings(),
                executor,
                callback
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "registerApp 缺少蓝牙权限", e)
        }
    }

    private fun setConnectedDevice(device: BluetoothDevice) {
        connectedDevice = device
        val name = try {
            @Suppress("MissingPermission")
            device.name ?: "电脑"
        } catch (e: SecurityException) {
            "电脑"
        }
        _deviceName.value = name
        _connected.value = true
        notifyConnection(true, name)
    }

    /** 主动连接已配对设备（通常电脑反向发起，这里保留以便手动触发） */
    fun connect(device: BluetoothDevice) {
        val h = hidDevice ?: return
        try {
            @Suppress("MissingPermission")
            h.connect(device)
        } catch (e: SecurityException) {
            Log.e(TAG, "connect 缺少权限", e)
        }
    }

    /** 断开当前已连接主机；返回是否成功发起断开（v4.3.0 供蓝牙页 toggle 提示用） */
    fun disconnect(): Boolean {
        val h = hidDevice ?: return false
        val d = connectedDevice ?: return false
        return try {
            @Suppress("MissingPermission")
            h.disconnect(d)
        } catch (e: SecurityException) {
            Log.e(TAG, "disconnect 缺少权限", e)
            false
        } catch (e: Throwable) {
            Log.e(TAG, "disconnect 异常", e)
            false
        }
    }

    // ---------------- 报告发送 ----------------

    /**
     * 统一发送键盘报告，并检查 sendReport() 的返回值。
     * 返回 false 表示蓝牙栈没有把报告投递出去（HID 通道未就绪、未真正连接、栈异常等）。
     * v4.1.0 及以前忽略了这个返回值，界面只按「排队字符数」就弹「已发送」，属于假成功；
     * v4.2.0 起如实统计，界面可区分「手表没发出去」和「主机没收到」。
     */
    private fun sendKeyboardReport(h: BluetoothHidDevice, d: BluetoothDevice, report: ByteArray): Boolean =
        try {
            @Suppress("MissingPermission")
            h.sendReport(d, HidDescriptor.ID_KEYBOARD.toInt(), report)
        } catch (e: SecurityException) {
            Log.e(TAG, "键盘报告缺少权限", e)
            false
        } catch (e: Throwable) {
            Log.e(TAG, "键盘报告发送异常", e)
            false
        }

    /** 鼠标移动/点击：buttons 位 0=左 1=右 2=中 */
    fun sendMouse(left: Boolean, right: Boolean, middle: Boolean, dx: Int, dy: Int, wheel: Int) {
        val h = hidDevice ?: return
        val d = connectedDevice ?: return
        val buttons = (if (left) 1 else 0) or (if (right) 2 else 0) or (if (middle) 4 else 0)
        val report = byteArrayOf(
            buttons.toByte(),
            dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(),
            wheel.coerceIn(-127, 127).toByte()
        )
        try {
            @Suppress("MissingPermission")
            h.sendReport(d, HidDescriptor.ID_MOUSE.toInt(), report)
        } catch (e: SecurityException) {
            Log.e(TAG, "sendMouse 缺少权限", e)
        }
    }

    /** 移动鼠标（无按键） */
    fun moveMouse(dx: Int, dy: Int) = sendMouse(false, false, false, dx, dy, 0)

    // ---------------- 9.0.0 统一鼠标位移节拍器 ----------------
    // 借鉴开源 WearMouse「降低数据流到 50Hz」的实现：
    // 传感器/触摸事件只把浮点位移累加到 pending 池，由独立线程按固定节拍（默认 50Hz=20ms）
    // 取整发出，不足 1px 的残差留到下一拍。这样报告频率恒定、不与蓝牙 HID 通道抢带宽，
    // 根治「一顿一顿 / 卡卡的」，同时慢速移动也连续、快速移动不丢位移。
    private val moveLock = Any()
    private var pendingDx = 0.0
    private var pendingDy = 0.0
    private var moveThread: HandlerThread? = null
    private var moveHandler: Handler? = null
    @Volatile
    private var moveRunning = false
    @Volatile
    private var moveIntervalMs = 20L

    private val moveRunnable = object : Runnable {
        override fun run() {
            if (!moveRunning) return
            try { flushMove() } catch (e: Throwable) { Log.w(TAG, "节拍发送异常", e) }
            moveHandler?.postDelayed(this, moveIntervalMs)
        }
    }

    /** 设置发送节拍间隔（毫秒），下一拍生效；9.0.0 由设置项「鼠标数据流频率」驱动 */
    fun setMoveIntervalMs(ms: Long) {
        moveIntervalMs = ms.coerceIn(8L, 40L)
    }

    /** 把浮点位移累加到待发池，节拍器按需启动。手势鼠标与触摸板统一走这里。 */
    fun queueMouseMove(dx: Float, dy: Float) {
        // 退到后台（active=false）后忽略迟到的传感器/触摸回调，避免重新拉起节拍器造成后台驻留
        if (!active) return
        if (dx == 0f && dy == 0f) return
        synchronized(moveLock) {
            pendingDx += dx
            pendingDy += dy
        }
        if (!moveRunning) startMovePacer()
    }

    /** 清空待发位移：禁用手势 / 离开触摸板 / 断连时调用，防止恢复瞬间跳一大格 */
    fun clearQueuedMove() {
        synchronized(moveLock) {
            pendingDx = 0.0
            pendingDy = 0.0
        }
    }

    /** 每拍吐出整数位移，残差保留；单拍超 127 的部分留到下一拍，不丢移动量 */
    private fun flushMove() {
        val rawX: Int
        val rawY: Int
        synchronized(moveLock) {
            rawX = pendingDx.toInt()
            rawY = pendingDy.toInt()
            pendingDx -= rawX
            pendingDy -= rawY
        }
        val x = rawX.coerceIn(-127, 127)
        val y = rawY.coerceIn(-127, 127)
        // 超出 int8 上限的部分放回池里下一拍继续发
        if (rawX != x || rawY != y) {
            synchronized(moveLock) {
                pendingDx += (rawX - x)
                pendingDy += (rawY - y)
            }
        }
        if (x != 0 || y != 0) sendMouse(false, false, false, x, y, 0)
    }

    private fun startMovePacer() {
        if (moveRunning) return
        moveRunning = true
        val t = HandlerThread("HidMovePacer").apply { start() }
        moveThread = t
        val h = Handler(t.looper)
        moveHandler = h
        h.post(moveRunnable)
    }

    private fun stopMovePacer() {
        moveRunning = false
        moveHandler?.removeCallbacks(moveRunnable)
        try { moveThread?.quitSafely() } catch (e: Throwable) {}
        moveThread = null
        moveHandler = null
    }

    /** 滚轮：正值向下、负值向上 */
    fun scroll(steps: Int) = sendMouse(false, false, false, 0, 0, steps)

    /**
     * 4.5.0「回中」：把光标送回屏幕正中间。
     *
     * HID 鼠标报告只有相对位移，没有绝对坐标，无法直接写一个坐标值。故用两段式：
     * ① 连续发足够多的左上大位移，把光标顶到屏幕左上角 (0,0)（超出屏幕的部分被主机边界钳制）；
     * ② 再按目标屏幕分辨率的一半发位移，把光标推到中心。
     * 每段之间留 REPORT_GAP_MS，逐条发而不一次堆积；每段限 60px 以减小主机"指针加速"带来的误差。
     * 屏幕尺寸由「手势鼠标 → 回中屏幕尺寸」设置项给出，默认 1920×1080。
     * @return 是否成功排入发送队列（未连接时 false）
     */
    fun recenter(screenW: Int = 1920, screenH: Int = 1080): Boolean {
        if (hidDevice == null || connectedDevice == null) return false
        val steps = ArrayList<Pair<Int, Int>>()
        // ① 120 × 36 = 4320，足够把 4096 宽的 DCI 4K 屏光标顶到左上角（8.4.0 覆盖 4096×2160）
        repeat(36) { steps.add(-120 to -120) }
        // ② 从左上角走到中心
        var rx = (screenW / 2).coerceIn(0, 4000)
        var ry = (screenH / 2).coerceIn(0, 4000)
        while (rx > 0 || ry > 0) {
            val sx = rx.coerceAtMost(60)
            val sy = ry.coerceAtMost(60)
            steps.add(sx to sy)
            rx -= sx
            ry -= sy
        }
        steps.forEachIndexed { i, (x, y) ->
            mainHandler.postDelayed({
                try {
                    sendMouse(false, false, false, x, y, 0)
                } catch (e: Throwable) {
                    Log.w(TAG, "回中报告发送失败", e)
                }
            }, i * REPORT_GAP_MS)
        }
        return true
    }

    // ---------------- 遥控防熄屏心跳 ----------------

    private val keepAwakeHandler = Handler(Looper.getMainLooper())
    private var keepAwakeRunning = false
    private var keepAwakeInterval = 20000L
    private val keepAwakeRunnable = object : Runnable {
        override fun run() {
            if (!keepAwakeRunning) return
            // 发一次"轻点左Shift"：不产生任何字符、不切换大小写，
            // 但 Windows 会把它当作用户输入，重置空闲计时 → 屏幕保持点亮。
            keepAlivePulse()
            keepAwakeHandler.postDelayed(this, keepAwakeInterval)
        }
    }

    private fun keepAlivePulse() {
        val h = hidDevice ?: return
        val d = connectedDevice ?: return
        try {
            // 左 Shift 按下（仅修饰键字节，无主键）→ 松开，全程不产生字符
            val press = ByteArray(8)
            press[0] = KeyMap.MOD_LSHIFT.toByte()
            if (!sendKeyboardReport(h, d, press)) Log.w(TAG, "防熄屏心跳报告发送失败")
            keepAwakeHandler.postDelayed({
                if (!sendKeyboardReport(h, d, ByteArray(8))) Log.w(TAG, "防熄屏松开报告发送失败")
            }, 40L)
        } catch (e: Throwable) {
            Log.w(TAG, "防熄屏心跳失败", e)
        }
    }

    /** 开启防熄屏心跳（鼠标模式下调用）。intervalMs 为心跳间隔。 */
    fun startKeepAwake(intervalMs: Long) {
        if (keepAwakeRunning) {
            // 间隔可能变了，重启定时
            keepAwakeHandler.removeCallbacks(keepAwakeRunnable)
        }
        keepAwakeRunning = true
        keepAwakeInterval = intervalMs.coerceIn(3000L, 120000L)
        keepAwakeHandler.removeCallbacks(keepAwakeRunnable)
        keepAwakeHandler.postDelayed(keepAwakeRunnable, keepAwakeInterval)
    }

    /** 停止防熄屏心跳 */
    fun stopKeepAwake() {
        keepAwakeRunning = false
        keepAwakeHandler.removeCallbacks(keepAwakeRunnable)
    }

    /**
     * 发送按键（按下→抬起），用于上下翻页、一键锁屏等。
     * @param modifier 修饰键位掩码，见 KeyMap
     * @param keys 最多 6 个 usage id
     */
    fun tapKeys(modifier: Int, vararg keys: Int) {
        val h = hidDevice ?: return
        val d = connectedDevice ?: return
        if (keys.isEmpty()) return
        val report = ByteArray(8)
        report[0] = modifier.toByte()
        keys.take(6).forEachIndexed { index, key -> report[2 + index] = key.toByte() }
        if (!sendKeyboardReport(h, d, report)) Log.w(TAG, "tapKeys 报告发送失败")
        // 稍微延时后释放所有按键，形成一次"点按"
        mainHandler.postDelayed({
            if (!sendKeyboardReport(h, d, ByteArray(8))) Log.w(TAG, "tapKeys 释放报告发送失败")
        }, 30L)
    }

    /**
     * 4.9.0 快捷键：发送一个 Consumer Control 16 位 usage（音量/静音/播放/切歌等）。
     * 5.2.0 起该报告统一走唯一的标准 Consumer 集合（Report ID 3，16 位小端）。
     * 按下后 80ms 发 0 释放，形成一次点按；Windows 收到「按下」就会触发并弹出音量条。
     * @param usage HID Consumer Page(0x0C) 的 usage id，例如音量+=0xE9、静音=0xE2、播放暂停=0xCD。
     * @return 是否至少成功投递了「按下」报告（未连接/发送失败返回 false）
     */
    fun sendConsumer(usage: Int): Boolean {
        val h = hidDevice ?: return false
        val d = connectedDevice ?: return false
        val report = byteArrayOf(
            (usage and 0xFF).toByte(),
            ((usage shr 8) and 0xFF).toByte()
        )
        val pressed = try {
            @Suppress("MissingPermission")
            h.sendReport(d, HidDescriptor.ID_CONSUMER.toInt(), report)
        } catch (e: SecurityException) {
            Log.e(TAG, "Consumer 报告缺少权限", e)
            false
        } catch (e: Throwable) {
            Log.e(TAG, "Consumer 报告发送异常", e)
            false
        }
        Log.d(TAG, "sendConsumer usage=0x${Integer.toHexString(usage)} pressed=$pressed")
        mainHandler.postDelayed({
            try {
                @Suppress("MissingPermission")
                h.sendReport(d, HidDescriptor.ID_CONSUMER.toInt(), byteArrayOf(0, 0))
            } catch (e: Throwable) {
                Log.w(TAG, "Consumer 报告释放失败", e)
            }
        }, 80L)
        return pressed
    }

    /**
     * 让电脑休眠（睡眠并熄屏）：发送 Consumer Control 的 Sleep 用法（0x82）。
     * 注意：很多台式机/部分笔记本不响应这个报告，故主流程改用 sleepByKeys()。
     * 这里保留作为兜底手段之一（5.2.0 起复用统一的 Consumer 报告）。
     */
    fun sleep() {
        sendConsumer(HidDescriptor.USAGE_SLEEP)
    }

    /**
     * 让 Windows 真正睡眠熄屏 —— 严格按「一步一按一松」的串行键盘序列。
     *
     * 完全依照用户确认的方式：
     *   1) 先按下 Win+X（Win 作修饰键、X 作主键），随后【松开】
     *   2) 松开后再依次按下 U、然后 S
     * 即 Win+X → 松开 → U → 松开 → S → 松开，屏幕立即熄灭。
     *
     * 关键（相比旧版）：
     *  - 每一步都单独发一帧「全 0」报告明确松开，绝不让 Win 修饰键残留到下一键，
     *    否则会变成 Win+U / Win+S（打开别的设置），菜单就走错了 —— 这正是旧版
     *    依赖 tapKeys 内部异步释放、在慢电脑上偶发失败的原因。
     *  - 每步「按下→保持 80ms→松开」，松开后再等 gapMs 让菜单逐级弹出，才发下一步。
     *
     * @param gapMs 每步之间的间隔毫秒数（默认 600ms，慢电脑也够菜单展开）
     */
    fun sleepByKeys(gapMs: Long = 600L) {
        // 1) Win+X —— 打开快速链接菜单（t=0 按下，t=80 明确松开）
        tapExact(KeyMap.MOD_LGUI, KeyMap.X, at = 0L)
        // 2) U —— 松开菜单展开后再按（t=gapMs）
        tapExact(KeyMap.MOD_NONE, KeyMap.U, at = gapMs)
        // 3) S —— 最后按 S 选择睡眠（t=gapMs*2）
        tapExact(KeyMap.MOD_NONE, KeyMap.S, at = gapMs * 2)
    }

    /**
     * 精确点按一个键：到点发送「按下」报告，保持 hold 毫秒后再发一帧「全 0」报告明确松开。
     * 与 tapKeys 不同，这里的松开是这一次点按自己负责的、固定时序，不依赖共享的异步释放，
     * 因此多键串行时不会出现修饰键残留或按键状态错乱。
     */
    private fun tapExact(modifier: Int, key: Int, at: Long, hold: Long = 80L) {
        val h = hidDevice ?: return
        val d = connectedDevice ?: return
        mainHandler.postDelayed({
            val press = ByteArray(8)
            press[0] = modifier.toByte()
            press[2] = key.toByte()
            if (!sendKeyboardReport(h, d, press)) Log.w(TAG, "sleep tapExact 按下报告发送失败")
            mainHandler.postDelayed({
                if (!sendKeyboardReport(h, d, ByteArray(8))) Log.w(TAG, "sleep tapExact 释放报告发送失败")
            }, hold)
        }, at)
    }

    /**
     * 输入一整段文本：用串行队列逐字符按下→抬起，避免连续输入时按键状态错乱。
     * 每个字符按住 20ms 后释放，再发下一个。
     *
     * HID 键盘只能发按键扫描码，无法映射的字符（中文等）会被跳过。
     * @param onResult 全部字符处理完后的真实结果回调 (成功字符数, 发送失败字符数)。
     *                 v4.1.0 及以前只按「排队字符数」弹「已发送」，无法区分蓝牙栈投递失败。
     * @return 实际排队发送的字符数，调用方可据此给出明确提示，避免「假发送成功」。
     */
    fun typeText(
        text: String,
        onProgress: ((Int, Int) -> Unit)? = null,
        onResult: ((Int, Int) -> Unit)? = null
    ): Int {
        val h = hidDevice ?: return 0
        val d = connectedDevice ?: return 0
        val chars = text.filter { KeyMap.fromChar(it) != null }
        var delay = 0L
        var finished = 0
        var failed = 0
        chars.forEachIndexed { index, c ->
            val (mod, usage) = KeyMap.fromChar(c) ?: return@forEachIndexed
            mainHandler.postDelayed({
                val press = ByteArray(8)
                press[0] = mod.toByte()
                press[2] = usage.toByte()
                val okPress = sendKeyboardReport(h, d, press)
                mainHandler.postDelayed({
                    val okRelease = sendKeyboardReport(h, d, ByteArray(8))
                    if (!okPress || !okRelease) failed++
                    finished++
                    onProgress?.invoke(index + 1, chars.length)
                    if (finished == chars.length) onResult?.invoke(chars.length - failed, failed)
                }, 20L)
            }, delay)
            delay += 45L
        }
        return chars.length
    }

    /**
     * v8.2.0 完全退出到后台时调用：彻底注销 HID 注册并关闭 profile 代理。
     *
     * 之前本方法定义了却从未被调用，注册一进 App 就挂到进程被强杀，
     * 系统蓝牙服务一直持有本 App 的回调 binder 和 SDP 记录（后台清不掉、冷启动变慢的根因）。
     * 现在由 App 的前台 Activity 计数在最后一个界面 onStop 后调用，页面切换不受影响。
     * 同时清掉所有定时任务，避免延迟报告继续在后台跑；页面回调由各 Activity 自己在销毁时注销。
     */
    fun release() {
        // v8.3.0：先主动断开已连接的 HID 主机。否则蓝牙栈可能因「仍有活跃 HID 连接」
        // 继续保持本 App 进程/重新拉起它，即使后面 unregisterApp 了也晚一步。
        try {
            if (connectedDevice != null) disconnect()
        } catch (ignored: Throwable) {
        }
        active = false
        stopKeepAwake()
        stopMovePacer()
        clearQueuedMove()
        try {
            // 心跳、报告队列（recenter / typeText / tapExact / 连接状态分发）一并取消
            mainHandler.removeCallbacksAndMessages(null)
            keepAwakeHandler.removeCallbacksAndMessages(null)
        } catch (ignored: Throwable) {
        }
        try {
            if (_registered.value) hidDevice?.unregisterApp()
            hidDevice?.let { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
        } catch (e: SecurityException) {
            Log.e(TAG, "release 缺少权限", e)
        } catch (e: Throwable) {
            Log.w(TAG, "release 异常（已忽略）", e)
        }
        hidDevice = null
        connectedDevice = null
        _registered.value = false
        _connected.value = false
        _deviceName.value = ""
        // 允许再次进入前台时重新 getProfileProxy → registerApp
        initialized = false
    }
}
