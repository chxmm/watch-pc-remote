package com.watchpcremote

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 应用入口(只做两件事)：
 *  1. 有上次崩溃记录 → 直接把堆栈显示在手表屏幕上(用户截图即可反馈根因)；
 *  2. 没有崩溃记录 → 立即拉起 MainActivity。
 *
 * 本页面刻意全部用代码构建界面、不引用任何 XML 布局与 drawable，
 * 保证在主界面因资源/主题问题崩掉时，这一页仍然能正常显示。
 */
class LauncherActivity : Activity() {

    private val startupHandler = Handler(Looper.getMainLooper())
    private var recoveryShown = false
    private var showCrashPageMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        var superError: Throwable? = null
        try {
            super.onCreate(savedInstanceState)
        } catch (t: Throwable) {
            // super 阶段就失败：记录下来，仍然尽力把原因显示到屏幕上
            superError = t
            CrashHandler.record("入口 super.onCreate", t)
        }

        val crash = try {
            CrashHandler.readLast(this)
        } catch (t: Throwable) {
            null
        }

        if (superError != null) {
            showCrashPageMode = true
            try {
                showCrashPage(crash ?: android.util.Log.getStackTraceString(superError))
            } catch (t: Throwable) {
                finish()
            }
            return
        }

        if (crash.isNullOrBlank()) {
            // 9.6.17：立即绘制黑底视图顶掉系统 splash，并设 1.2 秒兜底恢复入口
            try {
                setContentView(View(this).apply { setBackgroundColor(Color.BLACK) })
            } catch (ignored: Throwable) {
            }
            goMain()
            scheduleRecoveryCheck()
        } else {
            showCrashPageMode = true
            showCrashPage(crash)
        }
    }

    override fun onResume() {
        super.onResume()
        // 9.6.17：从系统权限弹窗/设置页返回时，若主页仍未进入，补一次自愈检查
        if (!showCrashPageMode && !MainActivity.entered && !recoveryShown && !isFinishing) {
            scheduleRecoveryCheck()
        }
    }

    private fun scheduleRecoveryCheck() {
        startupHandler.removeCallbacks(recoveryCheck)
        startupHandler.postDelayed(recoveryCheck, 1_200L)
    }

    private val recoveryCheck = Runnable {
        if (!isFinishing && !isDestroyed && !MainActivity.entered) showRecoveryPage()
    }

    private fun goMain() {
        try {
            // 9.6.11：不再加 FLAG_ACTIVITY_CLEAR_TASK，避免与 Wear OS 任务移除事务冲突
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        } catch (t: Throwable) {
            CrashHandler.record("启动主界面", t)
            showCrashPage("启动主界面失败：\n" + android.util.Log.getStackTraceString(t))
        }
    }

    /** 启动事务卡住时的可点击恢复页，避免用户只能一直停在图标画面 */
    private fun showRecoveryPage() {
        if (recoveryShown || isFinishing || isDestroyed || MainActivity.entered) return
        recoveryShown = true
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
        }
        val hint = TextView(this).apply {
            text = "启动较慢，点下方重新进入"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        }
        val retry = Button(this).apply {
            text = "重新进入"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = roundBg("#2F6FED")
            setOnClickListener { goMain() }
        }
        box.addView(hint, matchWrap())
        box.addView(retry, matchFixed(dp(46)))
        try { setContentView(box) } catch (ignored: Throwable) {}
    }

    /** 纯代码构建的崩溃展示页：黑底、小字、可滚动、可选中复制 */
    private fun showCrashPage(text: String) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(18), dp(14), dp(18))
        }

        val title = TextView(this).apply {
            this.text = "上次启动崩溃了"
            setTextColor(Color.parseColor("#FF6B6B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        }

        val body = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f)
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
        }

        val retry = Button(this).apply {
            this.text = "继续启动"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = roundBg("#2F6FED")
            setOnClickListener {
                try {
                    CrashHandler.clear(this@LauncherActivity)
                } catch (ignored: Throwable) {
                }
                goMain()
            }
        }

        // 9.5.1：清除日志上方增加「复制日志」，一键把完整崩溃堆栈复制到剪贴板，方便反馈
        val copy = Button(this).apply {
            this.text = "复制日志"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = roundBg("#3A7D5C")
            setOnClickListener {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("崩溃日志", text))
                    Toast.makeText(this@LauncherActivity, "日志已复制", Toast.LENGTH_SHORT).show()
                } catch (t: Throwable) {
                    Toast.makeText(this@LauncherActivity, "复制失败，请长按日志手动选中", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val clear = Button(this).apply {
            this.text = "清除日志"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = roundBg("#444449")
            setOnClickListener {
                try {
                    CrashHandler.clear(this@LauncherActivity)
                } catch (ignored: Throwable) {
                }
                this@LauncherActivity.finish()
            }
        }

        root.addView(title, matchWrap())
        root.addView(body, matchWrap())
        root.addView(retry, matchFixed(dp(44)))
        root.addView(copy, matchFixed(dp(44)))
        root.addView(clear, matchFixed(dp(44)))
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun roundBg(color: String): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 20f * resources.displayMetrics.density
        setColor(Color.parseColor(color))
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = (6 * resources.displayMetrics.density).toInt() }

    private fun matchFixed(height: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        height
    ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
}
