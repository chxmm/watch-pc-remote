package com.watchpcremote

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

/**
 * 手势/姿态引擎 —— 姿态算法基于 Google 开源 WearMouse(ginkage/wearmouse)。
 *
 * 姿态提取/佩戴校正/正交映射、线性软死区 + 低通慢漂移基线、atan2 全角 pitch
 * 等 2.11.0~4.5.0 的方案保持不变。
 *
 * 9.1.0 根治「一顿一顿 / 卡卡的」(严格对齐 WearMouse 官方单时基实现)：
 *  ① WearMouse 的「Reduce data rate to 50Hz」其实是把传感器采样周期从 11250us(88.89Hz)
 *     降到 20000us(50Hz)，并在【每次传感器回调里立刻发一帧 HID 报告】(四舍五入+残差累加)，
 *     全程只有一个时基、没有第二个定时器。
 *  ② v9.0.0 曾在传感器之外又加独立节拍器，两个时钟相位不固定会产生「拍频」
 *     (一拍攒 2 帧、下一拍 0 帧)，叠加 toInt 截断 + 空拍跳过不发报告，
 *     导致电脑端报告间隔忽长忽短 → 50Hz / 88Hz 都仍「一顿一顿」。
 *  ③ 现在本类把浮点位移直接交给 HidDeviceManager.sendGestureMove()：传感器回调即时发送、
 *     四舍五入保留残差、每帧都发报告(含 0 位移)保持节奏恒定，与 WearMouse 一致。
 *     触摸板因触摸事件频率不可控仍走固定节拍器，两者共用同一套残差与心跳逻辑。
 *
 * 无 Rotation Vector 的老表自动回退到陀螺仪积分，同样走单时基发送。
 */
