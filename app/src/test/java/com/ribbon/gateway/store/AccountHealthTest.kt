package com.ribbon.gateway.store

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 账号健康判定的口径检查。纯逻辑，CI 直接执行。
 *
 * 口径：只有「凭据失效 / 风控中 / 凭据已过期且无法续期」算问题账号；
 * 冷却、限流、无额度是暂时状态，不算。
 */
class AccountHealthTest {

    private val now = 1_000_000L

    private fun acc(
        authInvalid: Boolean = false,
        lastErrorKind: String = "",
        expiresAtMs: Long = 0L,
        refreshToken: String = "",
        refreshExpiresAtMs: Long = 0L,
        riskFlagged: Boolean = false,
        rateLimitedUntilMs: Long = 0L,
        credits: Double = -1.0,
    ) = Account(
        uid = "u", provider = "p", accessToken = "t",
        authInvalid = authInvalid, lastErrorKind = lastErrorKind, expiresAtMs = expiresAtMs,
        refreshToken = refreshToken, refreshExpiresAtMs = refreshExpiresAtMs,
        riskFlagged = riskFlagged, riskClearAt = if (riskFlagged) now + 60_000 else 0L,
        rateLimitedUntilMs = rateLimitedUntilMs, credits = credits,
    )

    @Test
    fun `authInvalid 标记或最近错误是鉴权失败：凭据失效`() {
        assertTrue(isProblemAccount(acc(authInvalid = true), now))
        assertTrue(isProblemAccount(acc(lastErrorKind = "AuthInvalid"), now))
    }

    @Test
    fun `风控中：问题账号`() {
        assertTrue(isProblemAccount(acc(riskFlagged = true), now))
    }

    @Test
    fun `凭据过期且 refresh_token 也过期：问题账号`() {
        assertTrue(isProblemAccount(acc(expiresAtMs = now - 1, refreshToken = "r", refreshExpiresAtMs = now - 1), now))
        assertTrue(isProblemAccount(acc(expiresAtMs = now - 1, refreshToken = ""), now))
    }

    @Test
    fun `凭据过期但 refresh_token 仍有效：等自动续期，不是问题账号`() {
        assertFalse(isProblemAccount(acc(expiresAtMs = now - 1, refreshToken = "r", refreshExpiresAtMs = now + 60_000), now))
    }

    @Test
    fun `冷却、限流、无额度：暂时状态，不是问题账号`() {
        assertFalse(isProblemAccount(acc(rateLimitedUntilMs = now + 60_000), now))
        assertFalse(isProblemAccount(acc(credits = 0.0), now))
    }

    @Test
    fun `完全正常的账号`() {
        assertFalse(isProblemAccount(acc(), now))
    }

    @Test
    fun `额度排序键：有额度排最前，无额度排最后`() {
        assertTrue(creditsSortKey(acc(credits = 100.0)) > creditsSortKey(acc(credits = -1.0)))
        assertTrue(creditsSortKey(acc(credits = -1.0)) > creditsSortKey(acc(credits = 0.0)))
    }
}
