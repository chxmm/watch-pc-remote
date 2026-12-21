package com.watchpcremote

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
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
 * 应用内「查看更新日志」（8.7.0 新增）。
 *
 * 联网优先：打开先用本地数据秒开，后台读网上 changelog.json，
 * 读到就从当前版本截取显示（来源标「在线」），读不到保留本地（来源标「本地」）。
 * 不跳浏览器、不需要手选版本，最上面是当前版本，越往下越新。
 */
class ChangeLogActivity : Activity() {

    private lateinit var settings: Settings
    private var logScroll: ScrollView? = null
    private var crownScroll: CrownScrollHelper? = null
    private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_change_log)
            settings = Settings(this)
            crownScroll = CrownScrollHelper(this, settings)
            logScroll = findViewById(R.id.change_log_scroll)

            // 先用本地数据秒开（起始版本用 logStartCode：测试版可覆盖为旧版本视角）
            val curCode = ChangeLogData.logStartCode(this)
            val curName = ChangeLogData.logStartName(this)
            val localUpdates = ChangeLogData.ALL.filter { it.versionCode > curCode }
            render(curName, curCode, localUpdates, fromRemote = false)

            // 后台联网优先刷新
            ChangeLogData.load(this) { list, fromRemote ->
                if (destroyed) return@load
                render(curName, curCode, list, fromRemote)
            }

            findViewById<Button>(R.id.change_log_back).setOnClickListener { finish() }
            applyRoundPadding()
        } catch (e: Throwable) {
            Log.e("ChangeLogActivity", "更新日志加载失败", e)
            Toast.makeText(this, "日志加载出错：" + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            finish()
        }
    }

    /** 渲染：当前版本在最上，往下逐版列出，越往下越新 */
    private fun render(curName: String, curCode: Int, updates: List<ChangeLogData.VersionLog>, fromRemote: Boolean) {
        val list = findViewById<LinearLayout>(R.id.change_log_list) ?: return
        list.removeAllViews()

        val source = if (fromRemote) "在线" else "本地"
        findViewById<TextView>(R.id.change_log_summary).text =
            "当前 v$curName · ${source}获取 · 往下看错过的 ${updates.size} 个版本（越往下越新）"

        val latestCode = ChangeLogData.ALL.lastOrNull()?.versionCode ?: curCode
        // 当前版本卡片也显示它自己的更新日志（上一版→本版）：从 ALL 里按版本号取。
        // 测试版模拟的旧版本（如 8001）在 ALL 里没有对应记录时，回退到占位文字。
        val curLog = ChangeLogData.ALL.firstOrNull { it.versionCode == curCode }
        list.addView(
            versionCard(
                versionName = curName,
                build = curLog?.build,
                items = curLog?.items?.takeIf { it.isNotEmpty() }
                    ?: listOf("这是你当前正在使用的版本。"),
                isCurrent = true,
                isLatest = curCode >= latestCode
            )
        )

        updates.forEach { v ->
            list.addView(
                versionCard(
                    versionName = v.versionName,
                    build = v.build,
                    items = v.items,
                    isCurrent = false,
                    isLatest = v.versionCode == latestCode
                )
            )
        }

        if (updates.isEmpty()) {
            list.addView(
                TextView(this).apply {
                    text = "当前已是最新版本"
                    textSize = 12f
                    setTextColor(Color.parseColor("#B0B0B0"))
                    setPadding(dp(4), dp(10), dp(4), dp(10))
                }
            )
        }
    }

    /** 一个版本卡片：标题（版本 + Build + 标记）+ 分条内容 */
    private fun versionCard(
        versionName: String,
        build: Int?,
        items: List<String>,
        isCurrent: Boolean,
        isLatest: Boolean
    ): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.card_bg)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val marks = buildString {
            if (isCurrent) append(" · 当前")
            if (isLatest) append(" · 最新")
        }
        val title = TextView(this).apply {
            text = "v$versionName" + (build?.let { "（Build $it）" } ?: "") + marks
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(if (isCurrent) "#64B5F6" else "#FFFFFF"))
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        card.addView(title, lp())

        items.forEach { text ->
            card.addView(
                TextView(this).apply {
                    this.text = "· $text"
                    textSize = 11f
                    setTextColor(0xFFE6E6E6.toInt())
                    setLineSpacing(dp(3).toFloat(), 1f)
                },
                lp()
            )
        }
        return card.also {
            it.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
    }

    private fun lp() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(6) }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            if (event.action == MotionEvent.ACTION_SCROLL) {
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) scrollLog(axis > 0)
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            Log.w("ChangeLogActivity", "表冠滚动失败（已忽略）", e)
            false
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) { scrollLog(false); return true }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) { scrollLog(true); return true }
                }
            }
            super.dispatchKeyEvent(event)
        } catch (e: Throwable) {
            Log.w("ChangeLogActivity", "按键滚动失败（已忽略）", e)
            false
        }
    }

    private fun scrollLog(forward: Boolean) {
        crownScroll?.scroll(logScroll, forward, settings.crownStepDp, resources.displayMetrics.density)
    }

    private fun applyRoundPadding() {
        try {
            val content: View = findViewById(R.id.change_log_content) ?: return
            val padH = dp(14)
            val padV = if (settings.roundMode) dp(40) else dp(6)
            content.setPadding(padH, padV, padH, padV)
        } catch (e: Throwable) {
            Log.w("ChangeLogActivity", "应用圆屏留白失败", e)
        }
    }

    override fun onDestroy() {
        destroyed = true
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
