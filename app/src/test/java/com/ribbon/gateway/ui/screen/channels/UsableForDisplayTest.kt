package com.ribbon.gateway.ui.screen.channels

import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 界面「可用」口径与凭据过期文案的边界。
 *
 * 口径：渠道卡与控制台共用 [isUsableForDisplay]——两页的「可用」数字必须一致。
 */
class UsableForDisplayTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val now = 1_700_000_000_000L

    private fun pool() = AccountPool(tmp.newFile("accounts.json"))

    private fun acc(
        enabled: Boolean = true,
        authInvalid: Boolean = false,
        expiresAtMs: Long = 0L,
        refreshToken: String = "",
        riskFlagged: Boolean = false,
        riskClearAt: Long = 0L,
        rateLimitedUntilMs: Long = 0L,
        credits: Double = -1.0,
        creditsCheckedAtMs: Long = 0L,
    ) = Account(
        uid = "u1",
        provider = "trae",
        accessToken = "t",
        enabled = enabled,
        authInvalid = authInvalid,
        expiresAtMs = expiresAtMs,
        refreshToken = refreshToken,
        riskFlagged = riskFlagged,
        riskClearAt = riskClearAt,
        rateLimitedUntilMs = rateLimitedUntilMs,
        credits = credits,
        creditsCheckedAtMs = creditsCheckedAtMs,
    )

    @Test
    fun `正常账号可用`() {
        assertTrue(acc().isUsableForDisplay(now, pool()))
    }

    @Test
    fun `停用 风控 冷却 新鲜零额度都不可用`() {
        val p = pool()
        assertFalse(acc(enabled = false).isUsableForDisplay(now, p))
        assertFalse(acc(riskFlagged = true, riskClearAt = now + 60_000L).isUsableForDisplay(now, p))
        assertFalse(acc(rateLimitedUntilMs = now + 60_000L).isUsableForDisplay(now, p))
        assertFalse(acc(credits = 0.0, creditsCheckedAtMs = now).isUsableForDisplay(now, p))
    }

    @Test
    fun `冷却到期与额度过新鲜期后恢复可用`() {
        val p = pool()
        assertTrue(acc(rateLimitedUntilMs = now - 1L).isUsableForDisplay(now, p))
        // 0 额度但查询时间已过 6 小时新鲜期：放回来再试
        assertTrue(acc(credits = 0.0, creditsCheckedAtMs = now - 7 * 3600_000L).isUsableForDisplay(now, p))
    }

    @Test
    fun `凭据过期不可用 不管能否续期`() {
        // 选号层面 AT 过期的号一定 401，网关会挡掉；能续期的号在界面归「过期」等待续期，
        // 不算「可用」——渠道卡与控制台同口径
        val p = pool()
        assertFalse(acc(expiresAtMs = now - 1L).isUsableForDisplay(now, p))
        assertFalse(acc(expiresAtMs = now - 1L, refreshToken = "r").isUsableForDisplay(now, p))
    }

    @Test
    fun `凭据失效不可用`() {
        assertFalse(acc(authInvalid = true).isUsableForDisplay(now, pool()))
    }

    // ── chExpiry 边界 ──────────────────────────────────────────────

    @Test
    fun `不足一分钟显示即将过期`() {
        assertEquals("凭据即将过期", chExpiry(acc(expiresAtMs = now + 59_000L), now))
        assertEquals("凭据即将过期", chExpiry(acc(expiresAtMs = now + 1L), now))
    }

    @Test
    fun `整小时不带零分`() {
        assertEquals("凭据 2 小时后过期", chExpiry(acc(expiresAtMs = now + 2 * 3600_000L), now))
        assertEquals("凭据 1 小时后过期", chExpiry(acc(expiresAtMs = now + 3600_000L), now))
    }

    @Test
    fun `非整小时仍带分钟`() {
        assertEquals("凭据 1 小时 30 分后过期", chExpiry(acc(expiresAtMs = now + 90 * 60_000L), now))
    }

    @Test
    fun `整点天数不带零小时`() {
        assertEquals("凭据 2 天后过期", chExpiry(acc(expiresAtMs = now + 2 * 24 * 3600_000L), now))
        assertEquals("凭据 2 天 3 小时后过期",
            chExpiry(acc(expiresAtMs = now + (2 * 24 + 3) * 3600_000L), now))
    }

    @Test
    fun `有续期票且开关开着才承诺到期前自动续期`() {
        assertEquals(
            "凭据 2 小时后过期 · 到期前自动续期",
            chExpiry(acc(expiresAtMs = now + 2 * 3600_000L, refreshToken = "rt"), now),
        )
    }

    @Test
    fun `关了渠道自动续期开关后不再承诺自动续期`() {
        assertEquals(
            "凭据 2 小时后过期 · 自动续期已关",
            chExpiry(acc(expiresAtMs = now + 2 * 3600_000L, refreshToken = "rt"), now, renewAllowed = false),
        )
        // 已过期且开关关闭：不能写「等待自动续期」，那份等待永远不会发生
        assertEquals(
            "凭据已过期",
            chExpiry(acc(expiresAtMs = now - 5_000L, refreshToken = "rt"), now, renewAllowed = false),
        )
    }
}
