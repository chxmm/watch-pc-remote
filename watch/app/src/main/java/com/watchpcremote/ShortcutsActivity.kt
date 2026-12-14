package com.watchpcremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 5.3.0 快捷键面板：音量 / 静音 / 多媒体播放 / 常用系统快捷键。
 *
 * 交互（5.1.0 重构，5.3.0 修复对齐与拖动）：
 *  - 普通模式：点一下=发送；长按=进入编辑模式。
 *  - 编辑模式：每个快捷键右上角出现「－」，点它直接隐藏；长按拖动可调整位置；
 *    底部「编辑」变「完成」退出编辑。
 *  - 底部两个按钮并排且等高：左「编辑 / 完成」，右「显示已隐藏（数量）」。
 *  - 5.3.0：拖动排序期间彻底禁止表冠 / 上下键 / 触摸引发的页面滚动，并停掉残留平滑滚动。
 *
 * 发送分两类：
 *  - Consumer 类走 sendConsumer()（音量、播放、切歌等，电脑端免装软件）；
 *  - 键盘类走 tapKeys()（锁屏、刷新、显示桌面等组合键）。
 *
 * 顺序、隐藏状态用 SharedPreferences 持久化（key=order / hidden），整页支持表冠/上下键滚动。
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
    private lateinit var btnEdit: Button

    private val handler = Handler(Looper.getMainLooper())
    private var editing = false

    // 拖拽状态：按住某按钮超过阈值后进入拖动
    private var draggingId: String? = null
    private var dragDownX = 0f
    private var dragDownY = 0f
    private var dragOriginX = 0f   // 拖动开始时 cell 的屏幕左上角（不含 translation）
    private var dragOriginY = 0f

    // 内置快捷键清单（id 顺序即默认显示顺序）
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
        btnEdit = findViewById(R.id.btn_edit_shortcuts)
        btnRestore.setOnClickListener { showRestoreHidden() }
        btnEdit.setOnClickListener { toggleEditMode() }
        findViewById<Button>(R.id.btn_back_shortcuts).setOnClickListener { finish() }

        applyRoundPadding()
        renderShortcuts()
    }

    /** 当前显示顺序：按持久化 order；隐藏的不显示；5.0.0 的置顶(pinned)兼容迁移到最前 */
    private fun orderedVisible(): List<Shortcut> {
        val hidden = hiddenIds()
        val order = savedOrder()
        return order.mapNotNull { id -> shortcuts.find { it.id == id } }
            .filterNot { it.id in hidden }
    }

    private fun renderShortcuts() {
        grid.removeAllViews()
        orderedVisible().forEach { s ->
            val cell = FrameLayout(this).apply {
                // tag 用于拖拽命中检测
                tag = s.id
            }
            val btn = Button(this).apply {
                text = s.label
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

            attachCellTouch(cell, btn, s)
            cell.addView(btn, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            // 编辑模式：右上角「－」直接隐藏该快捷键
            if (editing) {
                val minus = TextView(this).apply {
                    text = "－"
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setBackgroundColor(Color.parseColor("#D64545"))
                    contentDescription = "隐藏 ${s.label}"
                    setOnClickListener { hideShortcut(s) }
                }
                cell.addView(minus, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, dp(2), dp(2), 0)
                })
            }
            grid.addView(cell, lp)
        }

        val hiddenCount = shortcuts.count { it.id in hiddenIds() }
        // 5.3.0：圆屏上「显示已隐藏快捷键」会折行导致两个按钮不等高，缩短文案并给数字计数
        btnRestore.text = if (hiddenCount > 0) "显示已隐藏 $hiddenCount" else "显示已隐藏"
        btnEdit.text = if (editing) "完成" else "编辑"
    }

    /**
     * 单元格触摸：普通模式点=发送、长按=进编辑；编辑模式长按=拖动重排。
     * 用 Runnable 做 320ms 长按判定；拖动时按手指位置实时交换顺序。
     */
    private fun attachCellTouch(cell: FrameLayout, btn: Button, s: Shortcut) {
        val longPress = Runnable {
            if (!editing) {
                editing = true
                renderShortcuts()
                toast("已进入编辑：点右上角－隐藏，长按可拖动排序")
                return@Runnable
            }
            // 编辑模式长按 → 开始拖动
            // 5.3.0：先停掉表冠平滑滚动并禁止父 ScrollView 抢触摸，再记录初始屏幕位置，
            // 否则手指一移动页面就上下滑，排序会被打乱、格子还会自己慢慢往上走。
            crownScroll?.stop()
            scrollView().requestDisallowInterceptTouchEvent(true)
            draggingId = s.id
            val startLoc = IntArray(2)
            cell.getLocationOnScreen(startLoc)
            dragOriginX = startLoc[0].toFloat()
            dragOriginY = startLoc[1].toFloat()
            cell.bringToFront()
            cell.alpha = 0.85f
        }
        btn.setOnClickListener {
            if (editing) return@setOnClickListener   // 编辑模式点身体不发送，避免误触
            sendShortcut(s)
        }
        btn.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 记录屏幕坐标，供移动阈值判断（RAW 坐标与 cell.x 相对坐标不可混用）
                    dragDownX = event.rawX
                    dragDownY = event.rawY
                    handler.postDelayed(longPress, 320L)
                    false // 不拦截，让 onClick 仍可触发
                }
                MotionEvent.ACTION_MOVE -> {
                    if (draggingId == s.id) {
                        // 每一帧都重申：拖动中不许 ScrollView 接管触摸
                        scrollView().requestDisallowInterceptTouchEvent(true)
                        dragTo(cell, event.rawX, event.rawY)
                        true
                    } else {
                        // 手指移动超过阈值就取消长按（当作滚动/无效）
                        if (kotlin.math.abs(event.rawX - dragDownX) > dp(12) ||
                            kotlin.math.abs(event.rawY - dragDownY) > dp(12)) {
                            handler.removeCallbacks(longPress)
                        }
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPress)
                    if (draggingId == s.id) {
                        finishDrag(cell)
                        // 拖动结束后恢复父 ScrollView 的正常触摸处理
                        scrollView().requestDisallowInterceptTouchEvent(false)
                        true
                    } else false
                }
                else -> false
            }
        }
    }

    /** 拖动中：把 cell 平移到手指处，并按其中心命中的另一个 cell 实时交换顺序（数据层，松手统一重绘） */
    private fun dragTo(cell: FrameLayout, rawX: Float, rawY: Float) {
        // 用初始屏幕位置计算位移，不含上一帧 translation，避免漂移
        cell.translationX = rawX - dragOriginX - cell.width / 2f
        cell.translationY = rawY - dragOriginY - cell.height / 2f

        val target = cellUnder(rawX, rawY, excludeId = draggingId)
        if (target != null) {
            val cur = savedOrder().toMutableList()
            val from = cur.indexOf(draggingId)
            val to = cur.indexOf(target)
            if (from >= 0 && to >= 0 && from != to) {
                val moved = cur.removeAt(from)
                cur.add(to, moved)
                saveOrder(cur)
            }
        }
    }

    /** 找到手指下另一个单元格的 id（屏幕坐标命中，排除正在拖动的那个） */
    private fun cellUnder(rawX: Float, rawY: Float, excludeId: String?): String? {
        for (i in 0 until grid.childCount) {
            val child = grid.getChildAt(i)
            val id = child.tag as? String ?: continue
            if (id == excludeId) continue
            val loc = IntArray(2)
            child.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX <= loc[0] + child.width &&
                rawY >= loc[1] && rawY <= loc[1] + child.height) {
                return id
            }
        }
        return null
    }

    private fun finishDrag(cell: FrameLayout) {
        draggingId = null
        cell.translationX = 0f
        cell.translationY = 0f
        cell.alpha = 1f
        renderShortcuts()
    }

    private fun toggleEditMode() {
        editing = !editing
        renderShortcuts()
        toast(if (editing) "编辑中：－隐藏、长按拖动排序、点「完成」结束" else "已退出编辑")
    }

    private fun hideShortcut(s: Shortcut) {
        val hidden = hiddenIds()
        hidden.add(s.id)
        saveSet("hidden", hidden)
        toast("已隐藏 ${s.label}，可从「显示已隐藏快捷键」恢复")
        renderShortcuts()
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

    /** 恢复隐藏的快捷键：逐项点选恢复 */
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

    // ---------------- 持久化 ----------------
    /** 顺序：优先读 order；没有则兼容 5.0.0 的置顶 pinned 迁移到最前 */
    private fun savedOrder(): List<String> {
        val raw = sp.getString("order", null)
        val list = if (!raw.isNullOrEmpty()) {
            raw.split(",").filter { it.isNotEmpty() }.toMutableList()
        } else {
            val pinned = sp.getStringSet("pinned", emptySet()) ?: emptySet()
            (pinned.toList() + shortcuts.map { it.id }.filterNot { pinned.contains(it) }).toMutableList()
        }
        // 补齐新增项、剔除已不存在项
        val allIds = shortcuts.map { it.id }
        shortcuts.forEach { if (!list.contains(it.id)) list.add(it.id) }
        list.removeAll { it !in allIds }
        return list
    }

    private fun saveOrder(order: List<String>) {
        sp.edit().putString("order", order.joinToString(",")).apply()
    }

    private fun hiddenIds(): MutableSet<String> =
        sp.getStringSet("hidden", emptySet())?.toMutableSet() ?: mutableSetOf()

    private fun saveSet(key: String, value: Set<String>) {
        sp.edit().putStringSet(key, value).apply()
    }

    private fun applyRoundPadding() {
        val root = findViewById<View>(R.id.shortcuts_root) ?: return
        val padH = (if (settings.roundMode) 34 else 10) * resources.displayMetrics.density
        val padV = (if (settings.roundMode) 44 else 10) * resources.displayMetrics.density
        root.setPadding(padH.toInt(), padV.toInt(), padH.toInt(), padV.toInt())
    }

    // ---------------- 表冠 / 上下键滚动 ----------------
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return try {
            if (event.action == MotionEvent.ACTION_SCROLL) {
                // 5.3.0：拖动排序时吃掉表冠事件，绝不滚动列表
                if (draggingId != null) return true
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
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_STEM_1,
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_STEM_2 -> {
                    // 5.3.0：拖动排序时连按下带抬起一起吃掉，防止上下键/侧键把页面推走
                    if (draggingId != null) return true
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        scrollContent(event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                            event.keyCode == KeyEvent.KEYCODE_STEM_2)
                        return true
                    }
                }
            }
            super.dispatchKeyEvent(event)
        } catch (e: Throwable) {
            Log.w("ShortcutsActivity", "按键滚动失败（已忽略）", e)
            false
        }
    }

    private fun scrollContent(forward: Boolean) {
        // 双保险：即使事件漏进来，拖动中也绝不滚动
        if (draggingId != null) return
        crownScroll?.scroll(scrollView(), forward, 56, resources.displayMetrics.density)
    }

    private fun scrollView(): ScrollView = findViewById(R.id.shortcuts_scroll)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
