package com.ribbon.gateway.ui.screen.channels

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 签到徽标判定的检查用例。纯逻辑，CI 直接执行。
 *
 * 背景：原来只要「最近一次签到失败记录」存在就显示「签到失败」，而该记录只在下次
 * 签到成功时才清。没再签到就一直挂着，看起来像当前状态。
 * 改成只把**今天**的失败显示为「签到失败」，隔天自动变回「未签」。
 */
class CheckinBadgeTest {

    private val today = "2026-12-23"
    private val todayMs = 1_000_000L
    private val yesterdayMs = todayMs - 86_400_000L

    @Test
    fun `今天签到了显示已签`() {
        assertEquals(CheckinBadge.SIGNED, CheckinBadge.decide(checkedInToday = true, failedAtDay = null, today))
    }

    @Test
    fun `今天失败了显示签到失败`() {
        assertEquals(CheckinBadge.FAILED, CheckinBadge.decide(false, today, today))
    }

    @Test
    fun `昨天的失败不再显示失败`() {
        assertEquals(CheckinBadge.WAITING, CheckinBadge.decide(false, "2026-12-22", today))
    }

    @Test
    fun `没有记录显示未签`() {
        assertEquals(CheckinBadge.WAITING, CheckinBadge.decide(false, null, today))
    }

    @Test
    fun `今天签到了即使有失败记录也显示已签`() {
        // 失败后重试成功的场景：成功优先
        assertEquals(CheckinBadge.SIGNED, CheckinBadge.decide(true, today, today))
    }
    @Test
    fun `上次查到已签时 stale 查询失败不显签到失败`() {
        // 用户实测：卡片同时出现「已签 · 待确认」和「签到失败」，矛盾
        assertEquals(CheckinBadge.SIGNED, CheckinBadge.decideForBadge(lastKnownCheckedIn = true, failedAtDay = today, today))
        assertEquals(CheckinBadge.SIGNED, CheckinBadge.decideForBadge(true, null, today))
    }

    @Test
    fun `没签过且今天失败才显签到失败`() {
        assertEquals(CheckinBadge.FAILED, CheckinBadge.decideForBadge(false, today, today))
        assertEquals(CheckinBadge.WAITING, CheckinBadge.decideForBadge(false, null, today))
    }
}
