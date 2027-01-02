package com.ribbon.gateway.store

import com.ribbon.gateway.data.BreakerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 账号状态判定的检查用例。纯逻辑，CI 直接执行。
 */
class AccountStatusKindTest {

    private val now = 1_700_000_000_000L

    private fun acc(
        authInvalid: Boolean = false,
        lastErrorKind: String = "",
        expiresAtMs: Long = 0L,
        refreshToken: String = "",
        refreshExpiresAtMs: Long = 0L,
        riskFlagged: Boolean = false,
        rateLimitedUntilMs: Long = 0L,
        credits: Double = -1.0,
        creditsCheckedAtMs: Long = 0L,
        enabled: Boolean = true,
    ) = Account(
        uid = "u", provider = "p", accessToken = "t",
        authInvalid = authInvalid, lastErrorKind = lastErrorKind, expiresAtMs = expiresAtMs,
        refreshToken = refreshToken, refreshExpiresAtMs = refreshExpiresAtMs,
        riskFlagged = riskFlagged, riskClearAt = if (riskFlagged) now + 60_000 else 0L,
        rateLimitedUntilMs = rateLimitedUntilMs, credits = credits, enabled = enabled,
        creditsCheckedAtMs = creditsCheckedAtMs,
    )

    @Test
    fun `凭据失效：需人工，排最前`() {
        val s = AccountStatusKind.of(acc(authInvalid = true), now, breaker = null)
        assertEquals(AccountStatusKind.Kind.DEAD, s.kind)
        assertTrue(s.needsManual)
        assertTrue(AccountStatusKind.shouldList(s))
    }

    @Test
    fun `风控中：不需人工，到时自动解除`() {
        val s = AccountStatusKind.of(acc(riskFlagged = true), now, breaker = null)
        assertEquals(AccountStatusKind.Kind.RISK, s.kind)
        assertFalse(s.needsManual)
        assertTrue("要带剩余时间：${s.detail}", s.detail.contains("解除"))
    }

    @Test
    fun `凭据过期无法续期：需人工；能续期则算待续期`() {
        assertTrue(AccountStatusKind.of(acc(expiresAtMs = now - 1), now, null).needsManual)
        // 能续期的号原先落到 FINE：既不显示也不参与选号，账号凭空消失。
        // 现在必须列为「待续期」——可见、不需人工、续期成功就恢复。
        val stale = AccountStatusKind.of(
            acc(expiresAtMs = now - 1, refreshToken = "r", refreshExpiresAtMs = now + 1), now, null)
        assertEquals(AccountStatusKind.Kind.STALE, stale.kind)
        assertFalse("续期即可，不该要用户重新登录", stale.needsManual)
        assertTrue("必须可见，不能凭空消失", AccountStatusKind.shouldList(stale))
    }

    @Test
    fun `过期的 0 额度不再显示无额度（路由早已放行，文案不能反着说）`() {
        // 7 小时前查到的 0：选号侧 noCreditsNow 已放它回去接请求，
        // 状态页若仍显示「无额度·已暂停选号」就与实际行为相反，且永久留在问题列表。
        val stale = AccountStatusKind.of(
            acc(credits = 0.0, creditsCheckedAtMs = now - 7 * 3600_000L), now, null)
        assertEquals(AccountStatusKind.Kind.FINE, stale.kind)
        assertFalse(AccountStatusKind.shouldList(stale))
    }

    @Test
    fun `渠道不支持续期时过期号归已过期，不给点不动的续期按钮`() {
        val s = AccountStatusKind.of(
            acc(expiresAtMs = now - 1, refreshToken = "r", refreshExpiresAtMs = now + 1),
            now, null, supportsRefresh = false)
        assertEquals(AccountStatusKind.Kind.EXPIRED, s.kind)
    }

    @Test
    fun `熔断中：列出，不需人工，带剩余时间`() {
        val s = AccountStatusKind.of(acc(), now, breaker = BreakerState.OPEN, breakerRemainMs = 90_000)
        assertEquals(AccountStatusKind.Kind.BREAKING, s.kind)
        assertFalse(s.needsManual)
        assertTrue("应显示分钟：${s.detail}", s.detail.contains("分钟"))
    }

