package com.ribbon.gateway.store

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 签到失败后要不要做健康检查的规则。纯逻辑，CI 直接执行。
 *
 * 背景：8 个渠道的 checkin() 对 401 一律返回 Failed(message)，没有 errorKind。
 * 失效账号每轮批量都被重试、永远不进问题账号页。
 */
class CheckinHealthRuleTest {

    private val now = 100_000_000L

    @Test
    fun `签到成功不查`() {
        assertFalse(CheckinHealthRule.shouldProbe(result = null, creditsCheckedAtMs = 0, nowMs = now))
    }

    @Test
    fun `签到失败且额度不新鲜：查`() {
        assertTrue(CheckinHealthRule.shouldProbe(CheckinHealthRule.Outcome.FAILED, creditsCheckedAtMs = now - 7 * 3600_000L, nowMs = now))
        assertTrue(CheckinHealthRule.shouldProbe(CheckinHealthRule.Outcome.FAILED, creditsCheckedAtMs = 0, nowMs = now))
    }

    @Test
    fun `签到失败但 6 小时内查过额度：不查（避免重复打上游）`() {
        assertFalse(CheckinHealthRule.shouldProbe(CheckinHealthRule.Outcome.FAILED, creditsCheckedAtMs = now - 3600_000L, nowMs = now))
    }

    @Test
    fun `没有签到活动不算失败：不查`() {
        assertFalse(CheckinHealthRule.shouldProbe(CheckinHealthRule.Outcome.NOT_ELIGIBLE, creditsCheckedAtMs = 0, nowMs = now))
    }

    @Test
    fun `已签过：不查`() {
        assertFalse(CheckinHealthRule.shouldProbe(CheckinHealthRule.Outcome.ALREADY, creditsCheckedAtMs = 0, nowMs = now))
    }
}
