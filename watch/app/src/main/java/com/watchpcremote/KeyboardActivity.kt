package com.watchpcremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 手表键盘输入：编辑文本后点"发送"，逐字符通过 HID 键盘输入到电脑。
 * 6 条快捷短语可点"编辑"自定义，保存在本地。
 */
class KeyboardActivity : Activity() {

    private lateinit var hid: HidDeviceManager
    private lateinit var editText: EditText
    private lateinit var sp: SharedPreferences

    private val defaultPhrases = listOf("你好", "等一下", "好的", "是的", "不对", "1234")
    private val phraseIds = listOf(
        R.id.phrase1, R.id.phrase2, R.id.phrase3,
        R.id.phrase4, R.id.phrase5, R.id.phrase6
    )
    private var phrases: MutableList<String> = defaultPhrases.toMutableList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_keyboard)

        hid = HidDeviceManager.get(this)
        hid.init()

        sp = getSharedPreferences("watchpc", Context.MODE_PRIVATE)
        phrases = loadPhrases()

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

        refreshPhrases()
    }

    private fun loadPhrases(): MutableList<String> =
        MutableList(6) { i -> sp.getString("phrase_$i", null) ?: defaultPhrases[i] }

    private fun savePhrases() {
        val editor = sp.edit()
        phrases.forEachIndexed { i, text -> editor.putString("phrase_$i", text) }
        editor.apply()
    }

    private fun refreshPhrases() {
        phraseIds.forEachIndexed { index, id ->
            findViewById<Button>(id)?.apply {
                text = phrases[index]
                setOnClickListener {
                    val phrase = phrases[index]
                    if (hid.connected.value) {
                        // HID 键盘只能发扫描码，中文短语发不出去；不要静默失败
                        val sent = hid.typeText(phrase)
                        if (sent == 0) {
                            editText.append(phrase)
                            Toast.makeText(
                                this@KeyboardActivity,
                                "「$phrase」含中文，暂无法直接输入，已放入输入框",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } else {
                        editText.append(phrase)
                    }
                }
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
            Toast.makeText(this, "仅支持英文 / 数字 / 符号，中文暂无法输入", Toast.LENGTH_LONG).show()
            return
        }
        val skipped = text.length - queued
        Toast.makeText(
            this,
            if (skipped > 0) "正在发送 $queued 个字符（跳过 $skipped 个不支持的字符）"
            else "正在发送 $queued 个字符",
            Toast.LENGTH_SHORT
        ).show()
        editText.text.clear()
    }

    /** 键盘自检（v4.2.0）：发一个固定字母，并把「主机缓存描述符」的排查引导写进 App */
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
                    "❌ 没反应：主机缓存了旧的 HID 描述符。请在电脑/手机的蓝牙设置里【删除本设备】（不是在 App 里点断开），然后重新配对。\n\n" +
                    "📵 如果连的是【平时和手表配对的那台手机】：它同时承担手表配套连接，会缓存旧的蓝牙服务列表并占用链路，容易鼠标键盘一起失效；换另一台手机或电脑做主机通常就正常。想继续用它，需在手机蓝牙设置里删除本设备重新配对（会断开配套 App，需重新绑定）。\n\n" +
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

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        // 共享单例，不 release
    }
}
