package com.ribbon.gateway.store

import com.ribbon.gateway.core.TimeSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「无额度账号不参与选号」规则的检查用例。纯逻辑，CI 直接执行。
 *
 * 背景：201 个账号上游额度返回 0，但选号只按额度排序、不排除——
 * 它们仍会被选中发请求，得到「额度不足」白白消耗一次尝试，
 * 用户点「恢复」也修不好（上游仍是 0）。
 */
class AccountNoCreditsTest {

    private val now = TimeSource.millis()

    private fun acc(
        credits: Double,
        checkedAt: Long,
        enabled: Boolean = true,
        token: String = "t",
    ) = Account(
        uid = "u", provider = "p", accessToken = token,
        credits = credits, creditsCheckedAtMs = checkedAt, enabled = enabled,
    )

    @Test
    fun `刚查到 0 额度：算无额度，不参与选号`() {
        val a = acc(credits = 0.0, checkedAt = now - 60_000)
        assertTrue(a.noCreditsNow(now))
        assertFalse(a.isAvailableAt(now))
    }

    @Test
    fun `有额度：正常参与选号`() {
        val a = acc(credits = 100.0, checkedAt = now - 60_000)
        assertFalse(a.noCreditsNow(now))
        assertTrue(a.isAvailableAt(now))
    }

    @Test
    fun `额度未知（从未查过，-1）：不算无额度`() {
        val a = acc(credits = -1.0, checkedAt = 0)
        assertFalse(a.noCreditsNow(now))
        assertTrue(a.isAvailableAt(now))
    }

    @Test
    fun `0 额度超过新鲜期：放回来再试，不被永久挡住`() {
        val fresh = now - Account.NO_CREDITS_FRESH_MS + 60_000
        val stale = now - Account.NO_CREDITS_FRESH_MS
        assertTrue("新鲜期内仍排除", acc(0.0, fresh).noCreditsNow(now))
        assertFalse("过期后放回", acc(0.0, stale).noCreditsNow(now))
        assertTrue(acc(0.0, stale).isAvailableAt(now))
    }

    @Test
    fun `停用或凭据失效的号：不管额度都不参与选号`() {
        assertFalse(acc(credits = 100.0, checkedAt = now, enabled = false).isAvailableAt(now))
        assertFalse(acc(credits = 100.0, checkedAt = now, token = "").isAvailableAt(now))
    }
}
