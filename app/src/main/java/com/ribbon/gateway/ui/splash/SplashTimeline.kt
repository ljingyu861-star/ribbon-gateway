package com.ribbon.gateway.ui.splash

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 开屏（星尘汇聚）的时间轴：每个元素的透明度/位置都是「已过时间」的纯函数，
 * 不依赖 Compose，可以单独检查。界面每帧只是按时间取值渲染。
 *
 * 节奏（默认）：
 * - 0ms      近黑暗幕盖住壁纸，随后 1.6s 内淡出，壁纸渐显
 * - 150ms+   星尘从四周向中心汇聚（每颗有自己的延迟，1.1s 到位后消散）
 * - 1050ms   图标从 0.7 倍带一点回弹落到原位，外圈蓝光呼吸一下
 * - 1500ms   名字浮现
 * - 退场     内容就绪后开始，但不早于 [MIN_SHOW]、不晚于 [MAX_SHOW]，0.35s 淡出
 */
class SplashTimeline(
    /** 星尘数量；0 = 关闭动效时不画。 */
    val particles: Int,
    private val dustStartMs: Long,
    private val dustSpreadMs: Long,
    private val dustTravelMs: Long,
    private val logoAtMs: Long,
    private val logoDurMs: Long,
    private val glowAtMs: Long,
    private val nameAtMs: Long,
    private val nameDurMs: Long,
    private val veilDurMs: Long,
    private val minShowMs: Long,
    private val maxShowMs: Long,
    private val exitDurMs: Long,
) {

    /** 一颗星尘：从哪个角度、多远处出发，延迟多久。 */
    data class Particle(val angleRad: Float, val radiusFrac: Float, val delayMs: Long)

    /**
     * 第 [index] 颗星尘的参数。用固定的伪随机（按序号播种），每次启动都一样，
     * 重组时也不会跳。
     */
    fun particle(index: Int): Particle {
        var s = (index + 1) * 2654435761L
        fun rnd(): Float {
            s = s * 6364136223846793005L + 1442695040888963407L
            return ((s ushr 33).toFloat() / (1L shl 31).toFloat()).coerceIn(0f, 0.9999f)
        }
        val angle = ((index + rnd() * 0.8f) / particles.coerceAtLeast(1)) * (2.0 * PI).toFloat()
        val radius = 0.35f + 0.65f * rnd()
        val delay = (rnd() * dustSpreadMs).toLong()
        return Particle(angle, radius, delay)
    }

    /**
     * 暗幕不透明度：轻微压暗 → 0。只用来让星尘和图标更清楚，**不能太重**——
     * 开屏的背景图要一开始就看得见，压到近黑用户会以为没有背景。
     */
    fun veilAlpha(elapsedMs: Long): Float =
        VEIL_START * (1f - easeOutCubic(frac(elapsedMs, veilDurMs)))

    /** 星尘到中心的进度：0 = 还没出发，1 = 已到位（随后消散）。 */
    fun dustProgress(elapsedMs: Long, p: Particle): Float {
        if (particles <= 0) return 0f
        val start = dustStartMs + p.delayMs
        return easeOutCubic(frac(elapsedMs - start, dustTravelMs))
    }

    fun logoAlpha(elapsedMs: Long): Float = easeOutCubic(frac(elapsedMs - logoAtMs, logoDurMs))

    /** 图标缩放：0.7 → 1，中途略微超过 1 再落回（回弹）。 */
    fun logoScale(elapsedMs: Long): Float = 0.7f + 0.3f * easeOutBack(frac(elapsedMs - logoAtMs, logoDurMs))

    /** 外圈蓝光：亮起 → 回落到 0.35 的余辉。 */
    fun glowAlpha(elapsedMs: Long): Float {
        val t = frac(elapsedMs - glowAtMs, logoDurMs)
        if (t <= 0f) return 0f
        return if (t < 0.35f) t / 0.35f else 1f - 0.65f * ((t - 0.35f) / 0.65f)
    }

    fun nameAlpha(elapsedMs: Long): Float = easeOutCubic(frac(elapsedMs - nameAtMs, nameDurMs))

    /**
     * 退场开始时刻：内容就绪就退，但不早于 [minShowMs]（动画没放完就退等于白做），
     * 也不晚于 [maxShowMs]（内容迟迟没好也不能一直挡着）。
     */
    fun exitStartMs(readyAtMs: Long): Long =
        maxOf(minShowMs, readyAtMs).coerceAtMost(maxShowMs)

    /** 覆盖层整体不透明度：退场前恒为 1，退场期间 1 → 0。 */
    fun overlayAlpha(elapsedMs: Long, exitStartMs: Long): Float =
        (1f - (elapsedMs - exitStartMs).toFloat() / exitDurMs.toFloat()).coerceIn(0f, 1f)

    fun finished(elapsedMs: Long, exitStartMs: Long): Boolean =
        elapsedMs >= exitStartMs + exitDurMs

    private fun frac(x: Long, span: Long): Float =
        (x.toFloat() / span.toFloat()).coerceIn(0f, 1f)

    private fun easeOutCubic(t: Float): Float = 1f - (1f - t) * (1f - t) * (1f - t)

    private fun easeOutBack(t: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        val u = t - 1f
        return 1f + c3 * u * u * u + c1 * u * u
    }

    companion object {
        const val PARTICLES = 36
        const val DUST_START = 150L
        const val DUST_SPREAD = 250L
        const val DUST_TRAVEL = 1100L
        const val LOGO_AT = 1050L
        const val LOGO_DUR = 1000L
        const val GLOW_AT = 1000L
        const val NAME_AT = 1500L
        const val NAME_DUR = 1000L
        const val VEIL_DUR = 1600L
        /** 起始暗幕：0.55 够压暗，又能看清背景。 */
        const val VEIL_START = 0.55f
        const val MIN_SHOW = 1600L
        const val MAX_SHOW = 3200L
        const val EXIT_DUR = 350L

        /** 默认节奏。 */
        val Default = SplashTimeline(
            particles = PARTICLES, dustStartMs = DUST_START, dustSpreadMs = DUST_SPREAD,
            dustTravelMs = DUST_TRAVEL, logoAtMs = LOGO_AT, logoDurMs = LOGO_DUR, glowAtMs = GLOW_AT,
            nameAtMs = NAME_AT, nameDurMs = NAME_DUR, veilDurMs = VEIL_DUR,
            minShowMs = MIN_SHOW, maxShowMs = MAX_SHOW, exitDurMs = EXIT_DUR,
        )

        /** 用户关闭了动效：不画星尘，图标和名字直接淡入，很快让路。 */
        fun forReduceMotion(): SplashTimeline = SplashTimeline(
            particles = 0, dustStartMs = 0, dustSpreadMs = 0, dustTravelMs = 1,
            logoAtMs = 0, logoDurMs = 400, glowAtMs = 0, nameAtMs = 100, nameDurMs = 400,
            veilDurMs = 400, minShowMs = 600, maxShowMs = 1200, exitDurMs = 250,
        )

        // 下面这些只是把默认节奏的函数暴露成静态形式，方便检查用例直接调
        fun particle(index: Int): Particle = Default.particle(index)
        fun veilAlpha(elapsedMs: Long): Float = Default.veilAlpha(elapsedMs)
        fun logoAlpha(elapsedMs: Long): Float = Default.logoAlpha(elapsedMs)
        fun logoScale(elapsedMs: Long): Float = Default.logoScale(elapsedMs)
        fun dustProgress(elapsedMs: Long, p: Particle): Float = Default.dustProgress(elapsedMs, p)
        fun exitStartMs(readyAtMs: Long): Long = Default.exitStartMs(readyAtMs)
        fun overlayAlpha(elapsedMs: Long, exitStartMs: Long): Float =
            Default.overlayAlpha(elapsedMs, exitStartMs)
        fun finished(elapsedMs: Long, exitStartMs: Long): Boolean = Default.finished(elapsedMs, exitStartMs)
    }
}
