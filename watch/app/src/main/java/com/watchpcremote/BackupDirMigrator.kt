package com.watchpcremote

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File

/**
 * 10.2.2：把旧备份文件夹「腕上PC」一次性合并进新文件夹「腕控PC」。
 *
 * 背景：v9.9.0 起备份改存「下载/腕控PC/备份」，旧「下载/腕上PC/备份」只做了只读兼容、
 * 不迁移也不删除，导致文件管理器里同时出现「腕上PC」和「腕控PC」两个文件夹。
 * 用户要求：把「腕上PC」合并改名成「腕控PC」，旧备份文件名字不动，以后新备份继续用新名字。
 *
 * 做法（按顺序、能走哪条走哪条，失败静默跳过，不影响备份页打开）：
 *  1. App 专属目录（getExternalFilesDir）：File.renameTo 直接搬，空旧目录删掉；
 *  2. 公共下载目录（有「所有文件访问」时）：File.renameTo / 复制+删，空旧目录删掉；
 *  3. Android 10+：用 MediaStore 把旧路径条目的 RELATIVE_PATH 改到新目录（API 30+），
 *     改不动就「复制到新目录同名文件 + 删旧条目」，文件名始终不变；
 *  4. 新目录已有同名文件时跳过，不覆盖、不丢数据；
 *  5. 旧的 .watchpc_probe 探针一并清理；空掉的旧目录与父目录尝试删除；
 *  6. 幂等：旧目录已消失即结束；失败（如无权限删空目录）只在本进程退避 60 秒后再试。
 */
object BackupDirMigrator {
    private const val TAG = "BackupDirMigrator"
    const val NEW_DIR = "腕控PC/备份"
    const val OLD_DIR = "腕上PC/备份"
    private const val OLD_PARENT = "腕上PC"
    private const val NEW_PARENT = "腕控PC"
    private const val PROBE_NAME = ".watchpc_probe"

    @Volatile private var running = false
    @Volatile private var finished = false
    @Volatile private var lastAttempt = 0L

    /** 幂等异步入口：后台线程迁移，失败静默，绝不弹窗、不阻塞界面 */
    fun migrateAsync(context: Context) {
        if (finished || running) return
        val now = System.currentTimeMillis()
        if (now - lastAttempt < 60_000L) return
        lastAttempt = now
        val app = context.applicationContext
        running = true
        try {
            Thread {
                try {
                    if (migrate(app)) finished = true
                } catch (e: Throwable) {
                    Log.w(TAG, "迁移旧备份文件夹失败(已忽略)", e)
                } finally {
                    running = false
                }
            }.start()
        } catch (e: Throwable) {
            running = false
            Log.w(TAG, "启动迁移线程失败(已忽略)", e)
        }
    }

    /** 返回 true 表示旧文件夹已清空/不存在，不用再试 */
    private fun migrate(ctx: Context): Boolean {
        var clean = true
        clean = migrateAppPrivate(ctx) && clean
        clean = migratePublic(ctx) && clean
        return clean
    }

    /** App 专属目录（getExternalFilesDir/DIRECTORY_DOWNLOADS 下）：File API 直接搬 */
    private fun migrateAppPrivate(ctx: Context): Boolean {
        return try {
            val root = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
            val oldDir = File(root, OLD_DIR)
            if (!oldDir.exists()) return true
            val newDir = File(root, NEW_DIR)
            newDir.mkdirs()
            moveByFileApi(oldDir, newDir)
            removeEmptyDirs(oldDir, File(root, OLD_PARENT))
            !oldDir.exists()
        } catch (e: Throwable) {
            Log.w(TAG, "迁移应用专属目录旧备份失败(已忽略)", e)
            false
        }
    }

