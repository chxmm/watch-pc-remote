package com.watchpcremote

import android.bluetooth.BluetoothHidDevice

/**
 * HID 报告描述符 —— 来自 Google 官方 WearMouse 示例，经过真机验证。
 * 描述符写错会导致电脑无法识别设备，因此这里逐字保留官方字节序列。
 * 复合设备：键盘(Report ID 1) + 鼠标(Report ID 2) + 电池(Report ID 32)。
 */
object HidDescriptor {
    const val ID_KEYBOARD: Byte = 1
    const val ID_MOUSE: Byte = 2
    const val ID_BATTERY: Byte = 32
    // 2.3.0 新增：Consumer Control「Sleep」按钮，用于让电脑休眠熄屏（独立报告，不影响键鼠）
    const val ID_SLEEP: Byte = 33
    // 4.9.0 新增：Consumer Control 16 位 usage（音量/静音/播放/切歌等），独立报告 ID，不影响键鼠
    const val ID_CONSUMER: Byte = 34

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

        // ---------- Battery ----------
        0x05, 0x0C,       // Usage page (Consumer)
        0x09, 0x01,       // Usage (Consumer Control)
        0xA1.toByte(), 0x01,       // Collection (Application)
        0x85.toByte(), ID_BATTERY,           //   Report ID
        0x05, 0x01,       //   Usage page (Generic Desktop)
        0x09, 0x06,       //   Usage (Keyboard)
        0xA1.toByte(), 0x02,       //   Collection (Logical)
        0x05, 0x06,       //     Usage page (Generic Device Controls)
        0x09, 0x20,       //     Usage (Battery Strength)
        0x15, 0x00,       //     Logical minimum (0)
        0x26, 0xFF.toByte(), 0x00, // Logical maximum (255)
        0x75, 0x08,       //     Report size (8)
        0x95.toByte(), 0x01,       //     Report count (1)
        0x81.toByte(), 0x02,       //     Input (Data, Variable, Absolute)
        0xC0.toByte(),              //   End Collection
        0xC0.toByte(),              // End Collection

        // ---------- Consumer Control: Sleep（让电脑休眠熄屏）----------
        // 独立 Application Collection + 独立 Report ID，追加在末尾，前面键鼠字节一字未改
        0x05, 0x0C,       // Usage Page (Consumer)
        0x09, 0x01,       // Usage (Consumer Control)
        0xA1.toByte(), 0x01,       // Collection (Application)
        0x85.toByte(), ID_SLEEP,             //   Report ID
        0x09, 0x82.toByte(),       //   Usage (Sleep)
        0x15, 0x00,       //   Logical minimum (0)
        0x25, 0x01,       //   Logical maximum (1)
        0x75, 0x01,       //   Report size (1)
        0x95.toByte(), 0x01,       //   Report count (1)
        0x81.toByte(), 0x02,       //   Input (Data, Variable, Absolute)
        0x75, 0x07,       //   Report size (7)
        0x95.toByte(), 0x01,       //   Report count (1)
        0x81.toByte(), 0x01,       //   Input (Constant) ; padding
        0xC0.toByte(),              // End Collection

        // ---------- Consumer Control: 音量/静音/播放/切歌等（4.9.0 追加）----------
        // 16 位 Usage ID 数组，覆盖音量(0xE9/0xEA/0xE2)、播放(0xCD)、切歌(0xB5/0xB6)等。
        // 独立 Application Collection + 独立 Report ID，追加在末尾，前面键鼠/电池/休眠字节一字未改。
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
