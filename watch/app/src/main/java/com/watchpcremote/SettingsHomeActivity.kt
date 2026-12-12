package com.watchpcremote

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory

/**
 * 设置分类首页（2.12.0 新增）。
 * 点击进入某一个分类，再在分类页里改具体设置项，避免所有设置一口气铺出来太乱。
 * 底部关于卡片含：反馈邮箱 / 开发者 / 感谢开源 / 版本。
 */
class SettingsHomeActivity : Activity() {

    companion object {
        const val EXTRA_CATEGORY = "settings_category"
        private const val EMAIL = "xmm@fnnasnas.qzz.io"
    }

    private var homeScroll: ScrollView? = null
    private var crownScroll: CrownScrollHelper? = null
    private lateinit var settings: Settings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_settings_home)
            settings = Settings(this)
            crownScroll = CrownScrollHelper(this, settings)
            homeScroll = findViewById(R.id.home_scroll)

            bindCategory(R.id.cat_display, "display")
            bindCategory(R.id.cat_gesture, "gesture")
            bindCategory(R.id.cat_scroll, "scroll")
            bindCategory(R.id.cat_vibration, "vibration")
            bindCategory(R.id.cat_lock, "lock")

            findViewById<Button>(R.id.home_btn_back)?.setOnClickListener { finish() }

            // 关于卡片下方的「赞赏码」入口
            findViewById<View>(R.id.home_btn_reward)?.setOnClickListener {
                try {
                    startActivity(Intent(this, RewardActivity::class.java))
                } catch (e: Throwable) {
                    Log.e("SettingsHomeActivity", "打开赞赏码失败", e)
                }
            }

            fillAbout()
            applyRoundPadding()
        } catch (e: Throwable) {
            Log.e("SettingsHomeActivity", "设置首页加载失败", e)
            Toast.makeText(this, "设置页加载出错：" + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun bindCategory(viewId: Int, key: String) {
        try {
            findViewById<View>(viewId)?.setOnClickListener {
                try {
                    startActivity(
                        Intent(this, SettingsActivity::class.java).putExtra(EXTRA_CATEGORY, key)
                    )
                } catch (e: Throwable) {
                    Log.e("SettingsHomeActivity", "打开分类失败 key=$key", e)
                }
            }
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "绑定分类失败 id=$viewId", e)
        }
    }

    private fun fillAbout() {
        try {
            // 关于卡片：左侧三行小字（开发者 / 反馈邮箱标签 / 邮箱地址）为一个整体，右侧头像垂直居中
            findViewById<TextView>(R.id.home_about_dev).text = "开发者：@小喵咪 & AI"
            // 冒号紧贴括号，中间不留空格
            findViewById<TextView>(R.id.home_about_email_label).text = "反馈邮箱:(长按复制)"
            val emailTv = findViewById<TextView>(R.id.home_about_email)
            emailTv.text = EMAIL
            // 标签与地址都支持长按复制
            findViewById<TextView>(R.id.home_about_email_label).setOnLongClickListener { copyEmail(); true }
            emailTv.setOnLongClickListener { copyEmail(); true }
            findViewById<TextView>(R.id.home_about_credit).text =
                "感谢开源：手势算法参考 ginkage 的 WearMouse 开源项目（GitHub）"
            findViewById<TextView>(R.id.home_about_version).text = "版本 " + appVersion()

            // 头像裁剪成圆形
            try {
                val avatar = findViewById<ImageView>(R.id.home_about_avatar) ?: return
                val bmp = BitmapFactory.decodeResource(resources, R.drawable.qq_avatar)
                if (bmp != null) {
                    val round = RoundedBitmapDrawableFactory.create(resources, bmp)
                    round.isCircular = true
                    avatar.setImageDrawable(round)
                }
            } catch (e: Throwable) {
                Log.w("SettingsHomeActivity", "裁剪头像失败", e)
            }
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "填充关于卡片失败", e)
        }
    }

    /** 长按邮箱：复制到剪贴板并提示 */
    private fun copyEmail() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("反馈邮箱", EMAIL))
            Toast.makeText(this, "邮箱已复制：$EMAIL", Toast.LENGTH_SHORT).show()
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "复制邮箱失败", e)
            Toast.makeText(this, "复制失败", Toast.LENGTH_SHORT).show()
        }
    }

    /** 圆屏模式：内容上下左右留出间距 */
    private fun applyRoundPadding() {
        try {
            val content = findViewById<View>(R.id.home_content) ?: return
            val padH = dp(11)
            val padV = if (settings.roundMode) dp(40) else dp(10)
            content.setPadding(padH, padV, padH, padV)
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "应用圆屏留白失败", e)
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            if (event.action == MotionEvent.ACTION_SCROLL) {
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) scrollHome(axis > 0)
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "表冠滚动失败（已忽略）", e)
            false
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollHome(false)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollHome(true)
                        return true
                    }
                }
            }
            super.dispatchKeyEvent(event)
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "按键滚动失败（已忽略）", e)
            false
        }
    }

    private fun scrollHome(forward: Boolean) {
        crownScroll?.scroll(homeScroll, forward, 56, resources.displayMetrics.density)
    }

    private fun appVersion(): String = try {
        AppInfo.display(packageManager.getPackageInfo(packageName, 0).versionName)
    } catch (e: Exception) {
        AppInfo.display()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
