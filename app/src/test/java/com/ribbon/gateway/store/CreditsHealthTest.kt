package com.ribbon.gateway.store

import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CreditsResult
import com.ribbon.gateway.channel.ErrorKind
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 额度查询不改账号健康。纯逻辑，CI 直接执行。
 * 背景：TRAE 45 个账号额度查询 401，对话测试全部成功（2026-12-24 实测）。
 */
class CreditsHealthTest {

    @Test
    fun `任何额度查询结果都不改账号健康`() {
        val cases = listOf(
            CreditsResult.Ok(Credits(total = 1.0, unit = "积分")),
            CreditsResult.Failed(ErrorKind.AuthInvalid, "HTTP 401"),
            CreditsResult.Failed(ErrorKind.RateLimited, "HTTP 403"),
            CreditsResult.Failed(ErrorKind.Unknown, "额度查询异常"),
            CreditsResult.NotSupported,
        )
        for (r in cases) assertFalse("额度结果不应影响账号健康：$r", CreditsHealth.affectsAccountHealth(r))
    }
}
