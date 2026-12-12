package com.watchpcremote

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

/**
 * 手势/姿态引擎（3.6.0 再优化丝滑度）—— 姿态算法仍基于 Google 开源 WearMouse（ginkage/wearmouse）。
 *
 * 姿态提取/佩戴校正/正交映射（解决"斜着走、左右只动一点"）保持 2.11.0 方案不变，
 * 本次只重写"角速度→像素→发送"这一段，专治"一顿一顿"：
 *
 *  ① 采样率 SENSOR_DELAY_GAME(≈50Hz) → SENSOR_DELAY_FASTEST(100~200Hz)，采样更密；
 *  ② 旧的 highpass 用 (angle*800/10)^3 三次方曲线，造成"小幅被完全吃掉、过阈值突然一大步"
 *     的开关效应 —— 这正是一顿一顿的根源。现改为【线性软死区 + 低通慢漂移基线】：
 *     慢漂移被基线吸收，快速有意移动线性放行，不再有阈值突变；
 *  ③ 不再在每个传感器事件里 toInt() 截断输出，而是把浮点位移累加到 pending 池，
 *     用一个独立 10ms 定时器做【指数平滑吐出】(每帧吐一半 + 不足1px保底1px)，
 *     光标以约 100Hz 均匀跟进，残差全程保留，做到丝滑跟手。
 *
 * 4.5.0 再修「上下到某个限度就滑不动」与偶发顿挫：
 *  ④ pitch 原为 asin(参数.coerceIn(-1,1))，姿态超过 ±90° 后参数被钳死、pitch 恒为 ±π/2，
 *     上下彻底卡住；改用 atan2 的完整角（±90° 内数值一致，永不饱和），配合 clampAngle 防绕回跳变；
 *  ⑤ 慢漂移基线在"手在动"时按角速度连续冻结，否则会把持续倾斜整个吃掉，光标只能走有限距离；
 *  ⑥ 输出周期 10ms→12ms（减轻蓝牙 HID 通道拥塞）、平滑系数 0.5→0.65，
 *     且限幅时不再覆盖累积池、不再丢弃超出部分的移动量。
 *
 * 无 Rotation Vector 的老表自动回退到陀螺仪积分，并同样走平滑输出池。
 */
