package com.watchpcremote

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.GridLayout
import android.widget.ScrollView
import android.widget.Toast

/**
 * 4.9.0 快捷键面板：音量 / 静音 / 多媒体播放 / 常用系统快捷键。
 *
 * 分两类发送：
 *  - Consumer 类走 HidDeviceManager.sendConsumer()（音量、播放、切歌等，电脑端免装软件）；
 *  - 键盘类走 HidDeviceManager.tapKeys()（锁屏、刷新、显示桌面等组合键）。
 *
 * 每个快捷键可长按：置顶（排最前、带 ★）或隐藏（不显示，可从底部按钮恢复），
 * 置顶/隐藏状态用 SharedPreferences 持久化。整页支持表冠/上下键滚动。
 */
class ShortcutsActivity : Activity() {

    /** kind: 0=Consumer 报告, 1=键盘组合键 */
    private data class Shortcut(
        val id: String,
        val label: String,
        val kind: Int,
        val code: Int = 0,                  // Consumer usage 或单键 usage
        val modifier: Int = KeyMap.MOD_NONE,
        val keys: IntArray = intArrayOf()
    )

    private lateinit var hid: HidDeviceManager
    private lateinit var settings: Settings
    private lateinit var sp: SharedPreferences
    private var crownScroll: CrownScrollHelper? = null
    private lateinit var grid: GridLayout
    private lateinit var btnRestore: Button

    // 内置快捷键清单（顺序即默认显示顺序）
    private val shortcuts = listOf(
        Shortcut("vol_up", "音量+", 0, KeyMap.VOL_UP),
        Shortcut("vol_down", "音量-", 0, KeyMap.VOL_DOWN),
        Shortcut("mute", "静音", 0, KeyMap.MUTE),
        Shortcut("play_pause", "播放/暂停", 0, KeyMap.PLAY_PAUSE),
        Shortcut("next", "下一曲", 0, KeyMap.NEXT_TRACK),
        Shortcut("prev", "上一曲", 0, KeyMap.PREV_TRACK),
        Shortcut("stop", "停止", 0, KeyMap.STOP_TRACK),
        Shortcut("forward", "快进", 0, KeyMap.FAST_FORWARD),
        Shortcut("rewind", "快退", 0, KeyMap.REWIND),
        Shortcut("home", "浏览器主页", 0, KeyMap.BROWSER_HOME),
        Shortcut("calc", "计算器", 0, KeyMap.CALCULATOR),
        Shortcut("mail", "邮件", 0, KeyMap.EMAIL),
        Shortcut("search", "搜索", 0, KeyMap.SEARCH),
        // 键盘组合键：锁屏 Win+L、显示桌面 Win+D、资源管理器 Win+E、刷新 F5、任务视图 Win+Tab
        Shortcut("lock", "锁屏", 1, modifier = KeyMap.MOD_LGUI, keys = intArrayOf(0x0F)),       // L
        Shortcut("desktop", "显示桌面", 1, modifier = KeyMap.MOD_LGUI, keys = intArrayOf(0x07)), // D
        Shortcut("explorer", "资源管理器", 1, modifier = KeyMap.MOD_LGUI, keys = intArrayOf(0x08)), // E
        Shortcut("refresh", "刷新", 1, code = KeyMap.F5),
        Shortcut("taskview", "任务视图", 1, modifier = KeyMap.MOD_LGUI, keys = intArrayOf(KeyMap.TAB)),
        Shortcut("fullscreen", "全屏 F11", 1, code = KeyMap.F11),
        Shortcut("close", "关闭窗口", 1, modifier = KeyMap.MOD_LALT, keys = intArrayOf(KeyMap.F4)),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_shortcuts)

        hid = HidDeviceManager.get(this)
        hid.init()
        settings = Settings(this)
        sp = getSharedPreferences("shortcuts", Context.MODE_PRIVATE)
        crownScroll = CrownScrollHelper(this, settings)

        grid = findViewById(R.id.shortcuts_grid)
        btnRestore = findViewById(R.id.btn_restore_hidden)
        btnRestore.setOnClickListener { showRestoreHidden() }
        findViewById<Button>(R.id.btn_back_shortcuts).setOnClickListener { finish() }

