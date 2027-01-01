package com.watchpcremote

import android.content.Context
import android.content.SharedPreferences
import android.os.Build

/**
 * 全部可调档位都集中在这里，设置界面只负责循环切换。
 * 用户特别强调：表冠滑动间隔、震动间隔等都要有可选档位。
 *
 * 重要：所有索引读取都强制 coerceIn 到合法范围。
 * 早期版本存过的旧索引可能越界(数组变短/键名迁移)，
 * 若直接拿去当数组下标会抛 IndexOutOfBoundsException 导致闪退，故统一钳制。
 */
class Settings(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("watchpc", Context.MODE_PRIVATE)
    /** 9.6.14：SAF 备份文件夹授权单独存，不随「设置备份」迁移到别的设备 */
    private val treeSp: SharedPreferences =
        context.getSharedPreferences("watchpc_backup_tree", Context.MODE_PRIVATE)

    init {
        // 一次性迁移：旧版默认 axis=0(仅左右)，导致上下几乎不动。
        // 老用户 SharedPreferences 里已存 0，改默认值不会生效，这里强制升级一次到「左右+上下」。
        // 之后用户若自行改成别的轴向，会被尊重，不再覆盖。
        if (!sp.contains("axis_migrated_2")) {
            sp.edit().putInt("axis", 2).putBoolean("axis_migrated_2", true).apply()
        }
        // 9.6.2 一次性迁移：熄屏锁屏等待从「1/3/5/10/15/30 分钟 + 自定义分钟」
        // 改为「20秒/1/3/5分钟 + 自定义秒(最长5分钟)」，避免老用户已存的索引错位
        if (!sp.contains("screen_off_lock_delay_v2")) {
            val edit = sp.edit().putBoolean("screen_off_lock_delay_v2", true)
            if (sp.contains("screen_off_lock_delay_index")) {
                val oldIdx = sp.getInt("screen_off_lock_delay_index", 2)
                val newIdx = when (oldIdx) {
                    0 -> 1 // 1分钟
                    1 -> 2 // 3分钟
                    6 -> 4 // 自定义
                    else -> 3 // 5分钟及以上统一收敛到 5分钟
                }
                val oldCustomMin = sp.getInt("screen_off_lock_custom_minutes", 5).coerceIn(1, 120)
                edit.putInt("screen_off_lock_delay_index", newIdx)
                    .putInt("screen_off_lock_custom_seconds", (oldCustomMin.coerceAtMost(5) * 60))
            }
            edit.apply()
        }
    }

    // ---------- 档位定义 ----------
    // 鼠标灵敏度：陀螺仪角速度 → 像素的放大系数
    val sensitivityLevels = listOf(0.5f, 1.0f, 1.6f, 2.4f, 3.2f)
    val sensitivityLabels = listOf("极低", "低", "中", "高", "极高")

    // 鼠标死区(角速度低于该值不动，防抖)，单位 rad/s
    // 2.3.0 整体调低：旧默认 0.10 偏高，手腕正常摆动常被过滤导致"基本不动"
    val deadzoneLevels = listOf(0.02f, 0.05f, 0.10f, 0.18f)
    val deadzoneLabels = listOf("很灵敏", "灵敏", "标准", "稳健")

    // 表冠/滚动节流间隔：两次滚动指令之间的最小毫秒数
    val scrollIntervalLevels = listOf(0L, 30L, 60L, 100L, 160L, 240L)
    val scrollIntervalLabels = listOf("不限制", "30ms", "60ms", "100ms", "160ms", "240ms")

    // 每次滚动跨越的格数(一次滚动 = 几行)
    val scrollStepLevels = listOf(1, 2, 3, 5, 8)
    val scrollStepLabels = listOf("1格", "2格", "3格", "5格", "8格")

    // 6.1.0 表冠/滚动每条指令的滑动幅度(dp)。小米 Watch 5 等实体表冠机型一次上报表冠位移偏大，
    // 原来固定 56dp 会「一碰就滑很远」，这里做成可调，默认调小到 20dp(小)。
    val crownStepLevels = listOf(12, 20, 32, 46, 56)
    val crownStepLabels = listOf("极小", "小", "标准", "大", "很大")

    // 刷视频翻页方式：0=方向键上/下 1=W/S 键 2=鼠标滚轮
    // 不同 App/网页只认其中一种(有的只认方向键、有的只认 WASD、有的只认滚轮)，故做成可切换
    val videoScrollLabels = listOf("方向键 ↑↓", "W / S 键", "鼠标滚轮")

    // 10.1.0：震动强度整体调短促(毫秒)，避免小米实体表冠线性马达长震/拖尾
    // 10.2.0：新增「高」档(50ms)，三星等线性马达反馈更明显；小米实体表冠仍按档位收紧上限
    val vibrationLevels = listOf(0L, 10L, 18L, 30L, 50L)
    val vibrationLabels = listOf("关闭", "极轻", "轻", "中", "高")

    // 震动间隔：每 N 次滚动震动一次（新增「每10次」给实体表冠更多选择）
    val vibrationEveryLevels = listOf(1, 2, 3, 5, 10)
    val vibrationEveryLabels = listOf("每次", "每2次", "每3次", "每5次", "每10次")

    // 10.1.0 震动冷却：两次震动之间的最小时间，实体表冠一次旋转会上报大量事件，
    // 只按「每 N 次」节流在小米手表上仍会震得飞快，必须再加时间冷却。
    // 10.2.0：新增「0秒」档，让震动与滑动完全同步、不再有延迟感
    val vibrationCooldownLevels = listOf(0L, 200L, 350L, 500L, 800L, 1200L)
    val vibrationCooldownLabels = listOf("0秒", "0.2秒", "0.35秒", "0.5秒", "0.8秒", "1.2秒")

    // 锁屏方式(原"一键隐藏")：0=直接锁屏 1=显示桌面 2=先桌面后锁屏 3=关应用→桌面→睡眠熄屏
    val hideActionLabels = listOf(
        "锁屏 Win+L",
        "显示桌面 Win+D",
        "先桌面→再锁屏",
        "关应用→桌面→睡眠"
    )

    // "先桌面→再锁屏"的延迟毫秒数，可在锁屏方式的帮助页里自定义
    // 2.3.0 新增 0.1 / 0.2 秒超短档位
    val lockDelayOptions = listOf(100, 200, 300, 500, 1000, 2000, 3000)

    // 鼠标手势轴向
    val axisLabels = listOf("仅左右", "仅上下", "左右+上下")

    // 4.5.0「回中」目标屏幕尺寸：HID 相对鼠标无绝对坐标，按所选分辨率估算屏幕中心
    // 8.4.0 新增 DCI 4K 4096×2160(影院级 4K，宽 4096 高 2160)，满足比 4K UHD 更宽的屏幕
    // 8.5.0 末尾追加「自定义」档：点击可切到，长按该行填写任意宽×高；占位 0×0 仅用于对齐列表长度
    val recenterScreenLabels = listOf("1280×720", "1920×1080", "2560×1440", "3840×2160", "4096×2160", "自定义(长按填)")
    val recenterScreenSizes = listOf(1280 to 720, 1920 to 1080, 2560 to 1440, 3840 to 2160, 4096 to 2160, 0 to 0)
    val recenterCustomIndex: Int get() = recenterScreenLabels.lastIndex

    // 9.0.0 鼠标数据流频率(借鉴开源 WearMouse 的「降低数据流到 50Hz」选项)：
    // 手表蓝牙 HID 通道吞吐有限，发报告太快会在蓝牙栈堆积、主机侧表现为「一顿一顿」。
    // 统一按固定节拍发送(浮点残差累加保留)，默认 50Hz 最稳不卡，可按需调高。
    val mouseRateLabels = listOf("50Hz(最稳)", "60Hz", "75Hz", "88Hz(快)")
    val mouseRateIntervalMs = listOf(20L, 16L, 13L, 11L)
    /** 9.1.0 传感器采样周期(微秒)，精确对齐 WearMouse：50Hz=20000us、88.89Hz=11250us */
    val mouseRateSamplingUs = listOf(20000, 16000, 13333, 11250)
    /** 鼠标数据流节拍间隔(毫秒)，默认 20ms ≈ 50Hz(触摸板用；手势鼠标走传感器单时基) */
    val mouseReportIntervalMs: Long get() = mouseRateIntervalMs[mouseRateIndex]
    /** 手势鼠标传感器采样周期(微秒)，与发送节拍一一对应 */
    val mouseSamplingPeriodUs: Int get() = mouseRateSamplingUs[mouseRateIndex]
    var mouseRateIndex: Int
        get() = sp.getInt("mouse_rate", 0).coerceIn(0, mouseRateLabels.lastIndex)
        set(v) = sp.edit().putInt("mouse_rate", v.coerceIn(0, mouseRateLabels.lastIndex)).apply()

    // 佩戴方式：陀螺仪坐标系固定在表上，戴手腕相对"拿在手上"朝向变了，需做镜像补偿
    // 0=拿在手上 1=左手腕(6.1.0 起默认) 2=右手腕
    val wearLabels = listOf("拿在手上", "左手腕", "右手腕")

    // ---------- 当前值(索引，读取时一律钳制)----------
    var sensitivityIndex: Int
        get() = sp.getInt("sensitivity", 2).coerceIn(0, sensitivityLevels.lastIndex)
        set(v) = sp.edit().putInt("sensitivity", v.coerceIn(0, sensitivityLevels.lastIndex)).apply()

    var deadzoneIndex: Int
        get() = sp.getInt("deadzone", 1).coerceIn(0, deadzoneLevels.lastIndex)
        set(v) = sp.edit().putInt("deadzone", v.coerceIn(0, deadzoneLevels.lastIndex)).apply()

    var scrollIntervalIndex: Int
        get() = sp.getInt("scroll_interval", 2).coerceIn(0, scrollIntervalLevels.lastIndex)
        set(v) = sp.edit().putInt("scroll_interval", v.coerceIn(0, scrollIntervalLevels.lastIndex)).apply()

    var scrollStepIndex: Int
        get() = sp.getInt("scroll_step", 0).coerceIn(0, scrollStepLevels.lastIndex)
        set(v) = sp.edit().putInt("scroll_step", v.coerceIn(0, scrollStepLevels.lastIndex)).apply()

    /** 表冠/滚动幅度档位索引：默认 1 = 小(20dp)，解决实体表冠一次滑太远 */
    var crownStepIndex: Int
        get() = sp.getInt("crown_step", 1).coerceIn(0, crownStepLevels.lastIndex)
        set(v) = sp.edit().putInt("crown_step", v.coerceIn(0, crownStepLevels.lastIndex)).apply()
    val crownStepDp: Int get() = crownStepLevels[crownStepIndex]

    var vibrationIndex: Int
        get() = sp.getInt("vibration", 2).coerceIn(0, vibrationLevels.lastIndex)
        set(v) = sp.edit().putInt("vibration", v.coerceIn(0, vibrationLevels.lastIndex)).apply()

    var vibrationEveryIndex: Int
        get() = sp.getInt("vibration_every", 0).coerceIn(0, vibrationEveryLevels.lastIndex)
        set(v) = sp.edit().putInt("vibration_every", v.coerceIn(0, vibrationEveryLevels.lastIndex)).apply()

    /** 震动冷却档位索引：默认 2 = 0.35 秒（10.2.0 前面插入 0 秒档，老用户已存索引保持原值不变） */
    var vibrationCooldownIndex: Int
        get() = sp.getInt("vibration_cooldown", 2).coerceIn(0, vibrationCooldownLevels.lastIndex)
        set(v) = sp.edit().putInt("vibration_cooldown", v.coerceIn(0, vibrationCooldownLevels.lastIndex)).apply()

    /** 实际生效的最小震动间隔；小米手表自动延时 1.4 倍，适配实体表冠高频上报 */
    val vibrationCooldownMs: Long
        get() = (vibrationCooldownLevels[vibrationCooldownIndex] *
            if (isXiaomiWatchDevice()) 1.4 else 1.0).toLong()

    var hideActionIndex: Int
        get() = sp.getInt("hide_action", 0).coerceIn(0, hideActionLabels.lastIndex)
        set(v) = sp.edit().putInt("hide_action", v.coerceIn(0, hideActionLabels.lastIndex)).apply()

    /** 先显示桌面后，过多久自动锁屏(毫秒)。限制在 50~10000ms(支持 0.1/0.2 秒) */
    var lockDelayMs: Int
        get() = sp.getInt("lock_delay_ms", 300).coerceIn(50, 10000)
        set(v) = sp.edit().putInt("lock_delay_ms", v.coerceIn(50, 10000)).apply()

    // 8.6.0：睡眠序列 Win+X→U→S 每步间隔档位。
    // 9.6.27：删除「立即(无间隔)」档(90ms 会让 Win+X 两级菜单时序错位，实测误触重启)。
    // 9.7.1：实测 0.4 秒档仍会错位到 Win+S 打开搜索，故再去掉 0.3/0.4 两档，
    // 只留 0.5 / 0.6 / 0.8 / 1.0 秒四档，下限提到 500ms；旧 sp 存的 300/400L 自动夹到 500L。
    val sleepStepLabels = listOf("0.5秒", "0.6秒", "0.8秒", "1.0秒")
    val sleepStepOptions = listOf(500L, 600L, 800L, 1000L)

    /** 睡眠序列每步间隔毫秒数，默认 600ms(0.6 秒) */
    var sleepStepMs: Long
        get() = sp.getLong("sleep_step_ms", 600L).coerceIn(500L, 1000L)
        set(v) = sp.edit().putLong("sleep_step_ms", v.coerceIn(500L, 1000L)).apply()

    var axisIndex: Int
        get() = sp.getInt("axis", 2).coerceIn(0, axisLabels.lastIndex)
        set(v) = sp.edit().putInt("axis", v.coerceIn(0, axisLabels.lastIndex)).apply()

    /** 回中屏幕尺寸索引：默认 1 = 1920×1080 */
    var recenterScreenIndex: Int
        get() = sp.getInt("recenter_screen", 1).coerceIn(0, recenterScreenLabels.lastIndex)
        set(v) = sp.edit().putInt("recenter_screen", v.coerceIn(0, recenterScreenLabels.lastIndex)).apply()
    /** 8.5.0 自定义回中分辨率：宽 640~5120、高 480~2880，默认 2560×1440 */
    var customRecenterW: Int
        get() = sp.getInt("custom_recenter_w", 2560).coerceIn(640, 5120)
        set(v) = sp.edit().putInt("custom_recenter_w", v.coerceIn(640, 5120)).apply()
    var customRecenterH: Int
        get() = sp.getInt("custom_recenter_h", 1440).coerceIn(480, 2880)
        set(v) = sp.edit().putInt("custom_recenter_h", v.coerceIn(480, 2880)).apply()
    /** 回中目标分辨率：选中自定义档时返回用户填写的宽×高，否则返回预设档 */
    val recenterScreen: Pair<Int, Int>
        get() = if (recenterScreenIndex == recenterCustomIndex) customRecenterW to customRecenterH
                else recenterScreenSizes[recenterScreenIndex]

    /** 佩戴方式索引：6.1.0 起默认 1=左手腕；读取一律钳制 */
    var wearIndex: Int
        get() = sp.getInt("wear", 1).coerceIn(0, wearLabels.lastIndex)
        set(v) = sp.edit().putInt("wear", v.coerceIn(0, wearLabels.lastIndex)).apply()

    /** 手势方向微调：戴左手/右手/拿手上时，若某方向反了可用这两个开关单独翻转 */
    var invertGestureX: Boolean
        get() = sp.getBoolean("invert_gesture_x", false)
        set(v) = sp.edit().putBoolean("invert_gesture_x", v).apply()

    var invertGestureY: Boolean
        get() = sp.getBoolean("invert_gesture_y", false)
        set(v) = sp.edit().putBoolean("invert_gesture_y", v).apply()

    /** 刷视频翻页方式索引：默认滚轮(2)，保持旧版行为不变；读取一律钳制 */
    var videoScrollIndex: Int
        get() = sp.getInt("video_scroll", 2).coerceIn(0, videoScrollLabels.lastIndex)
        set(v) = sp.edit().putInt("video_scroll", v.coerceIn(0, videoScrollLabels.lastIndex)).apply()

    var invertScroll: Boolean
        get() = sp.getBoolean("invert_scroll", false)
        set(v) = sp.edit().putBoolean("invert_scroll", v).apply()

    var invertCrown: Boolean
        get() = sp.getBoolean("invert_crown", false)
        set(v) = sp.edit().putBoolean("invert_crown", v).apply()

    /**
     * 9.6.26：小米 Watch 5 / 三星等手表上报的表冠方向默认相反，
     * 在系统层面默认反转所有表冠相关输入；设置页仍显示 invertCrown（默认「关」），UI 不变。
     */
    val invertCrownEffective: Boolean
        get() = invertCrown xor CROWN_SYSTEM_DEFAULT_INVERT

    /** 圆屏模式：开启后主界面/设置页上下留出间距，避免内容被圆形边缘裁切 */
    var roundMode: Boolean
        get() = sp.getBoolean("round_mode", false)
        set(v) = sp.edit().putBoolean("round_mode", v).apply()

    /** 大按键模式：开启后主页只保留当前模式的一对主按键，并放大到几乎填满屏幕 */
    var bigButtons: Boolean
        get() = sp.getBoolean("big_buttons", false)
        set(v) = sp.edit().putBoolean("big_buttons", v).apply()

    /**
     * 手表常亮：主页遥控时保持手表屏幕常亮(这才是用户真正想防的熄屏)。
     * 通过 FLAG_KEEP_SCREEN_ON 实现，仅在 App 前台主页生效，离开自动熄灭省电。默认开。
     */
    var watchKeepAwake: Boolean
        get() = sp.getBoolean("watch_keep_awake", true)
        set(v) = sp.edit().putBoolean("watch_keep_awake", v).apply()

    /** 遥控防熄屏(发给电脑)：鼠标模式下定时发无害心跳，阻止电脑息屏/睡眠。6.1.0 起默认关 */
    var keepAwake: Boolean
        get() = sp.getBoolean("keep_awake", false)
        set(v) = sp.edit().putBoolean("keep_awake", v).apply()

    /**
     * 电脑防熄屏心跳间隔档位(毫秒)。
     * 0 秒 = 关闭心跳(不向电脑发送任何输入)——按用户要求作为默认档。
     * 这是发给电脑的，与「手表常亮 watchKeepAwake」是两回事。
     */
    val keepAwakeIntervalLevels = listOf(0L, 10000L, 20000L, 30000L, 60000L)
    val keepAwakeIntervalLabels = listOf("0秒(关闭)", "10秒", "20秒", "30秒", "60秒")
    var keepAwakeIntervalIndex: Int
        get() = sp.getInt("keep_awake_interval", 0).coerceIn(0, keepAwakeIntervalLevels.lastIndex)
        set(v) = sp.edit().putInt("keep_awake_interval", v.coerceIn(0, keepAwakeIntervalLevels.lastIndex)).apply()
    val keepAwakeIntervalMs: Long get() = keepAwakeIntervalLevels[keepAwakeIntervalIndex]

    /**
     * 手表熄屏时间：开启「手表常亮」后，无操作多久让手表屏幕熄灭(毫秒)。
     * 0 = 一直常亮(只要 App 在前台)。6.1.0 起默认 2 = 30秒(不再默认常亮)。
     * 到点后清除 FLAG_KEEP_SCREEN_ON 让系统熄屏；再有任何操作会自动重新点亮并重新计时。
     */
    val screenOffTimeoutLevels = listOf(0L, 15000L, 30000L, 60000L, 120000L)
    val screenOffTimeoutLabels = listOf("常亮不熄", "15秒", "30秒", "60秒", "2分钟")
    var screenOffTimeoutIndex: Int
        get() = sp.getInt("screen_off_timeout_index", 2).coerceIn(0, screenOffTimeoutLevels.lastIndex)
        set(v) = sp.edit().putInt("screen_off_timeout_index", v.coerceIn(0, screenOffTimeoutLevels.lastIndex)).apply()
    val screenOffTimeoutMs: Long get() = screenOffTimeoutLevels[screenOffTimeoutIndex]

    // ---------- 5.7.0 自动检测更新 ----------
    /** 打开应用时自动检测更新，默认开 */
    var autoCheckUpdate: Boolean
        get() = sp.getBoolean("auto_check_update", true)
        set(v) = sp.edit().putBoolean("auto_check_update", v).apply()

    /** 已选择「本次不更新」的版本号：该版本不再自动弹窗，出现更高版本仍会提示(0=未忽略) */
    var ignoredUpdateCode: Int
        get() = sp.getInt("ignored_update_code", 0)
        set(v) = sp.edit().putInt("ignored_update_code", v).apply()

    /** 上次自动检测时间戳，用于冷启动节流，避免短时间反复请求网络 */
    var lastAutoCheckMs: Long
        get() = sp.getLong("last_auto_check_ms", 0L)
        set(v) = sp.edit().putLong("last_auto_check_ms", v).apply()

    var deviceName: String
        get() {
            val saved = sp.getString("device_name", null)
            if (!saved.isNullOrBlank()) return saved
            val model = android.os.Build.MODEL
            return if (model.isNullOrBlank()) "WearWatch" else model
        }
        set(v) = sp.edit().putString("device_name", v).apply()

    // ---------- 7.4.0 触摸板专项设置 ----------
    /** 7.5.0 触摸板功能总开关：关闭后切模式跳过触摸板、触摸板入口按钮不显示(照顾觉得功能复杂的人) */
    var touchpadEnabled: Boolean
        get() = sp.getBoolean("touchpad_enabled", true)
        set(v) = sp.edit().putBoolean("touchpad_enabled", v).apply()

    /** 触摸板移动比例：手指在表盘上滑 1px 对应电脑光标移动的 HID 位移倍数(手表距离→电脑距离) */
    val touchpadGainLevels = listOf(1.0f, 2.0f, 3.0f, 4.5f, 6.5f, 9.0f)
    val touchpadGainLabels = listOf("很慢", "慢", "标准", "较快", "快", "很快")
    var touchpadGainIndex: Int
        get() = sp.getInt("touchpad_gain", 3).coerceIn(0, touchpadGainLevels.lastIndex)
        set(v) = sp.edit().putInt("touchpad_gain", v.coerceIn(0, touchpadGainLevels.lastIndex)).apply()
    val touchpadGain: Float get() = touchpadGainLevels[touchpadGainIndex]

    /** 触摸板微震动：轻点/右键触发时的轻微震动反馈，默认开 */
    var touchpadVibration: Boolean
        get() = sp.getBoolean("touchpad_vibration", true)
        set(v) = sp.edit().putBoolean("touchpad_vibration", v).apply()

    /** 双击当右键：轻点两下触摸板 = 鼠标右键，默认关 */
    var touchpadDoubleRight: Boolean
        get() = sp.getBoolean("touchpad_double_right", false)
        set(v) = sp.edit().putBoolean("touchpad_double_right", v).apply()

    /** 长按菜单等待时间档位(毫秒)，默认 500ms */
    val touchpadLongPressLevels = listOf(300L, 400L, 500L, 700L, 900L)
    val touchpadLongPressLabels = listOf("300ms", "400ms", "500ms", "700ms", "900ms")
    var touchpadLongPressIndex: Int
        get() = sp.getInt("touchpad_long_press", 2).coerceIn(0, touchpadLongPressLevels.lastIndex)
        set(v) = sp.edit().putInt("touchpad_long_press", v.coerceIn(0, touchpadLongPressLevels.lastIndex)).apply()
    val touchpadLongPressMs: Long get() = touchpadLongPressLevels[touchpadLongPressIndex]

    /** 触摸板引导：用户勾选「不再显示」后为 true，进触摸板跳过确认页；设置里可恢复 */
    var touchpadSkipGuide: Boolean
        get() = sp.getBoolean("touchpad_skip_guide", false)
        set(v) = sp.edit().putBoolean("touchpad_skip_guide", v).apply()

    /** 8.0.1 使用引导：点「开始使用」后为 true，之后冷启动不再自动弹引导页；设置首页仍可手动打开 */
    var guideShown: Boolean
        get() = sp.getBoolean("guide_shown", false)
        set(v) = sp.edit().putBoolean("guide_shown", v).apply()

    // ---------- 9.7.0 熄屏后自动锁电脑(后台守护) ----------
    /** 默认关：开启后需 App 保持后台运行，手表熄屏超过设定时间即自动锁电脑 */
    var screenOffAutoLock: Boolean
        get() = sp.getBoolean("screen_off_auto_lock", false)
        set(v) = sp.edit().putBoolean("screen_off_auto_lock", v).apply()

    /** 熄屏锁屏方式：0=固定锁屏 Win+L，1=跟随主页「锁屏」按钮（按锁屏方式设置执行） */
    val screenOffLockModeLabels = listOf("锁屏 Win+L", "跟随锁屏按钮")
    var screenOffLockModeIndex: Int
        get() = sp.getInt("screen_off_lock_mode", 0).coerceIn(0, screenOffLockModeLabels.lastIndex)
        set(v) = sp.edit().putInt("screen_off_lock_mode", v.coerceIn(0, screenOffLockModeLabels.lastIndex)).apply()

    /** 熄屏后多久锁屏(毫秒)档位：20秒起、最长 5 分钟，末位「自定义」点按切换即可弹出输入窗 */
    val screenOffLockDelayOptions = listOf(20_000L, 60_000L, 180_000L, 300_000L)
    val screenOffLockDelayLabels = listOf("20秒", "1分钟", "3分钟", "5分钟", "自定义")
    val screenOffLockCustomIndex: Int get() = screenOffLockDelayLabels.lastIndex
    var screenOffLockDelayIndex: Int
        get() = sp.getInt("screen_off_lock_delay_index", 3).coerceIn(0, screenOffLockDelayLabels.lastIndex)
        set(v) = sp.edit().putInt("screen_off_lock_delay_index", v.coerceIn(0, screenOffLockDelayLabels.lastIndex)).apply()
    /** 自定义等待秒数(1~300，即最长 5 分钟，可精确到秒)，默认 60 秒 */
    var screenOffLockCustomSeconds: Int
        get() = sp.getInt("screen_off_lock_custom_seconds", 60).coerceIn(1, 300)
        set(v) = sp.edit().putInt("screen_off_lock_custom_seconds", v.coerceIn(1, 300)).apply()
    /** 当前生效的熄屏锁屏等待毫秒数 */
    val screenOffLockDelayMs: Long
        get() = (if (screenOffLockDelayIndex == screenOffLockCustomIndex) screenOffLockCustomSeconds * 1000L
                 else screenOffLockDelayOptions[screenOffLockDelayIndex]).coerceIn(1_000L, 300_000L)

    /**
     * 10.0.0：检测是否为小米/红米手表（只读 Build 常量，无 binder 开销）。
     * 10.2.1：结果进程内只算一次——表冠每格都会调用，避免每次拼接 5 个 Build 字段产生垃圾。
     */
    fun isXiaomiWatchDevice(): Boolean = xiaomiWatchCached

    /** 10.0.0：用户是否手动改过「小米手表模式」；手动关闭后不再被自动开启覆盖 */
    var xiaomiWatchModeUserSet: Boolean
        get() = sp.getBoolean("xiaomi_watch_mode_user_set", false)
        set(v) = sp.edit().putBoolean("xiaomi_watch_mode_user_set", v).apply()

    /**
     * 10.0.0：小米手表蓝牙兼容模式（不限定某一代，覆盖小米手表全系）。
     * 小米/红米手表自动默认开启（除非用户手动关闭过）；其他手表默认关。
     * 开启后：①「开启蓝牙」直接跳系统蓝牙设置，绕开 ACTION_REQUEST_ENABLE 假开启；
     * ②扫描前弹 120 秒可见并走经典蓝牙 + BLE 双通道，无结果时引导系统蓝牙设置配对。
     */
    var xiaomiWatchMode: Boolean
        get() = if (isXiaomiWatchDevice() && !xiaomiWatchModeUserSet) true
                else sp.getBoolean("xiaomi_watch5_mode", false)
        set(v) = sp.edit().putBoolean("xiaomi_watch5_mode", v)
            .putBoolean("xiaomi_watch_mode_user_set", true).apply()

    /** 恢复默认时清除手动标记，让小米手表重新自动适配 */
    fun resetXiaomiWatchMode() {
        sp.edit().putBoolean("xiaomi_watch5_mode", false)
            .putBoolean("xiaomi_watch_mode_user_set", false).apply()
    }

    /** 10.0.0：自动连蓝牙（默认关）；开启后进入 App 自动连接上次连过的主机 */
    var autoConnectBluetooth: Boolean
        get() = sp.getBoolean("auto_connect_bluetooth", false)
        set(v) = sp.edit().putBoolean("auto_connect_bluetooth", v).apply()

    /** 上次成功连接的主机 MAC，供「自动连蓝牙」使用 */
    var lastConnectedAddress: String
        get() = sp.getString("last_connected_address", "") ?: ""
        set(v) = sp.edit().putString("last_connected_address", v).apply()

    /** 10.1.0：刷视频 / 手势鼠标模式下，表冠是否控制上下翻页（默认开，用不习惯可关） */
    var crownScrollControl: Boolean
        get() = sp.getBoolean("crown_scroll_control", true)
        set(v) = sp.edit().putBoolean("crown_scroll_control", v).apply()

    /** 9.6.14：SAF「选择备份文件夹」授权得到的持久化目录 URI，空串表示尚未授权 */
    var backupTreeUri: String
        get() = treeSp.getString("uri", "") ?: ""
        set(v) = treeSp.edit().putString("uri", v).apply()

    // ---------- 解析后的实际值 ----------
    val sensitivity: Float get() = sensitivityLevels[sensitivityIndex]
    val deadzone: Float get() = deadzoneLevels[deadzoneIndex]
    val scrollIntervalMs: Long get() = scrollIntervalLevels[scrollIntervalIndex]
    val scrollStep: Int get() = scrollStepLevels[scrollStepIndex]
    val vibrationMs: Long get() = vibrationLevels[vibrationIndex]
    val vibrationEvery: Int get() = vibrationEveryLevels[vibrationEveryIndex].coerceAtLeast(1)
    val hideAction: Int get() = hideActionIndex

    /** 滚动方向：结合"反转滚动"设置 */
    fun scrollDelta(crownSteps: Int): Int {
        val base = crownSteps * scrollStep
        return if (invertScroll) -base else base
    }

    /**
     * 手势方向微调符号：仅返回用户手动开关的 invertGestureX/Y(取值 ±1)。
     *
     * 2.11.0 起主路径改用 Rotation Vector 四元数，佩戴方式(左腕/右腕)的四元数
     * 旋转校正已在 GestureEngine 内完成，这里【不再】叠加佩戴镜像，避免重复校正把方向搞反。
     * 陀螺仪回退路径仍在 GestureEngine 内单独应用佩戴镜像符号。
     * 用户若觉得某方向反了，用这两个开关单独翻转即可。
     *
     * 返回 Pair<水平系数, 垂直系数>。
     */
    fun gestureSigns(): Pair<Int, Int> {
        var sx = 1
        var sy = 1
        if (invertGestureX) sx = -sx
        if (invertGestureY) sy = -sy
        return sx to sy
    }

    companion object {
        /** 9.6.26：系统级表冠默认反转基准（设置页不显示、不新增开关） */
        const val CROWN_SYSTEM_DEFAULT_INVERT = true

        /** 10.2.1：Build 字段是常量，进程内算一次即可 */
        private val xiaomiWatchCached: Boolean by lazy {
            val info = listOf(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.PRODUCT, Build.HARDWARE)
                .filterNotNull().joinToString(" ").lowercase()
            info.contains("xiaomi") || info.contains("redmi") ||
                info.contains("小米") || info.contains("红米")
        }
    }
}
