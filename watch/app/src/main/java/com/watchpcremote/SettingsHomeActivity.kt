package com.watchpcremote

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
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
        private const val EMAIL = "xmm@chxmm.qzz.io"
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
            bindCheckUpdate()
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

    // ===== 5.4.0 应用内检查更新 =====

    private var updateDlg: AlertDialog? = null
    private var progressDlg: ProgressDialog? = null

    private fun bindCheckUpdate() {
        try {
            findViewById<View>(R.id.home_btn_check_update)?.setOnClickListener { startCheckUpdate() }
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "绑定检查更新失败", e)
        }
    }

    private fun startCheckUpdate() {
        val checking = ProgressDialog(this).apply {
            setMessage("正在检查更新…")
            setCancelable(false)
            show()
        }
        UpdateManager.checkForUpdate(this) { info, error ->
            try { checking.dismiss() } catch (e: Throwable) {}
            when {
                error != null -> Toast.makeText(this, "检查更新失败：$error", Toast.LENGTH_LONG).show()
                info == null -> Toast.makeText(this, "已是最新版本", Toast.LENGTH_SHORT).show()
                else -> showUpdateDialog(info)
            }
        }
    }

    private fun showUpdateDialog(info: UpdateManager.UpdateInfo) {
        try {
            val title = "发现新版本 v${info.versionName}"
            val body = buildString {
                if (info.notes.isNotBlank()) append(info.notes).append("\n\n")
                append("点「下载并安装」后会自动下载；安装时请在系统界面点「安装」确认。")
                append("\n覆盖安装不会清除已有设置。")
            }
            updateDlg = AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(body)
                .setPositiveButton("下载并安装") { _, _ -> startDownload(info) }
                .setNegativeButton("稍后", null)
                .show()
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "显示更新提示失败", e)
            Toast.makeText(this, "显示更新提示失败", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startDownload(info: UpdateManager.UpdateInfo) {
        if (!canInstall()) {
            Toast.makeText(this, "请先允许本应用安装未知应用", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            } catch (e: Throwable) {
                try { startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)) } catch (e2: Throwable) {}
            }
            return
        }
        progressDlg = ProgressDialog(this).apply {
            setTitle("下载中")
            setMessage("正在下载 v${info.versionName}…")
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            setCancelable(false)
            show()
        }
        UpdateManager.download(this, info,
            progress = { p -> try { progressDlg?.progress = p } catch (e: Throwable) {} },
            done = { file, error ->
                try { progressDlg?.dismiss() } catch (e: Throwable) {}
                progressDlg = null
                if (error != null || file == null) {
                    Toast.makeText(this, "下载失败：$error", Toast.LENGTH_LONG).show()
                    return@download
                }
                installApk(file)
            }
        )
    }

    private fun canInstall(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return try { packageManager.canRequestPackageInstalls() } catch (e: Throwable) { false }
    }

    private fun installApk(file: java.io.File) {
        try {
            UpdateManager.install(this, file)
        } catch (e: Throwable) {
            Log.e("SettingsHomeActivity", "调起安装失败", e)
            Toast.makeText(this, "调起安装失败：${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        try { updateDlg?.dismiss() } catch (e: Throwable) {}
        try { progressDlg?.dismiss() } catch (e: Throwable) {}
        super.onDestroy()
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
