package com.watchpcremote

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * 蓝牙设备管理(全部在应用内完成，不跳系统)：
 * - 上半区"未配对设备"：应用内扫描出来的新设备，点按发起配对
 * - 下半区"已配对设备"：点按直接连接
 * - 每个设备前有类型图标(电脑/手机/耳机/手表/通用)，右侧显示信号百分比
 */
class BluetoothActivity : Activity() {

    companion object {
        /** 设备未上报信号时的占位值：比任何真实 RSSI 都小，排序时必然落最后 */
        private const val NO_RSSI = -127
        /** 10.1.0：扫描列表最多显示多少台设备，避免附近设备太多把手表拖卡 */
        private const val MAX_SCAN_ROWS = 60
        private const val UNNAMED_DEVICE = "未命名设备"
    }

    private lateinit var hid: HidDeviceManager
    private lateinit var settings: Settings
    private lateinit var statusText: TextView
    private lateinit var deviceNameText: TextView
    private lateinit var listUnpaired: LinearLayout
    private lateinit var listPaired: LinearLayout
    private lateinit var titleUnpaired: TextView
    private lateinit var titlePaired: TextView
    private lateinit var btnScan: TextView

    // 4.8.0：补上表冠/上下键滚动(此前本页漏接，圆屏下设备列表滑不动)
    private var btScroll: ScrollView? = null
    private var crownScroll: CrownScrollHelper? = null

    private val adapter: BluetoothAdapter? by lazy {
        (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    private var receiver: BroadcastReceiver? = null
    private var scanning = false
    /** 10.2.1：底部「小米手表模式」按钮，onResume 时刷新（从设置页改完返回也能同步文案） */
    private var btnXiaomiMode: TextView? = null

    // 9.9.1 小米手表 适配：BLE 辅助扫描 + 120 秒可见弹窗 + 扫描无结果提示 + 开启蓝牙后状态复查
    private var bleScanner: BluetoothLeScanner? = null
    private var bleScanning = false
    /** 请求 120 秒可见 / ADVERTISE 权限成功后要继续执行的动作 */
    private var discoverableContinuation: (() -> Unit)? = null
    /** 是否弹过「120 秒可见」系统弹窗（每次点扫描最多弹一次，避免反复打扰） */
    private var discoverableRequested = false
    private val bleScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val dev = result?.device ?: return
            // 10.1.0：BLE 广播包里常带 Local Name，经典蓝牙发现广播却常常只有 MAC，
            // 这里把广播名字一并带进去，解决小米手表扫到设备只显示地址的问题
            val advName = try { parseAdvName(result.scanRecord) } catch (e: Exception) { null }
            addFoundDevice(dev, result.rssi, advName)
        }
        override fun onScanFailed(errorCode: Int) {
            Log.w("BluetoothActivity", "BLE 辅助扫描失败 errorCode=$errorCode")
        }
    }

    /** 从 BLE 广播原始字节解析 Local Name（AD TYPE 0x08 完整名 / 0x09 短名），兼容 API 33 以下 */
    private fun parseAdvName(record: android.bluetooth.le.ScanRecord?): String? {
        val bytes = try { record?.bytes } catch (e: Exception) { return null } ?: return null
        var i = 0
        var shortName: String? = null
        while (i + 1 < bytes.size) {
            val len = bytes[i].toInt() and 0xFF
            if (len == 0 || i + 1 + len > bytes.size) break
            val type = bytes[i + 1].toInt() and 0xFF
            if (type == 0x08 || type == 0x09) {
                val name = String(bytes.copyOfRange(i + 2, i + 1 + len), Charsets.UTF_8).trim('\u0000')
                if (name.isNotBlank()) {
                    if (type == 0x08) return name
                    shortName = name
                }
            }
            i += 1 + len
        }
        return shortName
    }
    private val scanNoResultHandler = Handler(Looper.getMainLooper())
    private val scanNoResultRunnable = Runnable {
        if (scanning && scanned.isEmpty()) {
            if (settings.xiaomiWatchMode) showXiaomiScanHint()
            else setStatus("未发现设备，请确认电脑处于可发现状态，或到系统蓝牙设置里配对", holdMs = 6_000L)
        }
    }
    private val stateCheckHandler = Handler(Looper.getMainLooper())

    /** 10.2.4：是否处于「等待手机/电脑连入」被动接受模式 */
    private var passiveWait = false

    /** 10.2.3：顶部 HID 状态每 1.5 秒自动刷新一次，不用重进页面就能看到「已注册 / 未注册」变化 */
    private val hidStatusHandler = Handler(Looper.getMainLooper())
    private var hidStatusTicks = 0
    private val hidStatusRunnable = object : Runnable {
        override fun run() {
            hidStatusTicks++
            // 10.2.4：被动等待时向蓝牙栈核实是否已有主机连入(补 Callback/广播丢失)
            if (passiveWait) {
                try { hid.findConnectedHost() } catch (e: Throwable) { }
            }
            // 未注册时每 3 次(约 4.5 秒)催一次注册，HidDeviceManager 内部另有 1.5 秒限流
            refreshHidStatusNow(tryRegister = hidStatusTicks % 3 == 0)
            hidStatusHandler.postDelayed(this, 1_500L)
        }
    }

    /** 临时提示（扫描中 / 扫描结果 / 未发现设备）显示到这个时间点，期间不被 HID 状态刷新覆盖 */
    private var statusHoldUntil = 0L

    /**
     * 10.2.3：立即刷新顶部 HID 状态（同时被 1.5 秒定时器与列表刷新调用）。
     * 临时提示未到期时不覆盖；未注册时顺带催一次注册（HidDeviceManager 内部有 1.5 秒限流）。
     */
    private fun refreshHidStatusNow(tryRegister: Boolean = false) {
        val ad = adapter
        if (ad == null) {
            setStatus("本机不支持蓝牙")
            return
        }
        if (!ad.isEnabled) {
            setStatus("蓝牙未开启")
            return
        }
        if (System.currentTimeMillis() < statusHoldUntil) return
        val registered = hid.registered.value
        if (passiveWait) {
            if (hid.connected.value) {
                finishPassiveWait("已由手机/电脑连入")
                return
            }
            setStatus(
                if (registered) "等待手机/电脑连入…(在手机蓝牙点本手表)"
                else "HID注册中，等待手机/电脑连入…",
                red = !registered
            )
        } else {
            setStatus(
                if (registered) "HID已注册" else "HID未注册 (自动重试中)",
                red = !registered
            )
        }
        if (!registered && tryRegister) {
            try { hid.ensureRegistered() } catch (e: Throwable) { }
        }
    }

