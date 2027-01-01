package com.watchpcremote

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Choreographer
import android.widget.ScrollView
import kotlin.math.abs

/**
 * 表冠/按键「平滑滚动」统一辅助(首页不操控模式、设置首页、设置详情、帮助页共用)。
 *
 * 旧实现是离散步进：每次表冠事件直接 scrollBy 一大步(设置页 72dp/60ms、首页 18dp/16ms)，
 * 于是一格一格蹦，看起来一顿一顿。
 *
 * 3.2.0 起改为平滑跟随：
 *  - 每次表冠事件只把「目标位置 target」累加一小步；
 *  - 用 Choreographer 按屏幕刷新率逐帧把「当前位置 current」朝 target 逼近(缓动 EASE)，
 *    越接近越慢，转的时候内容连续跟着走，松手后平滑停下；
 *  - 到位即停止动画帧，不空转耗电。
 *
 * 同时保留：表冠方向反转(invertCrown)、震动反馈、极短节流防按键重复。全程异常兜底。
 */
class CrownScrollHelper(
    context: Context,
    private val settings: Settings,
    private val enableVibration: Boolean = true
) {

    init {
        CrownHaptics.bind(context)
    }

    private val choreographer: Choreographer = Choreographer.getInstance()

    private var viewRef: ScrollView? = null
    private var target = 0f      // 目标滚动位置
    private var current = 0f     // 当前动画位置
    private var animating = false
    private var lastEvent = 0L

    /**
     * 表冠滚动一次。forward=true 表示向下。
     * @return 是否真正产生了滚动(被节流/视图为空时返回 false)
     */
    fun scroll(view: ScrollView?, forward: Boolean, stepDp: Int, density: Float): Boolean {
        if (view == null) return false
        return try {
            val now = System.currentTimeMillis()
            if (now - lastEvent < 12L) return false   // 极短节流，防同一 tick 或按键重复
            lastEvent = now

            var dir = if (forward) 1 else -1
            if (settings.invertCrownEffective) dir = -dir

            // 换了视图/首次绑定：从当前实际位置重新起算，避免与手指拖动失步
            if (viewRef !== view) {
                viewRef = view
                current = view.scrollY.toFloat()
                target = current
            }

            val step = stepDp * density
            // 最大可滚动距离 = 子内容总高 - 视口高(computeVerticalScrollRange 是 protected，这里手动算)
            // child.height 已含其自身 padding；再加一点余量，交给系统 scrollTo 自行 clamp 兜底
            val contentHeight = if (view.childCount > 0) view.getChildAt(0).height else 0
            val max = (contentHeight - view.height).coerceAtLeast(0)
            target = (target + dir * step).coerceIn(0f, max.toFloat())

            if (enableVibration) CrownHaptics.tick(settings)
            startAnim()
            true
        } catch (e: Throwable) {
            false
        }
    }

    private fun startAnim() {
        if (animating) return
        animating = true
        current = viewRef?.scrollY?.toFloat() ?: target
        try {
            choreographer.postFrameCallback(frame)
        } catch (e: Throwable) {
            animating = false
        }
    }

    /**
     * 立即停止正在进行的平滑滚动(快捷键页长按拖动时调用)。
     * 否则表冠/上下键触发的缓动动画会在拖动过程中继续把列表慢慢推走，
     * 导致被拖的格子位置漂移、排序错乱。
     */
    fun stop() {
        try {
            choreographer.removeFrameCallback(frame)
            animating = false
            viewRef?.let { v ->
                target = v.scrollY.toFloat()
                current = target
            }
        } catch (e: Throwable) {
            // 忽略，停止动画失败不影响拖动
        }
    }

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val v = viewRef
            if (v == null) {
                animating = false
                return
            }
            try {
                val diff = target - current
                if (abs(diff) < 0.6f) {
                    current = target
                    v.scrollTo(v.scrollX, target.toInt())
                    animating = false   // 到位即停，不空转
                    return
                }
                current += diff * EASE
                v.scrollTo(v.scrollX, current.toInt())
                choreographer.postFrameCallback(this)
            } catch (e: Throwable) {
                animating = false
            }
        }
    }

    companion object {
        // 每帧朝目标靠近的比例：越小越柔和、越大越跟手。0.22 约 12 帧(200ms)到位。
        private const val EASE = 0.22f
    }
}

/**
 * 10.1.0 全应用统一的表冠震动节流器（首页、设置页、蓝牙页、帮助页共用）。
 *
 * 为什么需要它：小米等实体表冠一次旋转会连续上报大量 ACTION_SCROLL 事件，
 * 旧版只按「每 N 次」节流，即使调到「每5次」仍然震得飞快。
 * 现在改为「每 N 次 + 最小时间间隔」双节流，并对小米手表自动延长冷却、
 * 限制单次时长和振幅。
 *
 * 特别注意：小米 OS3 把系统 CLOCK_TICK / SEGMENT_FREQUENT_TICK 预定义触觉
 * 错误映射到 TEXTURE_TICK，会导致持续震动，因此这里绝不使用
 * createPredefined(EFFECT_TICK)，统一用极短 oneShot + 低振幅。
 */
object CrownHaptics {
    private var vibrator: Vibrator? = null
    private var lastAt = 0L
    private var count = 0

    fun bind(context: Context) {
        try {
            if (vibrator == null) {
                vibrator = context.applicationContext
                    .getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (e: Throwable) {
            vibrator = null
        }
    }

    fun tick(settings: Settings) {
        try {
            val ms = settings.vibrationMs
            if (ms <= 0) return
            count++
            if (count % settings.vibrationEvery != 0) return
            // 10.2.1：用单调时钟，避免用户改系统时间后冷却误判（卡住或瞬间连震）
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastAt < settings.vibrationCooldownMs) return
            val v = vibrator ?: return
            lastAt = now
            val xiaomi = settings.isXiaomiWatchDevice()
            // 10.2.0：新增「高」档。三星等线性马达直接给足 50ms 满振幅；
            // 小米实体表冠平时仍收紧到 14ms/60，只有明确选「高」才放宽到 24ms/110。
            val high = settings.vibrationIndex == settings.vibrationLevels.lastIndex
            val duration = if (xiaomi) ms.coerceAtMost(if (high) 24L else 14L) else ms
            val amplitude = if (xiaomi) (if (high) 110 else 60) else VibrationEffect.DEFAULT_AMPLITUDE
            try {
                v.vibrate(VibrationEffect.createOneShot(duration, amplitude))
            } catch (e: Exception) {
                @Suppress("DEPRECATION")
                v.vibrate(duration)
            }
        } catch (e: Throwable) {
            // 忽略，震动失败不影响滚动
        }
    }
}
