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
import android.provider.DocumentsContract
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
 *   ① 文件：优先经 MediaStore.Downloads 写到 下载/腕控PC/备份/（Android 10+ 免权限），
 *      失败退回 getExternalFilesDir(DIRECTORY_DOWNLOADS)/腕控PC/备份/，并可一键分享出去；
 *   ② 文本：生成 JSON 复制到剪贴板 + 弹窗显示全文(可长按全选复制)。
 * 导入两种通道：
 *   ① 文件：列出 下载/腕控PC/备份/ 与本 App 目录里的备份文件供选（同时兼容旧目录 下载/腕上PC/备份/），
 *      另提供系统文件选择器(SAF)；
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
        /** 9.9.0：备份目录改用 APP 名字「腕控PC」，旧目录保留只读兼容 */
        private const val BACKUP_DIR_NAME = "腕控PC/备份"
        private const val LEGACY_BACKUP_DIR_NAME = "腕上PC/备份"
        private const val REQ_STORAGE = 2001
        private const val REQ_OPEN_FILE = 2002
        private const val REQ_IMPORT_STORAGE = 2003
        // 9.6.16：若 Wear OS 系统仍不提供文件权限入口，可用第三方权限工具或 ADB 授权
        private const val ADB_OPS_CMD = "adb shell appops set com.watchpcremote MANAGE_EXTERNAL_STORAGE allow"
        private const val ADB_GRANT_CMD = "adb shell pm grant com.watchpcremote android.permission.READ_EXTERNAL_STORAGE"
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
    /** 9.6.12：导入弹窗是否打开，授权返回后据此自动重扫 */
    private var importDialogOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_backup)
            // 10.2.2：进备份页先把旧文件夹「腕上PC」里的旧备份合并进「腕控PC」（后台、幂等、失败静默）
            BackupDirMigrator.migrateAsync(this)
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

    override fun onResume() {
        super.onResume()
        // 9.6.12：从系统「所有文件访问权限」设置页返回后自动重扫，立即显示扫到的备份
        if (importDialogOpen) importFromFile()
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
        // 9.9.0：新备份文件名「时间戳在前 + 下划线 + 腕控PC备份」，按时间排序更容易找；旧备份仍可正常导入
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + "_腕控PC备份.json"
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

    /** 9.6.15：权限实测结果，带目录路径与实际列到的文件，便于在界面上直观确认 */
    private data class AccessProbe(
        val ok: Boolean,
        val dirPath: String,
        val visibleNames: List<String>,
        val probeRecreated: Boolean
    )

    /**
     * 9.6.12/9.6.15：用点开头的隐藏探针 `.watchpc_probe` 真正测读写权限：
     * 检测到就先删掉，再重新写入，再列目录确认，而不是只看文件是否存在或 SDK 版本猜权限。
     * 同时把实际扫描的路径和列到的文件名一并带回来展示，方便用户核对。
     */
    private fun probeDownloadAccess(): AccessProbe {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            BACKUP_DIR_NAME
        )
        val path = try { dir.absolutePath } catch (e: Throwable) { "下载/$BACKUP_DIR_NAME" }
        return try {
            var recreated = false
            var deleted = false
            if (!dir.exists()) dir.mkdirs()
            val probe = File(dir, ".watchpc_probe")
            if (probe.exists()) {
                deleted = try { probe.delete() } catch (e: Throwable) { false }
            }
            // 删掉后重新创建：能重建才证明当前确实有写入权
            try {
                probe.writeText("ok")
                recreated = probe.exists()
            } catch (e: Throwable) {
                Log.w(TAG, "重建权限探针失败(无写入权限)", e)
            }
            val names = dir.list() ?: return AccessProbe(false, path, emptyList(), recreated)
            val visible = names.filter { !it.startsWith(".") }.sorted()
            val canListProbe = names.contains(".watchpc_probe")
            val ok = (recreated || deleted) && (canListProbe || visible.isNotEmpty())
            AccessProbe(ok, path, visible, recreated)
        } catch (e: Throwable) {
            Log.w(TAG, "文件权限探测失败", e)
            AccessProbe(false, path, emptyList(), false)
        }
    }

    /** 9.6.14：从已授权的 SAF 目录 URI 读取备份（无需「所有文件访问」，Wear OS 上唯一可靠的目录授权） */
    private fun persistedTreeUri(): Uri? {
        val saved = settings.backupTreeUri
        val uris = try {
            contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri }
        } catch (e: Throwable) {
            emptyList()
        }
        if (saved.isNotBlank()) {
            val match = uris.firstOrNull { it.toString() == saved }
            if (match != null) return match
        }
        return uris.firstOrNull()
    }

    /** 递归列 SAF 目录树里的 .json 备份，最多 3 层，优先「腕控PC/备份」子目录 */
    private fun collectBackupsFromTree(treeUri: Uri): List<BackupItem> {
        val result = mutableListOf<BackupItem>()
        val treeRoot = try { DocumentsContract.getTreeDocumentId(treeUri) } catch (e: Throwable) { return result }
        fun walk(parentDocId: String, depth: Int, preferBackupDir: Boolean) {
            if (depth > 3 || result.size >= 30) return
            val childrenUri = try {
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            } catch (e: Throwable) { return }
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            var c: Cursor? = null
            val dirs = mutableListOf<Pair<String, String>>()
            try {
                c = contentResolver.query(childrenUri, cols, null, null, null)
                if (c != null) {
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    while (c.moveToNext()) {
                        val docId = if (idIdx >= 0) c.getString(idIdx) else continue
                        val name = if (nameIdx >= 0) c.getString(nameIdx) ?: "" else ""
                        val mime = if (mimeIdx >= 0) c.getString(mimeIdx) ?: "" else ""
                        if (name.startsWith(".")) continue
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR || mime.endsWith("/directory")) {
                            dirs.add(docId to name)
                        } else {
                            val docUri = try {
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            } catch (e: Throwable) { continue }
                            val text = readUriText(docUri).orEmpty()
                            if (isBackupJson(text)) {
                                result.add(BackupItem(name, text) {
                                    try { DocumentsContract.deleteDocument(contentResolver, docUri) } catch (e: Throwable) {
                                        Log.w(TAG, "删除 SAF 备份失败", e); false
                                    }
                                })
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "读取 SAF 备份目录失败", e)
            } finally {
                try { c?.close() } catch (e: Throwable) {}
            }
            if (preferBackupDir) {
                val backupDir = dirs.firstOrNull { it.second == "备份" || it.second.contains("备份") }
                if (backupDir != null) {
                    walk(backupDir.first, depth + 1, false)
                    return
                }
            }
            dirs.forEach { (id, _) -> walk(id, depth + 1, false) }
        }
        walk(treeRoot, 0, true)
        return result
    }

    /** 列出目录内候选备份文件（跳过隐藏探针），供导入扫描合并排序 */
    private fun listBackupFiles(dir: File): List<File> =
        try {
            dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") } ?: emptyList()
        } catch (e: Throwable) {
            emptyList()
        }

    private fun importFromFile() {
        val candidates = mutableListOf<BackupItem>()
        // 9.6.15：隐藏探针「有则删除 → 重新写入 → 再列目录」闭环实测，并把路径与列到的文件带回来
        val probe = probeDownloadAccess()
        val treeUri = persistedTreeUri()
        val treeBackups = if (treeUri != null) collectBackupsFromTree(treeUri) else emptyList()
        treeBackups.forEach { item ->
            if (candidates.none { c -> c.content == item.content }) candidates.add(item)
        }
        // 1) MediaStore 下载目录全量扫描（无需系统文件权限也能读到本 App 自己登记的备份）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            readBackupNamesFromMediaStore().forEach { (display, uri) ->
                val text = readUriText(uri).orEmpty()
                if (isBackupJson(text) && candidates.none { c -> c.content == text }) {
                    candidates.add(BackupItem(display, text) {
                        try { contentResolver.delete(uri, null, null) > 0 } catch (e: Throwable) {
                            Log.w(TAG, "删除 MediaStore 备份失败", e); false
                        }
                    })
                }
            }
        }
        // 2) 探针实测通过时直接列 下载/腕控PC/备份/ 与旧目录 下载/腕上PC/备份/，
        //    不限扩展名，覆盖文件管理器里能看到的所有来源备份（9.9.0 起旧目录只读兼容）
        val diskFiles = mutableListOf<File>()
        if (probe.ok) {
            @Suppress("DEPRECATION")
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            listOf(BACKUP_DIR_NAME, LEGACY_BACKUP_DIR_NAME).forEach { sub ->
                diskFiles += listBackupFiles(File(downloads, sub))
            }
        }
        // 3) App 专属目录（始终可读，同时兼容旧子目录）
        val appRoot = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        listOf(BACKUP_DIR_NAME, LEGACY_BACKUP_DIR_NAME).forEach { sub ->
            diskFiles += listBackupFiles(File(appRoot, sub))
        }
        diskFiles.sortedByDescending { it.lastModified() }.forEach { f ->
            val text = try { f.readText() } catch (e: Throwable) { "" }
            if (isBackupJson(text) && candidates.none { c -> c.content == text }) {
                candidates.add(BackupItem(f.name, text) { f.delete() })
            }
        }

        val hasAccess = probe.ok || treeUri != null
        showBackupListDialog(candidates, hasAccess, probe, treeUri)
    }

    /** 9.6.16：应用内直接申请 READ/WRITE_EXTERNAL_STORAGE，让系统弹出「访问您设备上的文件」授权框 */
    private fun requestStorageRuntimePermission() {
        try {
            // Android 11+ 对 targetSdk>=30 的应用会自动拒绝 WRITE_EXTERNAL_STORAGE，
            // 与 READ 同批申请会拖累 grantResults 判定；导入只需 READ，写入由导出流程单独申请
            (application as? App)?.setPermissionRequesting(true)
            requestPermissions(
                arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE),
                REQ_IMPORT_STORAGE
            )
        } catch (e: Throwable) {
            Log.w(TAG, "运行时申请文件权限失败", e)
            showPermissionHelpDialog()
        }
    }

    /** 9.6.16：系统不提供入口时的兜底说明——第三方权限工具或 ADB 命令，附一键复制 */
    private fun showPermissionHelpDialog() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val intro = TextView(this).apply {
            text = "本表系统设置可能不显示本应用的文件权限入口。" +
                "若授权弹窗无效，请用第三方权限工具（如 AppOps）把「所有文件访问」改为允许，" +
                "或在连接电脑后执行下面的 ADB 命令："
            textSize = 10f
            setTextColor(0xFFE6E6E6.toInt())
            setPadding(dp(4), dp(2), dp(4), dp(6))
        }
        box.addView(intro)
        val cmd = TextView(this).apply {
            text = ADB_OPS_CMD + "\n" + ADB_GRANT_CMD
            textSize = 9f
            setTextColor(Color.parseColor("#81C784"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setBackgroundResource(R.drawable.card_bg)
            setOnClickListener { copyAdbCommands() }
        }
        box.addView(cmd, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) })
        val copyTv = TextView(this).apply {
            text = "复制 ADB 命令…"
            textSize = 12f
            setTextColor(Color.parseColor("#64B5F6"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { copyAdbCommands() }
        }
        box.addView(copyTv)
        try { listDlg?.dismiss() } catch (e: Throwable) {}
        importDialogOpen = true
        listDlg = AlertDialog.Builder(this)
            .setTitle("文件权限获取方式")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭") { _, _ -> importDialogOpen = false }
            .setOnCancelListener { listDlg = null; importDialogOpen = false }
            .show()
    }

    private fun copyAdbCommands() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ADB 文件权限命令", ADB_OPS_CMD + "\n" + ADB_GRANT_CMD))
            Toast.makeText(this, "已复制 ADB 命令，可在甲壳虫ADB助手执行", Toast.LENGTH_LONG).show()
        } catch (e: Throwable) {
            Toast.makeText(this, "复制失败，请手动记下命令", Toast.LENGTH_LONG).show()
        }
    }

    /** 自定义备份列表：每项左边文件名(点=导入)，右边红色「删除」(点=确认后删除) */
    private fun showBackupListDialog(
        candidates: List<BackupItem>,
        hasAccess: Boolean,
        probe: AccessProbe,
        treeUri: Uri?
    ) {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        // 9.6.15：把探针闭环实测结果、真实扫描路径、目录内可见文件全部显示出来，
        // 让用户一眼确认「到底有没有权限、扫的是哪个目录、有没有扫到文件」
        val shortPath = probe.dirPath.substringAfter("/storage/emulated/0/", probe.dirPath)
        val status = buildString {
            append(if (!hasAccess) "没有文件权限，点击去授权（系统弹窗）\n"
                   else if (candidates.isEmpty()) "权限实测通过，但未找到备份\n"
                   else "已找到 ${candidates.size} 份备份\n")
            append("探针：").append(if (probe.probeRecreated) "删后重建成功" else "重建失败")
            append(" · 扫描：").append(shortPath)
            // 9.6.26：不再列出「目录文件：xxx」，下方备份列表已有，避免重复
        }
        val hint = TextView(this).apply {
            text = status
            textSize = 10f
            setTextColor(Color.parseColor("#FFCC80"))
            setPadding(dp(10), dp(6), dp(10), dp(8))
            if (!hasAccess || candidates.isEmpty()) {
                setOnClickListener {
                    try {
                        listDlg?.dismiss()
                        listDlg = null
                        importDialogOpen = false
                        // 9.6.16：先尝试系统运行时授权弹窗；已授予但未找到备份时打开系统文件选择器
                        if (!hasAccess) requestStorageRuntimePermission()
                        else openSystemFilePicker()
                    } catch (e: Throwable) {
                        Toast.makeText(this@BackupActivity, "请点「从系统选择文件…」", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        box.addView(hint, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(4) })

        // 9.6.16：Wear OS 系统设置可能隐藏本应用文件权限入口，明示第三方/ADB 授权途径
        if (!hasAccess) {
            val adbTv = TextView(this).apply {
                text = "系统无文件权限入口？点此看第三方 / ADB 授权…"
                textSize = 11f
                setTextColor(Color.parseColor("#FFAB91"))
                setPadding(dp(10), dp(4), dp(10), dp(8))
                setOnClickListener {
                    try { listDlg?.dismiss() } catch (e: Throwable) {}
                    listDlg = null
                    importDialogOpen = false
                    showPermissionHelpDialog()
                }
            }
            box.addView(adbTv, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) })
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
        importDialogOpen = true
        listDlg = AlertDialog.Builder(this)
            .setTitle("选择要导入的备份")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭") { _, _ -> importDialogOpen = false }
            .setOnCancelListener { listDlg = null; importDialogOpen = false }
            .show()
    }

    /** 点「删除」后先关列表框，弹确认框，再点「确认删除」才真正删除并刷新列表 */
    private fun confirmDeleteBackup(item: BackupItem) {
        try { listDlg?.dismiss() } catch (e: Throwable) {}
        listDlg = null
        importDialogOpen = false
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
        var c: Cursor? = null
        try {
            // 9.6.15：不再限定 RELATIVE_PATH 与 .json 后缀，全量扫下载目录条目，
            // 避免系统把路径规范化或文件后缀不同导致漏扫；内容由调用方校验
            @Suppress("DEPRECATION")
            c = contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj, null, null,
                "${MediaStore.Downloads.DATE_MODIFIED} DESC LIMIT 100"
            )
            if (c != null) {
                val idIdx = c.getColumnIndex(MediaStore.Downloads._ID)
                val nameIdx = c.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val display = if (nameIdx >= 0) (c.getString(nameIdx) ?: "备份") else "备份"
                    if (display.startsWith(".")) continue
                    val id = c.getLong(idIdx)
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

    /** 只把真正是本应用的备份 JSON 收进列表，避免把下载目录里无关文件当成备份 */
    private fun isBackupJson(text: String): Boolean =
        text.isNotBlank() && text.contains(FORMAT) && text.contains("\"prefs\"")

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
            val text = readUriText(uri).orEmpty()
            if (text.isNullOrBlank()) Toast.makeText(this, "读取文件失败，请用「从文本导入」", Toast.LENGTH_LONG).show()
            else restoreDone(restoreFromJson(text))
        }
    }

    /** 9.6.11：运行时存储权限申请结果（导出权限与导入权限统一在此处理） */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        when (requestCode) {
            REQ_IMPORT_STORAGE -> {
                (application as? App)?.setPermissionRequesting(false)
                if (granted) {
                    Toast.makeText(this, "已获得文件权限，正在重新扫描…", Toast.LENGTH_SHORT).show()
                    importFromFile()
                } else {
                    // 9.6.16：系统拒绝或不弹授权框时，明示第三方/ADB 授权途径
                    showPermissionHelpDialog()
                }
            }
            REQ_STORAGE -> {
                if (granted) exportToFile()
                else Toast.makeText(this, "未授予存储权限，可改用「导出为文本」", Toast.LENGTH_LONG).show()
            }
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
