package com.watchpcremote

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * 7.2.0 全屏触摸板：把手表触摸屏变成电脑鼠标触摸板。
 * - 手指滑动 = 移动光标(9.1.0 起按固定节拍 + 四舍五入残差发送，默认 50Hz，节奏恒定)
 * - 轻点一下 = 鼠标左键
 * - 长按 = 弹出菜单：上=右键，下=退出
 * - 禁用侧滑返回(不可 swipe to dismiss)，只能从长按菜单点「退出」离开
 * - 表冠在本界面停用，避免与手表表冠手势冲突
 */
class TouchpadActivity : Activity() {

    private lateinit var hid: HidDeviceManager
    private lateinit var settings: Settings
    private val main = Handler(Looper.getMainLooper())

    private var hint: TextView? = null

    // 触摸跟踪
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var moved = false          // 本次按下是否发生了有效滑动
    private var menuShowing = false    // 长按菜单弹出中：暂停光标控制
    private var longPressFired = false // 本次按下是否已触发长按
    private var suppressNextTap = false // 关闭菜单的那次触摸不触发左键，避免误点

    // 7.4.0 双击当右键：记录上次轻点时间
    private var lastTapTime = 0L

    private val longPressRunnable = Runnable {
        if (!menuShowing && !moved && !longPressFired) {
            longPressFired = true
            showMenu()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_touchpad)
        hint = findViewById(R.id.tp_hint)

        hid = try { HidDeviceManager.get(this) } catch (e: Throwable) {
            Toast.makeText(this, "初始化失败", Toast.LENGTH_SHORT).show(); finish(); return
        }
        settings = try { Settings(this) } catch (e: Throwable) { Settings(this) }

        // 9.1.0：触摸板按固定节拍发送(默认 50Hz)，与手势鼠标共用「四舍五入残差 + 恒定心跳」逻辑
        try { hid.setMoveIntervalMs(settings.mouseReportIntervalMs) } catch (e: Throwable) {}

        // 正式版：未连接电脑不允许进入触摸板(测试版曾临时去掉，现恢复)
        if (!hid.connected.value) {
            Toast.makeText(this, "请先在蓝牙设备管理里连接电脑", Toast.LENGTH_SHORT).show()
            finish(); return
        }

        // 保持屏幕常亮，避免操控中熄屏
        try { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } catch (e: Throwable) { }

        // 找到触摸区并接管触摸
        val area = findViewById<View>(R.id.tp_area)
        area.setOnTouchListener { _, ev -> handleTouch(ev) }
    }

    private fun handleTouch(ev: MotionEvent): Boolean {
        if (menuShowing) {
            // 菜单弹出时：两个按钮由自身 OnClickListener 消费，事件到不了这里；
            // 落到 tp_area 的都是菜单外的空白(含菜单四周的空隙)→ 点一下关闭菜单。
            // 标记 suppressNextTap，避免这次抬手被当成左键点击。
            if (ev.action == MotionEvent.ACTION_DOWN) {
                dismissMenu()
                suppressNextTap = true
            }
            return true
        }
        when (ev.action) {
            MotionEvent.ACTION_DOWN -> {
                suppressNextTap = false
                lastX = ev.x; lastY = ev.y
                downX = ev.x; downY = ev.y
                downTime = System.currentTimeMillis()
                moved = false
                longPressFired = false
                main.postDelayed(longPressRunnable, settings.touchpadLongPressMs)
                hideHint()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - lastX
                val dy = ev.y - lastY
                if (abs(ev.x - downX) > MOVE_SLOP || abs(ev.y - downY) > MOVE_SLOP) {
                    moved = true
                    main.removeCallbacks(longPressRunnable) // 滑动中不再触发长按
                }
                if (moved) {
                    sendMove(dx, dy)
                    hideHint()
                }
                lastX = ev.x; lastY = ev.y
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(longPressRunnable)
                // 刚刚点空白关闭了菜单，这次抬手不当成左键，直接消费掉
                if (suppressNextTap) {
                    suppressNextTap = false
                    return true
                }
                if (!moved && !longPressFired && ev.action == MotionEvent.ACTION_UP) {
                    val dt = System.currentTimeMillis() - downTime
                    if (dt < settings.touchpadLongPressMs) onTap() // 轻点 = 左键 / 双击 = 右键
                }
                return true
            }
        }
        return true
    }

