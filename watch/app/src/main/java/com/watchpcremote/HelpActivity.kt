package com.watchpcremote

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 单个设置项的说明页。
 * 顶部显示选项名，下面分条详细解释，底部是开发者关于框。
 * "锁屏方式"这一项还额外提供页内高级设置(选模式 + 自定义延迟)。
 */
class HelpActivity : Activity() {

    companion object {
        const val EXTRA_KEY = "help_key"
        // 6.9.0：从设置页「高级设置」按钮进入时只显示模式+延迟，跳过那一大段介绍文字
        const val EXTRA_ONLY_ADVANCED = "only_advanced"
    }

    private lateinit var settings: Settings
    private var helpScroll: ScrollView? = null
    private var crownScroll: CrownScrollHelper? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_help)
            settings = Settings(this)
            crownScroll = CrownScrollHelper(this, settings)

            val key = intent.getStringExtra(EXTRA_KEY)
            val entry = HelpContent.get(key)
            // 6.9.0：从「高级设置」按钮进来，只显示模式+延迟，不要介绍文字
            val onlyAdvanced = intent.getBooleanExtra(EXTRA_ONLY_ADVANCED, false)
            helpScroll = findViewById(R.id.help_scroll)

            if (onlyAdvanced) {
                // 精简页：标题改「高级设置」，隐藏简介与说明条目，直接渲染高级设置
                findViewById<TextView>(R.id.help_title).text = "高级设置"
                findViewById<View>(R.id.help_summary).visibility = View.GONE
                findViewById<View>(R.id.help_points).visibility = View.GONE
                renderLockExtras()
            } else {
                // 完整帮助页(右侧 ? 入口)：标题=选项名，含介绍与说明条目
                findViewById<TextView>(R.id.help_title).text = entry.title
                findViewById<TextView>(R.id.help_summary).text = entry.summary
                renderPoints(entry)
                if (key == "hide_trigger") renderLockExtras()
            }

            applyRoundPadding()
            findViewById<Button>(R.id.btn_help_back)?.setOnClickListener { finish() }
        } catch (e: Throwable) {
            Log.e("HelpActivity", "帮助页加载失败", e)
            Toast.makeText(this, "说明加载出错：" + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            finish()
        }
    }

    /** 分条渲染详细说明，末尾附一条小提示 */
    private fun renderPoints(entry: HelpContent.Entry) {
        val box = findViewById<LinearLayout>(R.id.help_points) ?: return
        box.removeAllViews()

        val lp = {
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.bottomMargin = dp(8) }
        }

        entry.points.forEach { text ->
            box.addView(
                TextView(this).apply {
                    this.text = "· $text"
                    textSize = 12f
                    setTextColor(0xFFE6E6E6.toInt())
                    setLineSpacing(dp(3).toFloat(), 1f)
                },
                lp()
            )
        }

        if (entry.tip.isNotBlank()) {
            box.addView(
                TextView(this).apply {
                    text = "小提示：${entry.tip}"
                    textSize = 11f
                    setTextColor(Color.parseColor("#FFC107"))
                    setLineSpacing(dp(3).toFloat(), 1f)
                },
                lp()
            )
        }
    }

    /** 锁屏方式的页内高级设置：模式 + 延迟时间，点一下立即保存 */
    private fun renderLockExtras() {
        val box = findViewById<LinearLayout>(R.id.help_extra) ?: return
        box.visibility = View.VISIBLE
        box.removeAllViews()

        box.addView(sectionLabel("高级设置 · 锁屏方式"))

        val modes = listOf(
            "直接锁屏 Win+L",
            "显示桌面 Win+D",
            "先桌面→再锁屏",
            "关应用→桌面→睡眠"
        )
        modes.forEachIndexed { index, label ->
            box.addView(
                choiceButton(label, settings.hideActionIndex == index) {
                    settings.hideActionIndex = index
                    toast("已设为：$label")
                    renderLockExtras()
                }
            )
        }

        box.addView(sectionLabel("延迟时间(影响“先桌面→再锁屏”与“关应用→桌面→睡眠”)"))
        settings.lockDelayOptions.forEach { ms ->
            val label = if (ms % 1000 == 0) "${ms / 1000}秒" else "${ms / 1000.0}秒"
            box.addView(
                choiceButton(label, settings.lockDelayMs == ms) {
                    settings.lockDelayMs = ms
                    toast("延迟已设为 $label")
                    renderLockExtras()
                }
            )
        }

        // 8.6.0：睡眠序列 Win+X→U→S 每步间隔档位(9.7.1 起为 0.5/0.6/0.8/1.0 秒四档)
        box.addView(sectionLabel("睡眠序列每步间隔(Win+X→U→S)"))
        settings.sleepStepOptions.forEachIndexed { index, ms ->
            val label = settings.sleepStepLabels[index]
            box.addView(
                choiceButton(label, settings.sleepStepMs == ms) {
                    settings.sleepStepMs = ms
                    toast("睡眠间隔已设为 $label")
                    renderLockExtras()
                }
            )
        }
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor("#FFC107"))
        setPadding(dp(4), dp(6), dp(4), dp(4))
    }

    private fun choiceButton(label: String, selected: Boolean, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundResource(if (selected) R.drawable.btn_round_red else R.drawable.btn_round)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).also { it.bottomMargin = dp(4) }
            setOnClickListener { onClick() }
        }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /**
     * 表冠 / 旋转表圈滚动帮助页( ACTION_SCROLL )。
     * 主页能滚、帮助页滚不动，正是因为少了这段。
     */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            if (event.action == MotionEvent.ACTION_SCROLL) {
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) scrollHelp(axis > 0)
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            Log.w("HelpActivity", "表冠滚动失败(已忽略)", e)
            false
        }
    }

    /** 部分手表把表冠上报为按键事件(上下键 / STEM 键) */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollHelp(false)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollHelp(true)
                        return true
                    }
                }
            }
            super.dispatchKeyEvent(event)
        } catch (e: Throwable) {
            Log.w("HelpActivity", "按键滚动失败(已忽略)", e)
            false
        }
    }

    /** 真正滚动内容区：统一走 CrownScrollHelper(含表冠反转 + 震动)，60ms 节流 */
    private fun scrollHelp(forward: Boolean) {
        crownScroll?.scroll(helpScroll, forward, settings.crownStepDp, resources.displayMetrics.density)
    }

    /** 圆屏模式下上下左右留白，内容不被圆边裁切。加在内容容器上，随内容一起滚动 */
    private fun applyRoundPadding() {
        try {
            val content: View = findViewById<View>(R.id.help_content) ?: return
            val padH = dp(14)
            // 圆屏留白不再放到根布局(会把底部返回按钮挤出屏幕)，而是放到可滚动内容里
            val padV = if (settings.roundMode) dp(40) else dp(6)
            content.setPadding(padH, padV, padH, padV)
        } catch (e: Throwable) {
            Log.w("HelpActivity", "应用圆屏留白失败", e)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
