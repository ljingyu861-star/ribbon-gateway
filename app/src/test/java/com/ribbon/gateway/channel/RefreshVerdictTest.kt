package com.ribbon.gateway.channel

import org.junit.Assert.assertEquals
import org.junit.Test

/** 续期「票是否作废」判定。纯逻辑，CI 直接执行。 */
class RefreshVerdictTest {

    @Test
    fun `实测：MiniMax 无效票是 400 + invalid_grant，必须判作废`() {
        val body = """{"error":"invalid_grant","error_description":"this refresh token can no longer be used, start a new authorization"}"""
        assertEquals(RefreshVerdict.Verdict.EXPIRED, RefreshVerdict.of(400, body))
    }

    @Test
    fun `400 但只是参数问题：不算作废`() {
        val body = """{"error":"invalid_request","error_description":"refresh_token is required"}"""
        assertEquals(RefreshVerdict.Verdict.TRANSIENT, RefreshVerdict.of(400, body))
    }

    @Test
    fun `裸 403（接入层限流）不判作废——原实现会把好账号标死`() {
        assertEquals(RefreshVerdict.Verdict.TRANSIENT, RefreshVerdict.of(403, ""))
        assertEquals(RefreshVerdict.Verdict.TRANSIENT,
            RefreshVerdict.of(403, """{"message":"rate limit exceeded"}"""))
    }

    @Test
    fun `403 带明确作废语义才判作废`() {
        assertEquals(RefreshVerdict.Verdict.EXPIRED,
            RefreshVerdict.of(403, """{"error":"invalid_grant"}"""))
    }

    @Test
    fun `401 恒判作废；5xx 恒判临时`() {
        assertEquals(RefreshVerdict.Verdict.EXPIRED, RefreshVerdict.of(401, ""))
        assertEquals(RefreshVerdict.Verdict.TRANSIENT, RefreshVerdict.of(500, ""))
        assertEquals(RefreshVerdict.Verdict.TRANSIENT, RefreshVerdict.of(503, "bad gateway"))
    }

    @Test
    fun `裸 401 无响应体语义也判作废：401 本身就是 token 作废`() {
        assertEquals(RefreshVerdict.Verdict.EXPIRED, RefreshVerdict.of(401, ""))
        assertEquals(RefreshVerdict.Verdict.EXPIRED, RefreshVerdict.of(401, "<html>401</html>"))
        assertEquals(RefreshVerdict.Verdict.EXPIRED,
            RefreshVerdict.of(401, """{"error":"invalid_client"}"""))
    }

    @Test
    fun `业务码 100002 与 200003 判作废`() {
        assertEquals(RefreshVerdict.Verdict.EXPIRED,
            RefreshVerdict.of(400, """{"code":100002,"msg":"session expired"}"""))
        assertEquals(RefreshVerdict.Verdict.EXPIRED,
            RefreshVerdict.of(400, """{"code":"200003"}"""))
    }

    @Test
    fun `业务码右侧有边界：1000021 不命中 100002`() {
        assertEquals(RefreshVerdict.Verdict.TRANSIENT,
            RefreshVerdict.of(400, """{"code":1000021}"""))
        assertEquals(RefreshVerdict.Verdict.TRANSIENT,
            RefreshVerdict.of(400, """{"code":"1000021"}"""))
    }
}
