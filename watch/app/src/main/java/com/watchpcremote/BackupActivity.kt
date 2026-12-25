package com.watchpcremote

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import android.os.Environment
import android.provider.MediaStore
import android.text.InputType
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 9.4.1 备份与恢复：把本 App 的全部设置一次性导出/导入，方便清数据测更新、换手表迁移。
 *
 * 备份范围 = 全部 4 个 SharedPreferences 文件：
 *   - watchpc              所有设置项 + 快捷短语 phrase_0..5
 *   - shortcuts            快捷键顺序/置顶/隐藏
 *   - watchpc_hidden_devices  隐藏的蓝牙设备
 *   - watchpc_pinned_devices  置顶的蓝牙设备
 *
 * 导出两种通道：
 *   ① 文件：优先经 MediaStore.Downloads 写到 下载/腕上PC/备份/（Android 10+ 免权限），
 *      失败退回 getExternalFilesDir(DIRECTORY_DOWNLOADS)/腕上PC/备份/，并可一键分享出去；
 *   ② 文本：生成 JSON 复制到剪贴板 + 弹窗显示全文(可长按全选复制)。
 * 导入两种通道：
 *   ① 文件：列出 下载/腕上PC/备份/ 与本 App 目录里的备份文件供选，另提供系统文件选择器(SAF)；
 *   ② 文本：粘贴备份 JSON 恢复。
 *
 * 全程 try-catch 兜底：Wear OS 上公共目录/文件选择器常受限，任何一条路失败都能用文本方式完成。
 */
class BackupActivity : Activity() {

    private lateinit var settings: Settings
    private var scroll: ScrollView? = null
    private var crownScroll: CrownScrollHelper? = null

    companion object {
        private const val TAG = "BackupActivity"
        private const val FORMAT = "watchpc_backup_v1"
        private const val BACKUP_DIR_NAME = "腕上PC/备份"
        private const val REQ_STORAGE = 2001
        private const val REQ_OPEN_FILE = 2002
        private val PREFS = arrayOf(
            "watchpc", "shortcuts", "watchpc_hidden_devices", "watchpc_pinned_devices"
        )
        private const val TYPE_STRING = "s"
        private const val TYPE_INT = "i"
        private const val TYPE_LONG = "l"
        private const val TYPE_FLOAT = "f"
        private const val TYPE_BOOL = "b"
        private const val TYPE_SET = "ss"
    }

