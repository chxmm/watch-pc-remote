package com.watchpcremote

import android.bluetooth.BluetoothHidDevice

/**
 * HID 报告描述符 —— 键盘/鼠标部分沿用 Google 官方 WearMouse 示例，逐字保留（真机验证过）。
 *
 * 5.2.0 调整（解决电脑端音量/多媒体键无反应）：
 *  - 只保留 3 个顶层集合：键盘(Report ID 1) + 鼠标(Report ID 2) + 消费类控制(Report ID 3)。
 *  - 旧版把「电池」「休眠」「音量」各自声明成一个 Usage Page(0x0C)/Usage(0x01) 的
 *    Consumer Control 顶层集合（同一个 Usage 出现 3 次），Windows 的 HID 类驱动是按顶层集合
 *    生成 PDO 的，系统只会把 HID_DEVICE_SYSTEM_CONSUMER 挂到其中一个上，加上旧配对会缓存
 *    旧描述符，导致音量/静音/播放等报告主机根本不解析。
 *  - 现在合并为唯一一个标准 Consumer Control 集合：16 位 Usage 数组（2 字节小端），
 *    Usage/Logical 范围 0..0x3FF，覆盖音量(0xE9/0xEA/0xE2)、播放(0xCD)、切歌(0xB5/0xB6)、
 *    休眠(0x82)、浏览器主页(0x223)、计算器(0x192) 等。这与常见多媒体蓝牙键盘的描述符一致。
 *  - 电池报告从未真正发送过，直接不再声明，避免多出一个空的 Consumer 集合。
 */
object HidDescriptor {
    const val ID_KEYBOARD: Byte = 1
    const val ID_MOUSE: Byte = 2
    // 5.2.0 起 Consumer Control 统一用 Report ID 3（与常见多媒体键盘一致）
    const val ID_CONSUMER: Byte = 3

    /** Consumer Page(0x0C) 的 Sleep 用法，让电脑休眠熄屏（兜底手段，主流程仍用 Win+X→U→S） */
    const val USAGE_SLEEP = 0x82

    val REPORT_DESC = byteArrayOf(
        // ---------- Keyboard ----------
        0x05, 0x01,       // Usage page (Generic Desktop)
        0x09, 0x06,       // Usage (Keyboard)
        0xA1.toByte(), 0x01,       // Collection (Application)
        0x85.toByte(), ID_KEYBOARD,          //   Report ID
        0x05, 0x07,       //   Usage page (Key Codes)
        0x19, 0xE0.toByte(),       //   Usage minimum (224)
        0x29, 0xE7.toByte(),       //   Usage maximum (231)
        0x15, 0x00,       //   Logical minimum (0)
        0x25, 0x01,       //   Logical maximum (1)
        0x75, 0x01,       //   Report size (1)
        0x95.toByte(), 0x08,       //   Report count (8)
        0x81.toByte(), 0x02,       //   Input (Data, Variable, Absolute) ; Modifier byte
        0x75, 0x08,       //   Report size (8)
        0x95.toByte(), 0x01,       //   Report count (1)
        0x81.toByte(), 0x01,       //   Input (Constant)                 ; Reserved byte
        0x75, 0x08,       //   Report size (8)
        0x95.toByte(), 0x06,       //   Report count (6)
        0x15, 0x00,       //   Logical minimum (0)
        0x25, 0x65,       //   Logical maximum (101)
        0x05, 0x07,       //   Usage page (Key Codes)
        0x19, 0x00,       //   Usage minimum (0)
        0x29, 0x65,       //   Usage maximum (101)
        0x81.toByte(), 0x00,       //   Input (Data, Array)              ; Key array (6 keys)
        0xC0.toByte(),              // End Collection

        // ---------- Mouse ----------
        0x05, 0x01,       // Usage Page (Generic Desktop)
        0x09, 0x02,       // Usage (Mouse)
        0xA1.toByte(), 0x01,       // Collection (Application)
        0x85.toByte(), ID_MOUSE,             //   Report ID
        0x09, 0x01,       //   Usage (Pointer)
        0xA1.toByte(), 0x00,       //   Collection (Physical)
        0x05, 0x09,       //     Usage Page (Buttons)
        0x19, 0x01,       //     Usage minimum (1)
        0x29, 0x03,       //     Usage maximum (3)
        0x15, 0x00,       //     Logical minimum (0)
        0x25, 0x01,       //     Logical maximum (1)
        0x75, 0x01,       //     Report size (1)
        0x95.toByte(), 0x03,       //     Report count (3)
        0x81.toByte(), 0x02,       //     Input (Data, Variable, Absolute)
        0x75, 0x05,       //     Report size (5)
        0x95.toByte(), 0x01,       //     Report count (1)
        0x81.toByte(), 0x01,       //     Input (constant)                 ; 5 bit padding
        0x05, 0x01,       //     Usage page (Generic Desktop)
        0x09, 0x30,       //     Usage (X)
        0x09, 0x31,       //     Usage (Y)
        0x09, 0x38,       //     Usage (Wheel)
        0x15, 0x81.toByte(),       //     Logical minimum (-127)
        0x25, 0x7F,       //     Logical maximum (127)
        0x75, 0x08,       //     Report size (8)
        0x95.toByte(), 0x03,       //     Report count (3)
        0x81.toByte(), 0x06,       //     Input (Data, Variable, Relative)
        0xC0.toByte(),              //   End Collection
        0xC0.toByte(),              // End Collection

        // ---------- Consumer Control（音量/静音/播放/切歌/休眠/应用键，唯一一个）----------
        // 16 位 Usage 数组（2 字节小端），标准多媒体键盘写法，Windows / macOS / Linux 通用。
        0x05, 0x0C,       // Usage Page (Consumer)
        0x09, 0x01,       // Usage (Consumer Control)
        0xA1.toByte(), 0x01,       // Collection (Application)
        0x85.toByte(), ID_CONSUMER,          //   Report ID
        0x15, 0x00,       //   Logical minimum (0)
        0x26, 0xFF.toByte(), 0x03, // Logical maximum (1023, 0x03FF)
        0x19, 0x00,       //   Usage minimum (0)
        0x2A, 0xFF.toByte(), 0x03, // Usage maximum (1023)
        0x75, 0x10,       //   Report size (16)
        0x95.toByte(), 0x01,       //   Report count (1)
        0x81.toByte(), 0x00,       //   Input (Data, Array, Absolute) ; 2 字节 usage id
        0xC0.toByte(),              // End Collection
    )

    fun sdpSettings(name: String) = android.bluetooth.BluetoothHidDeviceAppSdpSettings(
        name,
        "Wear OS HID Mouse & Keyboard",
        "WatchPCRemote",
        BluetoothHidDevice.SUBCLASS1_COMBO,
        REPORT_DESC
    )

    fun qosSettings() = android.bluetooth.BluetoothHidDeviceAppQosSettings(
        android.bluetooth.BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
        800, 9, 0, 11250,
        android.bluetooth.BluetoothHidDeviceAppQosSettings.MAX
    )
}
