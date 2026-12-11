# HID 数据与报告说明（v1）

本项目采用 **蓝牙 HID（Human Interface Device）** 协议，手表是 HID 设备，电脑是 HID 主机。
电脑端**无需安装任何软件**，直接使用系统自带的蓝牙栈。

## 为什么用 HID
- 兼容性最好：Windows / macOS / Linux / ChromeOS / Android TV 原生支持
- 零电脑端软件：配对后就是一个普通蓝牙鼠标+键盘
- 延迟低：走标准 HID 报告通道

## 设备标识
- 广播/配对名：`WPC-<手表型号>`，如 `WPC-Galaxy Watch 7`
- SDP 子类：`SUBCLASS1_COMBO`（复合设备：鼠标 + 键盘 + 电池）
- 注册 API：`BluetoothHidDevice.registerApp(sdp, null, qos, executor, callback)`

## HID 报告描述符
取自 Google 官方 WearMouse 示例（`HidDescriptor.kt`），已在真机验证。
包含三个 Report：

| Report ID | 类型 | 内容 |
|---|---|---|
| 1 | 键盘 | 1 字节修饰键 + 1 字节保留 + 6 字节按键 usage id |
| 2 | 鼠标 | 1 字节按键位 + X + Y + 滚轮（各 1 字节有符号，范围 -127~127） |
| 32 | 电池 | 1 字节电量 |

> ⚠️ 描述符字节不能随意改动，改错会导致电脑无法识别设备。

## 报告发送

### 鼠标（`HidDeviceManager.sendMouse`）
```
byte[0] = 按键位：bit0=左键, bit1=右键, bit2=中键
byte[1] = X 位移（相对，有符号）
byte[2] = Y 位移（相对，有符号）
byte[3] = 滚轮（有符号）
```
- 手势鼠标：由 `GestureEngine` 计算姿态变化 → X/Y 位移
- 滚轮：表冠旋转或翻页按钮 → 滚轮字节

### 键盘（`HidDeviceManager.tapKeys`）
```
byte[0] = 修饰键位掩码（Ctrl/Shift/Alt/GUI，见 KeyMap）
byte[1] = 0（保留）
byte[2..7] = 最多 6 个按键 usage id
```
按下后延时 30ms 发送全 0 报告释放，形成一次"点按"。
文字输入按字符串行发送（按下 20ms → 释放 → 下一个），避免按键状态错乱。

### 常用 usage id（见 KeyMap.kt）
- 字母 a~z：`0x04`~`0x1D`
- 方向键：上 `0x52` / 下 `0x51` / 左 `0x50` / 右 `0x4F`
- 回车 `0x28` / 空格 `0x2C` / Esc `0x29` / 退格 `0x2A`
- 一键锁屏：`修饰键=LEFT_GUI(0x08)` + `L(0x0F)`
- 显示桌面：`修饰键=LEFT_GUI(0x08)` + `D(0x07)`

## 键盘布局说明
HID 发送的是**物理按键位置（usage id）**，不是字符本身。
电脑收到后按当前键盘布局解释，因此：
- 美式键盘布局下英文字符最准确
- 中文需先由手表输入法生成，再逐字符发送；部分系统可直接接收 Unicode
