package com.watchpcremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * 手表键盘输入：编辑文本后点"发送"，逐字符通过 HID 键盘输入到电脑。
 * 6 条快捷短语可点"编辑"自定义，保存在本地。
 */
class KeyboardActivity : Activity() {

    private lateinit var hid: HidDeviceManager
    private lateinit var editText: EditText
    private lateinit var sp: SharedPreferences
    private var crownScroll: CrownScrollHelper? = null

    /**
     * v4.3.0：标准 HID 键盘只发按键扫描码，无法传输中文/Unicode(网上方案均需主机端输入法、
     * Windows Alt+X/Alt+小键盘，或电脑端常驻转译程序)。故默认短语不再预置中文：
     * 只留第 1 个 "123"，其余 5 个全部为空，由用户点右侧「编辑」自己设置。
     */
    private val defaultPhrases = listOf("123", "", "", "", "", "")
    /** 旧版预置短语：覆盖安装时把这些"用户从未改过"的默认值换成新默认，不误删真实自定义内容 */
    private val legacyPhrases = setOf("你好", "等一下", "好的", "是的", "不对", "1234")
    private val phraseIds = listOf(
        R.id.phrase1, R.id.phrase2, R.id.phrase3,
        R.id.phrase4, R.id.phrase5, R.id.phrase6
    )
    private var phrases: MutableList<String> = defaultPhrases.toMutableList()

