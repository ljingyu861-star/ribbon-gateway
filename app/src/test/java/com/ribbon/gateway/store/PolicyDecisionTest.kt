package com.ribbon.gateway.store

import com.ribbon.gateway.channel.toDisplayText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 策略拦截写回时「算不算账号风控」的检查用例。纯逻辑，CI 直接执行。
 *
 * 背景：buddy 11140「request illegal」是单次请求内容被拦截，和账号无关，
 * 但原来一律标 riskFlagged → 好账号进「问题账号」页显示「风控中」。
 */
class PolicyDecisionTest {

    @Test
    fun `WorkBuddy 11140 是封号算风控`() {
        // 用户确认：回 11140 的号就是被封了，换号能过只是别的号还没被封。
        // 原来当「单次内容拦截」只短冷却，被封的号 5 分钟后又被选号再撞。
        assertTrue(PolicyDecision.isAccountRisk("""HTTP 403: {"code":11140,"msg":"request illegal"}"""))
        assertTrue(PolicyDecision.isAccountRisk("账号被限制（code=11140 HTTP 403）"))
    }

    @Test
    fun `其它内容拦截不算账号风控`() {
        assertFalse(PolicyDecision.isAccountRisk("内容违规，无法生成"))
        assertFalse(PolicyDecision.isAccountRisk("prompt policy violation"))
    }

    @Test
    fun `明确指向账号的风控才标风控`() {
        assertTrue(PolicyDecision.isAccountRisk("""{"code":200109}"""))
        assertTrue(PolicyDecision.isAccountRisk("账号已被封禁"))
        assertTrue(PolicyDecision.isAccountRisk("非官方客户端调用"))
        assertTrue(PolicyDecision.isAccountRisk("risk control triggered"))
        assertTrue(PolicyDecision.isAccountRisk("account banned"))
    }

    @Test
    fun `内容拦截的冷却不超过 5 分钟`() {
        assertTrue(PolicyDecision.CONTENT_COOLDOWN_CAP_MS <= 5 * 60_000L)
    }

    @Test
    fun `通用展示文案「账号被限制」不能被判成风控`() {
        // PolicyBlocked 的 toDisplayText() 就是「账号被限制」；AutoClaw/Loomy/MiniMax 等
        // 失败消息直接用它拼接，reason 里没有 11140 时绝不能据此标封号。
        assertFalse(PolicyDecision.isAccountRisk("账号被限制(HTTP 403)"))
        assertFalse(PolicyDecision.isAccountRisk(com.ribbon.gateway.channel.ErrorKind.PolicyBlocked.toDisplayText()))
        assertFalse(PolicyDecision.isAccountRisk("request illegal"))
        assertTrue(PolicyDecision.isAccountRisk("账号被限制\n账号非官方客户端"))
        assertTrue(PolicyDecision.isAccountRisk("account suspended"))
    }
}
