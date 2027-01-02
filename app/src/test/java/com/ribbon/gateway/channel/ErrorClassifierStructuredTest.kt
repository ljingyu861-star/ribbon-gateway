package com.ribbon.gateway.channel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 结构化错误字段匹配的边界：不把限流/权限码误当凭据失效，并认字符串型 error。 */
class ErrorClassifierStructuredTest {

    @Test
    fun `error_code 含 token_limit 不是凭据失效`() {
        assertNotEquals(
            ErrorKind.AuthInvalid,
            ErrorClassifier.classify(429, "{\"error_code\":\"token_limit_exceeded\"}"),
        )
    }

    @Test
    fun `华为云风格鉴权码仍判凭据失效`() {
        assertEquals(ErrorKind.AuthInvalid, ErrorClassifier.classify(400, "{\"error_code\":\"APIG.0301\"}"))
        assertEquals(ErrorKind.AuthInvalid, ErrorClassifier.classify(401, "{\"error_code\":\"invalid_token\"}"))
    }

    @Test
    fun `error 字段是 OAuth 字符串时也能正确分类`() {
        assertEquals(ErrorKind.AuthInvalid, ErrorClassifier.classify(400, "{\"error\":\"invalid_token\"}"))
        assertEquals(ErrorKind.RateLimited, ErrorClassifier.classify(400, "{\"error\":\"rate_limit_exceeded\"}"))
    }
}
