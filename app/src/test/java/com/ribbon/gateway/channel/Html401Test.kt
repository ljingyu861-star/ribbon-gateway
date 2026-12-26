package com.ribbon.gateway.channel

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * HTML 401 不算凭据失效。纯逻辑，CI 直接执行。
 *
 * 背景：实测日志里出现 `HTTP 401: <html><head><title>401 Authorization Required</title>...`
 * ——这是上游接入层（nginx）拒绝，不是账号的 JSON 凭据失效响应。
 * 好账号被它标死（authInvalid=true），不再被选用。
 */
class Html401Test {

    @Test
    fun `HTML 401 不算凭据失效`() {
        val html = "<html>\r\n<head><title>401 Authorization Required</title></head>\r\n<body>\r\n<center>"
        assertEquals(ErrorKind.Unknown, ErrorClassifier.classify(401, html))
    }

    @Test
    fun `JSON 401 仍算凭据失效`() {
        assertEquals(ErrorKind.AuthInvalid, ErrorClassifier.classify(401, """{"code":401,"message":"token expired"}"""))
        assertEquals(ErrorKind.AuthInvalid, ErrorClassifier.classify(401, """{"error":{"code":"invalid_api_key","message":"bad key"}}"""))
    }

    @Test
    fun `空体 401 保守处理：不算凭据失效（宁可冷却也不误标死）`() {
        assertEquals(ErrorKind.Unknown, ErrorClassifier.classify(401, ""))
    }
}