    /**
     * 把手指像素位移按「移动比例」设置换算成 HID 相对位移(手表距离→电脑距离)。
     * 9.1.0：触摸事件频率高于蓝牙 HID 吞吐，故浮点位移进固定节拍器(默认 50Hz 四舍五入残差 +
     * 恒定心跳报告)，慢速连续、快速不丢、主机端报告间隔恒定。
     */
    private fun sendMove(px: Float, py: Float) {
        if (!hid.connected.value) return
        val gain = settings.touchpadGain
        try { hid.queueMouseMove(px * gain, py * gain) } catch (e: Throwable) { }
    }

    /**
     * 轻点处理：开启「双击当右键」时，若两次轻点间隔小于 DOUBLE_TAP_MS 则算右键；
     * 否则为左键。未开启时任何轻点都是左键。
     */
    private fun onTap() {
        val now = System.currentTimeMillis()
        if (settings.touchpadDoubleRight && now - lastTapTime < DOUBLE_TAP_MS) {
            lastTapTime = 0L
            rightClick()
        } else {
            lastTapTime = now
            leftClick()
        }
    }

    private fun leftClick() {
        if (!hid.connected.value) return
        try {
            hid.sendMouse(true, false, false, 0, 0, 0)
            main.postDelayed({ hid.sendMouse(false, false, false, 0, 0, 0) }, 60L)
            tapVibration()
        } catch (e: Throwable) { }
    }

    private fun rightClick() {
        if (!hid.connected.value) return
        try {
            hid.sendMouse(false, true, false, 0, 0, 0)
            main.postDelayed({ hid.sendMouse(false, false, false, 0, 0, 0) }, 60L)
            tapVibration()
        } catch (e: Throwable) { }
    }

    /** 微震动：轻点/右键时给一下极短反馈，受「触摸板微震动」开关控制 */
    private fun tapVibration() {
        if (!settings.touchpadVibration) return
        try {
            val v = getSystemService(VIBRATOR_SERVICE) as? Vibrator ?: return
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(18L)
            }
        } catch (e: Throwable) { }
    }

    /** 长按菜单：上方=右键，下方=退出 */
    private fun showMenu() {
        menuShowing = true
        val root = findViewById<View>(R.id.tp_menu)
        root.visibility = View.VISIBLE
        findViewById<View>(R.id.tp_right).setOnClickListener {
            rightClick()
            dismissMenu()
        }
        findViewById<View>(R.id.tp_exit).setOnClickListener { finish() }
    }

    private fun dismissMenu() {
        menuShowing = false
        findViewById<View>(R.id.tp_menu).visibility = View.GONE
    }

    private fun hideHint() {
        hint?.visibility = View.GONE
    }

    /** 禁止侧滑返回：吞掉表冠/上下键/物理返回，只能从长按菜单退出 */
    override fun onBackPressed() {
        // 不退出；提示用户用长按菜单
        Toast.makeText(this, "请长按屏幕 → 点「退出」离开", Toast.LENGTH_SHORT).show()
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        // 表冠停用：吞掉滚动事件
        if (event.action == MotionEvent.ACTION_SCROLL) return true
        return super.onGenericMotionEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_STEM_1, KeyEvent.KEYCODE_STEM_2 -> {
                // 表冠/上下键在触摸板界面停用
                if (event.action == KeyEvent.ACTION_DOWN) return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    Toast.makeText(this, "请长按屏幕 → 点「退出」离开", Toast.LENGTH_SHORT).show()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        main.removeCallbacks(longPressRunnable)
        try { hid.clearQueuedMove() } catch (e: Throwable) {}
        try { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) } catch (e: Throwable) { }
        super.onDestroy()
    }

    companion object {
        private const val MOVE_SLOP = 6f        // 超过该像素视为滑动，不算轻点
        private const val DOUBLE_TAP_MS = 320L  // 两次轻点间隔小于此值 = 双击右键
    }
}
