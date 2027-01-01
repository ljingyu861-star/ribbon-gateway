package com.ribbon.gateway.store

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Account.fromJson 对旧数据的迁移口径：
 * - 只有 refresh_token 时，OAuth 渠道不得把 RT 当 AT；
 * - 旧版 policy_blocked=true 没带时间不得变永久风控；
 * - 无时间的风控条目按 riskClearAtMs 过期（与文案一致）；
 * - 旧版查询失败写成 credits=0 且从未查过，按「未知」处理。
 *
 * 渠道判定走真实 ChannelRegistry：trae 是已注册的 OAuth 渠道（支持续期）；未注册 provider 视为孤儿。
 */
class AccountFromJsonMigrationTest {

    private val now = 1_700_000_000_000L

    @Test
    fun `只有 refresh_token 时 OAuth 渠道 accessToken 应为空`() {
        val a = Account.fromJson(JSONObject().put("provider", "oauth-ch").put("uid", "u")
            .put("refresh_token", "rt-123"))
        assertEquals("OAuth 渠道不得把 refresh_token 回填成 accessToken", "", a.accessToken)
        assertEquals("rt-123", a.refreshToken)
        assertFalse("没有 access_token 的号不得被当成可用", a.isUsable(now))
    }

    @Test
    fun `未注册渠道（孤儿）只有 refresh_token 时不回填`() {
        // 已删渠道的孤儿账号不会被路由；回填只会让界面误显示为「可用」
        val a = Account.fromJson(JSONObject().put("provider", "removed-cookie-ch").put("uid", "u")
            .put("refresh_token", "rt-123"))
        assertEquals("", a.accessToken)
        assertEquals("rt-123", a.refreshToken)
    }

    @Test
    fun `已注册的 OAuth 渠道只有 refresh_token 时不回填`() {
        // trae 是真实注册的 OAuth 渠道（refreshPolicy.supported=true）：RT 与 AT 是两张不同的票
        val a = Account.fromJson(JSONObject().put("provider", "trae").put("uid", "u")
            .put("refresh_token", "rt-123"))
        assertEquals("已注册 OAuth 渠道不得把 refresh_token 回填成 accessToken", "", a.accessToken)
    }

    @Test
    fun `有 access_token 时不改动原值`() {
        val a = Account.fromJson(JSONObject().put("provider", "oauth-ch").put("uid", "u")
            .put("access_token", "at-1").put("refresh_token", "rt-1"))
        assertEquals("at-1", a.accessToken)
    }

    @Test
    fun `policy_blocked 没带时间不视为风控`() {
        val a = Account.fromJson(JSONObject().put("provider", "p").put("uid", "u")
            .put("policy_blocked", true))
        assertFalse("旧版 policy_blocked=true 无 risk_clear_at，不得变永久风控", a.riskFlagged)
        assertFalse(a.riskActive(now))
    }

    @Test
    fun `policy_blocked 带 risk_clear_at 仍生效且会过期`() {
        val a = Account.fromJson(JSONObject().put("provider", "p").put("uid", "u")
            .put("policy_blocked", true).put("risk_clear_at", now + 60_000))
        assertTrue(a.riskFlagged)
        assertTrue(a.riskActive(now))
        assertFalse(a.riskActive(now + 61_000))
    }

    @Test
    fun `risk_active 没带时间也按一小时过期`() {
        val loadedAt = com.ribbon.gateway.core.TimeSource.millis()
        val a = Account.fromJson(JSONObject().put("provider", "p").put("uid", "u")
            .put("risk_active", true))
        // 旧数据无清除时间：加载时补 now+1h 锚点，文案「60 分钟后解除」才成立
        val clearAt = a.riskClearAt
        assertTrue(clearAt >= loadedAt + 3_600_000L)
        assertTrue(a.riskActive(loadedAt))
        assertFalse(a.riskActive(clearAt + 1))
    }

    @Test
    fun `credits 为 0 且从未查过且无明细时按未知处理`() {
        val a = Account.fromJson(JSONObject().put("provider", "p").put("uid", "u")
            .put("credits", 0.0).put("credits_checked_at", 0L))
        assertEquals(-1.0, a.credits, 0.0)
    }

    @Test
    fun `credits 为 0 但查过时间或有明细时保留 0`() {
        val checked = Account.fromJson(JSONObject().put("provider", "p").put("uid", "u")
            .put("credits", 0.0).put("credits_checked_at", now))
        assertEquals(0.0, checked.credits, 0.0)
        val withDetail = Account.fromJson(JSONObject().put("provider", "p").put("uid", "u")
            .put("credits", 0.0).put("credit_detail", JSONObject()))
        assertEquals(0.0, withDetail.credits, 0.0)
    }
}