class GestureEngine(
    context: Context,
    private val onMove: (dx: Float, dy: Float) -> Unit
) : SensorEventListener {

    private val sensorManager: SensorManager? =
        try {
            context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        } catch (e: Throwable) {
            Log.e("GestureEngine", "获取传感器服务失败，手势功能将禁用", e)
            null
        }
    private val rotationSensor: Sensor? =
        try { sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) } catch (e: Throwable) { null }
    private val gyroSensor: Sensor? =
        try { sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) } catch (e: Throwable) { null }
    private val useRotation: Boolean get() = rotationSensor != null

    private val settings = Settings(context)
    private val appContext = context.applicationContext

    /**
     * 9.0.0：enabled 关闭时顺手清空 HID 待发池，避免禁用手势后残留的浮点位移
     * 在下次启用瞬间吐出造成光标跳一格。
     */
    @Volatile
    var enabled: Boolean = false
        set(value) {
            field = value
            if (!value) {
                try { HidDeviceManager.get(appContext).clearQueuedMove() } catch (e: Throwable) {}
            }
        }

    // ---- 姿态路径状态(Rotation Vector)----
    private var baseYaw = 0.0
    private var basePitch = 0.0
    private var lastEffYaw = 0.0
    private var lastEffPitch = 0.0
    private var lastRotTs = 0L
    private var firstFrame = true
    // 原始姿态角(未减基线)，用于算真实角速度、判断"是否在主动移动"
    private var lastRawYaw = 0.0
    private var lastRawPitch = 0.0

    // ---- 陀螺仪回退状态 ----
    private var lastGyroTs = 0L
    private var smoothX = 0f
    private var smoothY = 0f

    companion object {
        // 角度(rad) → 像素 的基准增益，再乘灵敏度档位；对齐 WearMouse 手感
        const val CURSOR_SPEED = 800.0
        // 陀螺仪回退用
        const val SMOOTH = 0.4f
        const val MIN_DT_MS = 4f
        const val MAX_DT_MS = 64f

        // ---- 3.6.0 丝滑参数 ----
        // 慢漂移基线时间常数(秒)：比它更慢的姿态变化被当漂移吸收，快速移动放行
        const val BASE_TAU_S = 0.5
        // 姿态角死区(rad)：静止时的微小抖动归零。9.1.0 由 0.0004(约0.023°) 降到 0.00008(约0.0046°)，
        // 旧值在 50Hz 下相当于 1.15°/s 的角速度门限，慢速移动整帧被砍成 0 造成空拍顿挫；
        // 现在只滤掉真正的静态噪声，慢速移动交给四舍五入+残差累加连续输出。
        const val ANGLE_DEADZONE = 0.00008
        // 4.5.0：基线冻结参考角速度(rad/s)。手不动→基线正常吸收漂移；
        // 手在动→基线跟得极慢，姿态角变化能完整变成位移，不会"到某个角度就滑不动"。
        const val BASE_FREEZE_RATE = 0.25
        // 9.1.0：传感器采样周期即发送节拍(单时基)，回调直接经 HidDeviceManager.sendGestureMove
        // 四舍五入取整+残差累加发出，不再叠加第二个定时器，彻底消除双时钟拍频顿挫。
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!enabled) return
        if (useRotation && event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            onRotation(event.values, event.timestamp)
        } else if (!useRotation && event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            onGyro(event.values, event.timestamp)
        }
    }

    /** Rotation Vector 主路径：四元数姿态 → 正交角增量 → 线性映射像素 → 累加到输出池 */
    private fun onRotation(v: FloatArray, tsNs: Long) {
        if (v.size < 4) return
        var q1 = v[0].toDouble()          // x
        var q2 = v[1].toDouble()          // y
        val q3 = v[2].toDouble()          // z
        val q0 = v[3].toDouble()          // w (scalar)

        // 佩戴方式：旋转四元数虚部 x/y，校正手腕佩戴造成的轴向旋转(斜着走的根因)
        // 对齐 WearMouse：左腕逆时针 90°、右腕顺时针 90°
        when (settings.wearIndex) {
            1 -> { val x = q1; q1 = -q2; q2 = x }   // 左手腕
            2 -> { val x = q1; q1 = q2; q2 = -x }   // 右手腕
        }

        // 提取两个正交旋转角(WearMouse 官方公式)
        val yaw = atan2(2 * (q0 * q3 - q1 * q2), 1 - 2 * (q1 * q1 + q3 * q3))
        // 4.5.0 修「上下到某个限度就滑不动」：原来用 asin(参数.coerceIn(-1,1))，
        // 姿态超过 ±90° 时参数被钳到 ±1，pitch 恒为 ±π/2 再也不变，上下彻底卡死。
        // 改成 atan2 的完整角：±90° 内与 asin 数值一致，但永不饱和、也不前后折返。
        val pitch = atan2(2 * (q0 * q1 + q2 * q3), 1 - 2 * (q1 * q1 + q2 * q2))
        if (yaw.isNaN() || pitch.isNaN()) return

        // 时间步长(秒)，用于让基线跟踪速度与帧率无关
        var dt = if (lastRotTs > 0L) (tsNs - lastRotTs) / 1_000_000_000.0 else 0.008
        lastRotTs = tsNs
        if (dt <= 0.0 || dt > 0.2) dt = 0.008

        if (firstFrame) {
            baseYaw = yaw
            basePitch = pitch
            lastEffYaw = 0.0
            lastEffPitch = 0.0
            lastRawYaw = yaw
            lastRawPitch = pitch
            firstFrame = false
            return
        }

        // 真实角速度(用未减基线的原始姿态角算)，判断此刻是不是"手在主动移动"
        val rawDYaw = clampAngle(lastRawYaw - yaw)
        val rawDPitch = lastRawPitch - pitch
        lastRawYaw = yaw
        lastRawPitch = pitch
        val rate = max(abs(rawDYaw), abs(rawDPitch)) / dt
        val k = rate / BASE_FREEZE_RATE
        // 连续过渡、无开关效应：静止时 freeze≈1(正常吸收漂移)，
        // 移动时 freeze→0(基线几乎冻结，姿态变化完整映射成光标位移)
        val freeze = 1.0 / (1.0 + k * k)

        // 低通慢漂移基线：base 缓慢跟随当前姿态，吸收手抖/重力引起的缓慢变化
        val baseAlpha = (1.0 - exp(-dt / BASE_TAU_S)) * freeze
        baseYaw += clampAngle(yaw - baseYaw) * baseAlpha
        basePitch += clampAngle(pitch - basePitch) * baseAlpha
        // 高通输出 = 当前姿态 - 慢漂移基线
        val effYaw = clampAngle(yaw - baseYaw)
        val effPitch = clampAngle(pitch - basePitch)

        // 有效角的变化量；符号与旧版(last - new)一致，方向不翻转。
        // pitch 改用全角度后必须 clampAngle，防止 ±π 绕回时突然跳一大步。
        var dYaw = clampAngle(lastEffYaw - effYaw)
        var dPitch = clampAngle(lastEffPitch - effPitch)
        lastEffYaw = effYaw
        lastEffPitch = effPitch

        // 线性软死区：静止微抖归零，有意移动按比例线性放行(无 pow 开关效应)
        if (abs(dYaw) < ANGLE_DEADZONE) dYaw = 0.0
        if (abs(dPitch) < ANGLE_DEADZONE) dPitch = 0.0

        val gain = CURSOR_SPEED * settings.sensitivity
        val signs = settings.gestureSigns()
        var px = dYaw * gain * signs.first
        var py = dPitch * gain * signs.second
        when (settings.axisIndex) {
            0 -> py = 0.0   // 仅左右
            1 -> px = 0.0   // 仅上下
        }
        // 9.1.0：传感器单时基直接发报告(四舍五入+残差累加)，不经第二个节拍器。
        onMove(px.toFloat(), py.toFloat())
    }

    /** 陀螺仪回退(无 Rotation Vector 的老表)：保留积分逻辑 + 佩戴符号，同样走平滑输出池 */
    private fun onGyro(v: FloatArray, ts: Long) {
        val rawY = v[1]   // 绕 Y 轴 → 鼠标 X
        val rawX = v[0]   // 绕 X 轴 → 鼠标 Y
        if (lastGyroTs <= 0) {
            lastGyroTs = ts
            return
        }
        var gap = (ts - lastGyroTs) / 1_000_000f
        lastGyroTs = ts
        if (gap > 500f) {
            resetFilters()
            return
        }
        gap = gap.coerceIn(MIN_DT_MS, MAX_DT_MS)

        smoothY += (rawY - smoothY) * SMOOTH
        smoothX += (rawX - smoothX) * SMOOTH
        val dead = settings.deadzone * 0.3f
        val gy = if (abs(smoothY) < dead) 0f else smoothY
        val gx = if (abs(smoothX) < dead) 0f else smoothX

        val gain = settings.sensitivity * 260f
        val dtSec = gap / 1000f
        var mx = gy * gain * dtSec
        var my = gx * gain * dtSec

        when (settings.axisIndex) {
            0 -> my = 0f
            1 -> mx = 0f
        }
        val signs = settings.gestureSigns()
        // 陀螺仪路径沿用旧的佩戴镜像符号(四元数路径已在四元数层校正)
        val wearSx = if (settings.wearIndex == 1) -1 else 1
        val wearSy = if (settings.wearIndex == 2) -1 else 1
        mx *= signs.first * wearSx
        my *= signs.second * wearSy

        onMove(mx, my)
    }

    private fun clampAngle(a: Double): Double {
        var x = a
        while (x <= -PI) x += 2 * PI
        while (x >= PI) x -= 2 * PI
        return x
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun resetFilters() {
        firstFrame = true
        baseYaw = 0.0
        basePitch = 0.0
        lastEffYaw = 0.0
        lastEffPitch = 0.0
        lastRotTs = 0L
        lastRawYaw = 0.0
        lastRawPitch = 0.0
        lastGyroTs = 0L
        smoothX = 0f
        smoothY = 0f
    }

    fun start() {
        val sm = sensorManager ?: return
        resetFilters()
        // 9.1.0：采样周期精确对齐 WearMouse(50Hz=20000us、88.89Hz=11250us)，
        // 且传感器回调即发送节拍，全程单一时基，不再叠加第二个定时器。
        val samplingPeriodUs = settings.mouseSamplingPeriodUs
        try {
            HidDeviceManager.get(appContext).setMoveIntervalMs(settings.mouseReportIntervalMs)
        } catch (e: Throwable) {}
        try {
            val s = if (useRotation) rotationSensor else gyroSensor
            if (s != null) sm.registerListener(this, s, samplingPeriodUs)
        } catch (e: Throwable) {
            Log.e("GestureEngine", "注册传感器监听失败(已忽略)", e)
        }
    }

    fun stop() {
        try {
            sensorManager?.unregisterListener(this)
        } catch (e: Throwable) {
            Log.e("GestureEngine", "注销传感器监听失败(已忽略)", e)
        }
        try { HidDeviceManager.get(appContext).clearQueuedMove() } catch (e: Throwable) {}
        resetFilters()
    }

    /** 传感器是否可用(Rotation Vector 或陀螺仪，二选一) */
    fun available(): Boolean = rotationSensor != null || gyroSensor != null
}
