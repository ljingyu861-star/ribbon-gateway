package com.ribbon.gateway.channel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 额度查询结果类型的检查用例。纯逻辑，CI 直接执行。
 *
 * 背景：原来 `credits()` 返回 `Credits?`，用 null 同时表示「凭据失效」和「网络断了」，
 * 存储层分不出原因，账号一直显示「正常」而上游早已 401。现在改成能表达原因的结果类型。
 */
class CreditsResultTest {

    private val ok = CreditsResult.Ok(Credits(total = 99_000.0, unit = "积分"))

    @Test
    fun `成功结果带额度`() {
        assertEquals(99_000.0, ok.credits.total, 0.001)
        assertFalse(ok.isCredentialDead)
    }

    @Test
    fun `凭据失效能明确表达`() {
        val dead = CreditsResult.Failed(
            kind = ErrorKind.AuthInvalid,
            message = "HTTP 401",
        )
        assertTrue(dead.isCredentialDead)
        assertEquals(ErrorKind.AuthInvalid, dead.kind)
    }

    @Test
    fun `网络类失败不算凭据失效`() {
        // 超时、5xx、解析失败：账号可能是好的，不能标凭据失效
        for (kind in listOf(
            ErrorKind.Unknown,
            ErrorKind.RateLimited,
            ErrorKind.Queued,
            ErrorKind.Quota,
            ErrorKind.PolicyBlocked,
            ErrorKind.ParamError,
            ErrorKind.ModelGone,
            ErrorKind.ModelRateLimited,
            ErrorKind.ClientFingerprint,
        )) {
            assertFalse(
                "$kind 不该算凭据失效",
                CreditsResult.Failed(kind, "x").isCredentialDead,
            )
        }
    }

    @Test
    fun `只有 AuthInvalid 算凭据失效`() {
        val kinds = ErrorKind.entries
        val dead = kinds.filter { CreditsResult.Failed(it, "x").isCredentialDead }
        assertEquals(listOf(ErrorKind.AuthInvalid), dead)
    }

    @Test
    fun `不支持额度的渠道用 NotSupported 表示`() {
        val ns = CreditsResult.NotSupported
        assertFalse(ns.isCredentialDead)
    }

    @Test
    fun `只有 Ok 能取出额度`() {
        assertEquals(99_000.0, (ok as CreditsResult).creditsOrNull()?.total ?: -1.0, 0.001)
        assertEquals(null, CreditsResult.Failed(ErrorKind.Unknown, "x").creditsOrNull())
        assertEquals(null, CreditsResult.NotSupported.creditsOrNull())
    }
}
