package com.ribbon.gateway.store

import com.ribbon.gateway.core.TimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 额度查询失败不能洗白旧值。纯逻辑，CI 直接执行。
 *
 * 背景：`creditsCheckedAtMs` 原本在查询**失败**时也被写成 now，而 `credits` 保留旧值。
 * 三个消费方（noCreditsNow / totalCredits / creditsRankOf）只看 checkedAt 判新鲜，
 * 于是一次网络失败就把 6 小时前的旧值洗成「刚查过」：
 * 0 额度的号多挡 6 小时、总额把过期值当新鲜值累加。
 */
class CreditsFreshnessTest {

    private val now = TimeSource.millis()

    private fun acc(credits: Double, checkedAt: Long, attemptAt: Long) = Account(
        uid = "u", provider = "p", accessToken = "t",
        credits = credits, creditsCheckedAtMs = checkedAt,
        creditDetail = CreditSummary(failed = true, atMs = attemptAt),
    )

    @Test
    fun `失败后旧额度不再算新鲜：无额度判定要等真正重查成功`() {
        // 6 小时前查到的 0 额度，1 分钟前查询失败：不能被当成「刚查到的 0」
        val stale = now - 7 * 3600_000L
        val a = acc(credits = 0.0, checkedAt = stale, attemptAt = now - 60_000)
        assertFalse("过期 0 额度不该再挡选号", a.noCreditsNow(now))
    }

    @Test
    fun `失败不影响新鲜度判定：刚成功查到的 0 仍然挡选号`() {
        val a = acc(credits = 0.0, checkedAt = now - 60_000, attemptAt = now - 60_000)
        assertTrue("新鲜期内的 0 额度仍然要挡", a.noCreditsNow(now))
    }

    @Test
    fun `节流用最近一次尝试时间，含失败`() {
        // 从未成功查过、但刚失败过：节流要认这次尝试，不能立刻重打上游
        val a = acc(credits = -1.0, checkedAt = 0L, attemptAt = now - 60_000)
        assertEquals(now - 60_000, a.lastCreditsAttemptAtMs)
        assertTrue("刚尝试过，6 小时内不该再探测", now - a.lastCreditsAttemptAtMs < CheckinHealthRule.FRESH_MS)
    }

    @Test
    fun `节流取成功与失败两者中较新的`() {
        val a = acc(credits = 5.0, checkedAt = now - 7 * 3600_000L, attemptAt = now - 1000)
        assertEquals(now - 1000, a.lastCreditsAttemptAtMs)
    }
}
