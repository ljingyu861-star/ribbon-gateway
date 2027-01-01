package com.ribbon.gateway.ui.screen.channels

import com.ribbon.gateway.channel.ChannelErrorText
import com.ribbon.gateway.store.Account
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 问题账号统一过滤入口的口径测试。
 *
 * 口径：只有「凭据失效 / 风控中 / 凭据已过期且无法续期」算问题账号；
 * 冷却、限流、无额度是暂时状态，不算。
 */
class ProblemAccountTest {

    private val now = 1_700_000_000_000L

    private fun acc(
        authInvalid: Boolean = false,
        lastErrorKind: String = "",
        expiresAtMs: Long = 0L,
        refreshToken: String = "",
        refreshExpiresAtMs: Long = 0L,
        riskFlagged: Boolean = false,
        riskClearAt: Long = 0L,
        rateLimitedUntilMs: Long = 0L,
        credits: Double = -1.0,
    ) = Account(
        uid = "u1",
        provider = "trae",
        accessToken = "t",
        authInvalid = authInvalid,
        lastErrorKind = lastErrorKind,
        expiresAtMs = expiresAtMs,
        refreshToken = refreshToken,
        refreshExpiresAtMs = refreshExpiresAtMs,
        riskFlagged = riskFlagged,
        riskClearAt = riskClearAt,
        rateLimitedUntilMs = rateLimitedUntilMs,
        credits = credits,
    )

    @Test
    fun `正常账号不是问题账号`() {
        assertFalse(isProblemAccount(acc(), now))
    }

    @Test
    fun `凭据失效算问题账号`() {
        assertTrue(isProblemAccount(acc(authInvalid = true), now))
        assertTrue(
            isProblemAccount(acc(lastErrorKind = ChannelErrorText.KIND_AUTH_INVALID), now),
        )
    }

    @Test
    fun `风控中算问题账号`() {
        // riskClearAt=0 只出现在旧磁盘数据里，Account.fromJson 会在加载时补 now+1h；
        // 直接构造的对象不带时间 = 不是风控（与「60 分钟后解除」文案一致）
        assertFalse(isProblemAccount(acc(riskFlagged = true), now))
        assertTrue(isProblemAccount(acc(riskFlagged = true, riskClearAt = now + 60_000L), now))
        // 风控已到清除时间：自动恢复，不算问题账号
        assertFalse(isProblemAccount(acc(riskFlagged = true, riskClearAt = now - 1L), now))
    }

    @Test
    fun `凭据过期且无法续期算问题账号`() {
        assertTrue(isProblemAccount(acc(expiresAtMs = now - 1L), now))
        // 过期但续期票仍有效：等自动续期，不算问题账号
        assertFalse(
            isProblemAccount(
                acc(expiresAtMs = now - 1L, refreshToken = "r"), now,
            ),
        )
        // 过期且续期票也已过期：算问题账号
        assertTrue(
            isProblemAccount(
                acc(
                    expiresAtMs = now - 1L,
                    refreshToken = "r",
                    refreshExpiresAtMs = now - 1L,
                ),
                now,
            ),
        )
    }

    @Test
    fun `冷却限流无额度不算问题账号`() {
        assertFalse(isProblemAccount(acc(rateLimitedUntilMs = now + 60_000L), now))
        assertFalse(isProblemAccount(acc(credits = 0.0), now))
    }
}