    /** 10.2.4：进入/退出「等待手机/电脑连入」被动接受模式 */
    private fun togglePassiveWait() {
        if (passiveWait) {
            finishPassiveWait("已取消等待连入", cancelKeepAlive = true)
            return
        }
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            toast("请先打开蓝牙")
            return
        }
        // 用户主动点本按钮=明确使用意图，解除「划掉后台」闸门(否则 beginPairingKeepAlive 会直接返回)
        App.clearTaskCleared()
        // 立即开保活(前台服务 importance=125，系统不会注销 HID)，并把可发现时间延长到 3 分钟
        App.beginPairingKeepAlive(this, 3 * 60 * 1000L)
        passiveWait = true
        updatePassiveWaitButton()
        hid.ensureRegistered()
        // 若已经连上，直接结束等待
        if (hid.connected.value || hid.findConnectedHost() != null) {
            finishPassiveWait("手机/电脑已连入")
            return
        }
        statusHoldUntil = 0L
        setStatus("HID注册中，等待手机/电脑连入…")
        toast("保持本页或回到 App，到手机蓝牙里点本手表，确认「输入设备」已开")
        // 小米手表仍走 120 秒可见弹窗，让手机能重新发现/连接本手表；其余品牌已配对无需弹窗
        if (settings.xiaomiWatchMode) {
            discoverableRequested = false
            requestDiscoverableIfNeeded { }
        }
    }

    private fun updatePassiveWaitButton() {
        findViewById<Button>(R.id.btn_passive_wait)?.apply {
            text = if (passiveWait) "等待手机/电脑连入(已开启)" else "等待手机/电脑连入"
            setBackgroundResource(if (passiveWait) R.drawable.btn_round_green else R.drawable.btn_round)
            setTextColor(Color.parseColor(if (passiveWait) "#FFFFFF" else "#E8EDF2"))
        }
    }

    private fun finishPassiveWait(msg: String, cancelKeepAlive: Boolean = false) {
        if (!passiveWait) return
        passiveWait = false
        updatePassiveWaitButton()
        statusHoldUntil = 0L
        // 连上后不立刻缩短保活窗口：用户还在手机蓝牙设置页操作时，过早停前台服务会让刚连上的 HID 被注销；
        // 保持原 3 分钟窗口自然到期即可；仅用户主动点「关闭」时才立即停保活。
        if (cancelKeepAlive) App.endPairingKeepAlive()
        refreshHidStatusNow()
        toast(msg)
    }

    /**
     * 连接状态监听器：连接成功后立即刷新列表。
     * 之前只有首页注册了 onConnectionChanged(触发震动)，本页未监听，
     * 所以点已配对设备连上后只会震动、列表不刷新(仍显示"已配对")。
     */
    private val connectionListener: (Boolean, String?) -> Unit = { connected, _ ->
        runOnUiThread {
            // 连接成功/断开都立即重绘两处列表：已配对区状态 + 扫描区副标题
            loadPaired()
            renderScanned()
            if (connected) {
                if (passiveWait) finishPassiveWait("已由手机/电脑连入")
                else toast("已连接")
            }
        }
    }

    /** 扫描到的一个设备记录。-127 表示设备没上报信号(会排到最后) */
    private data class Scanned(
        val device: BluetoothDevice,
        val addr: String,
        val name: String,
        val rssi: Int,
        val bonded: Boolean,
        val icon: Int
    )

    /** 扫描结果：地址 → 记录。用 Map 保证同一设备只出现一次，信号更新后重排 */
    private val scanned = LinkedHashMap<String, Scanned>()

    // 10.1.0：MAC → 名称缓存，系统广播不带名字时也能显示真实设备名
    private val namePrefs by lazy { getSharedPreferences("watchpc_bt_names", Context.MODE_PRIVATE) }
    private var nameCache: Map<String, String> = emptyMap()
    private var bondedNameCache: Map<String, String> = emptyMap()

    /** 10.1.0：扫描行 View 复用缓存 + 持有子 View 引用，避免设备多时反复 inflate / Binder 调用 */
    private data class RowViews(
        val row: LinearLayout,
        val icon: ImageView,
        val nameTv: TextView,
        val addrTv: TextView,
        val subTv: TextView,
        val signalTv: TextView
    )
    private val rowCache = HashMap<String, RowViews>()

    // 4.5.0 长按「隐藏(不显示)」：只在本 App 的列表里隐藏，不动系统配对
    private val hiddenPrefs by lazy {
        getSharedPreferences("watchpc_hidden_devices", Context.MODE_PRIVATE)
    }
    private fun hiddenAddresses(): MutableSet<String> =
        (hiddenPrefs.getStringSet("addresses", emptySet()) ?: emptySet()).toMutableSet()
    private fun isHidden(addr: String?): Boolean = addr != null && hiddenAddresses().contains(addr)
    private fun hideDevice(addr: String?) {
        if (addr == null) return
        val s = hiddenAddresses()
        s.add(addr)
        hiddenPrefs.edit().putStringSet("addresses", s).apply()
    }
    private fun clearHidden() = hiddenPrefs.edit().remove("addresses").apply()

    // 4.7.0 长按「置顶」：把常用设备排在列表最前，只记地址、不动系统配对
    private val pinnedPrefs by lazy {
        getSharedPreferences("watchpc_pinned_devices", Context.MODE_PRIVATE)
    }
    private fun pinnedAddresses(): MutableSet<String> =
        (pinnedPrefs.getStringSet("addresses", emptySet()) ?: emptySet()).toMutableSet()
    private fun isPinned(addr: String?): Boolean = addr != null && pinnedAddresses().contains(addr)
    /** 置顶/取消置顶切换，返回切换后是否处于置顶 */
    private fun togglePin(addr: String?): Boolean {
        if (addr == null) return false
        val s = pinnedAddresses()
        val nowPinned = if (s.contains(addr)) {
            s.remove(addr)
            false
        } else {
            s.add(addr)
            true
        }
        pinnedPrefs.edit().putStringSet("addresses", s).apply()
        return nowPinned
    }
    /** 隐藏或删除设备时同步移除置顶记录，避免暗藏不可见的置顶项 */
    private fun clearPinned(addr: String?) {
        if (addr == null) return
        val s = pinnedAddresses()
        if (s.remove(addr)) pinnedPrefs.edit().putStringSet("addresses", s).apply()
    }

    // 扫描时设备连续上报：合并 600ms 再重排一次，避免一秒重建几十次把手表拖卡
    private val renderHandler = Handler(Looper.getMainLooper())
    private var renderPending = false

    /**
     * 配对流程防"假卡"：记录我们主动发起配对的设备地址 + 超时兜底。
     * 部分手表(如 OPPO Watch X2 的 ColorOS Watch)在系统配对对话框不弹/被吞时，
     * 会一直停在 BOND_BONDING，看起来像卡住。这里 30 秒后主动提示改用电脑配对。
     */
    private var pendingBondAddr: String? = null
    private val bondTimeoutHandler = Handler(Looper.getMainLooper())
    private val bondTimeoutRunnable = Runnable {
        if (pendingBondAddr != null) {
            pendingBondAddr = null
            toast("配对超时，请尝试在电脑上添加本手表配对")
            loadPaired()
            renderScanned()
        }
    }

    /** 发起配对时启动超时计时 */
    private fun startBondTimeout(addr: String) {
        pendingBondAddr = addr
        bondTimeoutHandler.removeCallbacks(bondTimeoutRunnable)
        bondTimeoutHandler.postDelayed(bondTimeoutRunnable, 30000L)
    }

    /** 配对成功/失败时清除计时 */
    private fun clearBondTimeout() {
        pendingBondAddr = null
        bondTimeoutHandler.removeCallbacks(bondTimeoutRunnable)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bluetooth)
        settings = Settings(this)
        refreshNameCache()
        hid = HidDeviceManager.get(this)
        // 9.6.18：进蓝牙页先确保 HID SDP 注册在，避免电脑配对时扫不到 HID 鼠标/键盘
        hid.ensureRegistered()
        // v8.3.0：注册统一由 App 的前台计数管理
        hid.addConnectionListener(connectionListener)

        statusText = findViewById(R.id.bt_status)
        deviceNameText = findViewById(R.id.bt_device_name)
        listUnpaired = findViewById(R.id.list_unpaired)
        listPaired = findViewById(R.id.list_paired)
        titleUnpaired = findViewById(R.id.title_unpaired)
        titlePaired = findViewById(R.id.title_paired)
        btnScan = findViewById(R.id.btn_scan)

        // 4.8.0：绑定滚动容器 + 表冠辅助，与其他页面一致(含反转/震动)
        btScroll = findViewById(R.id.bt_scroll)
        crownScroll = CrownScrollHelper(this, settings)

        btnScan.setOnClickListener { toggleScan() }
        findViewById<TextView>(R.id.btn_passive_wait)?.setOnClickListener { togglePassiveWait() }
        updatePassiveWaitButton()
        findViewById<TextView>(R.id.btn_bt_refresh)?.setOnClickListener { loadPaired() }
        findViewById<TextView>(R.id.btn_bt_back)?.setOnClickListener { finish() }
        findViewById<TextView>(R.id.btn_show_hidden)?.setOnClickListener {
            clearHidden()
            toast("已恢复显示所有设备")
            refreshAll()
        }
        // 10.0.0：蓝牙页底部一键切换小米手表模式，与设置→蓝牙与连接共用同一开关
        btnXiaomiMode = findViewById(R.id.btn_xiaomi_mode)
        updateXiaomiModeButton()
        btnXiaomiMode?.setOnClickListener {
            settings.xiaomiWatchMode = !settings.xiaomiWatchMode
            updateXiaomiModeButton()
            toast(if (settings.xiaomiWatchMode)
                "已开启：系统设置开蓝牙 + 120秒可见 + 双通道扫描"
            else "已关闭：恢复标准蓝牙流程")
        }

        // 9.9.1：进页面就监听蓝牙开关状态，系统开/关蓝牙时实时同步，避免「假开启」列表残留
        registerReceiverIfNeeded()
        ensurePermissionThenLoad()

        // 8.0.1 测试版：从使用引导页跳过来时，直接定位到底部「连接不上请看」说明。
        // 列表是异步加载的，故在首帧与稍后各滚一次，保证内容填充后仍停在底部。
        if (intent.getBooleanExtra("scroll_to_help", false)) {
            btScroll?.post { btScroll?.fullScroll(View.FOCUS_DOWN) }
            btScroll?.postDelayed({ btScroll?.fullScroll(View.FOCUS_DOWN) }, 600)
        }
    }

    /**
     * 9.9.1：经典蓝牙扫描/发现在 targetSdk=30 的旧权限模型下还要 ACCESS_FINE_LOCATION，
     * 且 Android 12+ 规定 FINE 必须与 COARSE 成对申请；BLUETOOTH_ADVERTISE 在请求
     * 「120 秒可被其他蓝牙设备发现」弹窗时单独申请。
     */
    private fun requiredPermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
    }.toTypedArray()

    private fun ensurePermissionThenLoad() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 300)
            return
        }
        hid.ensureRegistered()
        refreshNameCache()
        loadPaired()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 300) {
            // 9.6.18：蓝牙权限刚授予时立即补注册 HID（此前一次失败会永久不再注册）
            hid.ensureRegistered()
            refreshNameCache()
            loadPaired()
        } else if (requestCode == 301) {
            // ADVERTISE 权限结果：无论是否授予都继续扫描，不阻塞主流程
            val next = discoverableContinuation
            discoverableContinuation = null
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE)
                == PackageManager.PERMISSION_GRANTED
            ) requestDiscoverableDialog()
            else next?.invoke()
        }
    }

    /** 圆屏模式：上下/左右留白，避免被圆形屏幕边缘裁切 */
    private fun applyRoundPadding() {
        val root = findViewById<android.view.View>(R.id.content_root) ?: return
        val padH = (if (settings.roundMode) 34 else 10) * resources.displayMetrics.density
        val padV = (if (settings.roundMode) 44 else 10) * resources.displayMetrics.density
        root.setPadding(padH.toInt(), padV.toInt(), padH.toInt(), padV.toInt())
    }

    // ---------------- 4.8.0 表冠 / 上下键滚动(本页此前漏接) ----------------

    /** 表冠 / 旋转表圈滚动(ACTION_SCROLL)，与设置页、帮助页一致 */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            if (event.action == MotionEvent.ACTION_SCROLL) {
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) scrollBt(axis > 0)
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            Log.w("BluetoothActivity", "表冠滚动失败(已忽略)", e)
            false
        }
    }

    /** 部分手表把表冠上报为按键事件(上下键 / STEM 键) */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollBt(false)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollBt(true)
                        return true
                    }
                }
            }
            super.dispatchKeyEvent(event)
        } catch (e: Throwable) {
            Log.w("BluetoothActivity", "按键滚动失败(已忽略)", e)
            false
        }
    }

    /** 真正滚动内容区：统一走 CrownScrollHelper(含表冠反转 + 震动) */
    private fun scrollBt(forward: Boolean) {
        crownScroll?.scroll(btScroll, forward, settings.crownStepDp, resources.displayMetrics.density)
    }

    // ---------------- 已配对设备(下半区) ----------------

    /** 9.6.20：仅检测到小米/红米手表时才追加「(小米手表名称为未知设备)」说明 */
    private fun isXiaomiWatch(): Boolean {
        return try {
            val info = listOf(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.PRODUCT, Build.HARDWARE)
                .filterNotNull().joinToString(" ").lowercase()
            info.contains("xiaomi") || info.contains("redmi") ||
                info.contains("小米") || info.contains("红米")
        } catch (e: Throwable) {
            false
        }
    }

    /** 9.6.21：顶部状态居中；HID 未注册标红并提示重进本界面 */
    private fun setStatus(text: String, red: Boolean = false, holdMs: Long = 0L) {
        statusText.text = text
        statusText.setTextColor(if (red) Color.parseColor("#FF5252") else Color.parseColor("#FFFFFF"))
        // 10.2.3：holdMs > 0 表示临时提示，这段时间内不让 1.5 秒定时刷新覆盖；<=0 则恢复正常刷新
        statusHoldUntil = if (holdMs > 0) System.currentTimeMillis() + holdMs else 0L
    }

    private fun loadPaired() {
        applyRoundPadding()
        val ad = adapter
        if (ad == null) {
            setStatus("本机不支持蓝牙")
            deviceNameText.visibility = View.GONE
            return
        }
        if (!ad.isEnabled) {
            setStatus("蓝牙未开启")
            deviceNameText.visibility = View.GONE
            btnScan.text = "开启蓝牙"
            listPaired.removeAllViews()
            return
        }
        btnScan.text = if (scanning) "停止扫描" else "扫描附近设备"

        // 9.6.21 / 10.2.3：顶部只显示 HID 注册状态（居中）；由 1.5 秒定时器自动刷新，不用重进页面
        refreshHidStatusNow(tryRegister = true)
        val localName = try { ad.name } catch (e: SecurityException) { "未知" } ?: "未知"
        deviceNameText.text = "本机名称：$localName" +
            if (isXiaomiWatch()) " (小米手表名称为未知设备)" else ""
        deviceNameText.visibility = View.VISIBLE

        val bonded: Set<BluetoothDevice> = try {
            ad.bondedDevices ?: emptySet()
        } catch (e: SecurityException) {
            emptySet()
        }

        listPaired.removeAllViews()
        if (bonded.isEmpty()) {
            listPaired.addView(hint("暂无已配对设备，先点下方扫描"))
        } else {
            // 4.7.0：置顶设备排最前，其余按名称排序让列表稳定，不会每次刷新乱跳
            bonded.sortedWith(
                compareByDescending<BluetoothDevice> { isPinned(safeAddress(it)) }
                    .thenBy { safeName(it).lowercase() }
            ).forEach { device ->
                // 4.5.0：被长按「隐藏」的设备不显示(配对关系仍在)
                if (isHidden(safeAddress(device))) return@forEach
                // 用 MAC 地址判断是否为当前连接设备，比设备名更可靠(重名/无权限时名字可能为空)
                val connected = hid.connected.value && try {
                    hid.connectedAddress() == device.address
                } catch (e: SecurityException) { false }
                val pinnedMark = if (isPinned(safeAddress(device))) "★ " else ""
                listPaired.addView(
                    deviceRow(
                        device = device,
                        subtitle = pinnedMark + if (connected) "已连接 · 点断开" else "已配对 · 点连接",
                        rssiPercent = null,           // 已配对设备拿不到实时信号，显示状态
                        onClick = {
                            // v4.3.0：已连接设备再点一下即断开，与"点连接"形成 toggle
                            if (connected) {
                                if (hid.disconnect()) toast("正在断开 ${safeName(device)} …")
                                else toast("断开失败，请稍后重试")
                            } else {
                                // 10.2.3：点连接即开始保活，系统配对框把 App 挤后台时 HID 不会被注销
                                App.beginPairingKeepAlive(this@BluetoothActivity)
                                try {
                                    val ok = hid.connect(device)
                                    toast(if (ok) "正在连接 ${safeName(device)} …"
                                    else "手表主动连接未被接受，请点「等待手机/电脑连入」由对方发起")
                                } catch (e: Throwable) {
                                    toast("连接失败：${e.message}")
                                }
                            }
                        },
                        onLongClick = { showDeviceActions(device) }
                    )
                )
            }
        }
        updateShowHiddenButton()
    }

    // ---------------- 4.5.0 长按：隐藏 / 删除设备 ----------------

    /** 4.7.0 长按设备：从上到下「置顶/取消置顶」→「隐藏(不显示)」→「删除设备」 */
    private fun showDeviceActions(device: BluetoothDevice) {
        val name = safeName(device)
        val addr = safeAddress(device)
        val alreadyPinned = isPinned(addr)
        val pinLabel = if (alreadyPinned) "取消置顶" else "置顶"
        try {
            AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(arrayOf(pinLabel, "隐藏(不显示)", "删除设备")) { _, which ->
                    when (which) {
                        0 -> {
                            val nowPinned = togglePin(addr)
                            toast(if (nowPinned) "已置顶 $name" else "已取消置顶 $name")
                            refreshAll()
                        }
                        1 -> {
                            hideDevice(addr)
                            clearPinned(addr)   // 隐藏时同步移除置顶，避免暗藏不可见的置顶项
                            toast("已隐藏 $name，可在下方「显示已隐藏设备」恢复")
                            refreshAll()
                        }
                        2 -> confirmRemove(device)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        } catch (e: Throwable) {
            Log.w("BluetoothActivity", "长按菜单弹出失败", e)
            toast("操作失败")
        }
    }

    /** 点「删除设备」后的二次确认：你确认要删除吗 + 底部「删除」 */
    private fun confirmRemove(device: BluetoothDevice) {
        val name = safeName(device)
        try {
            AlertDialog.Builder(this)
                .setTitle("你确认要删除吗")
                .setMessage("「$name」将被取消配对，之后需要重新配对才能使用。")
                .setPositiveButton("删除") { _, _ -> doRemoveBond(device) }
                .setNegativeButton("取消", null)
                .show()
        } catch (e: Throwable) {
            Log.w("BluetoothActivity", "删除确认弹出失败", e)
            toast("操作失败")
        }
    }

    private fun doRemoveBond(device: BluetoothDevice) {
        val name = safeName(device)
        try {
            // 是当前连接设备就先断开，避免解除配对后 HID 还挂着
            if (hid.connected.value && try {
                    hid.connectedAddress() == safeAddress(device)
                } catch (e: SecurityException) { false }
            ) hid.disconnect()
            // removeBond 是系统隐藏 API，用反射调用；被系统限制时给出手动取消配对的提示
            @Suppress("MissingPermission")
            val ok = device.javaClass.getMethod("removeBond").invoke(device) as? Boolean ?: false
            if (ok) clearPinned(safeAddress(device))   // 删除时同步移除置顶记录
            toast(if (ok) "已删除 $name，需要重新配对" else "删除失败，请在系统蓝牙设置里取消配对")
            clearBondTimeout()
            refreshAll()
        } catch (e: Throwable) {
            Log.w("BluetoothActivity", "removeBond 失败", e)
            toast("删除失败，请在系统蓝牙设置里取消配对")
        }
    }

    private fun refreshAll() {
        try {
            loadPaired()
            renderScanned()
            updateShowHiddenButton()
        } catch (e: Throwable) {
            Log.w("BluetoothActivity", "刷新列表失败", e)
        }
    }

    /** 有隐藏设备时才显示「显示已隐藏设备」，点一下全部恢复显示 */
    private fun updateShowHiddenButton() {
        val b = findViewById<TextView>(R.id.btn_show_hidden) ?: return
        val n = hiddenAddresses().size
        b.visibility = if (n > 0) android.view.View.VISIBLE else android.view.View.GONE
        b.text = "显示已隐藏设备($n)"
    }

    // ---------------- 应用内扫描(上半区) ----------------

    private fun toggleScan() {
        val ad = adapter ?: return
        if (!ad.isEnabled) {
            // 9.9.1 小米手表 模式：ACTION_REQUEST_ENABLE 在部分 Wear OS 上会「假开启」
            // （点确认后底下出现配对手机，但系统蓝牙其实没开），直接跳系统蓝牙设置最可靠。
            if (settings.xiaomiWatchMode) {
                openSystemBluetoothSettings("请在系统蓝牙设置里打开蓝牙，返回后点扫描附近设备")
                return
            }
            // 开启蓝牙需要 BLUETOOTH_CONNECT，先显式检查再发起(避免权限被拒时抛异常)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 300
                )
                return
            }
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 400)
            } catch (e: Exception) {
                openSystemBluetoothSettings("无法直接开启蓝牙，请在系统蓝牙设置里打开")
            }
            return
        }
        if (scanning) stopScan() else startScan()
    }

    /** 打开手表系统蓝牙设置页（小米手表 模式的可靠入口） */
    private fun openSystemBluetoothSettings(msg: String) {
        try {
            startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
            toast(msg)
        } catch (e: Exception) {
            toast("无法打开系统蓝牙设置")
        }
    }

    private fun startScan() {
        val ad = adapter ?: return
        val missing = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this@BluetoothActivity, Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED
            ) add(Manifest.permission.BLUETOOTH_SCAN)
            if (ContextCompat.checkSelfPermission(this@BluetoothActivity, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 300)
            return
        }
        registerReceiverIfNeeded()
        hid.ensureRegistered()
        refreshNameCache()
        // 每次重新扫描先清空旧结果，避免上一轮的弱信号设备残留
        scanned.clear()
        rowCache.clear()
        renderHandler.removeCallbacksAndMessages(null)
        renderPending = false
        listUnpaired.removeAllViews()
        scanNoResultHandler.removeCallbacks(scanNoResultRunnable)
        discoverableRequested = false
        // 9.9.1 小米手表 模式：扫描前申请「120 秒内对其他蓝牙设备可见」（与开源 WearMouse 一致），
        // 既让电脑端能反向搜到手表，也让系统顺带完成经典蓝牙的定位权限门禁；
        // 用户同意或拒绝后都继续双通道扫描，不阻塞。
        if (settings.xiaomiWatchMode) requestDiscoverableIfNeeded { doStartScan() }
        else doStartScan()
    }

    /** 申请 120 秒可见弹窗（Android 12+ 先补 BLUETOOTH_ADVERTISE 权限） */
    private fun requestDiscoverableIfNeeded(next: () -> Unit) {
        val ad = adapter
        if (ad == null || !ad.isEnabled || discoverableRequested) {
            next()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            discoverableContinuation = next
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE), 301
            )
            return
        }
        discoverableContinuation = next
        requestDiscoverableDialog()
    }

    private fun requestDiscoverableDialog() {
        discoverableRequested = true
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120),
                401
            )
        } catch (e: Exception) {
            Log.w("BluetoothActivity", "120 秒可见弹窗失败(已忽略)", e)
            val next = discoverableContinuation
            discoverableContinuation = null
            next?.invoke()
        }
    }

    /** 真正启动经典蓝牙发现 + （小米模式）BLE 辅助扫描 */
    private fun doStartScan() {
        val ad = adapter ?: return
        try {
            if (ad.isDiscovering) ad.cancelDiscovery()
            val ok = ad.startDiscovery()
            scanning = ok
            if (settings.xiaomiWatchMode) startBleScan()
            btnScan.text = if (ok) "停止扫描" else "扫描附近设备"
            setStatus(
                if (ok) "正在扫描附近设备…(发现后按信号强弱排序)" else "扫描启动失败，请检查蓝牙与权限",
                holdMs = if (ok) 60_000L else 6_000L
            )
            if (ok) {
                // 10.2.3：点「扫描附近设备」当场开启配对保活（前台也保活，不等退出页面/被系统挤到后台）；
                // 电脑端配对时系统弹窗把 App 挤到后台，HID 也不会被注销，三星等表上识别更稳。
                App.beginPairingKeepAlive(this)
                listUnpaired.addView(hint("搜索中…"))
                scanNoResultHandler.postDelayed(scanNoResultRunnable, 10000L)
            }
        } catch (e: SecurityException) {
            toast("缺少扫描权限，请允许位置与附近设备权限")
            scanning = false
        }
    }

    /** BLE 辅助扫描：部分小米手表 上经典发现被系统限制时，BLE 仍可拿到周围设备 */
    private fun startBleScan() {
        val scanner = try { adapter?.bluetoothLeScanner } catch (e: Exception) { null }
        if (scanner == null || bleScanning) return
        bleScanner = scanner
        try {
            val settingsBle = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, settingsBle, bleScanCallback)
            bleScanning = true
        } catch (e: SecurityException) {
            Log.w("BluetoothActivity", "BLE 辅助扫描缺权限", e)
        } catch (e: Exception) {
            Log.w("BluetoothActivity", "BLE 辅助扫描不可用", e)
        }
    }

    private fun stopBleScan() {
        if (!bleScanning) return
        try {
            @Suppress("MissingPermission")
            bleScanner?.stopScan(bleScanCallback)
        } catch (e: Exception) { }
        bleScanning = false
    }

    private fun stopScan() {
        try { adapter?.cancelDiscovery() } catch (e: SecurityException) { }
        stopBleScan()
        scanNoResultHandler.removeCallbacks(scanNoResultRunnable)
        scanning = false
        btnScan.text = "扫描附近设备"
        setStatus(if (scanned.isEmpty()) {
            "已停止扫描，未发现设备"
        } else {
            "已停止扫描，发现 ${scanned.size} 个设备(已按信号排序)"
        }, holdMs = 4_000L)
        // 停止时再刷一次，确保最终顺序一定是按信号从强到弱
        renderScanned()
    }

    /** 9.9.1：小米模式扫描无结果时的明确引导（系统蓝牙设置配对电脑后回本应用连接） */
    private fun showXiaomiScanHint() {
        if (isFinishing || isDestroyed) return
        try {
            AlertDialog.Builder(this)
                .setTitle("未扫到蓝牙设备")
                .setMessage(
                    "小米手表 的系统蓝牙可能限制第三方应用扫描。\n" +
                    "可先在手表「设置 → 蓝牙」里打开蓝牙并配对电脑，再回到本应用「已配对设备」直接点电脑连接；" +
                    "也可以点下面「去系统蓝牙设置」，并允许本应用的位置权限后重试。"
                )
                .setPositiveButton("去系统蓝牙设置") { _, _ ->
                    openSystemBluetoothSettings("配对电脑后回本应用点「已配对设备」连接")
                }
                .setNegativeButton("知道了", null)
                .show()
        } catch (e: Throwable) {
            Log.w("BluetoothActivity", "扫描无结果弹窗失败", e)
        }
    }

    private fun registerReceiverIfNeeded() {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device = getDeviceExtra(intent)
                        val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt()
                        device?.let { addFoundDevice(it, rssi) }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        scanning = false
                        stopBleScan()
                        scanNoResultHandler.removeCallbacks(scanNoResultRunnable)
                        btnScan.text = "扫描附近设备"
                        resolveMissingNames()
                        renderScanned()
                        setStatus(if (scanned.isEmpty()) {
                            "未发现附近设备"
                        } else {
                            "扫描结束，发现 ${scanned.size} 个设备(已按信号排序)"
                        }, holdMs = 4_000L)
                    }
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        // 9.9.1：系统蓝牙开/关实时同步，避免点「开启蓝牙」后系统其实没开、列表残留假象
                        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF)
                        if (state == BluetoothAdapter.STATE_OFF) {
                            stopScan()
                            listPaired.removeAllViews()
                        }
                        stateCheckHandler.postDelayed({ loadPaired(); renderScanned() }, 300L)
                    }
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        val device = getDeviceExtra(intent)
                        val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                        // 9.6.18：配对期间确保 HID SDP 记录存在，电脑端才能识别为鼠标/键盘
                        hid.ensureRegistered()
                        when (state) {
                            BluetoothDevice.BOND_BONDED -> {
                                // 配对成功：清除超时计时，同步扫描区状态后刷新列表
                                if (device != null) {
                                    clearBondTimeout()
                                    // 扫描结果里的 bonded 是发现时的快照，配对成功后要更新，
                                    // 否则扫描区仍显示「未配对 · 点配对」，点了会重复发起配对
                                    val addr = try { device.address } catch (e: SecurityException) { null }
                                    if (addr != null) {
                                        val named = safeName(device)
                                        if (named != addr && named != "未知设备") rememberName(addr, named)
                                        scanned[addr]?.let {
                                            scanned[addr] = it.copy(bonded = true, name = named)
                                        }
                                    }
                                    refreshNameCache()
                                    toast("配对成功：" + safeName(device))
                                    loadPaired()
                                    renderScanned()
                                }
                            }
                            BluetoothDevice.BOND_NONE -> {
                                // 配对失败/被取消/超时拒绝：给出明确提示，不再"假卡"
                                val prevState = intent.getIntExtra(
                                    BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE
                                )
                                // 只在"曾经处于配对中→回到NONE"时算失败；忽略无关的NONE广播
                                if (prevState == BluetoothDevice.BOND_BONDING && device != null) {
                                    clearBondTimeout()
                                    toast("配对失败，请尝试在电脑上添加本手表配对")
                                    loadPaired()
                                    renderScanned()
                                }
                            }
                            // BOND_BONDING：配对进行中，交给上面的 30 秒超时兜底，不弹提示
                        }
                    }
                }
            }
        }
        receiver = r
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(r, filter)
            }
        } catch (e: Exception) {
            Log.e("BluetoothActivity", "注册扫描广播失败", e)
        }
    }

    private fun getDeviceExtra(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    /** 一次性刷新 MAC→名称缓存（本机 SharedPreferences + 已配对设备名），避免每行重复 Binder 调用 */
    private fun refreshNameCache() {
        nameCache = try {
            namePrefs.all.filterValues { it is String }.mapValues { it.value as String }
        } catch (e: Exception) { emptyMap() }
        bondedNameCache = buildMap {
            try {
                @Suppress("MissingPermission")
                adapter?.bondedDevices?.forEach { d ->
                    val a = try { d.address } catch (e: SecurityException) { null }
                    val n = try { d.name } catch (e: SecurityException) { null }
                    if (a != null && !n.isNullOrBlank() && n != a && n != "未知设备") put(a, n)
                }
            } catch (e: Exception) { }
        }
    }

    /** 10.1.0：按顺序取真实设备名：广播名 → 设备名 → 已配对名 → 历史缓存 → 上次扫描名 */
    private fun resolveName(
        addr: String,
        advName: String?,
        rawName: String?,
        prevName: String? = null
    ): String? {
        return listOf(advName, rawName, bondedNameCache[addr], nameCache[addr], prevName)
            .firstOrNull { !it.isNullOrBlank() && it != addr && it != "未知设备" && it != UNNAMED_DEVICE }
    }

    private fun rememberName(addr: String, name: String) {
        if (nameCache[addr] == name) return
        nameCache = nameCache + (addr to name)
        try { namePrefs.edit().putString(addr, name).apply() } catch (e: Exception) { }
    }

    /** 收到一个扫描结果：更新记录并按信号强弱重新排序 */
    private fun addFoundDevice(device: BluetoothDevice, rssi: Int, advName: String? = null) {
        val addr = try { device.address } catch (e: SecurityException) { return }
        val bonded = try { device.bondState == BluetoothDevice.BOND_BONDED } catch (e: SecurityException) { false }
        val rawName = try { device.name } catch (e: SecurityException) { null }
        val prev = scanned[addr]
        val realName = resolveName(addr, advName, rawName, prev?.name)
        val displayName = if (realName != null) {
            rememberName(addr, realName)
            realName
        } else UNNAMED_DEVICE
        val icon = try { deviceIcon(device) } catch (e: SecurityException) { R.drawable.ic_dev_other }

        // 同一设备可能多次上报，保留最强的那次；本次没带信号就沿用旧值
        val effective = when {
            rssi == Short.MIN_VALUE.toInt() -> prev?.rssi ?: NO_RSSI
            prev != null && prev.rssi > rssi -> prev.rssi
            else -> rssi
        }
        scanned[addr] = Scanned(device, addr, displayName, effective, bonded, icon)
        scheduleRender()
    }

    /** 扫描结束后再补查一次未命名设备的名字（部分设备要等发现结束 SDP 缓存才有名字） */
    private fun resolveMissingNames() {
        val unknown = scanned.values.filter { it.name == UNNAMED_DEVICE }.take(12)
        if (unknown.isEmpty()) return
        stateCheckHandler.post {
            var changed = false
            unknown.forEach { item ->
                val n = try { item.device.name } catch (e: SecurityException) { null }
                val real = resolveName(item.addr, n, null)
                if (real != null) {
                    rememberName(item.addr, real)
                    scanned[item.addr] = item.copy(name = real)
                    changed = true
                }
            }
            if (changed) renderScanned()
        }
    }

    private fun scheduleRender() {
        if (renderPending) return
        renderPending = true
        renderHandler.postDelayed({
            renderPending = false
            renderScanned()
        }, 600L)
    }

    /**
     * 10.1.0：重建"未配对设备"列表，按信号从强到弱排序。
     * 一次读取置顶/隐藏集合、复用已创建的列表行 View、最多展示 60 台，解决设备多时上下滑动卡顿。
     */
    private fun renderScanned() {
        listUnpaired.removeAllViews()

        if (scanned.isEmpty()) {
            listUnpaired.addView(hint(if (scanning) "搜索中…" else "未发现未配对设备"))
            return
        }

        val pinned = pinnedAddresses()
        val hidden = hiddenAddresses()
        val connectedAddr = try { hid.connectedAddress() } catch (e: SecurityException) { null }
        val isConnected = hid.connected.value

        // 4.7.0：置顶设备排最前，其余按信号从强到弱、再按名称
        val sorted = scanned.values.sortedWith(
            compareByDescending<Scanned> { pinned.contains(it.addr) }
                .thenByDescending { it.rssi }
                .thenBy { it.name.lowercase() }
        )
        val visible = sorted.filter { !hidden.contains(it.addr) }
        val shown = visible.take(MAX_SCAN_ROWS)

        shown.forEach { item ->
            val thisConnected = isConnected && connectedAddr == item.addr
            val pinnedMark = if (pinned.contains(item.addr)) "★ " else ""
            val subtitle = pinnedMark + when {
                thisConnected -> "已连接 · 点断开"
                item.bonded -> "已配对 · 点连接"
                else -> "未配对 · 点配对"
            }
            val v = rowCache[item.addr] ?: createCachedRow(item).also { rowCache[item.addr] = it }
            updateCachedRow(v, item, subtitle,
                rssiPercent = if (item.rssi == NO_RSSI) null else rssiToPercent(item.rssi),
                onClick = {
                    // 扫描区同样支持"再点一下断开"，与已配对区行为一致
                    if (thisConnected) {
                        if (hid.disconnect()) toast("正在断开 ${item.name} …")
                        else toast("断开失败，请稍后重试")
                    } else if (item.bonded) {
                        // 10.2.3：点连接即开始保活（与已配对列表一致）
                        App.beginPairingKeepAlive(this@BluetoothActivity)
                        try {
                            val ok = hid.connect(item.device)
                            toast(if (ok) "正在连接 ${item.name} …"
                            else "手表主动连接未被接受，请点「等待手机/电脑连入」由对方发起")
                        } catch (e: Throwable) {
                            toast("连接失败：${e.message}")
                        }
                    } else {
                        // 10.2.3：点配对即开始保活，配对弹窗把 App 挤到后台时 HID 不会被注销
                        App.beginPairingKeepAlive(this@BluetoothActivity)
                        try {
                            hid.ensureRegistered()
                            val ok = item.device.createBond()
                            if (ok) {
                                startBondTimeout(item.addr)
                                toast("正在配对 ${item.name} …")
                            } else {
                                toast("发起配对失败，请尝试在电脑上添加本手表配对")
                            }
                        } catch (e: SecurityException) {
                            toast("配对缺少权限，请尝试在电脑上添加本手表配对")
                        } catch (e: Throwable) {
                            toast("配对失败，请尝试在电脑上添加本手表配对")
                        }
                    }
                },
                onLongClick = { showDeviceActions(item.device) }
            )
            listUnpaired.addView(v.row)
        }
        if (visible.size > shown.size) {
            listUnpaired.addView(hint("还有 ${visible.size - shown.size} 个弱信号设备未显示，可在系统蓝牙设置里查看"))
        }
    }

    /** RSSI 转百分比：-30dBm≈最满，-100dBm≈最弱 */
    private fun rssiToPercent(rssi: Int): Int {
        val pct = ((rssi + 100) * 100.0 / 70.0).toInt()
        return pct.coerceIn(0, 100)
    }

    // ---------------- 设备行(图标 + 名称 + 信号) ----------------

    /** 创建可复用的扫描列表行（只创建一次，后续扫描只更新文字） */
    private fun createCachedRow(item: Scanned): RowViews {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8, 8, 8, 8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isClickable = true
            isLongClickable = true
            setBackgroundResource(R.drawable.card_bg)
        }
        val icon = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8) }
        }
        row.addView(icon)
        val textBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameTv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        textBox.addView(nameTv)
        val addrTv = TextView(this).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#7C7C7C"))
            setPadding(0, dp(1), 0, 0)
        }
        textBox.addView(addrTv)
        val subTv = TextView(this).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#AAAAAA"))
        }
        textBox.addView(subTv)
        row.addView(textBox)
        val signalTv = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.END
        }
        row.addView(signalTv)
        return RowViews(row, icon, nameTv, addrTv, subTv, signalTv)
    }

    /** 只更新行内容，不重建 View、不重复调用 BluetoothDevice Binder 接口 */
    private fun updateCachedRow(
        v: RowViews,
        item: Scanned,
        subtitle: String,
        rssiPercent: Int?,
        onClick: () -> Unit,
        onLongClick: () -> Unit
    ) {
        v.icon.setImageResource(item.icon)
        v.nameTv.text = item.name
        v.addrTv.text = item.addr
        v.subTv.text = subtitle
        v.signalTv.text = when {
            rssiPercent != null -> "$rssiPercent%"
            subtitle.contains("已连接") -> "已连接"
            else -> "—"
        }
        v.signalTv.setTextColor(when {
            rssiPercent == null -> Color.parseColor("#AAAAAA")
            rssiPercent >= 70 -> Color.parseColor("#4CAF50")
            rssiPercent >= 40 -> Color.parseColor("#FFB300")
            else -> Color.parseColor("#E53935")
        })
        v.row.setOnClickListener { onClick() }
        v.row.setOnLongClickListener { onLongClick(); true }
    }

    private fun deviceRow(
        device: BluetoothDevice,
        subtitle: String,
        rssiPercent: Int?,
        onClick: () -> Unit,
        onLongClick: (() -> Unit)? = null
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8, 8, 8, 8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isClickable = true
            setBackgroundResource(R.drawable.card_bg)
        }
        // 图标
        val icon = ImageView(this)
        icon.setImageResource(deviceIcon(device))
        icon.layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8) }
        row.addView(icon)

        // 名称 + 副标题
        val textBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val displayName = safeName(device)
        val nameTv = TextView(this).apply {
            text = displayName
            textSize = 13f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        textBox.addView(nameTv)

        // 有名字的设备：在名字下方补一行 MAC 地址；没名字时 nameTv 已是地址，不重复显示
        val addr = safeAddress(device)
        if (displayName != addr) {
            textBox.addView(TextView(this).apply {
                text = addr
                textSize = 10f
                setTextColor(Color.parseColor("#7C7C7C"))
                setPadding(0, dp(1), 0, 0)
            })
        }

        val subTv = TextView(this).apply {
            text = subtitle
            textSize = 10f
            setTextColor(Color.parseColor("#AAAAAA"))
        }
        textBox.addView(subTv)
        row.addView(textBox)

        // 右侧信号百分比
        val signal = TextView(this).apply {
            text = when {
                rssiPercent != null -> "$rssiPercent%"
                subtitle.contains("已连接") -> "已连接"   // 4.7.0：置顶项副标题带★前缀，用 contains
                else -> "—"
            }
            textSize = 12f
            gravity = Gravity.END
            setTextColor(
                when {
                    rssiPercent == null -> Color.parseColor("#AAAAAA")
                    rssiPercent >= 70 -> Color.parseColor("#4CAF50")
                    rssiPercent >= 40 -> Color.parseColor("#FFB300")
                    else -> Color.parseColor("#E53935")
                }
            )
        }
        row.addView(signal)

        row.setOnClickListener { onClick() }
        // 4.5.0：长按弹出「隐藏(不显示)/ 删除设备」菜单
        if (onLongClick != null) {
            row.isLongClickable = true
            row.setOnLongClickListener { onLongClick.invoke(); true }
        }
        return row
    }

    private fun deviceIcon(device: BluetoothDevice): Int {
        val major = try { device.bluetoothClass?.majorDeviceClass } catch (e: SecurityException) { null }
        return when (major) {
            BluetoothClass.Device.Major.COMPUTER -> R.drawable.ic_dev_computer
            BluetoothClass.Device.Major.PHONE -> R.drawable.ic_dev_phone
            BluetoothClass.Device.Major.AUDIO_VIDEO -> R.drawable.ic_dev_audio
            BluetoothClass.Device.Major.WEARABLE -> R.drawable.ic_dev_watch
            else -> R.drawable.ic_dev_other
        }
    }

    private fun hint(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextColor(Color.parseColor("#888888"))
            setPadding(8, 8, 8, 8)
        }
    }

    private fun safeName(device: BluetoothDevice): String {
        val addr = try { device.address } catch (e: SecurityException) { return "未知设备" }
        val raw = try { device.name } catch (e: SecurityException) { null }
        return resolveName(addr, null, raw) ?: addr
    }

    /** 蓝牙 MAC 地址：无权限时给占位文字 */
    private fun safeAddress(device: BluetoothDevice): String = try {
        device.address ?: "地址未知"
    } catch (e: SecurityException) {
        "地址未知"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 400) {
            // 9.9.1：ACTION_REQUEST_ENABLE 可能在系统蓝牙未真正打开时返回 OK，延迟复查实际状态
            stateCheckHandler.postDelayed({ loadPaired(); renderScanned() }, 500L)
            stateCheckHandler.postDelayed({
                if (adapter?.isEnabled != true) {
                    toast("系统蓝牙未开启，请到系统蓝牙设置里打开")
                    openSystemBluetoothSettings("请在系统里打开蓝牙后返回")
                }
            }, 1200L)
        } else if (requestCode == 401) {
            // 120 秒可见弹窗返回(resultCode=秒数，RESULT_CANCELED=-1)：无论同意与否都不阻塞扫描
            val next = discoverableContinuation
            discoverableContinuation = null
            next?.invoke()
        }
    }

    override fun onResume() {
        super.onResume()
        updateXiaomiModeButton()
        // 10.2.3：进页面立即刷新一次顶部 HID 状态，并启动 1.5 秒定时刷新
        updatePassiveWaitButton()
        if (passiveWait) {
            try { hid.findConnectedHost() } catch (e: Throwable) { }
        }
        hidStatusTicks = 0
        hidStatusHandler.removeCallbacks(hidStatusRunnable)
        hidStatusHandler.post(hidStatusRunnable)
        loadPaired()
        // 从系统蓝牙设置返回时复查实际开关状态
        stateCheckHandler.postDelayed({ loadPaired(); renderScanned() }, 400L)
    }

    /** 10.2.1：同步底部小米手表模式按钮文案（设置页改动后返回本页也能即时显示） */
    private fun updateXiaomiModeButton() {
        btnXiaomiMode?.text = "小米手表模式：" + if (settings.xiaomiWatchMode) "开" else "关"
    }

    override fun onPause() {
        // 10.2.3：退到后台/被对话框遮挡时停止 1.5 秒定时刷新，避免后台耗电与无效重试
        hidStatusHandler.removeCallbacks(hidStatusRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        rowCache.clear()
        hid.removeConnectionListener(connectionListener)
        renderHandler.removeCallbacksAndMessages(null)
        bondTimeoutHandler.removeCallbacks(bondTimeoutRunnable)
        scanNoResultHandler.removeCallbacks(scanNoResultRunnable)
        stateCheckHandler.removeCallbacksAndMessages(null)
        hidStatusHandler.removeCallbacks(hidStatusRunnable)
        discoverableContinuation = null
        pendingBondAddr = null
        stopBleScan()
        try { adapter?.cancelDiscovery() } catch (e: SecurityException) { }
        receiver?.let {
            try { unregisterReceiver(it) } catch (e: Exception) { }
        }
        receiver = null
    }
}
