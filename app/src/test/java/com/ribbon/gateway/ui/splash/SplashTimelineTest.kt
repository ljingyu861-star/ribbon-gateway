package com.ribbon.gateway.ui.splash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 开屏（星尘汇聚）时间轴的检查用例。纯逻辑，不依赖 Compose，CI 直接执行。
 */
class SplashTimelineTest {

    @Test
    fun `粒子参数是确定的且在合理范围`() {
        val a = (0 until SplashTimeline.PARTICLES).map { SplashTimeline.particle(it) }
        val b = (0 until SplashTimeline.PARTICLES).map { SplashTimeline.particle(it) }
        assertEquals(a, b)
        assertTrue(a.all { it.radiusFrac in 0.35f..1f })
        assertTrue(a.all { it.delayMs in 0..SplashTimeline.DUST_SPREAD })
        // 粒子要散在整圈，不能挤在一起
        val angles = a.map { it.angleRad }.sorted()
        assertTrue(angles.first() < 1f && angles.last() > 5f)
    }

    @Test
    fun `暗幕只轻微压暗且淡到透明，背景一开始就要看得见`() {
        assertTrue("起始太重会像没有背景：${SplashTimeline.veilAlpha(0L)}", SplashTimeline.veilAlpha(0L) in 0.45f..0.6f)
        assertEquals(0f, SplashTimeline.veilAlpha(SplashTimeline.VEIL_DUR), 0.001f)
        assertTrue(SplashTimeline.veilAlpha(SplashTimeline.VEIL_DUR / 2) < SplashTimeline.veilAlpha(0L))
    }

    @Test
    fun `图标在粒子汇聚后才出现并带一点回弹`() {
        assertEquals(0f, SplashTimeline.logoAlpha(SplashTimeline.LOGO_AT - 1), 0.001f)
        assertEquals(1f, SplashTimeline.logoAlpha(SplashTimeline.LOGO_AT + SplashTimeline.LOGO_DUR), 0.001f)
        val scales = (SplashTimeline.LOGO_AT..SplashTimeline.LOGO_AT + SplashTimeline.LOGO_DUR step 20)
            .map { SplashTimeline.logoScale(it.toLong()) }
        assertTrue("最小不小于 0.7：${scales.min()}", scales.min() >= 0.69f)
        assertTrue("最大有回弹但不超过 1.12：${scales.max()}", scales.max() in 1.01f..1.12f)
    }

    @Test
    fun `粒子在自己的延迟后才开始移动并最终到达`() {
        val p = SplashTimeline.particle(7)
        val start = SplashTimeline.DUST_START + p.delayMs
        assertEquals(0f, SplashTimeline.dustProgress(start - 1, p), 0.001f)
        assertEquals(1f, SplashTimeline.dustProgress(start + SplashTimeline.DUST_TRAVEL, p), 0.001f)
        val mid = SplashTimeline.dustProgress(start + SplashTimeline.DUST_TRAVEL / 2, p)
        assertTrue("中途应在 0 和 1 之间：$mid", mid > 0.4f && mid < 0.99f)
    }

    @Test
    fun `内容就绪再早也不早于最短展示时间，再晚也不超过最长`() {
        assertEquals(SplashTimeline.MIN_SHOW.toLong(), SplashTimeline.exitStartMs(0L))
        // 内容在 2.2s 就绪：早于最短展示，仍要等到最短展示
        assertEquals(SplashTimeline.MIN_SHOW.toLong(), SplashTimeline.exitStartMs(2200L))
        // 内容在 3.5s 才就绪：晚于最短展示，就绪即退
        assertEquals(3500L, SplashTimeline.exitStartMs(3500L))
        assertEquals(SplashTimeline.MAX_SHOW.toLong(), SplashTimeline.exitStartMs(99_000L))
    }

    @Test
    fun `退场前覆盖层不透明，退场结束后完全透明并标记完成`() {
        val exit = SplashTimeline.exitStartMs(0L)
        assertEquals(1f, SplashTimeline.overlayAlpha(exit - 1, exit), 0.001f)
        assertEquals(0f, SplashTimeline.overlayAlpha(exit + SplashTimeline.EXIT_DUR, exit), 0.001f)
        assertTrue(!SplashTimeline.finished(exit + SplashTimeline.EXIT_DUR - 1, exit))
        assertTrue(SplashTimeline.finished(exit + SplashTimeline.EXIT_DUR, exit))
    }

    @Test
    fun `关闭动效时没有粒子且快速通过`() {
        val t = SplashTimeline.forReduceMotion()
        assertEquals(0, t.particles)
        assertTrue(t.exitStartMs(0L) <= 800L)
        assertEquals(0f, t.dustProgress(10_000L, SplashTimeline.particle(0)), 0.001f)
    }

    @Test
    fun `退场必须晚于所有元素播完并留一点停留`() {
        // 这是真实踩过的坑：最短展示 1.6s，但图标 2.05s、名字 2.5s 才播完，
        // 结果动画没放完就被盖掉，用户看到的是"没播完就进去了"。
        val lastElement = maxOf(
            SplashTimeline.LOGO_AT + SplashTimeline.LOGO_DUR,
            SplashTimeline.NAME_AT + SplashTimeline.NAME_DUR,
            SplashTimeline.DUST_START + SplashTimeline.DUST_SPREAD + SplashTimeline.DUST_TRAVEL,
        )
        assertTrue(
            "最短展示 ${SplashTimeline.MIN_SHOW}ms 要不早于最后一个元素播完 + 300ms（${lastElement + 300}ms）",
            SplashTimeline.MIN_SHOW >= lastElement + 300,
        )
        assertTrue(SplashTimeline.MAX_SHOW > SplashTimeline.MIN_SHOW)
    }
}