    /**
     * 9.2.0 防误触：屏幕/表冠只要还在滑动(含惯性滚动)，就暂不接受快捷短语点击，
     * 等滚动完全停下来再过一小段静默期才允许触发，避免「只是上下滑」误发短语到电脑。
     */
    private var lastScrollTimeMs = 0L
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchSlopPx = 0
    private var touchDragging = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_keyboard)

        hid = HidDeviceManager.get(this)
        // v8.3.0：注册统一由 App 的前台计数管理

        sp = getSharedPreferences("watchpc", Context.MODE_PRIVATE)
        phrases = loadPhrases()
        crownScroll = CrownScrollHelper(this, Settings(this))
        touchSlopPx = ViewConfiguration.get(this).scaledTouchSlop

        // 监听 ScrollView 的滚动(含手指抬起后的惯性滑动)，刷新「最近滚动时间」
        findViewById<ScrollView>(R.id.keyboard_scroll).setOnScrollChangeListener { _, _, _, _, _ ->
            lastScrollTimeMs = System.currentTimeMillis()
        }

        editText = findViewById(R.id.edit_text)
        findViewById<Button>(R.id.btn_send).setOnClickListener { sendText() }
        findViewById<Button>(R.id.btn_clear).setOnClickListener { editText.text.clear() }
        findViewById<Button>(R.id.btn_enter).setOnClickListener {
            if (hid.connected.value) hid.tapKeys(KeyMap.MOD_NONE, KeyMap.ENTER)
            else toastNoConnection()
        }
        findViewById<Button>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<Button>(R.id.btn_edit_phrases).setOnClickListener { showPhraseEditor() }
        findViewById<Button>(R.id.btn_test_keyboard).setOnClickListener { showKeyboardSelfTest() }
        // 4.9.0：快捷键面板入口(音量/播放/常用键)
        findViewById<Button>(R.id.btn_shortcuts).setOnClickListener {
            startActivity(Intent(this, ShortcutsActivity::class.java))
        }

        applyRoundPadding()
        refreshPhrases()
    }

    /**
     * 9.5.0 圆屏模式留白：
     *  - 顶部加大留白，避免输入框第一行(如长 IP)被圆屏顶弧裁掉；
     *  - 左右加大留白，让输入框连自带的下划线一起缩进圆屏安全区：
     *    下划线宽度天然等于输入框宽度，输入框多长横线就多长、左右对齐，不再伸到圆屏左边外；
     *  - 关闭圆屏模式时恢复原来的 10dp，完全保持现状。
     */
    private fun applyRoundPadding() {
        try {
            val root = findViewById<View>(R.id.keyboard_root) ?: return
            val padH = dp(if (Settings(this).roundMode) 28 else 10)
            val padV = dp(if (Settings(this).roundMode) 40 else 10)
            root.setPadding(padH, padV, padH, padV)
        } catch (e: Throwable) {
            Log.w("KeyboardActivity", "应用圆屏留白失败", e)
        }
    }

    private fun loadPhrases(): MutableList<String> =
        MutableList(6) { i ->
            val saved = sp.getString("phrase_$i", null)
            when {
                saved == null -> defaultPhrases[i]
                saved in legacyPhrases -> defaultPhrases[i]  // 旧默认值 → 换成新默认
                else -> saved                                // 用户自己设置的内容一律保留
            }
        }

    private fun savePhrases() {
        val editor = sp.edit()
        phrases.forEachIndexed { i, text -> editor.putString("phrase_$i", text) }
        editor.apply()
    }

    /** 根据短语长度自适应字号：短的放大、长的缩小，配合固定高度保证一行/多行都居中不撑高 */
    private fun phraseTextSizeSp(text: String): Float = when {
        text.length <= 4 -> 12f
        text.length <= 8 -> 10f
        text.length <= 14 -> 9f
        else -> 8f
    }

    /** 9.2.0：滑动中、或刚停下不足 SCROLL_SETTLE_MS 时，一律不触发短语 */
    private fun canTriggerPhrase(): Boolean =
        System.currentTimeMillis() - lastScrollTimeMs >= SCROLL_SETTLE_MS

    private fun refreshPhrases() {
        phraseIds.forEachIndexed { index, id ->
            findViewById<Button>(id)?.apply {
                text = phrases[index]
                isAllCaps = false   // 7.1.0：保留用户输入的大小写，避免设置页小写、外层按钮被主题强制显示成大写
                setTextSize(TypedValue.COMPLEX_UNIT_SP, phraseTextSizeSp(phrases[index]))
                setOnClickListener {
                    // 9.2.0：上下滑/滚动惯性未停时忽略这次点击，避免误触发
                    if (!canTriggerPhrase()) return@setOnClickListener
                    val phrase = phrases[index]
                    if (phrase.isEmpty()) {
                        Toast.makeText(this@KeyboardActivity, "此短语为空，点右侧「编辑」自己设置", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    if (hid.connected.value) {
                        // HID 键盘只能发扫描码，中文短语发不出去；不要静默失败
                        val sent = hid.typeText(phrase)
                        if (sent == 0) {
                            editText.append(phrase)
                            Toast.makeText(
                                this@KeyboardActivity,
                                "「$phrase」含中文，HID 无法发送，已放入输入框",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } else {
                        editText.append(phrase)
                    }
                }
            }
        }
        // 9.5.0：按每行最高的一格统一该行三个按钮高度，保证短文本矮、长文本整行一起拉长且严格对齐
        alignPhraseRows()
    }

    /**
     * 9.5.1 测试版：整行等高，根治「换行后按钮上下浮动 / 对不齐」。
     *
     * 网上对 LinearLayout 同行多行按钮错位的通用解法有两点：
     *  1) 水平 LinearLayout 默认 baselineAligned=true，会把同行按钮「第一行文字基线」强行对齐，
     *     只要有一格文字换行，整行其他格就会被基线一起拉偏（下坠 / 上下浮动）→ XML 已设 baselineAligned=false；
     *  2) 旧版用 row.post 读 measuredHeight 属于异步时序，常读到上一帧的旧高度，导致「修了没效果」。
     *
     * 现在改为：首帧布局后(row.post)按该行真实宽度主动同步 measure 每个按钮，
     * 取该行最大高度后用 minHeight 锁定三个按钮（layout_height 仍为 wrap_content）：
     *  - 短短语行 → 保持 44dp 紧凑高度；
     *  - 有长短语换行的行 → 整行一起等高拉长，任何重新测量都不会把按钮压矮，顶/底边严格齐平。
     *
     * 9.5.1 修复崩溃：上一版用 OnPreDrawListener 且缓存了 ViewTreeObserver 引用，
     * 在回调里 removeOnPreDrawListener 时 observer 已 not alive，抛 IllegalStateException。
     * 这里不再碰 ViewTreeObserver，改用 row.post 等布局完成后同步测量，绝不崩。
     */
    private fun alignPhraseRows() {
        val rows = listOf(
            R.id.phrase_row1 to listOf(R.id.phrase1, R.id.phrase2, R.id.phrase3),
            R.id.phrase_row2 to listOf(R.id.phrase4, R.id.phrase5, R.id.phrase6)
        )
        rows.forEach { (rowId, ids) ->
            val row = findViewById<LinearLayout>(rowId) ?: return@forEach
            row.isBaselineAligned = false
            val btns = ids.mapNotNull { findViewById<Button>(it) }
            if (btns.isEmpty()) return@forEach
            row.post { alignRowNow(row, btns) }
        }
    }

    /** 按行内真实宽度同步测量，再用 minHeight 统一整行高度（不依赖 post 的异步时序） */
    private fun alignRowNow(row: LinearLayout, btns: List<Button>) {
        val baseMin = dp(44)
        val margins = btns.sumOf { b ->
            val lp = b.layoutParams as? LinearLayout.LayoutParams
            (lp?.leftMargin ?: 0) + (lp?.rightMargin ?: 0)
        }
        val btnWidth = ((row.width - margins) / btns.size - 1).coerceAtLeast(dp(40))
        val widthSpec = View.MeasureSpec.makeMeasureSpec(btnWidth, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        // 先回到基准 minHeight，按真实宽度同步测量各自所需高度
        btns.forEach { b ->
            b.minHeight = baseMin
            b.measure(widthSpec, heightSpec)
        }
        val maxH = (btns.maxOfOrNull { it.measuredHeight } ?: return).coerceAtLeast(baseMin)
        btns.forEach { b ->
            if (b.minHeight != maxH) {
                b.minHeight = maxH
                b.requestLayout()
            }
        }
    }

    /** 编辑 6 条快捷短语：弹窗里填，保存后即时生效 */
    private fun showPhraseEditor() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        val inputs = phrases.map { value ->
            EditText(this).apply {
                setText(value)
                textSize = 14f
                inputType = InputType.TYPE_CLASS_TEXT
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.card_bg)
                setPadding(dp(10), dp(6), dp(10), dp(6))
            }.also { et ->
                box.addView(
                    et,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                )
            }
        }

        val scroll = ScrollView(this).apply { addView(box) }

        AlertDialog.Builder(this)
            .setTitle("编辑快捷短语")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                inputs.forEachIndexed { i, et ->
                    phrases[i] = et.text.toString().ifBlank { defaultPhrases[i] }
                }
                savePhrases()
                refreshPhrases()
                Toast.makeText(this, "短语已保存", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun sendText() {
        val text = editText.text.toString()
        if (text.isEmpty()) return
        if (!hid.connected.value) {
            toastNoConnection()
            return
        }
        // v4.2.0：不再按「排队数」就弹「已发送」，等 sendReport 的真实结果回调再给结论
        val queued = hid.typeText(text, onResult = { ok, failed ->
            if (failed > 0) {
                Toast.makeText(
                    this,
                    "有 $failed 个字符发送失败：请在蓝牙设置删除本设备后重新配对",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(this, "已发出 $ok 个字符", Toast.LENGTH_SHORT).show()
            }
        })
        if (queued == 0) {
            // 一个字符都发不出去：明确告知，且不清空输入框，避免「假发送成功」
            Toast.makeText(this, "仅支持英文/数字/符号；HID 协议无法传输中文", Toast.LENGTH_LONG).show()
            return
        }
        val skipped = text.length - queued
        Toast.makeText(
            this,
            if (skipped > 0) "正在发送 $queued 个字符(跳过 $skipped 个不支持的字符)"
            else "正在发送 $queued 个字符",
            Toast.LENGTH_SHORT
        ).show()
        editText.text.clear()
    }

    /** 键盘自检(v4.2.0)：发一个固定字母，并把「主机缓存描述符」的排查引导写进 App */
    private fun showKeyboardSelfTest() {
        if (!hid.connected.value) {
            toastNoConnection()
            return
        }
        hid.typeText("a", onResult = { _, failed ->
            if (failed > 0) {
                Toast.makeText(this, "报告发送失败，请删除设备后重新配对", Toast.LENGTH_LONG).show()
            }
        })

        val tv = TextView(this).apply {
            text = "已尝试发送字母 a，请到目标设备的【输入框】里看结果。\n\n" +
                    "✅ 出现 a：键盘正常，之前多半是没点开输入框、主机没给输入焦点。\n\n" +
                    "❌ 没反应：主机缓存了旧的 HID 描述符。请在电脑/手机的蓝牙设置里【删除本设备】(不是在 App 里点断开)，然后重新配对。\n\n" +
                    "📵 如果连的是【平时和手表配对的那台手机】：它同时承担手表配套连接，会缓存旧的蓝牙服务列表并占用链路，容易鼠标键盘一起失效；换另一台手机或电脑做主机通常就正常。想继续用它，需在手机蓝牙设置里删除本设备重新配对(会断开配套 App，需重新绑定)。\n\n" +
                    "📱 连手机时：先点开一个能输入的文本框，并确认「设置 → 辅助功能 → 物理键盘」已开启；部分机型还要在输入法里打开「硬件键盘支持」。\n\n" +
                    "💡 鼠标能动、键盘没反应，是描述符被主机缓存的典型现象，改动只在重新配对后生效。"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        AlertDialog.Builder(this)
            .setTitle("键盘自检")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun toastNoConnection() {
        Toast.makeText(this, "请先与电脑配对连接", Toast.LENGTH_SHORT).show()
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
            Log.w("KeyboardActivity", "表冠滚动失败(已忽略)", e)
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
            Log.w("KeyboardActivity", "按键滚动失败(已忽略)", e)
            false
        }
    }

    private fun scrollContent(forward: Boolean) {
        // 表冠/上下键滚动同样算「正在滑动」，滚动期间及刚停下时抑制短语误触
        lastScrollTimeMs = System.currentTimeMillis()
        crownScroll?.scroll(findViewById(R.id.keyboard_scroll), forward, Settings(this).crownStepDp, resources.displayMetrics.density)
    }

    /** 9.2.0：捕获手指上下滑手势，只要超过 touch slop 就持续刷新「最近滑动时间」 */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = ev.x
                touchDownY = ev.y
                touchDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!touchDragging &&
                    (abs(ev.x - touchDownX) > touchSlopPx || abs(ev.y - touchDownY) > touchSlopPx)
                ) {
                    touchDragging = true
                }
                if (touchDragging) lastScrollTimeMs = System.currentTimeMillis()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (touchDragging) lastScrollTimeMs = System.currentTimeMillis()
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        // 共享单例，不 release
    }

    companion object {
        /**
         * 9.5.0：从 300ms 缩短到 100ms。
         * 静止点按本身不会刷新 lastScrollTimeMs，本来就是点一下立刻发送；
         * 这 100ms 只用于滤掉「正在拖动/惯性滚动最后一帧」的误触，几乎无感，
         * 兼顾「点一下就发」与「上下滑不误发」。
         */
        private const val SCROLL_SETTLE_MS = 100L
    }
}
