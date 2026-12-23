package com.ribbon.gateway.channel.impl

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搭子网页接口 / 取 token 的结果类型检查用例。纯逻辑，CI 直接执行。
 *
 * 背景：原来用 object 级共享变量（lastCallError / lastCallHttpCode / lastTokenError）
 * 在函数之间传失败原因。多账号并发时 A 的结果会被 B 读到——A 查额度 401 写了码，
 * B 读到就被标凭据失效；A 取 token 断网，B 的真 401 被误归网络问题。
 * 改成返回值携带，每次调用各拿各的结果。
 */
class DumateResultsTest {

    @Test
    fun `网页接口成功携带 JSON`() {
        val r = DumateWeb.Ok(JSONObject("""{"a":1}"""))
        assertEquals(1, (r as DumateWeb.Ok).json.optInt("a"))
        assertEquals(null, r.failureOrNull())
    }

    @Test
    fun `网页接口失败携带 HTTP 码与原因`() {
        val f = DumateWeb.Failed(401, "HTTP 401 ...") as DumateWeb.Failed
        assertEquals(401, f.httpCode)
        assertEquals("HTTP 401 ...", f.error)
        assertTrue(f.isAuthInvalid)
    }

    @Test
    fun `网页接口 403 不算凭据失效`() {
        // 对话路径把 403 当策略拦截，这里口径一致
        assertEquals(false, DumateWeb.Failed(403, "x").isAuthInvalid)
        assertEquals(false, DumateWeb.Failed(500, "x").isAuthInvalid)
        assertEquals(false, DumateWeb.Failed(0, "网络异常").isAuthInvalid)
    }

    @Test
    fun `网络类失败 httpCode 为 0`() {
        val f = DumateWeb.Failed.network("timeout")
        assertEquals(0, f.httpCode)
        assertEquals("timeout", f.error)
    }

    @Test
    fun `取 token 的三种结果能区分`() {
        assertTrue(DumateToken.Ok("t", 1L) is DumateToken.Ok)
        assertTrue(DumateToken.Rejected("cookie 失效") is DumateToken.Rejected)
        assertTrue(DumateToken.Transient("断网") is DumateToken.Transient)
    }

    @Test
    fun `只有 Rejected 才算凭据失效`() {
        assertEquals(true, DumateToken.Rejected("x").isCredentialRejected)
        assertEquals(false, DumateToken.Transient("x").isCredentialRejected)
        assertEquals(false, DumateToken.Ok("t", 1L).isCredentialRejected)
    }
}
