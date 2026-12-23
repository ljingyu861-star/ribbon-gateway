package com.ribbon.gateway.store

import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CreditsResult
import com.ribbon.gateway.channel.ErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 额度查询 → 账号状态变更规则的检查用例。纯逻辑，CI 直接执行。
 *
 * 背景：额度路径原来拿到 401 直接标凭据失效，不先续期；对话路径会先续期。
 * 一个只是 access_token 过期的账号刷新额度就被误标。
 */
class CreditsHealthTest {

    private val ok = CreditsResult.Ok(Credits(total = 1.0, unit = "积分"))

    @Test
    fun `查到额度不动账号状态`() {
        assertEquals(CreditsHealth.Decision.None, CreditsHealth.decide(ok, canRenew = false))
    }

    @Test
    fun `401 且能续期：先续期而不是直接标失效`() {
        val r = CreditsResult.Failed(ErrorKind.AuthInvalid, "HTTP 401")
        assertEquals(CreditsHealth.Decision.TryRenew, CreditsHealth.decide(r, canRenew = true))
    }

    @Test
    fun `401 且不能续期：标失效并带原因`() {
        val r = CreditsResult.Failed(ErrorKind.AuthInvalid, "HTTP 401")
        val d = CreditsHealth.decide(r, canRenew = false) as CreditsHealth.Decision.MarkDead
        assertTrue("原因要带上游状态码：${d.reason}", d.reason.contains("401"))
        assertTrue("原因要提示重新登录：${d.reason}", d.reason.contains("重新登录"))
    }

    @Test
    fun `403 不是凭据失效：不标、不续期`() {
        // 渠道实现里 403 已归 Unknown；这里锁住规则：即便将来有人把 403 归成 AuthInvalid
        // 之外的鉴权类，也不会走标失效路径
        for (kind in listOf(ErrorKind.Unknown, ErrorKind.RateLimited, ErrorKind.PolicyBlocked,
                ErrorKind.Quota, ErrorKind.Queued)) {
            assertEquals(
                "$kind 不该动账号状态",
                CreditsHealth.Decision.None,
                CreditsHealth.decide(CreditsResult.Failed(kind, "HTTP 403"), canRenew = true),
            )
        }
    }

    @Test
    fun `网络超时不标失效`() {
        val r = CreditsResult.Failed(ErrorKind.Unknown, "额度查询异常")
        assertEquals(CreditsHealth.Decision.None, CreditsHealth.decide(r, canRenew = true))
    }

    @Test
    fun `渠道不支持额度查询不标失效`() {
        assertEquals(CreditsHealth.Decision.None, CreditsHealth.decide(CreditsResult.NotSupported, canRenew = true))
    }
}
