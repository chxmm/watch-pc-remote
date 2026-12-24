package com.watchpcremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 5.3.0 快捷键面板：音量 / 静音 / 多媒体播放 / 常用系统快捷键。
 *
 * 交互(5.1.0 重构，5.3.0 修复对齐与拖动)：
 *  - 普通模式：点一下=发送一次；6.5.0 起长按=连续发送(每 180ms 一次)，不再自动进入编辑；
 *    编辑只能点底部「编辑 / 完成」按钮进入。
 *  - 编辑模式：每个快捷键右上角出现「－」，点它直接隐藏；长按拖动可调整位置；
 *    底部「编辑」变「完成」退出编辑。
 *  - 底部仅两个等宽按钮：左「编辑 / 完成」，右「显示已隐藏(长按重置)」；
 *    6.2.0 起右侧按钮内两行排版(第二行小字「(长按重置)」)，没有隐藏快捷键时隐藏该按钮。
 *  - 5.3.0：拖动排序期间彻底禁止表冠 / 上下键 / 触摸引发的页面滚动，并停掉残留平滑滚动。
 *
 * 发送分两类：
 *  - Consumer 类走 sendConsumer()(音量、播放、切歌等，电脑端免装软件)；
 *  - 键盘类走 tapKeys()(锁屏、刷新、显示桌面等组合键)。
 *
 * 顺序、隐藏状态用 SharedPreferences 持久化(key=order / hidden)，整页支持表冠/上下键滚动。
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
    private val vibrator: Vibrator? by lazy {
        try { getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator } catch (e: Throwable) { null }
    }
    private lateinit var sp: SharedPreferences
    private var crownScroll: CrownScrollHelper? = null
    private lateinit var grid: GridLayout
    private lateinit var btnRestore: Button
    private lateinit var btnEdit: Button

    private val handler = Handler(Looper.getMainLooper())
    private var editing = false

    // ===== 5.5.0 拖拽状态(重写)=====
    // 关键修复：旧版在 GridLayout 子视图上调 bringToFront()，会把该子视图移到 child 列表末尾，
    // 从而改变它在 GridLayout 中的行列位置——表现就是「只有最后一个能拖，其他一拖就跳位」。
    // 新方案：由 Activity 的 dispatchTouchEvent 统一处理拖动，用 translationZ 提升视觉层级，
    // 绝不动 child 索引；命中目标后直接改数据顺序并实时重绘，让其他格子自动让位。
    private var draggingId: String? = null
    private var touchCellId: String? = null   // 当前按下落在哪个格子上
    private var touchMinusId: String? = null  // 6.4.0：当前按下是否落在编辑模式的红色「－」上
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchMoved = false
    private val longPress = Runnable { onLongPressFired() }
    // 6.5.0：普通模式长按 = 连续发送(每 REPEAT_INTERVAL_MS 一次)，不再自动进编辑
    private val repeatPress = Runnable { repeatTick() }
    private var repeatSending = false

    /** 连续发送一次并排下一次；放在函数里避免 Runnable 初始化时自我引用导致类型递归 */
    private fun repeatTick() {
        val id = touchCellId ?: return
        val s = shortcuts.find { it.id == id } ?: return
        repeatSending = true
        sendShortcut(s, silent = true)
        handler.postDelayed(repeatPress, REPEAT_INTERVAL_MS)
    }
    private var dragHoverId: String? = null   // 当前悬停覆盖的目标格子(避免重复重绘)
    // 7.1.0：拖动到屏幕边缘自动滚动
    private var lastDragX = 0f
    private var lastDragY = 0f
    private val autoScroll = Runnable { autoScrollTick() }

    companion object {
        private const val REPEAT_INTERVAL_MS = 180L   // 连续发送间隔
        private const val AUTO_SCROLL_INTERVAL_MS = 30L
    }

    // 内置快捷键清单(id 顺序即默认显示顺序)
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
        // v8.3.0：注册统一由 App 的前台计数管理
        settings = Settings(this)
        sp = getSharedPreferences("shortcuts", Context.MODE_PRIVATE)
        crownScroll = CrownScrollHelper(this, settings)

        grid = findViewById(R.id.shortcuts_grid)
        btnRestore = findViewById(R.id.btn_restore_hidden)
        btnEdit = findViewById(R.id.btn_edit_shortcuts)
        btnRestore.setOnClickListener { showRestoreHidden() }
        // 长按「显示已隐藏」恢复默认排序与显示状态(6.2.0 取消独立「重置」按钮)
        btnRestore.setOnLongClickListener { resetToDefault(); true }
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
            // UNDEFINED(Integer.MIN_VALUE)= 不指定行列；不能用 -1(会被当成非法起始索引引发布局崩溃)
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
            // 6.4.0：不再依赖 TextView 自己的 OnClickListener(会被网格统一触摸分发干扰)，
            // 改为打 tag 后在 dispatchTouchEvent 的 ACTION_UP 里直接判定并隐藏
            if (editing) {
                val minus = TextView(this).apply {
                    tag = "minus:${s.id}"
                    text = "－"
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setBackgroundColor(Color.parseColor("#D64545"))
                    contentDescription = "隐藏 ${s.label}"
                }
                cell.addView(minus, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.END).apply {
                    setMargins(0, dp(2), dp(2), 0)
                })
            }
            grid.addView(cell, lp)
        }

        val hiddenCount = shortcuts.count { it.id in hiddenIds() }
        // 6.4.0：底部固定两个等宽按钮，右侧始终显示(即使 0 个隐藏也显示「显示已隐藏 0」)
        btnRestore.visibility = View.VISIBLE
        val sb = SpannableStringBuilder("显示已隐藏 $hiddenCount\n")
        val start = sb.length
        sb.append("(长按重置)")
        sb.setSpan(RelativeSizeSpan(0.75f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        btnRestore.text = sb
        btnEdit.text = if (editing) "完成" else "编辑"
    }

    /**
     * 5.5.0：按钮只保留「点击发送」。长按与拖动统一在 Activity 级 dispatchTouchEvent 处理，
     * 这样无论哪个格子都能被拖动，也不会因重建视图丢失长按回调。
     */
    private fun attachCellTouch(cell: FrameLayout, btn: Button, s: Shortcut) {
        btn.setOnClickListener {
            if (editing || draggingId != null) return@setOnClickListener  // 编辑/拖动中不发送
            sendShortcut(s)
        }
    }

    // ===== 统一触摸分发：长按进编辑 / 编辑模式长按拖动 =====

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // 只接管落在快捷键网格区域内的触摸，其余(按钮、空白)交给系统默认处理
        val inGrid = isInsideGrid(event.rawX, event.rawY)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handler.removeCallbacks(longPress)
                handler.removeCallbacks(repeatPress)
                repeatSending = false
                touchMoved = false
                dragHoverId = null
                touchMinusId = null
                if (inGrid) {
                    touchCellId = cellIdUnder(event.rawX, event.rawY)
                    // 6.4.0：按在红色「－」上时不启动长按拖动，改为抬手时直接隐藏
                    touchMinusId = minusIdUnder(event.rawX, event.rawY)
                    touchDownX = event.rawX
                    touchDownY = event.rawY
                    if (touchCellId != null && touchMinusId == null) {
                        if (editing) {
                            // 编辑模式：长按拖动排序
                            handler.postDelayed(longPress, 320L)
                        } else {
                            // 6.5.0 普通模式：长按连续发送，编辑只能点底部「编辑」进入
                            handler.postDelayed(repeatPress, 320L)
                        }
                    }
                } else {
                    touchCellId = null
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (draggingId != null) {
                    // 拖动中：紧跟手指 + 实时让位；彻底禁止父 ScrollView 抢触摸
                    scrollView().requestDisallowInterceptTouchEvent(true)
                    lastDragX = event.rawX
                    lastDragY = event.rawY
                    dragTo(event.rawX, event.rawY)
                    return true
                }
                if (touchCellId != null && !touchMoved) {
                    if (kotlin.math.abs(event.rawX - touchDownX) > dp(10) ||
                        kotlin.math.abs(event.rawY - touchDownY) > dp(10)) {
                        touchMoved = true
                        handler.removeCallbacks(longPress)  // 移动过大：当作滚动，取消长按
                        handler.removeCallbacks(repeatPress) // 6.5.0：同时停止连续发送
                        repeatSending = false
                    } else {
                        // 未超阈值的微小移动：跟随更新，拖动开始时贴住手指不跳变
                        touchDownX = event.rawX
                        touchDownY = event.rawY
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                handler.removeCallbacks(repeatPress)
                if (draggingId != null) {
                    handler.removeCallbacks(autoScroll)
                    finishDrag()
                    scrollView().requestDisallowInterceptTouchEvent(false)
                    touchMinusId = null
                    touchCellId = null
                    repeatSending = false
                    return true
                }
                // 6.5.0：长按连续发送时，抬手那一下不要再触发一次普通点击(避免多发一次)
                val wasRepeating = repeatSending
                repeatSending = false
                if (event.actionMasked == MotionEvent.ACTION_UP && wasRepeating) {
                    touchMinusId = null
                    touchCellId = null
                    return true
                }
                // 6.4.0：红色「－」由这里直接处理，绕开网格长按/拖动分发导致的点击丢失
                val minusId = touchMinusId
                if (event.actionMasked == MotionEvent.ACTION_UP && minusId != null && !touchMoved) {
                    touchMinusId = null
                    touchCellId = null
                    shortcuts.find { it.id == minusId }?.let { hideShortcut(it) }
                    return true
                }
                touchMinusId = null
                touchCellId = null
            }
        }
        return super.dispatchTouchEvent(event)
    }

    /** 320ms 长按到点：仅编辑模式下开始拖动；普通模式长按已改为连续发送，不再进入编辑 */
    private fun onLongPressFired() {
        if (!editing) return
        val id = touchCellId ?: return
        startDrag(id)
    }

    private fun startDrag(id: String) {
        crownScroll?.stop()
        scrollView().requestDisallowInterceptTouchEvent(true)
        draggingId = id
        dragHoverId = id
        val cell = cellById(id) ?: return
        // 5.5.0：用 translationZ 提升层级，绝不用 bringToFront(后者会打乱 GridLayout 位置)
        cell.translationZ = 1000f
        cell.alpha = 0.88f
        lastDragX = touchDownX
        lastDragY = touchDownY
        handler.removeCallbacks(autoScroll)
        handler.postDelayed(autoScroll, AUTO_SCROLL_INTERVAL_MS)
        moveDragCell(touchDownX, touchDownY)
    }

    /**
     * 7.1.0：长按拖动到屏幕顶部/底部边缘时自动滚动页面，
     * 解决「想把按钮拖到最上面，但页面不往上走」的问题。
     * 跟随手指位置周期性滚动 ScrollView，并在滚动后继续做命中让位。
     */
    private fun autoScrollTick() {
        if (draggingId == null) return
        val sv = scrollView()
        // 7.8.0：热区改为「相对 ScrollView 可见高度的比例」，不再用固定 dp。
        // 圆屏上 getGlobalVisibleRect 的矩形顶/底与实际可达触摸区有偏差，固定 72dp 热区
        // 在部分密度下手指够不到 → 上滚永远不触发，表现就是「拖到上面不会往上走」。
        val loc = IntArray(2)
        sv.getLocationOnScreen(loc)
        val viewTop = loc[1].toFloat()
        val viewBottom = viewTop + sv.height
        val edge = (sv.height * 0.30f).coerceIn(dp(56).toFloat(), dp(150).toFloat())
        val maxStep = dp(16)
        var dy = 0
        if (lastDragY < viewTop + edge) {
            // 顶部热区：内容下移、露出上方格子(scrollY 减小)
            if (sv.scrollY > 0) {
                val strength = ((viewTop + edge - lastDragY) / edge).coerceIn(0f, 1f)
                dy = -(maxStep * strength).toInt()
                if (dy > -1) dy = -1
            }
        } else if (lastDragY > viewBottom - edge) {
            // 底部热区：内容上移、露出下方格子(scrollY 增大)
            if (sv.canScrollVertically(1)) {
                val strength = ((lastDragY - (viewBottom - edge)) / edge).coerceIn(0f, 1f)
                dy = (maxStep * strength).toInt()
                if (dy < 1) dy = 1
            }
        }
        if (dy != 0) {
            sv.scrollBy(0, dy)
            // 滚动后按手指当前位置继续做命中让位，按钮才会跟着往上挪
            dragTo(lastDragX, lastDragY)
        }
        handler.postDelayed(autoScroll, AUTO_SCROLL_INTERVAL_MS)
    }

    /**
     * 拖动中：把被拖格子平移到手指处，并按命中目标实时交换重绘。
     * 6.0.0 起改为「网格方向约束」：
     *  - 上下拖 → 仅在同列内上下交换，绝不动另一列；
     *  - 左右拖 → 仅交换同一行的左右两个；
     *  - 斜向拖 → 按主移动方向取同列(上下)或同行(左右)的目标，不跨列串联。
     * 采用「两两交换」而非整体插入，避免右边一列跟着顺移。
     */
    private fun dragTo(rawX: Float, rawY: Float) {
        moveDragCell(rawX, rawY)
        val id = draggingId ?: return
        val target = cellIdUnder(rawX, rawY, excludeId = id) ?: return
        val vis = orderedVisible().map { it.id }
        val from = vis.indexOf(id)
        val to = vis.indexOf(target)
        if (from < 0 || to < 0 || from == to) return
        val fromRow = from / 2
        val fromCol = from % 2
        val toRow = to / 2
        val toCol = to % 2
        // 计算真正要交换的目标索引：同列→to；同行→to；斜向→按主方向取同列/同行
        val swapIdx = when {
            fromCol == toCol -> to                       // 同列上下
            fromRow == toRow -> to                       // 同行左右
            kotlin.math.abs(rawY - touchDownY) >= kotlin.math.abs(rawX - touchDownX) -> {
                val idx = toRow * 2 + fromCol            // 纵向为主：取目标行、原列
                if (idx in vis.indices) idx else -1
            }
            else -> {
                val idx = fromRow * 2 + toCol            // 横向为主：取原行、目标列
                if (idx in vis.indices) idx else -1
            }
        }
        if (swapIdx < 0 || swapIdx >= vis.size || swapIdx == from) return
        val otherId = vis[swapIdx]
        // 7.1.0：用「实际要交换的目标」去重，而不是手指命中的格子。
        // 斜向拖动时 otherId≠target，旧代码记 target 导致下一个格子被误判为重复而不再让位。
        if (otherId == dragHoverId) return
        dragHoverId = otherId
        val cur = savedOrder().toMutableList()
        val a = cur.indexOf(id)
        val b = cur.indexOf(otherId)
        if (a >= 0 && b >= 0 && a != b) {
            cur[a] = otherId
            cur[b] = id
            saveOrder(cur)
            renderShortcuts()
            // 重绘后重新找到被拖格子，恢复悬浮状态并贴住手指
            cellById(id)?.apply {
                translationZ = 1000f
                alpha = 0.88f
            }
            moveDragCell(rawX, rawY)
        }
    }

    /** 把被拖格子平移到手指处(居中于手指) */
    private fun moveDragCell(rawX: Float, rawY: Float) {
        val id = draggingId ?: return
        val cell = cellById(id) ?: return
        val loc = IntArray(2)
        cell.getLocationOnScreen(loc)
        // loc 已包含上一次 translation，用增量方式计算，避免逐帧累加漂移
        cell.translationX += rawX - (loc[0] + cell.width / 2f)
        cell.translationY += rawY - (loc[1] + cell.height / 2f)
    }

    private fun finishDrag() {
        draggingId = null
        dragHoverId = null
        renderShortcuts()   // 清掉 translation 并落定最终顺序
    }

    /** 6.4.0：找到手指下编辑模式的红色「－」对应的快捷键 id(屏幕坐标命中) */
    private fun minusIdUnder(rawX: Float, rawY: Float): String? {
        for (i in 0 until grid.childCount) {
            val group = grid.getChildAt(i) as? ViewGroup ?: continue
            for (j in 0 until group.childCount) {
                val child = group.getChildAt(j) ?: continue
                val tag = child.tag as? String ?: continue
                if (!tag.startsWith("minus:")) continue
                val loc = IntArray(2)
                child.getLocationOnScreen(loc)
                if (rawX >= loc[0] && rawX <= loc[0] + child.width &&
                    rawY >= loc[1] && rawY <= loc[1] + child.height) {
                    return tag.removePrefix("minus:")
                }
            }
        }
        return null
    }

    private fun cellById(id: String): View? = (0 until grid.childCount)
        .map { grid.getChildAt(it) }
        .firstOrNull { (it.tag as? String) == id }

    private fun isInsideGrid(rawX: Float, rawY: Float): Boolean {
        val loc = IntArray(2)
        grid.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX <= loc[0] + grid.width &&
               rawY >= loc[1] && rawY <= loc[1] + grid.height
    }

    /**
     * 找到手指下另一个格子的 id(屏幕坐标命中，排除正在拖动的那个)。
     * 7.8.0：往上拖时手指常落在两个格子间隙或圆屏边缘的空白区，旧版只做「矩形精确命中」，
     * 一旦没正好压在格子上就返回 null，dragTo 直接放弃 → 表现就是「往下能换、往上不走」。
     * 现在增加「最近格子」回退：精确命中优先，否则返回手指附近(约 1.3 个格子内)最近的格子。
     */
    private fun cellIdUnder(rawX: Float, rawY: Float, excludeId: String? = null): String? {
        var nearestId: String? = null
        var nearestDistSq = Float.MAX_VALUE
        var cellW = 1
        var cellH = 1
        for (i in 0 until grid.childCount) {
            val child = grid.getChildAt(i)
            val id = child.tag as? String ?: continue
            if (id == excludeId) continue
            val loc = IntArray(2)
            child.getLocationOnScreen(loc)
            cellW = child.width
            cellH = child.height
            if (rawX >= loc[0] && rawX <= loc[0] + child.width &&
                rawY >= loc[1] && rawY <= loc[1] + child.height) {
                return id
            }
            val cx = loc[0] + child.width / 2f
            val cy = loc[1] + child.height / 2f
            val dx = rawX - cx
            val dy = rawY - cy
            val d = dx * dx + dy * dy
            if (d < nearestDistSq) {
                nearestDistSq = d
                nearestId = id
            }
        }
        val cellSize = if (cellW > cellH) cellW else cellH
        val limit = cellSize * 1.3f
        return if (nearestId != null && nearestDistSq <= limit * limit) nearestId else null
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

    /** 发送一个快捷键：Consumer 或键盘组合；silent=连续发送时不弹 Toast 以免刷屏 */
    private fun sendShortcut(s: Shortcut, silent: Boolean = false) {
        if (!hid.connected.value) {
            if (!silent) toast("请先与电脑配对连接")
            return
        }
        val ok = if (s.kind == 0) {
            hid.sendConsumer(s.code)
        } else {
            if (s.keys.isNotEmpty()) hid.tapKeys(s.modifier, *s.keys)
            else hid.tapKeys(s.modifier, s.code)
            true
        }
        if (!silent) toast(if (ok || s.kind == 1) "已发送：${s.label}" else "发送失败，请删除设备后重新配对")
        // 6.6.0：点一下震一下；长按连续发送时每发一次震一下(180ms 间隔，形成「当、当、当」的节奏)
        // 时长跟随设置里的震动强度，选「关闭」时不震
        if (ok || s.kind == 1) feedback(settings.vibrationMs)
    }

    private fun feedback(ms: Long) {
        if (ms <= 0L) return
        try {
            val v = vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(ms)
            }
        } catch (e: Throwable) { }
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

    /**
     * 5.5.0：长按「显示已隐藏」恢复出厂默认——顺序回到内置清单顺序、所有快捷键重新显示。
     * 用确认弹窗避免误触，清空 order / pinned / hidden 三个持久化键。
     */
    private fun resetToDefault() {
        try {
            // 7.1.0：确认框顶部增加「显示已隐藏」按钮，长按重置进来即能直接恢复隐藏项
            val pad = dp(20)
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, dp(8), pad, 0)
            }
            val btnShowHidden = Button(this).apply {
                text = "显示已隐藏"
                isAllCaps = false
                textSize = 13f
            }
            val message = TextView(this).apply {
                text = "把所有快捷键恢复到最初的默认顺序，并重新显示所有已隐藏的快捷键？"
                textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(0, dp(14), 0, 0)
            }
            box.addView(btnShowHidden, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            box.addView(message, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val dlg = AlertDialog.Builder(this)
                .setTitle("恢复默认布局")
                .setView(box)
                .setPositiveButton("恢复默认") { _, _ ->
                    sp.edit()
                        .remove("order")
                        .remove("pinned")
                        .remove("hidden")
                        .apply()
                    editing = false
                    renderShortcuts()
                    toast("已恢复默认顺序与显示")
                }
                .setNegativeButton("取消", null)
                .show()
            btnShowHidden.setOnClickListener {
                dlg.dismiss()
                showRestoreHidden()
            }
        } catch (e: Throwable) {
            Log.w("ShortcutsActivity", "恢复默认失败", e)
        }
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
            Log.w("ShortcutsActivity", "表冠滚动失败(已忽略)", e)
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
            Log.w("ShortcutsActivity", "按键滚动失败(已忽略)", e)
            false
        }
    }

    private fun scrollContent(forward: Boolean) {
        // 双保险：即使事件漏进来，拖动中也绝不滚动
        if (draggingId != null) return
        crownScroll?.scroll(scrollView(), forward, settings.crownStepDp, resources.displayMetrics.density)
    }

    private fun scrollView(): ScrollView = findViewById(R.id.shortcuts_scroll)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
