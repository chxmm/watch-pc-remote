package com.watchpcremote

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 设置界面：所有档位循环切换，点击即在可选值之间轮换。
 * 涵盖用户要求的：表冠滑动间隔、震动强度、震动间隔、灵敏度、翻页格数等。
 *
 * 稳定性：整页刷新用 try-catch 包裹，单行出错仅跳过并提示，绝不闪退。
 */
class SettingsActivity : Activity() {

    companion object {
        const val EXTRA_CATEGORY = "settings_category"
        private const val EMAIL = "xmm@chxmm.qzz.io"
        // 每个分类包含的选项行 id；null category(兼容旧入口)时显示全部
        private val CATEGORY_ROWS: Map<String, List<Int>> = mapOf(
            "display" to listOf(R.id.row_round_mode, R.id.row_big_buttons),
            "gesture" to listOf(
                R.id.row_sensitivity, R.id.row_mouse_rate, R.id.row_deadzone, R.id.row_axis,
                R.id.row_wear, R.id.row_invert_gesture_x, R.id.row_invert_gesture_y,
                R.id.row_recenter_screen,
                R.id.row_keep_awake, R.id.row_keep_awake_interval,
                R.id.row_watch_keep_awake, R.id.row_screen_off_timeout
            ),
            "scroll" to listOf(
                R.id.row_scroll_interval, R.id.row_scroll_step, R.id.row_video_scroll,
                R.id.row_invert_scroll, R.id.row_invert_crown, R.id.row_crown_step,
                R.id.row_crown_scroll_control
            ),
            "vibration" to listOf(
                R.id.row_vibration, R.id.row_vibration_every, R.id.row_vibration_cooldown
            ),
            "lock" to listOf(
                R.id.row_hide_trigger,
                R.id.row_screen_off_auto_lock, R.id.row_screen_off_lock_delay,
                R.id.row_screen_off_lock_mode, R.id.row_screen_off_guard_test
            ),
            "touchpad" to listOf(
                R.id.row_touchpad_enabled,
                R.id.row_touchpad_gain, R.id.row_touchpad_vibration,
                R.id.row_touchpad_double_right, R.id.row_touchpad_long_press,
                R.id.row_touchpad_restore_guide
            ),
            "bluetooth" to listOf(R.id.row_auto_connect_bluetooth, R.id.row_xiaomi_watch5_mode)
        )
    }

    private lateinit var s: Settings
    /** 9.6.6：当前打开的分类页，「恢复默认」只重置本分类，不影响其它分类 */
    private var currentCategory: String? = null
    private var settingsScroll: ScrollView? = null
    private var crownScroll: CrownScrollHelper? = null
    private val vibrator: Vibrator? by lazy { getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator }

