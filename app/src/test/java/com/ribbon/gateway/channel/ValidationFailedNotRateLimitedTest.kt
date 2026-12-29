package com.ribbon.gateway.channel

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 上游明确标注「请求校验不通过」时不能按限流处理。纯逻辑，CI 直接执行。
 *
 * 背景：TRAE 的 4011 文案写的是「exceeded the rate limit」，但实为校验不通过；
 * 渠道已在错误帧里标 type=request_validation_failed。分类器原来不认这个 type，
 * 只按文案里的 rate limit 关键词判成限流 → 账号被写 5 分钟冷却 →
 * 所有 TRAE 账号陆续进冷却，后续请求全部 503「所有账号都在冷却」。
 */
class ValidationFailedNotRateLimitedTest {

    private val frame = """{"error":{"message":"TRAE code=4011 We're sorry, your requests have exceeded the rate limit. Please wait and try again later.","type":"request_validation_failed","code":4011}}"""

    @Test
    fun `标注 request_validation_failed 的错误帧不算限流`() {
        assertEquals(ErrorKind.Unknown, ErrorClassifier.classify(200, frame))
    }

    @Test
    fun `没有该标注、文案写限流的仍是限流`() {
        val f = """{"error":{"message":"rate limit exceeded","type":"rate_limit_error","code":429}}"""
        assertEquals(ErrorKind.RateLimited, ErrorClassifier.classify(200, f))
    }
}
