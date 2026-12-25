package com.watchpcremote

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 赞赏码页(4.4.0 新增)。
 * 顶部标题「赞赏码」+ 作者说明，下面两个框分别是微信 / 支付宝，框里放各自的码。
 * 点框切换下方大图(四周留白、不铺满屏幕)，再点一下放大到只有付款码本身。
 * 放大层不显示任何文字，方便别人直接扫码；点任意处或按返回键关闭。
 */
class RewardActivity : Activity() {

    private lateinit var settings: Settings
    private var crownScroll: CrownScrollHelper? = null
    private var rewardScroll: ScrollView? = null
    private var zoom: FrameLayout? = null
    private var zoomImage: ImageView? = null
    private var image: ImageView? = null
    private var label: TextView? = null
    private var boxWechat: LinearLayout? = null
    private var boxAlipay: LinearLayout? = null
    private var currentWechat = true
    /** 放大前的窗口亮度，用于关闭放大后恢复，避免退出后一直最亮耗电 */
    private var savedBrightness: Float? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_reward)
            settings = Settings(this)
            crownScroll = CrownScrollHelper(this, settings)
            rewardScroll = findViewById(R.id.reward_scroll)
            zoom = findViewById(R.id.reward_zoom)
            zoomImage = findViewById(R.id.reward_zoom_image)
            image = findViewById(R.id.reward_image)
            label = findViewById(R.id.reward_label)
            boxWechat = findViewById(R.id.reward_box_wechat)
            boxAlipay = findViewById(R.id.reward_box_alipay)

            boxWechat?.setOnClickListener { select(true) }
            boxAlipay?.setOnClickListener { select(false) }
            image?.setOnClickListener { showZoom() }
            findViewById<TextView>(R.id.reward_zoom_tip)?.setOnClickListener { showZoom() }
            zoom?.setOnClickListener { hideZoom() }
            findViewById<Button>(R.id.reward_btn_back)?.setOnClickListener { finish() }

            select(true)
            applyRoundPadding()
        } catch (e: Throwable) {
            Log.e("RewardActivity", "赞赏码页加载失败", e)
            Toast.makeText(this, "页面加载出错：" + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            finish()
        }
    }

    /** 切换显示哪一个码，同时同步选中框、括号说明和放大层 */
    private fun select(wechat: Boolean) {
        currentWechat = wechat
        val res = if (wechat) R.drawable.reward_wechat else R.drawable.reward_alipay
        try {
            image?.setImageResource(res)
            zoomImage?.setImageResource(res)
            label?.text = if (wechat) "(微信赞赏码)" else "(支付宝赞赏码)"
            boxWechat?.setBackgroundResource(if (wechat) R.drawable.reward_box_on else R.drawable.reward_box)
            boxAlipay?.setBackgroundResource(if (wechat) R.drawable.reward_box else R.drawable.reward_box_on)
        } catch (e: Throwable) {
            Log.w("RewardActivity", "切换赞赏码失败", e)
        }
    }

    /** 点一下放大：把屏幕亮度拉到最高并保持常亮，方便别人用手机扫码；关闭后恢复原亮度 */
    private fun showZoom() {
        try {
            zoom?.visibility = View.VISIBLE
            val attrs = window.attributes
            if (savedBrightness == null) savedBrightness = attrs.screenBrightness
            attrs.screenBrightness = 1f
            window.attributes = attrs
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (e: Throwable) {
            Log.w("RewardActivity", "放大失败", e)
        }
    }

    private fun hideZoom() {
        try {
            zoom?.visibility = View.GONE
            restoreBrightness()
        } catch (e: Throwable) {
            Log.w("RewardActivity", "关闭放大失败", e)
        }
    }

    /** 恢复放大前的窗口亮度，并清掉常亮标志 */
    private fun restoreBrightness() {
        try {
            savedBrightness?.let {
                val attrs = window.attributes
                attrs.screenBrightness = it
                window.attributes = attrs
                savedBrightness = null
            }
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (e: Throwable) {
            Log.w("RewardActivity", "恢复屏幕亮度失败", e)
        }
    }

    override fun onPause() {
        super.onPause()
        restoreBrightness()
    }

    /** 圆屏模式：内容上下左右留出间距 */
    private fun applyRoundPadding() {
        try {
            val content = findViewById<View>(R.id.reward_content) ?: return
            val padH = dp(11)
            val padV = if (settings.roundMode) dp(40) else dp(10)
            content.setPadding(padH, padV, padH, padV)
        } catch (e: Throwable) {
            Log.w("RewardActivity", "应用圆屏留白失败", e)
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            if (event.action == MotionEvent.ACTION_SCROLL) {
                if (zoom?.visibility == View.VISIBLE) return true
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) scrollReward(axis > 0)
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            Log.w("RewardActivity", "表冠滚动失败(已忽略)", e)
            false
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN &&
                zoom?.visibility == View.VISIBLE
            ) {
                hideZoom()
                return true
            }
            if (zoom?.visibility == View.VISIBLE) return super.dispatchKeyEvent(event)
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollReward(false)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollReward(true)
                        return true
                    }
                }
            }
            super.dispatchKeyEvent(event)
        } catch (e: Throwable) {
            Log.w("RewardActivity", "按键滚动失败(已忽略)", e)
            false
        }
    }

    private fun scrollReward(forward: Boolean) {
        crownScroll?.scroll(rewardScroll, forward, settings.crownStepDp, resources.displayMetrics.density)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
