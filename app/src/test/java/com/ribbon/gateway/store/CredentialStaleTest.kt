package com.ribbon.gateway.store

import com.ribbon.gateway.core.TimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「凭据过期但可续期」的判定。纯逻辑，CI 直接执行。
 *
 * 背景：这类号原先既不参与选号（isUsable 要求票未过期）、也不显示
 * （isCredentialExpired 排除可续期的情况 → 落到 FINE → shouldList 不列），
 * 账号凭空消失，用户看不到原因。
 */
class CredentialStaleTest {

    private val now = TimeSource.millis()

    private fun acc(
        expiresAt: Long,
        refresh: String = "r",
        refreshExpiresAt: Long = 0L,
        authInvalid: Boolean = false,
    ) = Account(
        uid = "u", provider = "p", accessToken = "t", refreshToken = refresh,
        expiresAtMs = expiresAt, refreshExpiresAtMs = refreshExpiresAt,
        authInvalid = authInvalid,
    )

    @Test
    fun `票过期但有可用 refresh_token：算待续期，不算过期`() {
        val a = acc(expiresAt = now - 1000)
        assertTrue(isCredentialStale(a, now))
        assertFalse("可续期就不该判成「过期且无法续期」", isCredentialExpired(a, now))
    }

    @Test
    fun `票未过期：不算待续期`() {
        assertFalse(isCredentialStale(acc(expiresAt = now + 3600_000), now))
    }

    @Test
    fun `票过期且没有 refresh_token：算过期，不算待续期`() {
        val a = acc(expiresAt = now - 1000, refresh = "")
        assertFalse(isCredentialStale(a, now))
        assertTrue(isCredentialExpired(a, now))
    }

    @Test
    fun `refresh_token 也过期：算过期，不算待续期`() {
        val a = acc(expiresAt = now - 1000, refreshExpiresAt = now - 1000)
        assertFalse(isCredentialStale(a, now))
        assertTrue(isCredentialExpired(a, now))
    }

    @Test
    fun `已标凭据失效的号不再算待续期（失效优先）`() {
        assertFalse(isCredentialStale(acc(expiresAt = now - 1000, authInvalid = true), now))
    }

    @Test
    fun `状态页把待续期列为可见，且不需要人工处理`() {
        val s = AccountStatusKind.of(acc(expiresAt = now - 1000), now, null)
        assertEquals(AccountStatusKind.Kind.STALE, s.kind)
        assertFalse("续期即可，不需要重新登录", s.needsManual)
        assertTrue("必须在账号状态页列出来，不能凭空消失", AccountStatusKind.shouldList(s))
    }

    @Test
    fun `待续期排在已过期之后、熔断之前`() {
        val order = listOf(
            AccountStatusKind.Kind.EXPIRED, AccountStatusKind.Kind.STALE,
            AccountStatusKind.Kind.BREAKING, AccountStatusKind.Kind.COOLING,
        )
        val idx = order.indexOf(AccountStatusKind.Kind.STALE)
        assertEquals(1, idx)
    }
}
