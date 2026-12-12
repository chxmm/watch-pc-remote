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
        val sent = hid.typeText(text)
        if (sent == 0) {
            // 一个字符都发不出去：明确告知，且不清空输入框，避免「假发送成功」
            Toast.makeText(this, "仅支持英文 / 数字 / 符号，中文暂无法输入", Toast.LENGTH_LONG).show()
            return
        }
        val skipped = text.length - sent
        Toast.makeText(
            this,
            if (skipped > 0) "已发送 $sent 个字符（跳过 $skipped 个不支持的字符）" else "已发送 $text",
            Toast.LENGTH_SHORT
        ).show()
        editText.text.clear()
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