    /** 当前显示的备份列表对话框（点删除时先关掉，避免与确认框叠加） */
    private var listDlg: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_backup)
            settings = Settings(this)
            crownScroll = CrownScrollHelper(this, settings)
            scroll = findViewById(R.id.backup_scroll)

            findViewById<View>(R.id.backup_export_file).setOnClickListener { exportToFile() }
            findViewById<View>(R.id.backup_export_text).setOnClickListener { exportToText() }
            findViewById<View>(R.id.backup_import_file).setOnClickListener { importFromFile() }
            findViewById<View>(R.id.backup_import_text).setOnClickListener { importFromText() }
            findViewById<View>(R.id.backup_back).setOnClickListener { finish() }

            applyRoundPadding()
        } catch (e: Throwable) {
            Log.e(TAG, "备份页加载失败", e)
            Toast.makeText(this, "备份页出错：" + (e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            finish()
        }
    }

    // ---------------- 序列化 ----------------

    private fun buildBackupJson(): String {
        val root = JSONObject()
        root.put("format", FORMAT)
        root.put("app", packageName)
        root.put("versionName", try { AppInfo.display(packageManager.getPackageInfo(packageName, 0).versionName) } catch (e: Throwable) { AppInfo.display() })
        root.put("exportedAt", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
        val prefsObj = JSONObject()
        for (name in PREFS) {
            val sp = getSharedPreferences(name, Context.MODE_PRIVATE)
            val arr = JSONArray()
            for ((k, v) in sp.all) {
                val item = JSONObject()
                item.put("k", k)
                when (v) {
                    is String -> { item.put("t", TYPE_STRING); item.put("v", v) }
                    is Int -> { item.put("t", TYPE_INT); item.put("v", v) }
                    is Long -> { item.put("t", TYPE_LONG); item.put("v", v) }
                    is Float -> { item.put("t", TYPE_FLOAT); item.put("v", v.toDouble()) }
                    is Boolean -> { item.put("t", TYPE_BOOL); item.put("v", v) }
                    is Set<*> -> {
                        item.put("t", TYPE_SET)
                        val sa = JSONArray()
                        v.forEach { sa.put(it.toString()) }
                        item.put("v", sa)
                    }
                    else -> continue
                }
                arr.put(item)
            }
            prefsObj.put(name, arr)
        }
        root.put("prefs", prefsObj)
        return root.toString(2)
    }

    /** @return 错误信息，null 表示成功 */
    private fun restoreFromJson(json: String): String? {
        val root = try { JSONObject(json) } catch (e: Throwable) { return "备份文本格式不正确" }
        if (root.optString("format") != FORMAT) return "不是本应用的备份文件"
        val prefsObj = root.optJSONObject("prefs") ?: return "备份内容为空"
        // 先全部解析校验通过，再逐文件写入，避免半截数据破坏现有设置
        val parsed = mutableMapOf<String, MutableList<Triple<String, String, Any>>>()
        for (name in PREFS) {
            val arr = prefsObj.optJSONArray(name) ?: continue
            val list = mutableListOf<Triple<String, String, Any>>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val k = item.optString("k")
                val t = item.optString("t")
                if (k.isBlank()) continue
                val v: Any = when (t) {
                    TYPE_STRING -> item.optString("v")
                    TYPE_INT -> item.optInt("v")
                    TYPE_LONG -> item.optLong("v")
                    TYPE_FLOAT -> item.optDouble("v").toFloat()
                    TYPE_BOOL -> item.optBoolean("v")
                    TYPE_SET -> {
                        val sa = item.optJSONArray("v") ?: JSONArray()
                        val set = mutableSetOf<String>()
                        for (j in 0 until sa.length()) set.add(sa.optString(j))
                        set
                    }
                    else -> continue
                }
                list.add(Triple(k, t, v))
            }
            parsed[name] = list
        }
        if (parsed.isEmpty()) return "备份里没有可恢复的设置"
        for ((name, list) in parsed) {
            val sp = getSharedPreferences(name, Context.MODE_PRIVATE)
            val ed = sp.edit().clear()
            for ((k, t, v) in list) {
                when (t) {
                    TYPE_STRING -> ed.putString(k, v as String)
                    TYPE_INT -> ed.putInt(k, v as Int)
                    TYPE_LONG -> ed.putLong(k, v as Long)
                    TYPE_FLOAT -> ed.putFloat(k, v as Float)
                    TYPE_BOOL -> ed.putBoolean(k, v as Boolean)
                    TYPE_SET -> @Suppress("unchecked_cast") ed.putStringSet(k, v as Set<String>)
                }
            }
            if (!ed.commit()) return "写入 $name 失败"
        }
        return null
    }

    private fun restoreDone(err: String?) {
        if (err != null) {
            Toast.makeText(this, "导入失败：$err", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("导入成功")
            .setMessage("全部设置已恢复。建议重启应用让设置完全生效。")
            .setPositiveButton("立即重启") { _, _ -> restartApp() }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun restartApp() {
        try {
            val intent = packageManager.getLaunchIntentForPackage(packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            }
            finishAffinity()
        } catch (e: Throwable) {
            Toast.makeText(this, "请手动重开应用", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------- 导出：文件 ----------------

    private fun exportToFile() {
        val json = try { buildBackupJson() } catch (e: Throwable) {
            Toast.makeText(this, "生成备份失败", Toast.LENGTH_LONG).show()
            return
        }
        val name = "腕上鼠标备份_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".json"
        // Android 10+ 用 MediaStore 写公共下载目录，无需存储权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = writeToDownloadsViaMediaStore(name, json)
            if (uri != null) {
                AlertDialog.Builder(this)
                    .setTitle("已导出到文件")
                    .setMessage("位置：下载/$BACKUP_DIR_NAME/$name\n\n可以分享出去，或到「从文件导入」里恢复。")
                    .setPositiveButton("分享文件") { _, _ -> shareTextAsFile(json, name) }
                    .setNegativeButton("完成", null)
                    .show()
                return
            }
        } else if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                REQ_STORAGE
            )
            return
        } else {
            val file = writeToPublicDownloadsLegacy(name, json)
            if (file != null) {
                Toast.makeText(this, "已保存到：下载/$BACKUP_DIR_NAME/$name", Toast.LENGTH_LONG).show()
                return
            }
        }
        // 兜底：写到 App 专属外部目录，并提供分享
        val file = writeToAppDir(name, json)
        if (file != null) {
            AlertDialog.Builder(this)
                .setTitle("已导出备份")
                .setMessage("公共下载目录不可写，已存到本应用目录。\n点「分享」可保存到任意位置，或改用「导出为文本」。")
                .setPositiveButton("分享文件") { _, _ -> shareFile(file) }
                .setNegativeButton("完成", null)
                .show()
        } else {
            Toast.makeText(this, "文件导出不可用，请用「导出为文本」", Toast.LENGTH_LONG).show()
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun writeToDownloadsViaMediaStore(name: String, json: String): Uri? {
        return try {
            val values = android.content.ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + BACKUP_DIR_NAME)
                }
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) } ?: return null
            uri
        } catch (e: Throwable) {
            Log.w(TAG, "MediaStore 写下载目录失败", e)
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun writeToPublicDownloadsLegacy(name: String, json: String): File? {
        return try {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), BACKUP_DIR_NAME)
            if (!dir.exists() && !dir.mkdirs()) return null
            val file = File(dir, name)
            FileOutputStream(file).use { it.write(json.toByteArray(Charsets.UTF_8)) }
            file
        } catch (e: Throwable) {
            Log.w(TAG, "旧版写公共下载目录失败", e)
            null
        }
    }

    private fun writeToAppDir(name: String, json: String): File? {
        return try {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir, BACKUP_DIR_NAME)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, name)
            FileOutputStream(file).use { it.write(json.toByteArray(Charsets.UTF_8)) }
            file
        } catch (e: Throwable) {
            Log.w(TAG, "写 App 目录失败", e)
            null
        }
    }

    /** 把文本内容临时存成文件再分享（无需公共目录权限） */
    private fun shareTextAsFile(json: String, name: String) {
        val file = writeToAppDir(name, json)
        if (file != null) shareFile(file)
        else sharePlainText(json)
    }

    private fun shareFile(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "分享备份文件"))
        } catch (e: Throwable) {
            Log.w(TAG, "分享文件失败", e)
            Toast.makeText(this, "无法分享，请用「导出为文本」", Toast.LENGTH_LONG).show()
        }
    }

    private fun sharePlainText(json: String) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, json)
            }
            startActivity(Intent.createChooser(intent, "分享备份文本"))
        } catch (e: Throwable) {
            Toast.makeText(this, "无法分享，请用「导出为文本」", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------- 导出：文本 ----------------

    private fun exportToText() {
        val json = try { buildBackupJson() } catch (e: Throwable) {
            Toast.makeText(this, "生成备份失败", Toast.LENGTH_LONG).show()
            return
        }
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("腕上鼠标备份", json))
        } catch (e: Throwable) {
            Log.w(TAG, "复制剪贴板失败", e)
        }
        val tv = TextView(this).apply {
            text = json
            textSize = 10f
            setTextColor(0xFFE6E6E6.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val sv = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("备份文本(已复制到剪贴板)")
            .setView(sv)
            .setPositiveButton("复制并关闭") { _, _ ->
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("腕上鼠标备份", json))
                    Toast.makeText(this, "已复制，可粘贴保存", Toast.LENGTH_SHORT).show()
                } catch (e: Throwable) {
                    Toast.makeText(this, "长按文本全选复制", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ---------------- 导入：文件 ----------------

    /** 一个可导入/可删除的备份条目 */
    private data class BackupItem(val display: String, val content: String, val delete: () -> Boolean)

    private fun importFromFile() {
        val candidates = mutableListOf<BackupItem>()
        // 1) MediaStore 下载目录
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            readBackupNamesFromMediaStore().forEach { (display, uri) ->
                val text = readUriText(uri)
                if (!text.isNullOrBlank()) {
                    candidates.add(BackupItem(display, text) {
                        try { contentResolver.delete(uri, null, null) > 0 } catch (e: Throwable) {
                            Log.w(TAG, "删除 MediaStore 备份失败", e); false
                        }
                    })
                }
            }
        } else if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), BACKUP_DIR_NAME)
            dir.listFiles()?.filter { it.name.endsWith(".json") }?.sortedByDescending { it.lastModified() }?.forEach { f ->
                val text = try { f.readText() } catch (e: Throwable) { "" }
                candidates.add(BackupItem(f.name, text) { f.delete() })
            }
        }
        // 2) App 专属目录
        val appDir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir, BACKUP_DIR_NAME)
        appDir.listFiles()?.filter { it.name.endsWith(".json") }?.sortedByDescending { it.lastModified() }?.forEach { f ->
            val text = try { f.readText() } catch (e: Throwable) { "" }
            if (text.isNotBlank() && candidates.none { c -> c.content == text }) {
                candidates.add(BackupItem(f.name, text) { f.delete() })
            }
        }

        showBackupListDialog(candidates)
    }

    /** 自定义备份列表：每项左边文件名(点=导入)，右边红色「删除」(点=确认后删除) */
    private fun showBackupListDialog(candidates: List<BackupItem>) {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        candidates.forEach { item ->
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(8), dp(6), dp(8))
                setBackgroundResource(R.drawable.card_bg)
            }
            val nameTv = TextView(this).apply {
                text = item.display
                textSize = 11f
                setTextColor(0xFFE6E6E6.toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
                setOnClickListener { restoreDone(restoreFromJson(item.content)) }
            }
            val delTv = TextView(this).apply {
                text = "删除"
                textSize = 11f
                setTextColor(Color.parseColor("#FF6B6B"))
                setPadding(dp(8), dp(4), dp(4), dp(4))
                setOnClickListener { confirmDeleteBackup(item) }
            }
            row.addView(nameTv)
            row.addView(delTv)
            box.addView(row, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) })
        }

        // 底部：从系统选择文件
        val pickTv = TextView(this).apply {
            text = "从系统选择文件…"
            textSize = 12f
            setTextColor(Color.parseColor("#64B5F6"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { openSystemFilePicker() }
        }
        box.addView(pickTv, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(2) })

        try { listDlg?.dismiss() } catch (e: Throwable) {}
        listDlg = AlertDialog.Builder(this)
            .setTitle("选择要导入的备份")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭", null)
            .setOnCancelListener { listDlg = null }
            .show()
    }

    /** 点「删除」后先关列表框，弹确认框，再点「确认删除」才真正删除并刷新列表 */
    private fun confirmDeleteBackup(item: BackupItem) {
        try { listDlg?.dismiss() } catch (e: Throwable) {}
        listDlg = null
        AlertDialog.Builder(this)
            .setTitle("删除备份")
            .setMessage("确定删除这个备份文件？\n${item.display}\n\n删除后无法恢复。")
            .setPositiveButton("确认删除") { _, _ ->
                val ok = item.delete()
                Toast.makeText(this, if (ok) "已删除备份" else "删除失败，文件可能已不存在", Toast.LENGTH_SHORT).show()
                importFromFile()
            }
            .setNegativeButton("取消") { _, _ -> importFromFile() }
            .setOnCancelListener { importFromFile() }
            .show()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun readBackupNamesFromMediaStore(): List<Pair<String, Uri>> {
        val result = mutableListOf<Pair<String, Uri>>()
        val proj = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.DATE_MODIFIED)
        val sel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
        } else null
        val args = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf("%${BACKUP_DIR_NAME}%")
        } else null
        var c: Cursor? = null
        try {
            @Suppress("DEPRECATION")
            c = contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj, sel, args,
                "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            )
            if (c != null) {
                val idIdx = c.getColumnIndex(MediaStore.Downloads._ID)
                val nameIdx = c.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val display = if (nameIdx >= 0) c.getString(nameIdx) else "备份"
                    val id = c.getLong(idIdx)
                    if (!display.endsWith(".json")) continue
                    val uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())
                    result.add(display to uri)
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "查询 MediaStore 备份失败", e)
        } finally {
            try { c?.close() } catch (e: Throwable) {}
        }
        return result
    }

    private fun readUriText(uri: Uri): String? {
        return try {
            contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (e: Throwable) {
            Log.w(TAG, "读取文件失败 $uri", e)
            null
        }
    }

    private fun openSystemFilePicker() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, REQ_OPEN_FILE)
        } catch (e: Throwable) {
            Log.w(TAG, "系统文件选择器不可用", e)
            Toast.makeText(this, "无文件选择器，请用「从文本导入」", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------- 导入：文本 ----------------

    private fun importFromText() {
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            hint = "粘贴「导出为文本」得到的备份内容"
            minLines = 5
            maxLines = 10
            textSize = 10f
            setTextColor(0xFFE6E6E6.toInt())
            setHintTextColor(0xFF808080.toInt())
        }
        // 自动填入剪贴板(若像是备份 JSON)
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.getItemAt(0)?.text?.toString()
            if (!clip.isNullOrBlank() && clip.contains("watchpc_backup_v1")) et.setText(clip)
        } catch (e: Throwable) {}
        val sv = ScrollView(this).apply { addView(et) }
        AlertDialog.Builder(this)
            .setTitle("粘贴备份文本")
            .setView(sv)
            .setPositiveButton("导入") { _, _ ->
                val text = et.text.toString().trim()
                if (text.isBlank()) Toast.makeText(this, "请先粘贴备份内容", Toast.LENGTH_SHORT).show()
                else restoreDone(restoreFromJson(text))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_STORAGE) {
            if (resultCode == RESULT_OK) exportToFile()
            else Toast.makeText(this, "未授予存储权限，可改用「导出为文本」", Toast.LENGTH_LONG).show()
        } else if (requestCode == REQ_OPEN_FILE && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri == null) {
                Toast.makeText(this, "未选择文件", Toast.LENGTH_SHORT).show()
                return
            }
            val text = readUriText(uri)
            if (text.isNullOrBlank()) Toast.makeText(this, "读取文件失败，请用「从文本导入」", Toast.LENGTH_LONG).show()
            else restoreDone(restoreFromJson(text))
        }
    }

    // ---------------- 圆屏 / 表冠滚动 ----------------

    private fun applyRoundPadding() {
        try {
            val content: View = findViewById(R.id.backup_content) ?: return
            val padH = dp(12)
            val padV = if (settings.roundMode) dp(40) else dp(10)
            content.setPadding(padH, padV, padH, padV)
        } catch (e: Throwable) {
            Log.w(TAG, "应用圆屏留白失败", e)
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            if (event.action == MotionEvent.ACTION_SCROLL) {
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) scrollBackup(axis > 0)
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            false
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) { scrollBackup(false); return true }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) { scrollBackup(true); return true }
                }
            }
            super.dispatchKeyEvent(event)
        } catch (e: Throwable) {
            super.dispatchKeyEvent(event)
        }
    }

    private fun scrollBackup(forward: Boolean) {
        crownScroll?.scroll(scroll, forward, settings.crownStepDp, resources.displayMetrics.density)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
