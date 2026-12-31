package com.watchpcremote

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView

/**
 * 8.0.1 本地测试版：首次启动使用引导页。
 * 全屏可滚动，圆屏留白，表冠 / 上下键滚动统一走 CrownScrollHelper(含反转与震动)。
 * 「开始使用」写 guideShown=true 后关闭，下次冷启动不再提示；
 * 「稍后再看」会把 guideShown 显式写回 false(清除之前可能点过「开始使用」留下的已看过标志)，
 * 下次冷启动仍会提示——这样从设置里再次查看引导、点「稍后再看」后，下次打开还会弹。
 * 本页不注册/不连接 HID，不影响首页的静默 HID 注册(单例基于 applicationContext)。
 */
class GuideActivity : Activity() {

    private lateinit var settings: Settings
    private var crownScroll: CrownScrollHelper? = null
    private var guideScroll: ScrollView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_guide)
            settings = Settings(this)
            crownScroll = CrownScrollHelper(this, settings)
            guideScroll = findViewById(R.id.guide_scroll)

            // 9.6.20：灰色「去设置」与「开始使用」同样写 guideShown=true(下次不再弹)，并进入设置首页
            findViewById<Button>(R.id.guide_btn_settings)?.setOnClickListener {
                try {
                    settings.guideShown = true
                } catch (e: Throwable) {
                    Log.w("GuideActivity", "写入引导标志失败", e)
                }
                try {
                    startActivity(Intent(this, SettingsHomeActivity::class.java))
                } catch (e: Throwable) {
                    Log.w("GuideActivity", "打开设置首页失败", e)
                }
                finish()
            }
            findViewById<Button>(R.id.guide_btn_start)?.setOnClickListener {
                try {
                    settings.guideShown = true
                } catch (e: Throwable) {
                    Log.w("GuideActivity", "写入引导标志失败", e)
                }
                finish()
            }
            findViewById<Button>(R.id.guide_btn_later)?.setOnClickListener {
                try {
                    // 显式写回 false：即使之前点过「开始使用」留下 true，点「稍后再看」也恢复成"未看过"，
                    // 下次冷启动 MainActivity 会照常弹引导页。
                    settings.guideShown = false
                } catch (e: Throwable) {
                    Log.w("GuideActivity", "重置引导标志失败", e)
                }
                finish()
            }
            // 10.0.0：检测到小米/红米手表时提示开启「小米手表模式」(小米手表已自动开启)
            findViewById<TextView>(R.id.guide_xiaomi_tip)?.let { tip ->
                if (settings.isXiaomiWatchDevice()) {
                    tip.text = if (settings.xiaomiWatchMode)
                        "小米手表：已自动开启「小米手表模式」。若蓝牙扫不到设备，请到 设置 → 蓝牙与连接 确认本模式为「开」，并允许位置权限。"
                    else
                        "小米手表：建议开启「小米手表模式」。到 设置 → 蓝牙与连接 打开，并允许位置权限，蓝牙扫描会更稳定。"
                    tip.visibility = View.VISIBLE
                }
            }
            // ① 段快捷入口：直接去蓝牙设备管理页，并滚到底部「连接不上请看」说明
            findViewById<View>(R.id.guide_btn_bluetooth)?.setOnClickListener {
                try {
                    val intent = Intent(this, BluetoothActivity::class.java)
                    intent.putExtra("scroll_to_help", true)
                    startActivity(intent)
                } catch (e: Throwable) {
                    Log.w("GuideActivity", "打开蓝牙设备管理页失败", e)
                }
            }
            applyRoundPadding()
        } catch (e: Throwable) {
            Log.e("GuideActivity", "引导页加载失败", e)
            finish()
        }
    }

    /** 圆屏模式：上下留出间距，避免首尾文字被圆形屏幕边缘裁切 */
    private fun applyRoundPadding() {
        try {
            val content = findViewById<View>(R.id.guide_content) ?: return
            val padH = dp(11)
            val padV = if (settings.roundMode) dp(40) else dp(10)
            content.setPadding(padH, padV, padH, padV)
        } catch (e: Throwable) {
            Log.w("GuideActivity", "应用圆屏留白失败", e)
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            if (event.action == MotionEvent.ACTION_SCROLL) {
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) scrollGuide(axis > 0)
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            Log.w("GuideActivity", "表冠滚动失败(已忽略)", e)
            false
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollGuide(false)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollGuide(true)
                        return true
                    }
                }
            }
            super.dispatchKeyEvent(event)
        } catch (e: Throwable) {
            Log.w("GuideActivity", "按键滚动失败(已忽略)", e)
            false
        }
    }

    private fun scrollGuide(forward: Boolean) {
        crownScroll?.scroll(guideScroll, forward, settings.crownStepDp, resources.displayMetrics.density)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
