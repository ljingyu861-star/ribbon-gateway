package com.ribbon.gateway.channel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 展示层脱敏：JSON 键值、URL 无引号键值、裸 Bearer 令牌都要打码，普通文案不能误伤。 */
class RedactDisplayTest {

    @Test
    fun `带引号的敏感键值被打码`() {
        val s = """{"access_token":"eyJhbGciOiJIUzI1NiJ9.aaa.bbb"}""".redactForDisplay()
        assertTrue(s.contains("<redacted>"))
        assertFalse(s.contains("eyJhbGci"))
        assertTrue(s.contains("access_token:<redacted>"))
    }

    @Test
    fun `URL 查询串里的无引号令牌被打码`() {
        val s = "GET /x?access_token=abcdef1234567890&page=2".redactForDisplay()
        assertTrue(s.contains("access_token:<redacted>"))
        assertTrue(s.contains("&page=2"))
        assertFalse(s.contains("abcdef1234567890"))
    }

    @Test
    fun `裸 Bearer 令牌被打码且保留 Bearer 字样`() {
        val s = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig".redactForDisplay()
        assertTrue(s.contains("Bearer <redacted>"))
        assertFalse(s.contains("eyJhbGci"))
    }

    @Test
    fun `api_key 与 x-api-key 也覆盖`() {
        val a = """{"api_key":"sk-1234567890abcdef"}""".redactForDisplay()
        assertTrue(a.contains("api_key:<redacted>"))
        assertFalse(a.contains("sk-1234567890abcdef"))

        val b = "x-api-key: sk-abcdef0123456789".redactForDisplay()
        assertTrue(b.contains("x-api-key:<redacted>"))
        assertFalse(b.contains("sk-abcdef0123456789"))
    }

    @Test
    fun `错误类型词与普通中文文案不被误伤`() {
        // error 字段的 invalid_token 是类型说明，不是凭据值，不应被打码
        assertEquals("""{"error":"invalid_token"}""", """{"error":"invalid_token"}""".redactForDisplay())
        assertEquals("模型 token 已过期", "模型 token 已过期".redactForDisplay())
        assertEquals("请求过于频繁，请稍后重试", "请求过于频繁，请稍后重试".redactForDisplay())
    }

    @Test
    fun `重复脱敏幂等`() {
        val once = """{"refresh_token":"rt-0123456789abcdef"}""".redactForDisplay()
        assertEquals(once, once.redactForDisplay())
    }
}