class GestureEngine(
    context: Context,
    private val onMove: (dx: Int, dy: Int) -> Unit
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

    @Volatile
    var enabled = false

    // ---- 姿态路径状态（Rotation Vector）----
    private var baseYaw = 0.0
    private var basePitch = 0.0
    private var lastEffYaw = 0.0
    private var lastEffPitch = 0.0
    private var lastRotTs = 0L
    private var firstFrame = true
    // 原始姿态角（未减基线），用于算真实角速度、判断"是否在主动移动"
    private var lastRawYaw = 0.0
    private var lastRawPitch = 0.0

    // ---- 统一平滑输出池 ----
    private var accumX = 0.0
    private var accumY = 0.0
    private val outHandler = Handler(Looper.getMainLooper())
    private var outRunning = false
    private val outRunnable = object : Runnable {
        override fun run() {
            // stop() 之后不再自我续期，否则会留下每 10ms 空转的定时器（后台耗电 + 持有页面引用）
            if (!outRunning) return
            if (enabled) {
                flushSmooth()
            } else {
                // 禁用时清空，避免恢复瞬间突然跳一大格
                accumX = 0.0
                accumY = 0.0
            }
            outHandler.postDelayed(this, OUT_INTERVAL_MS)
        }
    }

    // ---- 陀螺仪回退状态 ----
    private var lastGyroTs = 0L
    private var smoothX = 0f
    private var smoothY = 0f

    companion object {
        // 角度(rad) → 像素 的基准增益，再乘灵敏度档位；对齐 WearMouse 手感
        const val CURSOR_SPEED = 800.0
        // 单帧/单次吐出的像素上限（HID 报告 int8 上限 127，留余量）
        const val MAX_STEP = 96
        // 陀螺仪回退用
        const val SMOOTH = 0.4f
        const val MIN_DT_MS = 4f
        const val MAX_DT_MS = 64f

        // ---- 3.6.0 丝滑参数 ----
        // 慢漂移基线时间常数(秒)：比它更慢的姿态变化被当漂移吸收，快速移动放行
        const val BASE_TAU_S = 0.5
        // 姿态角死区(rad)：静止时的微小抖动归零（约 0.023°）
        const val ANGLE_DEADZONE = 0.0004
        // 平滑输出周期(ms)：4.5.0 由 10ms 调到 12ms（约 83Hz）。
        // 10ms 几乎顶满蓝牙 HID interrupt 通道，报告堆积会造成"一顿一顿"。
        const val OUT_INTERVAL_MS = 12L
        // 指数平滑：每次吐出 pending 的比例，剩余留下一帧（调高减少滞后）
        const val OUT_SMOOTH = 0.65
        // 4.5.0：基线冻结参考角速度(rad/s)。手不动→基线正常吸收漂移；
        // 手在动→基线跟得极慢，姿态角变化能完整变成位移，不会"到某个角度就滑不动"。
        const val BASE_FREEZE_RATE = 0.25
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

        // 佩戴方式：旋转四元数虚部 x/y，校正手腕佩戴造成的轴向旋转（斜着走的根因）
        // 对齐 WearMouse：左腕逆时针 90°、右腕顺时针 90°
        when (settings.wearIndex) {
            1 -> { val x = q1; q1 = -q2; q2 = x }   // 左手腕
            2 -> { val x = q1; q1 = q2; q2 = -x }   // 右手腕
        }

        // 提取两个正交旋转角（WearMouse 官方公式）
        val yaw = atan2(2 * (q0 * q3 - q1 * q2), 1 - 2 * (q1 * q1 + q3 * q3))
        // 4.5.0 修「上下到某个限度就滑不动」：原来用 asin(参数.coerceIn(-1,1))，
        // 姿态超过 ±90° 时参数被钳到 ±1，pitch 恒为 ±π/2 再也不变，上下彻底卡死。
        // 改成 atan2 的完整角：±90° 内与 asin 数值一致，但永不饱和、也不前后折返。
        val pitch = atan2(2 * (q0 * q1 + q2 * q3), 1 - 2 * (q1 * q1 + q2 * q2))
        if (yaw.isNaN() || pitch.isNaN()) return

        // 时间步长（秒），用于让基线跟踪速度与帧率无关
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

        // 真实角速度（用未减基线的原始姿态角算），判断此刻是不是"手在主动移动"
        val rawDYaw = clampAngle(lastRawYaw - yaw)
        val rawDPitch = lastRawPitch - pitch
        lastRawYaw = yaw
        lastRawPitch = pitch
        val rate = max(abs(rawDYaw), abs(rawDPitch)) / dt
        val k = rate / BASE_FREEZE_RATE
        // 连续过渡、无开关效应：静止时 freeze≈1（正常吸收漂移），
        // 移动时 freeze→0（基线几乎冻结，姿态变化完整映射成光标位移）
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

        // 线性软死区：静止微抖归零，有意移动按比例线性放行（无 pow 开关效应）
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
        accumX += px
        accumY += py
    }

    /**
     * 平滑吐出：每 10ms 把 pending 池按比例吐出（指数平滑），残差保留。
     * 每帧吐 OUT_SMOOTH 比例 + 不足 1px 但已累积到 ≥1px 时保底吐 1px，
     * 保证"慢速也能连续动、快速不会滞后"，且单帧限幅防止瞬间跳变。
     */
    private fun flushSmooth() {
        var px = accumX
        var py = accumY
        val mag = max(abs(px), abs(py))
        // 只限制「本帧吐出的量」，不再把 accum 覆盖成限幅后的值。
        // 旧逻辑会丢掉超出 MAX_STEP 的那部分移动量，大幅摆腕时表现为"突然少一截"的顿挫。
        if (mag > MAX_STEP) {
            val s = MAX_STEP / mag
            px *= s
            py *= s
        }
        var dx = (px * OUT_SMOOTH).toInt()
        var dy = (py * OUT_SMOOTH).toInt()
        if (dx == 0 && abs(px) >= 1.0) dx = if (px > 0.0) 1 else -1
        if (dy == 0 && abs(py) >= 1.0) dy = if (py > 0.0) 1 else -1
        accumX -= dx
        accumY -= dy
        if (dx != 0 || dy != 0) onMove(dx, dy)
    }

    /** 陀螺仪回退（无 Rotation Vector 的老表）：保留积分逻辑 + 佩戴符号，同样走平滑输出池 */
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
        // 陀螺仪路径沿用旧的佩戴镜像符号（四元数路径已在四元数层校正）
        val wearSx = if (settings.wearIndex == 1) -1 else 1
        val wearSy = if (settings.wearIndex == 2) -1 else 1
        mx *= signs.first * wearSx
        my *= signs.second * wearSy

        accumX += mx.toDouble()
        accumY += my.toDouble()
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
        accumX = 0.0
        accumY = 0.0
        lastGyroTs = 0L
        smoothX = 0f
        smoothY = 0f
    }

    fun start() {
        val sm = sensorManager ?: return
        resetFilters()
        try {
            val s = if (useRotation) rotationSensor else gyroSensor
            // FASTEST：采样更密，配合平滑输出池让光标连续跟手
            if (s != null) sm.registerListener(this, s, SensorManager.SENSOR_DELAY_FASTEST)
        } catch (e: Throwable) {
            Log.e("GestureEngine", "注册传感器监听失败（已忽略）", e)
        }
        if (!outRunning) {
            outRunning = true
            outHandler.post(outRunnable)
        }
    }

    fun stop() {
        try {
            sensorManager?.unregisterListener(this)
        } catch (e: Throwable) {
            Log.e("GestureEngine", "注销传感器监听失败（已忽略）", e)
        }
        outRunning = false
        outHandler.removeCallbacks(outRunnable)
        resetFilters()
    }

    /** 传感器是否可用（Rotation Vector 或陀螺仪，二选一） */
    fun available(): Boolean = rotationSensor != null || gyroSensor != null
}