    /** 公共下载目录：先试 File API（有权限时最快），再走 MediaStore（免权限） */
    @Suppress("DEPRECATION")
    private fun migratePublic(ctx: Context): Boolean {
        val downloads = try {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        } catch (e: Throwable) {
            Log.w(TAG, "取公共下载目录失败(已忽略)", e)
            return true
        }
        val oldDir = File(downloads, OLD_DIR)
        val newDir = File(downloads, NEW_DIR)
        // 1) 有文件权限时用文件接口直接搬
        if (oldDir.exists()) {
            try {
                newDir.mkdirs()
                moveByFileApi(oldDir, newDir)
                removeEmptyDirs(oldDir, File(downloads, OLD_PARENT))
            } catch (e: Throwable) {
                Log.w(TAG, "文件接口迁移旧备份失败(已忽略)", e)
            }
        }
        // 2) MediaStore：改 RELATIVE_PATH / 复制+删（文件名保持原名）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                migrateViaMediaStore(ctx)
            } catch (e: Throwable) {
                Log.w(TAG, "MediaStore 迁移旧备份失败(已忽略)", e)
            }
        }
        // 3) MediaStore 搬完后可能留下空目录，再试着删一次
        if (oldDir.exists()) {
            try {
                removeEmptyDirs(oldDir, File(downloads, OLD_PARENT))
            } catch (e: Throwable) {
                Log.w(TAG, "删空旧目录失败(已忽略)", e)
            }
        }
        return !oldDir.exists()
    }

    /**
     * 旧目录内文件搬到新目录：文件名保持原样；新目录已有同名文件时跳过（不覆盖）；
     * 旧的 .watchpc_probe 探针直接删；其他 . 开头的隐藏文件不动。
     */
    private fun moveByFileApi(oldDir: File, newDir: File): Int {
        var moved = 0
        val files = try { oldDir.listFiles() } catch (e: Throwable) { null } ?: return 0
        try { newDir.mkdirs() } catch (e: Throwable) {}
        for (f in files) {
            try {
                if (f.isDirectory) continue
                if (f.name == PROBE_NAME) {
                    f.delete()
                    continue
                }
                if (f.name.startsWith(".")) continue
                val dst = File(newDir, f.name)
                if (dst.exists()) continue // 同名冲突：保留两边，不覆盖不丢数据
                if (f.renameTo(dst)) {
                    moved++
                } else {
                    // 没权限/跨目录 rename 失败：复制成功后删源，失败保留源文件
                    try {
                        f.copyTo(dst, overwrite = false)
                        if (dst.exists() && dst.length() == f.length()) {
                            f.delete()
                            moved++
                        } else {
                            try { if (dst.exists()) dst.delete() } catch (e: Throwable) {}
                        }
                    } catch (e: Throwable) {
                        Log.w(TAG, "复制旧备份失败 ${f.name}", e)
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "搬移旧备份失败 ${f.name}", e)
            }
        }
        return moved
    }

    /** 旧目录空了就删掉它和它的父目录「腕上PC」；删不掉（无权限）就留给下次 */
    private fun removeEmptyDirs(oldDir: File, oldParent: File) {
        try {
            val left = oldDir.listFiles()
            if (left != null && left.isEmpty()) {
                oldDir.delete()
                val parentLeft = oldParent.listFiles()
                if (parentLeft != null && parentLeft.isEmpty()) oldParent.delete()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "删除空旧目录失败(已忽略)", e)
        }
    }

    /**
     * MediaStore 迁移：一次查询 Download 下条目，挑出位于「Download/腕上PC/...」的旧备份与
     * 「Download/腕控PC/...」已有文件名；旧条目逐个改 RELATIVE_PATH（API 30+），
     * 不行就复制成新目录下同名文件再删旧条目。
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun migrateViaMediaStore(ctx: Context) {
        val resolver = ctx.contentResolver
        val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val proj = arrayOf(
            MediaStore.Downloads._ID,
            MediaStore.Downloads.DISPLAY_NAME,
            MediaStore.Downloads.RELATIVE_PATH
        )
        val olds = mutableListOf<Triple<Long, String, String>>()
        val existingNew = HashSet<String>()
        var c: android.database.Cursor? = null
        try {
            c = resolver.query(base, proj, null, null, "${MediaStore.Downloads.DATE_MODIFIED} DESC LIMIT 300")
            if (c != null) {
                val idIdx = c.getColumnIndex(MediaStore.Downloads._ID)
                val nameIdx = c.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                val relIdx = c.getColumnIndex(MediaStore.Downloads.RELATIVE_PATH)
                while (c.moveToNext()) {
                    val name = (if (nameIdx >= 0) c.getString(nameIdx) else null) ?: continue
                    val rel = (if (relIdx >= 0) c.getString(relIdx) else null) ?: continue
                    val norm = rel.trimEnd('/')
                    if (norm == "Download/$OLD_PARENT" || norm.startsWith("Download/$OLD_PARENT/")) {
                        olds.add(Triple(c.getLong(idIdx), name, rel))
                    } else if (norm == "Download/$NEW_PARENT/备份" || norm.startsWith("Download/$NEW_PARENT/")) {
                        existingNew.add(name)
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "查询 MediaStore 旧备份失败", e)
        } finally {
            try { c?.close() } catch (e: Throwable) {}
        }

        for ((id, name, rel) in olds) {
            try {
                val uri = Uri.withAppendedPath(base, id.toString())
                if (name.startsWith(".")) {
                    // 旧探针等隐藏文件：尽量删掉，不迁移
                    try { resolver.delete(uri, null, null) } catch (e: Throwable) {}
                    continue
                }
                if (existingNew.contains(name)) continue // 新目录已有同名：跳过不覆盖
                var moved = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        val cv = ContentValues().apply {
                            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/$NEW_DIR/")
                        }
                        moved = resolver.update(uri, cv, null, null) > 0
                    } catch (e: Throwable) {
                        Log.w(TAG, "MediaStore 改路径失败，改走复制 $name", e)
                    }
                }
                if (!moved) moved = copyAndDeleteMediaStore(ctx, uri, name)
                if (moved) existingNew.add(name)
                Log.i(TAG, "旧备份迁移${if (moved) "成功" else "失败"}：$name（原路径 $rel）")
            } catch (e: Throwable) {
                Log.w(TAG, "迁移 MediaStore 旧备份失败 $name", e)
            }
        }
    }

    /** 读旧条目 → 插入新目录同名条目（原名）→ 写成功后再删旧条目；失败保留旧文件 */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun copyAndDeleteMediaStore(ctx: Context, oldUri: Uri, name: String): Boolean {
        val resolver = ctx.contentResolver
        var newUri: Uri? = null
        return try {
            val bytes = resolver.openInputStream(oldUri)?.use { it.readBytes() } ?: return false
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/$NEW_DIR/")
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return false
            newUri = uri
            val okOut = try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) } != null
            } catch (e: Throwable) {
                Log.w(TAG, "写新备份失败 $name", e)
                false
            }
            if (!okOut) {
                try { resolver.delete(uri, null, null) } catch (e: Throwable) {}
                return false
            }
            try {
                resolver.delete(oldUri, null, null) > 0
            } catch (e: Throwable) {
                Log.w(TAG, "删旧备份失败 $name", e)
                false
            }
        } catch (e: Throwable) {
            Log.w(TAG, "复制旧备份失败 $name", e)
            try { newUri?.let { resolver.delete(it, null, null) } } catch (e2: Throwable) {}
            false
        }
    }
}
