package com.watchpcremote

/**
 * HID 键盘扫描码（Usage ID）。来自 USB HID Usage Tables / Google 官方示例。
 * 键名与需求对应：刷短视频用 UP/DOWN，一键锁屏用 Win+L。
 */
object KeyMap {
    // 修饰键位掩码
    const val MOD_NONE = 0
    const val MOD_LCTRL = 1 shl 0
    const val MOD_LSHIFT = 1 shl 1
    const val MOD_LALT = 1 shl 2
    const val MOD_LGUI = 1 shl 3      // Windows / Command 键
    const val MOD_RCTRL = 1 shl 4
    const val MOD_RSHIFT = 1 shl 5
    const val MOD_RALT = 1 shl 6
    const val MOD_RGUI = 1 shl 7

    // 特殊键
    const val ENTER = 0x28
    const val ESC = 0x29
    const val BACKSPACE = 0x2A
    const val TAB = 0x2B
    const val SPACE = 0x2C
    const val MINUS = 0x2D
    const val EQUAL = 0x2E
    const val LEFT_BRACKET = 0x2F
    const val RIGHT_BRACKET = 0x30
    const val BACKSLASH = 0x31
    const val SEMICOLON = 0x33
    const val QUOTE = 0x34
    const val GRAVE = 0x35
    const val COMMA = 0x36
    const val PERIOD = 0x37
    const val SLASH = 0x38
    const val CAPS_LOCK = 0x39

    const val F1 = 0x3A
    const val F2 = 0x3B
    const val F3 = 0x3C
    const val F4 = 0x3D
    const val F5 = 0x3E
    const val F6 = 0x3F
    const val F7 = 0x40
    const val F8 = 0x41
    const val F9 = 0x42
    const val F10 = 0x43
    const val F11 = 0x44
    const val F12 = 0x45

    const val INSERT = 0x49
    const val HOME = 0x4A
    const val PAGE_UP = 0x4B
    const val DELETE = 0x4C
    const val END = 0x4D
    const val PAGE_DOWN = 0x4E
    const val RIGHT = 0x4F
    const val LEFT = 0x50
    const val DOWN = 0x51
    const val UP = 0x52

    // 刷视频翻页用的 W / S 键（HID Usage ID，与下方 lowerMap 中 w/s 一致）
    const val W = 0x1A
    const val S = 0x16

    // 睡眠快捷键序列 Win+X → U → S 用到的键（与 lowerMap 一致）
    const val X = 0x1B
    const val U = 0x18

    // 媒体 / 消费者控制 —— 以下均为 HID Consumer Page(0x0C) 的标准 Usage ID，
    // 4.9.0 起通过 HidDeviceManager.sendConsumer() 发送，电脑端免装软件即可识别。
    const val VOL_UP = 0xE9
    const val VOL_DOWN = 0xEA
    const val MUTE = 0xE2
    const val PLAY_PAUSE = 0xCD
    const val NEXT_TRACK = 0xB5
    const val PREV_TRACK = 0xB6
    const val STOP_TRACK = 0xB7
    const val FAST_FORWARD = 0xB3
    const val REWIND = 0xB4
    const val BROWSER_HOME = 0x223
    const val CALCULATOR = 0x192
    const val EMAIL = 0x18A
    const val SEARCH = 0x221

    private val lowerMap = mapOf(
        'a' to 0x04, 'b' to 0x05, 'c' to 0x06, 'd' to 0x07, 'e' to 0x08,
        'f' to 0x09, 'g' to 0x0A, 'h' to 0x0B, 'i' to 0x0C, 'j' to 0x0D,
        'k' to 0x0E, 'l' to 0x0F, 'm' to 0x10, 'n' to 0x11, 'o' to 0x12,
        'p' to 0x13, 'q' to 0x14, 'r' to 0x15, 's' to 0x16, 't' to 0x17,
        'u' to 0x18, 'v' to 0x19, 'w' to 0x1A, 'x' to 0x1B, 'y' to 0x1C, 'z' to 0x1D,
        '1' to 0x1E, '2' to 0x1F, '3' to 0x20, '4' to 0x21, '5' to 0x22,
        '6' to 0x23, '7' to 0x24, '8' to 0x25, '9' to 0x26, '0' to 0x27,
        ' ' to SPACE, '-' to MINUS, '=' to EQUAL, '[' to LEFT_BRACKET, ']' to RIGHT_BRACKET,
        '\\' to BACKSLASH, ';' to SEMICOLON, '\'' to QUOTE, '`' to GRAVE,
        ',' to COMMA, '.' to PERIOD, '/' to SLASH
    )

    /** 返回 (modifier, usageId)。需要 Shift 的字符自动加左 Shift。 */
    fun fromChar(c: Char): Pair<Int, Int>? {
        lowerMap[c.lowercaseChar()]?.let { return MOD_NONE to it }
        // 大写字母
        if (c in 'A'..'Z') return MOD_LSHIFT to (lowerMap[c.lowercaseChar()] ?: return null)
        // 需要 Shift 的符号
        val shiftSymbols = mapOf(
            '!' to 0x1E, '@' to 0x1F, '#' to 0x20, '$' to 0x21, '%' to 0x22,
            '^' to 0x23, '&' to 0x24, '*' to 0x25, '(' to 0x26, ')' to 0x27,
            '_' to MINUS, '+' to EQUAL, '{' to LEFT_BRACKET, '}' to RIGHT_BRACKET,
            '|' to BACKSLASH, ':' to SEMICOLON, '"' to QUOTE, '~' to GRAVE,
            '<' to COMMA, '>' to PERIOD, '?' to SLASH
        )
        shiftSymbols[c]?.let { return MOD_LSHIFT to it }
        if (c == '\n') return MOD_NONE to ENTER
        if (c == '\t') return MOD_NONE to TAB
        return null
    }
}