    @Test
    fun `半开试探中也算熔断`() {
        assertEquals(AccountStatusKind.Kind.BREAKING, AccountStatusKind.of(acc(), now, BreakerState.HALF_OPEN).kind)
    }

    @Test
    fun `熔断文案：到期前带剩余分钟，到期后说下个请求验证`() {
        val remaining = AccountStatusKind.of(acc(), now, BreakerState.OPEN, breakerRemainMs = 90_000)
        assertEquals("熔断中，2 分钟后解除", remaining.detail)
        val due = AccountStatusKind.of(acc(), now, BreakerState.OPEN, breakerRemainMs = 0)
        assertEquals("熔断已到期，下个请求验证后恢复", due.detail)
        assertEquals("恢复中，下一个请求验证",
            AccountStatusKind.of(acc(), now, BreakerState.HALF_OPEN).detail)
    }

    @Test
    fun `剩余分钟向上取整`() {
        // 61 秒：原先 61/60=1 显示「1 分钟」，实际还剩 1 分 01 秒，按 2 分钟报
        val s = AccountStatusKind.of(acc(), now, BreakerState.OPEN, breakerRemainMs = 61_000)
        assertEquals("熔断中，2 分钟后解除", s.detail)
        val exact = AccountStatusKind.of(acc(), now, BreakerState.OPEN, breakerRemainMs = 120_000)
        assertEquals("熔断中，2 分钟后解除", exact.detail)
        val under = AccountStatusKind.of(acc(), now, BreakerState.OPEN, breakerRemainMs = 59_000)
        assertEquals("熔断中，59 秒后解除", under.detail)
    }

    @Test
    fun `待续期文案缩短`() {
        val stale = AccountStatusKind.of(
            acc(expiresAtMs = now - 1, refreshToken = "r", refreshExpiresAtMs = now + 1), now, null)
        assertEquals("凭据过期，等待自动续期(或点续期)", stale.detail)
    }

    @Test
    fun `冷却中：列出，不需人工`() {
        val s = AccountStatusKind.of(acc(rateLimitedUntilMs = now + 30_000), now, null)
        assertEquals(AccountStatusKind.Kind.COOLING, s.kind)
        assertTrue(AccountStatusKind.shouldList(s))
    }

    @Test
    fun `无额度：单独一类，不算冷却（不会自动恢复）`() {
        // 刚查到的 0 额度（creditsCheckedAtMs 在新鲜期内）
        val s = AccountStatusKind.of(
            acc(credits = 0.0, creditsCheckedAtMs = now - 60_000), now, null)
        assertEquals(AccountStatusKind.Kind.NO_CREDITS, s.kind)
        assertTrue("要列出：${s.kind}", AccountStatusKind.shouldList(s))
        assertFalse("无额度不需要人工确认：${s.needsManual}", s.needsManual)
    }

    @Test
    fun `正常账号和停用账号不列出`() {
        assertFalse(AccountStatusKind.shouldList(AccountStatusKind.of(acc(), now, BreakerState.CLOSED)))
        assertFalse(AccountStatusKind.shouldList(AccountStatusKind.of(acc(enabled = false), now, null)))
    }

    @Test
    fun `严重度优先：失效压过风控，风控压过熔断`() {
        assertEquals(AccountStatusKind.Kind.DEAD, AccountStatusKind.of(acc(authInvalid = true, riskFlagged = true), now, BreakerState.OPEN).kind)
        assertEquals(AccountStatusKind.Kind.RISK, AccountStatusKind.of(acc(riskFlagged = true), now, BreakerState.OPEN).kind)
    }

    @Test
    fun `需人工的排在自动恢复的前面`() {
        val dead = AccountStatusKind.of(acc(authInvalid = true), now, null)
        val breaking = AccountStatusKind.of(acc(), now, BreakerState.OPEN)
        assertTrue(AccountStatusKind.order(dead) < AccountStatusKind.order(breaking))
    }
}