        applyRoundPadding()
        renderShortcuts()
    }

    /** 置顶在前（按内置顺序），隐藏的不显示；每次重绘前先刷新恢复按钮 */
    private fun renderShortcuts() {
        val pinned = pinnedIds()
        val hidden = hiddenIds()
        val ordered = shortcuts.sortedWith(
            compareByDescending<Shortcut> { it.id in pinned }
                .thenBy { shortcuts.indexOf(it) }
        )

        grid.removeAllViews()
        var visible = 0
        ordered.forEach { s ->
            if (s.id in hidden) return@forEach
            visible++
            val btn = Button(this).apply {
                text = if (s.id in pinned) "★ ${s.label}" else s.label
                textSize = 11f
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.card_bg)
            }
            // UNDEFINED（Integer.MIN_VALUE）= 不指定行列；不能用 -1（会被当成非法起始索引引发布局崩溃）
            val lp = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED, 1f),
                GridLayout.spec(GridLayout.UNDEFINED, 1f)
            ).apply {
                width = 0
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                setMargins(0, 0, dp(6), dp(6))
            }
            btn.setOnClickListener { sendShortcut(s) }
            btn.setOnLongClickListener { showShortcutMenu(s); true }
            grid.addView(btn, lp)
        }

        val hiddenCount = shortcuts.count { it.id in hidden }
        btnRestore.text = if (hiddenCount > 0) "显示已隐藏快捷键（$hiddenCount）" else "显示已隐藏快捷键"
    }

    /** 发送一个快捷键：Consumer 或键盘组合 */
    private fun sendShortcut(s: Shortcut) {
        if (!hid.connected.value) {
            toast("请先与电脑配对连接")
            return
        }
        val ok = if (s.kind == 0) {
            hid.sendConsumer(s.code)
        } else {
            if (s.keys.isNotEmpty()) hid.tapKeys(s.modifier, *s.keys)
            else hid.tapKeys(s.modifier, s.code)
            true
        }
        toast(if (ok || s.kind == 1) "已发送：${s.label}" else "发送失败，请删除设备后重新配对")
    }

    /** 长按菜单：置顶/取消置顶、隐藏 */
    private fun showShortcutMenu(s: Shortcut) {
        val pinned = pinnedIds()
        val isPinned = s.id in pinned
        val first = if (isPinned) "取消置顶" else "置顶"
        try {
            AlertDialog.Builder(this)
                .setTitle(s.label)
                .setItems(arrayOf(first, "隐藏（不显示）")) { _, which ->
                    when (which) {
                        0 -> {
                            if (isPinned) pinned.remove(s.id) else pinned.add(s.id)
                            saveSet("pinned", pinned)
                            toast(if (isPinned) "已取消置顶 ${s.label}" else "已置顶 ${s.label}")
                            renderShortcuts()
                        }
                        1 -> {
                            val hidden = hiddenIds()
                            hidden.add(s.id)
                            saveSet("hidden", hidden)
                            toast("已隐藏 ${s.label}，可从下方按钮恢复")
                            renderShortcuts()
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        } catch (e: Throwable) {
            Log.w("ShortcutsActivity", "长按菜单弹出失败", e)
            toast("操作失败")
        }
    }

    /** 恢复隐藏的快捷键：多选式弹窗，逐项点选恢复 */
    private fun showRestoreHidden() {
        val hidden = hiddenIds()
        val candidates = shortcuts.filter { it.id in hidden }
        if (candidates.isEmpty()) {
            toast("没有已隐藏的快捷键")
            return
        }
        val labels = candidates.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("恢复已隐藏快捷键")
            .setItems(labels) { _, which ->
                val s = candidates[which]
                val cur = hiddenIds()
                cur.remove(s.id)
                saveSet("hidden", cur)
                toast("已恢复 ${s.label}")
                renderShortcuts()
            }
            .setNegativeButton("完成", null)
            .show()
    }

    private fun pinnedIds(): MutableSet<String> =
        sp.getStringSet("pinned", emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun hiddenIds(): MutableSet<String> =
        sp.getStringSet("hidden", emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun saveSet(key: String, value: Set<String>) {
        sp.edit().putStringSet(key, value).apply()
    }

    private fun applyRoundPadding() {
        val root = findViewById<android.view.View>(R.id.shortcuts_root) ?: return
        val padH = (if (settings.roundMode) 34 else 10) * resources.displayMetrics.density
        val padV = (if (settings.roundMode) 44 else 10) * resources.displayMetrics.density
        root.setPadding(padH.toInt(), padV.toInt(), padH.toInt(), padV.toInt())
    }

    // ---------------- 表冠 / 上下键滚动 ----------------
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            if (event.action == MotionEvent.ACTION_SCROLL) {
                val axis = event.getAxisValue(MotionEvent.AXIS_SCROLL)
                if (axis != 0f) scrollContent(axis > 0)
                return true
            }
            super.onGenericMotionEvent(event)
        } catch (e: Throwable) {
            Log.w("ShortcutsActivity", "表冠滚动失败（已忽略）", e)
            false
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) { scrollContent(false); return true }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                    if (event.action == KeyEvent.ACTION_DOWN) { scrollContent(true); return true }
                }
            }
            super.dispatchKeyEvent(event)
        } catch (e: Throwable) {
            Log.w("ShortcutsActivity", "按键滚动失败（已忽略）", e)
            false
        }
    }

    private fun scrollContent(forward: Boolean) {
        crownScroll?.scroll(findViewById(R.id.shortcuts_scroll), forward, 56, resources.displayMetrics.density)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
