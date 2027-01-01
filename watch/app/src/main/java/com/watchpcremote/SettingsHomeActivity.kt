package com.watchpcremote

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 设置分类首页(2.12.0 新增)。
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
    private var qqZoom: View? = null
    private var qqZoomImage: ImageView? = null
    /** 放大二维码前的窗口亮度，关闭时恢复(避免一直最亮耗电) */
    private var savedBrightness: Float? = null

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
            bindCategory(R.id.cat_touchpad, "touchpad")
            bindCategory(R.id.cat_bluetooth, "bluetooth")
            bindCategory(R.id.cat_lock, "lock")

            findViewById<Button>(R.id.home_btn_back)?.setOnClickListener { finish() }

            // 8.7.0：使用引导卡片放大——主标题字号加大、说明用英文括号小字填满右侧，
            // 仍是一行(singleLine + ellipsize 保证圆屏上不超出被裁)
            findViewById<TextView>(R.id.home_guide_label)?.let { tv ->
                val label = SpannableStringBuilder("使用引导")
                val start = label.length
                label.append("(第一次用？看一遍就会)")
                label.setSpan(
                    RelativeSizeSpan(0.72f), start, label.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                label.setSpan(
                    ForegroundColorSpan(Color.parseColor("#B0B0B0")), start, label.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                tv.text = label
            }

            // 8.0.1：使用引导入口，随时再次查看
            findViewById<View>(R.id.home_btn_guide)?.setOnClickListener {
                try {
                    startActivity(Intent(this, GuideActivity::class.java))
                } catch (e: Throwable) {
                    Log.e("SettingsHomeActivity", "打开使用引导失败", e)
                }
            }

            // 关于卡片下方的「赞赏码」入口
            findViewById<View>(R.id.home_btn_reward)?.setOnClickListener {
                try {
                    startActivity(Intent(this, RewardActivity::class.java))
                } catch (e: Throwable) {
                    Log.e("SettingsHomeActivity", "打开赞赏码失败", e)
                }
            }

            // 8.3.0：清后台前主动注销蓝牙 HID 注册并关闭本任务全部界面。
            // 系统强杀不会给 App 执行 release() 的机会，这个按钮让用户能在进程还活着时先注销，
            // 之后系统蓝牙服务不再持有 SDP 记录/回调 binder，就不会把进程重新拉起。
            findViewById<View>(R.id.home_btn_quit)?.setOnClickListener {
                try {
                    ScreenOffLockService.stop(this, force = true)
                    HidDeviceManager.get(this).release()
                    Toast.makeText(this, "已注销蓝牙 HID，可安全清后台", Toast.LENGTH_SHORT).show()
                } catch (e: Throwable) {
                    Log.e("SettingsHomeActivity", "彻底退出注销失败", e)
                } finally {
                    try { finishAffinity() } catch (e: Throwable) { finish() }
                }
            }

            fillAbout()
            bindFeedback()
            bindCheckUpdate()
            bindLogsCard()
            bindBackupCard()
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
            // 关于卡片：左侧「开发者」小字，右侧头像垂直居中
            // 8.0.0：反馈邮箱已移到下方的「反馈」卡片，见 bindFeedback()
            findViewById<TextView>(R.id.home_about_dev).text = "开发者：@小喵咪 & AI"
            findViewById<TextView>(R.id.home_about_credit).text =
                "感谢开源：手势算法参考 ginkage 的 WearMouse 开源项目(GitHub)"
            // 5.7.0：去掉「版本 」前缀给左侧开关腾地方，vX.Y.Z(Build N)已能表明含义
            findViewById<TextView>(R.id.home_about_version).text = appVersion()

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
    private var progressDlg: AlertDialog? = null   // 5.6.0 自定义下载对话框
    private var installDlg: AlertDialog? = null    // 5.6.0 下载完成后的安装对话框
    private var pendingInfo: UpdateManager.UpdateInfo? = null  // 当前待安装的版本信息
    private var pendingApk: File? = null           // 已下载/已缓存的安装包，返回后可重试安装

    // 权限设置页返回后继续流程
    private var permissionRequestCode = 1001

    private fun bindCheckUpdate() {
        try {
            findViewById<View>(R.id.home_btn_check_update)?.setOnClickListener { startCheckUpdate() }
            // 5.7.0 自动检测更新开关：默认开，切换用小窗(Toast)提示
            val sw = findViewById<android.widget.Switch>(R.id.home_sw_auto_update)
            sw.isChecked = settings.autoCheckUpdate
            sw.setOnCheckedChangeListener { _, checked ->
                settings.autoCheckUpdate = checked
                Toast.makeText(this,
                    if (checked) "自动检测更新 已开启" else "自动检测更新 已关闭",
                    Toast.LENGTH_SHORT).show()
            }
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "绑定检查更新失败", e)
        }
    }

    /** 8.9.0：历史更新日志卡片(常驻)——点进去才显示最近 20 个版本日志，不在首页铺开 */
    private fun bindLogsCard() {
        try {
            findViewById<View>(R.id.home_logs_card)?.setOnClickListener {
                try {
                    startActivity(Intent(this, ChangeLogActivity::class.java))
                } catch (e: Throwable) {
                    Log.e("SettingsHomeActivity", "打开更新日志失败", e)
                }
            }
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "绑定更新日志卡片失败", e)
        }
    }

    /** 9.4.1：备份与恢复卡片(常驻)——点进去导入/导出全部设置 */
    private fun bindBackupCard() {
        try {
            findViewById<View>(R.id.home_backup_card)?.setOnClickListener {
                try {
                    startActivity(Intent(this, BackupActivity::class.java))
                } catch (e: Throwable) {
                    Log.e("SettingsHomeActivity", "打开备份页失败", e)
                }
            }
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "绑定备份卡片失败", e)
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
            pendingInfo = info
            // 6.0.0：更新弹窗弹出时后台测两个下载源延迟，选最快的供稍后下载使用
            UpdateManager.probeFastestUrl(info)
            // 10.2.2：与首页自动检测更新弹窗统一用 dialog_update_home（含「查看历史更新日志」入口）
            val view = layoutInflater.inflate(R.layout.dialog_update_home, null)
            view.findViewById<TextView>(R.id.du_title).text = "发现新版本 v${info.versionName}"
            if (info.notes.isNotBlank()) {
                view.findViewById<TextView>(R.id.du_notes).text = info.notes
            }
            ChangeLogData.bindEntryButton(this, view.findViewById(R.id.du_changelog), info.versionCode) {
                try { updateDlg?.dismiss() } catch (e: Throwable) {}
            }
            view.findViewById<Button>(R.id.du_install).setOnClickListener {
                try { updateDlg?.dismiss() } catch (e: Throwable) {}
                startDownload(info)
            }
            view.findViewById<Button>(R.id.du_later).setOnClickListener {
                try { updateDlg?.dismiss() } catch (e: Throwable) {}
            }
            view.findViewById<Button>(R.id.du_skip).setOnClickListener {
                settings.ignoredUpdateCode = info.versionCode
                try { updateDlg?.dismiss() } catch (e: Throwable) {}
                Toast.makeText(this, "已跳过本版本，发现更新版本时会再次提示", Toast.LENGTH_SHORT).show()
            }
            view.findViewById<Button>(R.id.du_disable).setOnClickListener {
                settings.autoCheckUpdate = false
                try {
                    findViewById<android.widget.Switch>(R.id.home_sw_auto_update)?.isChecked = false
                } catch (e: Throwable) {}
                try { updateDlg?.dismiss() } catch (e: Throwable) {}
                Toast.makeText(this, "自动检测更新 已关闭", Toast.LENGTH_SHORT).show()
            }
            updateDlg = AlertDialog.Builder(this).setView(view).setCancelable(true).show()
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "显示更新提示失败", e)
            Toast.makeText(this, "显示更新提示失败", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startDownload(info: UpdateManager.UpdateInfo) {
        if (!canInstall()) {
            Toast.makeText(this, "请先允许本应用安装未知应用", Toast.LENGTH_LONG).show()
            try {
                startActivityForResult(
                    Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")),
                    permissionRequestCode
                )
            } catch (e: Throwable) {
                try {
                    startActivityForResult(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS), permissionRequestCode)
                } catch (e2: Throwable) {}
            }
            return
        }
        // 5.6.0：先扫缓存——之前下过且校验通过就直接用，不重复下载(防三星睡眠模式反复下)
        val cached = UpdateManager.cachedApk(this, info)
        if (cached != null) {
            pendingApk = cached
            showInstallDialog(info)
            return
        }
        showDownloadDialog(info)
    }

    /** 自定义下载对话框：MB 进度 + 速度 + 预计剩余时间 */
    private fun showDownloadDialog(info: UpdateManager.UpdateInfo) {
        try {
            val view = layoutInflater.inflate(R.layout.dialog_download, null)
            val bar = view.findViewById<ProgressBar>(R.id.dl_bar)
            val sizeTv = view.findViewById<TextView>(R.id.dl_size)
            val speedTv = view.findViewById<TextView>(R.id.dl_speed)
            val percentTv = view.findViewById<TextView>(R.id.dl_percent)
            val sourceTv = view.findViewById<TextView>(R.id.dl_source)
            bar.max = 100
            progressDlg = AlertDialog.Builder(this)
                .setView(view)
                .setCancelable(false)
                .show()
            UpdateManager.download(this, info,
                progress = { p ->
                    try {
                        val pct = if (p.total > 0) (p.downloaded * 100f / p.total).roundToInt().coerceIn(0, 100) else 0
                        bar.progress = pct
                        percentTv.text = "$pct%"
                        sizeTv.text = String.format(Locale.US, "%.1f / %.1f MB",
                            p.downloaded / 1048576f, p.total / 1048576f)
                        speedTv.text = formatSpeedEta(p.speedBps, p.etaSec)
                        if (p.source.isNotBlank()) sourceTv.text = "下载线路：${p.source}"
                    } catch (e: Throwable) {}
                },
                done = { file, error ->
                    try { progressDlg?.dismiss() } catch (e: Throwable) {}
                    progressDlg = null
                    if (error != null || file == null) {
                        Toast.makeText(this, "下载失败：$error", Toast.LENGTH_LONG).show()
                        return@download
                    }
                    pendingApk = file
                    showInstallDialog(info)
                }
            )
        } catch (e: Throwable) {
            Log.e("SettingsHomeActivity", "显示下载框失败", e)
            Toast.makeText(this, "显示下载框失败", Toast.LENGTH_LONG).show()
        }
    }

    /** 5.6.0：下载完成后的安装界面，中间圆形按钮可反复点，重新调起系统安装管理器 */
    private fun showInstallDialog(info: UpdateManager.UpdateInfo) {
        try {
            pendingInfo = info
            if (installDlg?.isShowing == true) return
            val view = layoutInflater.inflate(R.layout.dialog_install, null)
            view.findViewById<TextView>(R.id.in_title).text = "v${info.versionName} 已下载完成"
            val retry = view.findViewById<View>(R.id.in_retry)
            retry.setOnClickListener { installApk(pendingApk ?: return@setOnClickListener) }
            // 5.9.0：「稍后」放进布局内底部，取消系统按钮栏，避免把居中的圆圈挤出正中
            view.findViewById<View>(R.id.in_later).setOnClickListener { clearPending() }
            installDlg = AlertDialog.Builder(this)
                .setView(view)
                .setCancelable(true)
                .setOnCancelListener { clearPending() }
                .show()
        } catch (e: Throwable) {
            Log.e("SettingsHomeActivity", "显示安装框失败", e)
            Toast.makeText(this, "显示安装框失败", Toast.LENGTH_LONG).show()
        }
    }

    /** 速度 + 预计剩余时间，小字一行 */
    private fun formatSpeedEta(speed: Long, etaSec: Long): String {
        val speedText = when {
            speed >= 1048576L -> String.format(Locale.US, "%.1f MB/s", speed / 1048576f)
            speed >= 1024L -> String.format(Locale.US, "%.0f KB/s", speed / 1024f)
            speed > 0 -> "$speed B/s"
            else -> "计算中…"
        }
        val etaText = when {
            etaSec < 0 -> "预计剩余 --"
            etaSec >= 60 -> "预计剩余 ${etaSec / 60}分${etaSec % 60}秒"
            else -> "预计剩余 ${etaSec}秒"
        }
        return "$speedText · $etaText"
    }

    private fun canInstall(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return try { packageManager.canRequestPackageInstalls() } catch (e: Throwable) { false }
    }

    private fun installApk(file: File) {
        try {
            UpdateManager.install(this, file)
        } catch (e: Throwable) {
            Log.e("SettingsHomeActivity", "调起安装失败", e)
            Toast.makeText(this, "调起安装失败：${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    /** 5.6.0：用户主动退出安装界面——清空待装状态，但保留 cacheDir/update.apk 供下次直接安装 */
    private fun clearPending() {
        installDlg = null
        pendingApk = null
    }

    /** 从权限设置页返回后：已授权且有待安装信息 → 继续下载/安装流程，回到更新界面 */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != permissionRequestCode) return
        val info = pendingInfo ?: return
        if (canInstall()) {
            try { updateDlg?.dismiss() } catch (e: Throwable) {}
            startDownload(info)
        }
    }

    /** 5.6.0：安装界面/权限页被系统覆盖(如三星睡眠模式)返回后，恢复更新界面 */
    override fun onResume() {
        super.onResume()
        try {
            if (pendingApk != null && pendingApk!!.exists() && installDlg?.isShowing != true) {
                pendingInfo?.let { showInstallDialog(it) }
            }
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "恢复安装界面失败", e)
        }
    }

    override fun onDestroy() {
        try { updateDlg?.dismiss() } catch (e: Throwable) {}
        try { progressDlg?.dismiss() } catch (e: Throwable) {}
        try { installDlg?.dismiss() } catch (e: Throwable) {}
        restoreBrightness()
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

    /** 8.0.0 反馈卡片：邮箱长按复制，点 QQ 群号放大显示入群二维码 */
    private fun bindFeedback() {
        try {
            val emailTv = findViewById<TextView>(R.id.home_feedback_email)
            // 冒号紧贴括号，中间不留空格；地址独占下一行
            emailTv.text = "反馈邮箱:(长按复制)\n$EMAIL"
            emailTv.setOnLongClickListener { copyEmail(); true }
            qqZoom = findViewById(R.id.home_qq_zoom)
            qqZoomImage = findViewById(R.id.home_qq_zoom_image)
            findViewById<View>(R.id.home_feedback_qq)?.setOnClickListener { showQqZoom() }
            qqZoom?.setOnClickListener { hideQqZoom() }
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "绑定反馈卡片失败", e)
        }
    }

    /** 放大层：图片限制在圆屏内切区内，避免二维码四角被圆弧裁掉导致扫码失败。
     *  8.0.1 测试版：图片已紧裁到只剩二维码，边长系数由 0.70 提到 0.76；
     *  同时把窗口亮度拉到最高并保持常亮，方便别人用手机扫。 */
    private fun showQqZoom() {
        try {
            val dm = resources.displayMetrics
            val side = (Math.min(dm.widthPixels, dm.heightPixels) * 0.76f).toInt()
            qqZoomImage?.layoutParams?.let { lp ->
                lp.width = side
                lp.height = side
                qqZoomImage?.layoutParams = lp
            }
            qqZoom?.visibility = View.VISIBLE
            val attrs = window.attributes
            if (savedBrightness == null) savedBrightness = attrs.screenBrightness
            attrs.screenBrightness = 1f
            window.attributes = attrs
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "放大入群二维码失败", e)
        }
    }

    private fun hideQqZoom() {
        try {
            qqZoom?.visibility = View.GONE
            restoreBrightness()
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "关闭放大失败", e)
        }
    }

    /** 恢复放大前的窗口亮度，并清掉常亮标志，避免退出后一直最亮耗电 */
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
            Log.w("SettingsHomeActivity", "恢复屏幕亮度失败", e)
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
                if (qqZoom?.visibility == View.VISIBLE) return true
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) scrollHome(axis > 0)
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            Log.w("SettingsHomeActivity", "表冠滚动失败(已忽略)", e)
            false
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN &&
                qqZoom?.visibility == View.VISIBLE
            ) {
                hideQqZoom()
                return true
            }
            if (qqZoom?.visibility == View.VISIBLE) return super.dispatchKeyEvent(event)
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
            Log.w("SettingsHomeActivity", "按键滚动失败(已忽略)", e)
            false
        }
    }

    private fun scrollHome(forward: Boolean) {
        crownScroll?.scroll(homeScroll, forward, settings.crownStepDp, resources.displayMetrics.density)
    }

    private fun appVersion(): String = try {
        AppInfo.display(packageManager.getPackageInfo(packageName, 0).versionName)
    } catch (e: Exception) {
        AppInfo.display()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