    /** 7.9.0：点击设置项更改档位时给一次震动反馈，时长跟随「震动强度」档位(0=关则不震) */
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_settings)
            s = Settings(this)
            crownScroll = CrownScrollHelper(this, s)
            settingsScroll = findViewById(R.id.settings_scroll)

            // 按分类只显示本分类的选项行；顶部加分类标题
            val category = intent.getStringExtra(EXTRA_CATEGORY)
            currentCategory = category
            applyCategory(category)

            refresh()
            bindClicks()
        } catch (e: Throwable) {
            // 兜底：任何异常都记录并提示，而不是直接崩溃退出
            Log.e("SettingsActivity", "初始化设置页失败", e)
            Toast.makeText(this, "设置页加载出错：" + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            finish()
        }
    }

    /** 按分类过滤选项行，并在内容顶部插入一个大标题；关于卡片移到分类首页，这里隐藏 */
    private fun applyCategory(category: String?) {
        val visibleIds = if (category != null) CATEGORY_ROWS[category]?.toSet() else null
        rows().forEach { row ->
            try {
                val btn = findViewById<View>(row.btnId) ?: return@forEach
                val parent = btn.parent as? View
                // 有分类且不属于本分类 → 整行隐藏(父容器是每行的 LinearLayout)
                val show = visibleIds == null || visibleIds.contains(row.btnId)
                btn.visibility = if (show) View.VISIBLE else View.GONE
                parent?.visibility = if (show) View.VISIBLE else View.GONE
            } catch (e: Throwable) {
                Log.w("SettingsActivity", "过滤行失败 id=${row.btnId}", e)
            }
        }
        // 6.8.0：锁屏方式的「高级设置」入口只在「锁屏与安全」页出现(无分类的全部设置页也显示)
        try {
            val lockAreaShow = category == null || category == "lock"
            findViewById<View>(R.id.lock_advanced_area)?.visibility =
                if (lockAreaShow) View.VISIBLE else View.GONE
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "高级设置入口显隐失败", e)
        }
        // 9.6.24：测试按钮不在 rows() 动态文案列表里，单独按分类显隐
        findViewById<View>(R.id.row_screen_off_guard_test)?.visibility =
            if (visibleIds == null || visibleIds.contains(R.id.row_screen_off_guard_test)) View.VISIBLE else View.GONE
        // 关于卡片已移到分类首页
        findViewById<View>(R.id.about_card)?.visibility = View.GONE

        // 内容顶部插入分类标题
        val titleText = when (category) {
            "display" -> "显示与按键"
            "gesture" -> "手势鼠标"
            "scroll" -> "翻页与表冠"
            "vibration" -> "震动反馈"
            "lock" -> "锁屏与安全"
            "touchpad" -> "触摸板"
            "bluetooth" -> "蓝牙与连接"
            else -> "设置"
        }
        try {
            val root = findViewById<LinearLayout>(R.id.content_root) ?: return
            val title = TextView(this).apply {
                text = titleText
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }
            title.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.bottomMargin = (10 * resources.displayMetrics.density).toInt() }
            root.addView(title, 0)
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "插入分类标题失败", e)
        }
    }

    private data class Row(val btnId: Int, val label: String, val current: () -> String)

    /** 每行右侧"?"按钮 → 对应的帮助文案 key(见 HelpContent) */
    private val helpKeys: Map<Int, String> = mapOf(
        R.id.help_round_mode to "round_mode",
        R.id.help_big_buttons to "big_buttons",
        R.id.help_sensitivity to "sensitivity",
        R.id.help_mouse_rate to "mouse_rate",
        R.id.help_deadzone to "deadzone",
        R.id.help_axis to "axis",
        R.id.help_wear to "wear",
        R.id.help_invert_gesture_x to "invert_gesture_x",
        R.id.help_invert_gesture_y to "invert_gesture_y",
        R.id.help_scroll_interval to "scroll_interval",
        R.id.help_scroll_step to "scroll_step",
        R.id.help_video_scroll to "video_scroll",
        R.id.help_vibration to "vibration",
        R.id.help_vibration_every to "vibration_every",
        R.id.help_vibration_cooldown to "vibration_cooldown",
        R.id.help_hide_trigger to "hide_trigger",
        R.id.help_screen_off_auto_lock to "screen_off_auto_lock",
        R.id.help_screen_off_lock_delay to "screen_off_lock_delay",
        R.id.help_screen_off_lock_mode to "screen_off_lock_mode",
        R.id.help_invert_scroll to "invert_scroll",
        R.id.help_invert_crown to "invert_crown",
        R.id.help_crown_step to "crown_step",
        R.id.help_crown_scroll_control to "crown_scroll_control",
        R.id.help_keep_awake to "keep_awake",
        R.id.help_keep_awake_interval to "keep_awake_interval",
        R.id.help_watch_keep_awake to "watch_keep_awake",
        R.id.help_screen_off_timeout to "screen_off_timeout",
        R.id.help_touchpad_enabled to "touchpad_enabled",
        R.id.help_touchpad_gain to "touchpad_gain",
        R.id.help_touchpad_vibration to "touchpad_vibration",
        R.id.help_touchpad_double_right to "touchpad_double_right",
        R.id.help_touchpad_long_press to "touchpad_long_press",
        R.id.help_touchpad_restore_guide to "touchpad_restore_guide",
        R.id.help_xiaomi_watch5_mode to "xiaomi_watch5_mode",
        R.id.help_auto_connect_bluetooth to "auto_connect_bluetooth"
    )

    private fun rows(): List<Row> = listOf(
        Row(R.id.row_round_mode, "圆屏模式") { if (s.roundMode) "开" else "关" },
        Row(R.id.row_big_buttons, "大按键模式") { if (s.bigButtons) "开" else "关" },
        Row(R.id.row_sensitivity, "鼠标灵敏度") { s.sensitivityLabels[s.sensitivityIndex] },
        Row(R.id.row_mouse_rate, "数据流频率") { s.mouseRateLabels[s.mouseRateIndex] },
        Row(R.id.row_deadzone, "防抖死区") { s.deadzoneLabels[s.deadzoneIndex] },
        Row(R.id.row_axis, "手势方向") { s.axisLabels[s.axisIndex] },
        Row(R.id.row_wear, "佩戴方式") { s.wearLabels[s.wearIndex] },
        Row(R.id.row_invert_gesture_x, "手势左右翻转") { if (s.invertGestureX) "开" else "关" },
        Row(R.id.row_invert_gesture_y, "手势上下翻转") { if (s.invertGestureY) "开" else "关" },
        Row(R.id.row_recenter_screen, "回中屏幕尺寸") { s.recenterScreenLabels[s.recenterScreenIndex] },
        Row(R.id.row_scroll_interval, "表冠滑动间隔") { s.scrollIntervalLabels[s.scrollIntervalIndex] },
        Row(R.id.row_scroll_step, "每次翻页格数") { s.scrollStepLabels[s.scrollStepIndex] },
        Row(R.id.row_video_scroll, "刷视频翻页") { s.videoScrollLabels[s.videoScrollIndex] },
        Row(R.id.row_vibration, "震动强度") { s.vibrationLabels[s.vibrationIndex] },
        Row(R.id.row_vibration_every, "震动间隔") { s.vibrationEveryLabels[s.vibrationEveryIndex] },
        Row(R.id.row_vibration_cooldown, "震动冷却") { s.vibrationCooldownLabels[s.vibrationCooldownIndex] },
        Row(R.id.row_hide_trigger, "锁屏方式") { s.hideActionLabels[s.hideActionIndex] },
        Row(R.id.row_screen_off_auto_lock, "手表熄屏锁屏") { if (s.screenOffAutoLock) "开" else "关" },
        Row(R.id.row_screen_off_lock_delay, "手表熄屏后多久锁屏") {
            if (s.screenOffLockDelayIndex == s.screenOffLockCustomIndex) "自定义 ${formatLockSeconds(s.screenOffLockCustomSeconds)}"
            else s.screenOffLockDelayLabels[s.screenOffLockDelayIndex]
        },
        Row(R.id.row_screen_off_lock_mode, "手表熄屏锁屏方式") { s.screenOffLockModeLabels[s.screenOffLockModeIndex] },
        Row(R.id.row_invert_scroll, "翻页方向反转") { if (s.invertScroll) "开" else "关" },
        Row(R.id.row_invert_crown, "表冠方向反转") { if (s.invertCrown) "开" else "关" },
        Row(R.id.row_crown_step, "表冠滑动幅度") { s.crownStepLabels[s.crownStepIndex] },
        Row(R.id.row_crown_scroll_control, "表冠翻页控制") { if (s.crownScrollControl) "开" else "关" },
        Row(R.id.row_keep_awake, "电脑防熄屏") { if (s.keepAwake) "开" else "关" },
        Row(R.id.row_keep_awake_interval, "心跳间隔") { s.keepAwakeIntervalLabels[s.keepAwakeIntervalIndex] },
        Row(R.id.row_watch_keep_awake, "手表常亮") { if (s.watchKeepAwake) "开" else "关" },
        Row(R.id.row_screen_off_timeout, "熄屏时间") { s.screenOffTimeoutLabels[s.screenOffTimeoutIndex] },
        Row(R.id.row_touchpad_enabled, "触摸板功能") { if (s.touchpadEnabled) "开" else "关" },
        Row(R.id.row_touchpad_gain, "移动比例") { s.touchpadGainLabels[s.touchpadGainIndex] },
        Row(R.id.row_touchpad_vibration, "微震动") { if (s.touchpadVibration) "开" else "关" },
        Row(R.id.row_touchpad_double_right, "双击当右键") { if (s.touchpadDoubleRight) "开" else "关" },
        Row(R.id.row_touchpad_long_press, "长按时间") { s.touchpadLongPressLabels[s.touchpadLongPressIndex] },
        Row(R.id.row_touchpad_restore_guide, "恢复引导") {
            if (s.touchpadSkipGuide) "已跳过·点此恢复" else "引导开启中"
        },
        Row(R.id.row_auto_connect_bluetooth, "自动连蓝牙") { if (s.autoConnectBluetooth) "开" else "关" },
        Row(R.id.row_xiaomi_watch5_mode, "小米手表模式") { if (s.xiaomiWatchMode) "开" else "关" }
    )

    /** 9.6.6：按当前分类恢复默认；category==null(兼容旧入口显示全部)时恢复全部 */
    private fun resetCategory(category: String?) {
        fun resetDisplay() {
            s.roundMode = false; s.bigButtons = false
        }
        fun resetGesture() {
            // axis 默认必须是 2(左右+上下)：Settings 的迁移专门把老值 0 升到 2，
            // 因为 0=仅左右会导致手势上下动不了，恢复默认不能把这个老 bug 带回来
            s.sensitivityIndex = 2; s.deadzoneIndex = 1; s.axisIndex = 2
            s.mouseRateIndex = 0
            s.recenterScreenIndex = 1
            s.customRecenterW = 2560; s.customRecenterH = 1440
            s.wearIndex = 1; s.invertGestureX = false; s.invertGestureY = false
            s.keepAwake = false; s.keepAwakeIntervalIndex = 0
            s.watchKeepAwake = true; s.screenOffTimeoutIndex = 2
        }
        fun resetScroll() {
            s.scrollIntervalIndex = 2; s.scrollStepIndex = 0; s.videoScrollIndex = 2
            s.invertScroll = false; s.invertCrown = false
            s.crownStepIndex = 1
            s.crownScrollControl = true
        }
        fun resetVibration() {
            s.vibrationIndex = 2; s.vibrationEveryIndex = 0; s.vibrationCooldownIndex = 2
        }
        fun resetLock() {
            s.hideActionIndex = 0
            s.screenOffAutoLock = false
            s.screenOffLockModeIndex = 0
            s.screenOffLockDelayIndex = 3
            s.screenOffLockCustomSeconds = 60
            ScreenOffLockService.stop(this, force = true)
        }
        fun resetTouchpad() {
            s.touchpadEnabled = true
            s.touchpadGainIndex = 3; s.touchpadVibration = true
            s.touchpadDoubleRight = false; s.touchpadLongPressIndex = 2
            s.touchpadSkipGuide = false
        }
        when (category) {
            "display" -> resetDisplay()
            "gesture" -> resetGesture()
            "scroll" -> resetScroll()
            "vibration" -> resetVibration()
            "lock" -> resetLock()
            "touchpad" -> resetTouchpad()
            "bluetooth" -> { s.autoConnectBluetooth = false; s.resetXiaomiWatchMode() }
            else -> {
                resetDisplay(); resetGesture(); resetScroll()
                resetVibration(); resetLock(); resetTouchpad()
                s.autoConnectBluetooth = false
                s.resetXiaomiWatchMode()
            }
        }
    }

    /** 把秒数显示成易读形式：整分钟显示「X分钟」，其余显示「X秒」 */
    private fun formatLockSeconds(sec: Int): String {
        return if (sec >= 60 && sec % 60 == 0) "${sec / 60}分钟" else "${sec}秒"
    }

    private fun refresh() {
        // 9.6.8：这三项名称加上「手表」后较长，改为「标签一行(末尾带冒号) + 选项值一行」，避免圆屏中间截断
        val twoLineIds = setOf(
            R.id.row_screen_off_auto_lock,
            R.id.row_screen_off_lock_delay,
            R.id.row_screen_off_lock_mode
        )
        rows().forEach { row ->
            try {
                val text = if (row.btnId in twoLineIds) "${row.label}：\n${row.current()}"
                           else "${row.label}：${row.current()}"
                findViewById<Button>(row.btnId).text = text
            } catch (e: Throwable) {
                Log.w("SettingsActivity", "刷新行失败 id=${row.btnId}", e)
            }
        }
        applyRoundPadding()
    }

    /** 圆屏模式：上下留出间距，避免被圆形屏幕边缘裁切 */
    private fun applyRoundPadding() {
        try {
            val root = findViewById<android.view.View>(R.id.content_root) ?: return
            val padH = (14 * resources.displayMetrics.density).toInt()
            val padV = if (s.roundMode) (44 * resources.displayMetrics.density).toInt() else padH
            root.setPadding(padH, padV, padH, padV)
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "应用圆屏留白失败", e)
        }
    }

    private fun bindClicks() {
        mapOf<Int, () -> Unit>(
            R.id.row_round_mode to { s.roundMode = !s.roundMode },
            R.id.row_big_buttons to { s.bigButtons = !s.bigButtons },
            R.id.row_sensitivity to { s.sensitivityIndex = (s.sensitivityIndex + 1) % s.sensitivityLevels.size },
            R.id.row_mouse_rate to {
                s.mouseRateIndex = (s.mouseRateIndex + 1) % s.mouseRateLabels.size
                // 9.0.0：切换后立即把新节拍同步给 HID 发送器，不用重启
                try { HidDeviceManager.get(this).setMoveIntervalMs(s.mouseReportIntervalMs) } catch (e: Throwable) {}
            },
            R.id.row_deadzone to { s.deadzoneIndex = (s.deadzoneIndex + 1) % s.deadzoneLevels.size },
            R.id.row_axis to { s.axisIndex = (s.axisIndex + 1) % s.axisLabels.size },
            R.id.row_wear to { s.wearIndex = (s.wearIndex + 1) % s.wearLabels.size },
            R.id.row_invert_gesture_x to { s.invertGestureX = !s.invertGestureX },
            R.id.row_invert_gesture_y to { s.invertGestureY = !s.invertGestureY },
            R.id.row_recenter_screen to { s.recenterScreenIndex = (s.recenterScreenIndex + 1) % s.recenterScreenLabels.size },
            R.id.row_scroll_interval to { s.scrollIntervalIndex = (s.scrollIntervalIndex + 1) % s.scrollIntervalLevels.size },
            R.id.row_scroll_step to { s.scrollStepIndex = (s.scrollStepIndex + 1) % s.scrollStepLevels.size },
            R.id.row_video_scroll to { s.videoScrollIndex = (s.videoScrollIndex + 1) % s.videoScrollLabels.size },
            R.id.row_vibration to { s.vibrationIndex = (s.vibrationIndex + 1) % s.vibrationLevels.size },
            R.id.row_vibration_every to { s.vibrationEveryIndex = (s.vibrationEveryIndex + 1) % s.vibrationEveryLevels.size },
            R.id.row_vibration_cooldown to { s.vibrationCooldownIndex = (s.vibrationCooldownIndex + 1) % s.vibrationCooldownLevels.size },
            R.id.row_hide_trigger to { s.hideActionIndex = (s.hideActionIndex + 1) % s.hideActionLabels.size },
            R.id.row_screen_off_auto_lock to {
                s.screenOffAutoLock = !s.screenOffAutoLock
                if (s.screenOffAutoLock) {
                    if (HidDeviceManager.get(this).connected.value) {
                        ScreenOffLockService.start(this)
                        Toast.makeText(this, "已开启：连电脑自动后台待命，熄屏后自动锁电脑", Toast.LENGTH_LONG).show()
                    } else {
                        ScreenOffLockService.stop(this, force = true)
                        Toast.makeText(this, "已开启：连接电脑后自动启动后台守护", Toast.LENGTH_LONG).show()
                    }
                } else {
                    ScreenOffLockService.stop(this, force = true)
                    Toast.makeText(this, "已关闭手表熄屏锁屏", Toast.LENGTH_SHORT).show()
                }
            },
            R.id.row_screen_off_lock_delay to {
                // 9.6.5：自定义并入点按循环最后一项，切到即弹输入框；返回/取消后仍留在「自定义」档
                val next = (s.screenOffLockDelayIndex + 1) % s.screenOffLockDelayLabels.size
                s.screenOffLockDelayIndex = next
                if (next == s.screenOffLockCustomIndex) {
                    showCustomScreenOffLockDialog()
                }
            },
            // 点「熄屏锁屏方式」直接弹单选窗，不用在长列表里循环切换
            R.id.row_screen_off_lock_mode to { showScreenOffLockModeDialog() },
            // 9.6.25：熄屏守护测试，弹小窗提示后等待熄屏，固定 20 秒只发通知不锁屏
            R.id.row_screen_off_guard_test to { showGuardTestStartDialog() },
            R.id.row_invert_scroll to { s.invertScroll = !s.invertScroll },
            R.id.row_invert_crown to { s.invertCrown = !s.invertCrown },
            R.id.row_crown_step to { s.crownStepIndex = (s.crownStepIndex + 1) % s.crownStepLevels.size },
            R.id.row_crown_scroll_control to { s.crownScrollControl = !s.crownScrollControl },
            R.id.row_keep_awake to { s.keepAwake = !s.keepAwake },
            R.id.row_keep_awake_interval to { s.keepAwakeIntervalIndex = (s.keepAwakeIntervalIndex + 1) % s.keepAwakeIntervalLevels.size },
            R.id.row_watch_keep_awake to { s.watchKeepAwake = !s.watchKeepAwake },
            R.id.row_screen_off_timeout to { s.screenOffTimeoutIndex = (s.screenOffTimeoutIndex + 1) % s.screenOffTimeoutLevels.size },
            R.id.row_touchpad_enabled to { s.touchpadEnabled = !s.touchpadEnabled },
            R.id.row_touchpad_gain to { s.touchpadGainIndex = (s.touchpadGainIndex + 1) % s.touchpadGainLevels.size },
            R.id.row_touchpad_vibration to { s.touchpadVibration = !s.touchpadVibration },
            R.id.row_touchpad_double_right to { s.touchpadDoubleRight = !s.touchpadDoubleRight },
            R.id.row_touchpad_long_press to { s.touchpadLongPressIndex = (s.touchpadLongPressIndex + 1) % s.touchpadLongPressLevels.size },
            R.id.row_xiaomi_watch5_mode to {
                s.xiaomiWatchMode = !s.xiaomiWatchMode
                Toast.makeText(this,
                    if (s.xiaomiWatchMode) "已开启小米手表模式，请在蓝牙设备管理页使用"
                    else "已关闭小米手表模式，恢复标准蓝牙流程",
                    Toast.LENGTH_SHORT).show()
            },
            R.id.row_auto_connect_bluetooth to {
                s.autoConnectBluetooth = !s.autoConnectBluetooth
                Toast.makeText(this,
                    if (s.autoConnectBluetooth) "已开启：进 App 自动连接上次电脑"
                    else "已关闭：进 App 不再自动连接蓝牙",
                    Toast.LENGTH_SHORT).show()
            }
        ).forEach { (id, action) ->
            findViewById<Button>(id)?.setOnClickListener {
                try {
                    action()
                    refresh()
                    feedback(s.vibrationMs)
                } catch (e: Throwable) {
                    Log.e("SettingsActivity", "切换档位失败 id=$id", e)
                }
            }
        }
        // 8.5.0：长按「回中屏幕尺寸」填写自定义宽×高(用 AlertDialog + 两个数字输入框，与键盘页快捷短语一致)
        findViewById<Button>(R.id.row_recenter_screen)?.setOnLongClickListener {
            showCustomScreenDialog()
            true
        }
        // 9.6.3：长按也可打开「熄屏后多久锁屏」自定义秒数(点按切到「自定义」同样会弹)
        findViewById<Button>(R.id.row_screen_off_lock_delay)?.setOnLongClickListener {
            showCustomScreenOffLockDialog()
            true
        }

        findViewById<Button>(R.id.btn_reset)?.setOnClickListener {
            try {
                // 9.6.6：只恢复当前分类页的默认，不再把其它分类的设置一起清掉
                resetCategory(currentCategory)
                refresh()
                feedback(s.vibrationMs)
                Toast.makeText(this, "已恢复本页默认", Toast.LENGTH_SHORT).show()
            } catch (e: Throwable) {
                Log.e("SettingsActivity", "恢复默认失败", e)
            }
        }
        // 7.4.0 恢复触摸板引导：把「不再显示」标志清掉，下次进触摸板重新弹说明页
        findViewById<Button>(R.id.row_touchpad_restore_guide)?.setOnClickListener {
            try {
                s.touchpadSkipGuide = false
                refresh()
                feedback(s.vibrationMs)
                Toast.makeText(this, "已恢复触摸板引导，下次进入将显示说明", Toast.LENGTH_SHORT).show()
            } catch (e: Throwable) {
                Log.e("SettingsActivity", "恢复触摸板引导失败", e)
            }
        }

        findViewById<Button>(R.id.btn_back)?.setOnClickListener {
            // 6.1.0：直接 finish() 回到上一层的设置首页。
            // 旧代码在这里再 startActivity(SettingsHomeActivity)，返回栈变成
            // 「首页 → 二级页 → 新首页」，在新首页点返回会回到二级页、二级页再返回又新建首页，
            // 表现就是「返回键在设置里来回打转、退不出去」。手势返回不会新建页面所以没这个问题。
            finish()
        }

        // 右侧"?"：打开该选项的说明页
        helpKeys.forEach { (viewId, key) ->
            try {
                findViewById<View>(viewId)?.setOnClickListener {
                    try {
                        startActivity(
                            Intent(this, HelpActivity::class.java)
                                .putExtra(HelpActivity.EXTRA_KEY, key)
                        )
                    } catch (e: Throwable) {
                        Log.e("SettingsActivity", "打开说明页失败 key=$key", e)
                        Toast.makeText(this, "无法打开说明", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Throwable) {
                Log.w("SettingsActivity", "绑定说明按钮失败 id=$viewId", e)
            }
        }

        // 7.0.0：高级设置按钮排版——标题「高级设置」放大居中，说明文字并入按钮内部、按可用宽度自适应字号并换行不截断
        try {
            val adv = findViewById<Button>(R.id.btn_lock_advanced)
            val title = "高级设置"
            val hint = "点击调整锁屏方式与延迟时间"
            adv.post {
                try {
                    val availW = (adv.width - adv.paddingLeft - adv.paddingRight)
                        .coerceAtLeast(40).toFloat()
                    val dm = resources.displayMetrics
                    val paint = android.text.TextPaint()
                    // 从大到小挑一个能把说明压进最多两行、又尽量大的字号(sp)
                    var hintSp = 11
                    for (cand in intArrayOf(11, 10, 9, 8, 7)) {
                        paint.textSize = TypedValue.applyDimension(
                            TypedValue.COMPLEX_UNIT_SP, cand.toFloat(), dm)
                        val lines = Math.ceil((paint.measureText("($hint)") / availW).toDouble()).toInt()
                        if (lines <= 2) { hintSp = cand; break }
                        hintSp = cand
                    }
                    val sb = SpannableStringBuilder()
                    sb.append(title)
                    sb.setSpan(StyleSpan(Typeface.BOLD), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(
                        AbsoluteSizeSpan(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, dm).toInt(), false),
                        0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.append('\n')
                    val hStart = sb.length
                    sb.append("($hint)")
                    sb.setSpan(
                        AbsoluteSizeSpan(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, hintSp.toFloat(), dm).toInt(), false),
                        hStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(
                        ForegroundColorSpan(Color.parseColor("#CFCFCF")),
                        hStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    adv.text = sb
                } catch (e: Throwable) {
                    Log.w("SettingsActivity", "高级设置按钮排版失败", e)
                }
            }
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "高级设置按钮排版初始化失败", e)
        }

        // 6.9.0：锁屏方式下方的「高级设置」按钮 → 直接进入精简页(只显示模式+延迟，无介绍文字)
        try {
            findViewById<View>(R.id.btn_lock_advanced)?.setOnClickListener {
                try {
                    startActivity(
                        Intent(this, HelpActivity::class.java)
                            .putExtra(HelpActivity.EXTRA_KEY, "hide_trigger")
                            .putExtra(HelpActivity.EXTRA_ONLY_ADVANCED, true)
                    )
                } catch (e: Throwable) {
                    Log.e("SettingsActivity", "打开高级设置失败", e)
                    Toast.makeText(this, "无法打开高级设置", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "绑定高级设置按钮失败", e)
        }

        // 底部关于卡片：反馈邮箱 / 开发者 / 头像 / 版本
        try {
            // 反馈邮箱分两行：第一行"反馈邮箱：(长按复制)"，第二行邮箱地址；长按可复制
            val emailTv = findViewById<TextView>(R.id.about_email)
            emailTv.text = "反馈邮箱:(长按复制)\n$EMAIL"
            emailTv.setOnLongClickListener { copyEmail(); true }
            findViewById<TextView>(R.id.about_dev).text = "开发者：@小喵咪"
            findViewById<TextView>(R.id.about_ai).text = "& AI"
            findViewById<TextView>(R.id.about_version).text = "版本 " + appVersion()
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "填充关于卡片失败", e)
        }
    }

    /** 长按邮箱：复制到剪贴板并提示 */
    private fun copyEmail() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("反馈邮箱", EMAIL))
            Toast.makeText(this, "邮箱已复制：$EMAIL", Toast.LENGTH_SHORT).show()
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "复制邮箱失败", e)
            Toast.makeText(this, "复制失败", Toast.LENGTH_SHORT).show()
        }
    }

    /** 8.5.0：长按「回中屏幕尺寸」填写自定义分辨率(宽×高)，保存后自动切到自定义档 */
    private fun showCustomScreenDialog() {
        try {
            fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(4))
            }
            val tip = TextView(this).apply {
                text = "自定义回中分辨率(宽×高)\n宽 640~5120，高 480~2880"
                textSize = 12f
                setTextColor(Color.WHITE)
                setPadding(0, 0, 0, dp(8))
            }
            box.addView(tip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            fun field(label: String, value: Int): EditText {
                val tv = TextView(this).apply {
                    text = label
                    textSize = 12f
                    setTextColor(Color.WHITE)
                }
                box.addView(tv, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                return EditText(this).apply {
                    setText(value.toString())
                    inputType = InputType.TYPE_CLASS_NUMBER
                    textSize = 16f
                    setTextColor(Color.WHITE)
                    setBackgroundResource(R.drawable.card_bg)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }.also { et ->
                    box.addView(et, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
                }
            }
            val wEt = field("宽度(像素)", s.customRecenterW)
            val hEt = field("高度(像素)", s.customRecenterH)
            val scroll = ScrollView(this).apply { addView(box) }

            AlertDialog.Builder(this)
                .setTitle("自定义屏幕尺寸")
                .setView(scroll)
                .setPositiveButton("保存") { _, _ ->
                    try {
                        val w = wEt.text.toString().toIntOrNull()
                        val h = hEt.text.toString().toIntOrNull()
                        if (w == null || h == null) {
                            Toast.makeText(this, "请填写宽和高", Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }
                        s.customRecenterW = w
                        s.customRecenterH = h
                        s.recenterScreenIndex = s.recenterCustomIndex
                        refresh()
                        feedback(s.vibrationMs)
                        Toast.makeText(this, "已设为 ${s.customRecenterW}×${s.customRecenterH}", Toast.LENGTH_SHORT).show()
                    } catch (e: Throwable) {
                        Log.w("SettingsActivity", "保存自定义屏幕尺寸失败", e)
                        Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "打开自定义屏幕尺寸失败", e)
            Toast.makeText(this, "无法打开输入框", Toast.LENGTH_SHORT).show()
        }
    }

    /** 9.6.2：点「熄屏锁屏方式」弹单选窗，二选一 */
    private fun showScreenOffLockModeDialog() {
        try {
            val labels = s.screenOffLockModeLabels
            AlertDialog.Builder(this)
                .setTitle("手表熄屏锁屏方式")
                .setSingleChoiceItems(labels.toTypedArray(), s.screenOffLockModeIndex) { dialog, which ->
                    s.screenOffLockModeIndex = which
                    refresh()
                    feedback(s.vibrationMs)
                    Toast.makeText(this, "已设为：${labels[which]}", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "打开熄屏锁屏方式选择失败", e)
            Toast.makeText(this, "无法打开选择窗", Toast.LENGTH_SHORT).show()
        }
    }

    /** 9.6.26：点「熄屏守护测试」弹小窗，提示可熄屏，20 秒后只发通知不锁屏（圆屏防截断） */
    private fun showGuardTestStartDialog() {
        try {
            ScreenOffLockService.startTest(this)
            val pad = (10 * resources.displayMetrics.density).toInt()
            val msg = TextView(this).apply {
                text = "测试已开始，可以熄屏。\n需连续熄屏20秒，中途亮屏会重新等待。"
                textSize = 14f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(pad, pad / 2, pad, pad / 2)
            }
            AlertDialog.Builder(this)
                .setTitle("熄屏守护测试")
                .setView(ScrollView(this).apply { addView(msg) })
                .setPositiveButton("知道了") { dialog, _ -> dialog.dismiss() }
                .show()
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "打开熄屏守护测试提示失败", e)
            Toast.makeText(this, "无法启动测试", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 9.6.5：自定义等待，两行输入(上秒、下分)，精确到秒、最长 5 分钟。
     * 点按切到「自定义」会自动弹出(默认填入当前自定义值)，长按该行也可随时打开；
     * 点返回/取消后仍保留在「自定义」档，按当前自定义值生效，不会退回其它档位。
     */
    private fun showCustomScreenOffLockDialog() {
        try {
            fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
            val cur = s.screenOffLockCustomSeconds
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(4))
            }
            val tip = TextView(this).apply {
                text = "自定义熄屏后多久锁电脑\n可精确到秒，最长 5 分钟(300 秒)"
                textSize = 12f
                setTextColor(Color.WHITE)
                setPadding(0, 0, 0, dp(6))
            }
            box.addView(tip, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            fun numberRow(label: String, value: String): EditText {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, dp(6))
                }
                val tv = TextView(this).apply {
                    text = label
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    setPadding(0, 0, dp(8), 0)
                }
                row.addView(tv, LinearLayout.LayoutParams(dp(30), LinearLayout.LayoutParams.WRAP_CONTENT))
                val et = EditText(this).apply {
                    setText(value)
                    inputType = InputType.TYPE_CLASS_NUMBER
                    textSize = 16f
                    setTextColor(Color.WHITE)
                    setBackgroundResource(R.drawable.card_bg)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                }
                row.addView(et, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                box.addView(row, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                return et
            }
            val etSec = numberRow("秒", (cur % 60).toString())
            val etMin = numberRow("分", (cur / 60).toString())
            AlertDialog.Builder(this)
                .setTitle("自定义锁屏等待")
                .setView(ScrollView(this).apply { addView(box) })
                .setPositiveButton("保存") { _, _ ->
                    try {
                        val sec = etSec.text.toString().toIntOrNull()
                        val min = etMin.text.toString().toIntOrNull()
                        if (sec == null || min == null || sec !in 0..59 || min !in 0..5 || (min * 60 + sec) !in 1..300) {
                            Toast.makeText(this, "秒填 0~59、分填 0~5，最长 5 分钟", Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }
                        val total = min * 60 + sec
                        s.screenOffLockCustomSeconds = total
                        s.screenOffLockDelayIndex = s.screenOffLockCustomIndex
                        refresh()
                        feedback(s.vibrationMs)
                        Toast.makeText(this, "已设为熄屏后 ${formatLockSeconds(total)}锁屏", Toast.LENGTH_SHORT).show()
                    } catch (e: Throwable) {
                        Log.w("SettingsActivity", "保存自定义熄屏锁屏时间失败", e)
                        Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "打开自定义熄屏锁屏时间失败", e)
        }
    }

    /** 表冠/旋转表圈滚动设置页 */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            if (event.action == MotionEvent.ACTION_SCROLL) {
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) scrollSettings(axis > 0)
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "表冠滚动失败(已忽略)", e)
            false
        }
    }

    /** 上下键/STEM 键滚动设置页 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollSettings(false)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollSettings(true)
                        return true
                    }
                }
            }
            super.dispatchKeyEvent(event)
        } catch (e: Throwable) {
            Log.w("SettingsActivity", "按键滚动失败(已忽略)", e)
            false
        }
    }

    /** 真正滚动：统一走 CrownScrollHelper(含表冠反转 + 震动)，幅度按「表冠滑动幅度」设置 */
    private fun scrollSettings(forward: Boolean) {
        crownScroll?.scroll(settingsScroll, forward, s.crownStepDp, resources.displayMetrics.density)
    }

    private fun appVersion(): String = try {
        AppInfo.display(packageManager.getPackageInfo(packageName, 0).versionName)
    } catch (e: Exception) {
        AppInfo.display()
    }
}
