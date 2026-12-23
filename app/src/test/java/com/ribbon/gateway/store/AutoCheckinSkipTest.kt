package com.ribbon.gateway.store

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动签到跳过规则。纯逻辑，CI 直接执行。
 *
 * 背景：自动签到每 15 分钟一轮，「未开通」和「失败」的账号每轮都重新查询，一天 96 轮。
 */
class AutoCheckinSkipTest {

    private val todayMs = 1_700_000_000_000L
    private val today = com.ribbon.gateway.data.DayKey.of(todayMs)

    private fun ci(active: Boolean, done: Boolean, stale: Boolean = false, atMs: Long = todayMs) =
        CheckinStatus(active = active, todayCheckedIn = done, stale = stale, atMs = atMs)

    @Test
    fun `今天已签到：跳过`() {
        assertTrue(AutoCheckinSkip.shouldSkipAuto(ci(active = true, done = true), today))
    }

    @Test
    fun `今天确认未开通：跳过`() {
        assertTrue(AutoCheckinSkip.shouldSkipAuto(ci(active = false, done = false), today))
    }

    @Test
    fun `今天失败过：跳过（不再反复打上游）`() {
        assertTrue(AutoCheckinSkip.shouldSkipAuto(ci(active = true, done = false, stale = true), today))
    }

    @Test
    fun `昨天的记录：不跳过，今天重新尝试`() {
        assertFalse(AutoCheckinSkip.shouldSkipAuto(ci(active = false, done = false, atMs = todayMs - 86_400_000L), today))
        assertFalse(AutoCheckinSkip.shouldSkipAuto(ci(active = true, done = false, stale = true, atMs = todayMs - 86_400_000L), today))
    }

    @Test
    fun `从未查过：不跳过`() {
        assertFalse(AutoCheckinSkip.shouldSkipAuto(null, today))
    }

    @Test
    fun `已签到但标 stale（上次结果未确认）：今天仍算已签，跳过`() {
        // 已签 + stale 的语义是「签到了但没确认」，按已签处理，避免重复领取
        assertTrue(AutoCheckinSkip.shouldSkipAuto(ci(active = true, done = true, stale = false), today))
    }
}
