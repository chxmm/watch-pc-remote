package com.watchpcremote

/**
 * 版本信息集中管理。
 *
 * 版本号遵循 x.y.0 格式；另外按用户要求增加一个"建立版本（Build）"序号：
 * 从第一个版本开始数，每发一版 +1，从 1 写起。
 * 历史：1.0.0=1, 1.1.0=2 ... 2.14.0=25, 3.0.0=26, 3.1.0=27, 3.2.0=28, 3.3.0=29, 3.4.0=30, 3.5.0=31, 3.6.0=32, 3.7.0=33, 3.8.0=34, 3.9.0=35, 4.0.0=36, 4.1.0=37, 4.2.0=38, 4.3.0=39, 4.4.0=40, 4.5.0=41, 4.6.0=42, 4.7.0=43, 4.8.0=44, 4.9.0=45, 5.0.0=46, 5.1.0=47, 5.2.0=48, 5.3.0=49, 5.4.0=50，因此 5.5.0 = Build 51。
 */
object AppInfo {
    const val VERSION_NAME = "5.5.0"
    const val VERSION_CODE = 5050
    const val BUILD = 51

    /** 用于界面显示：v5.5.0（Build 51） */
    fun display(realVersion: String? = null): String =
        "v${realVersion ?: VERSION_NAME}（Build $BUILD）"
}
