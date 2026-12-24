package com.ribbon.gateway.server

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 带图片请求的判定与「渠道不支持图片」学习缓存的检查用例。纯逻辑，CI 直接执行。
 *
 * 背景：真实流量里千问办公处理带截图的请求要白等 10–25 秒才回
 * 「Image preprocessing failed」。路由层没有图片感知，每次都白试。
 */
class RequestShapeTest {

    private val t0 = 1_000_000L

    @Test
    fun `OpenAI 格式的 image_url 部件算带图`() {
        val b = JSONObject("""{"messages":[{"role":"user","content":[
            {"type":"text","text":"看图"},{"type":"image_url","image_url":{"url":"data:image/png;base64,xx"}}]}]}""")
        assertTrue(RequestShape.hasImage(b))
    }

    @Test
    fun `Anthropic 格式的 image 部件算带图`() {
        val b = JSONObject("""{"messages":[{"role":"user","content":[
            {"type":"image","source":{"type":"base64"}},{"type":"text","text":"hi"}]}]}""")
        assertTrue(RequestShape.hasImage(b))
    }

    @Test
    fun `纯文本请求不算带图`() {
        val b = JSONObject("""{"messages":[{"role":"user","content":"你好"},{"role":"user","content":[{"type":"text","text":"hi"}]}]}""")
        assertFalse(RequestShape.hasImage(b))
    }

    @Test
    fun `正文里出现图片网址但不是图片部件不算带图`() {
        val b = JSONObject("""{"messages":[{"role":"user","content":[{"type":"text","text":"见 https://x/a.png"}]}]}""")
        assertFalse(RequestShape.hasImage(b))
    }

    @Test
    fun `空请求体不算带图`() {
        assertFalse(RequestShape.hasImage(null))
        assertFalse(RequestShape.hasImage(JSONObject()))
    }

    @Test
    fun `渠道对带图请求报图片错误后，一段时间内不再选它`() {
        val c = ImageUnsupportedCache()
        assertFalse(c.isUnsupported("qwen_office", t0))
        c.mark("qwen_office", t0)
        assertTrue(c.isUnsupported("qwen_office", t0 + 60_000))
        // 只影响这个渠道
        assertFalse(c.isUnsupported("raccoon", t0))
    }

    @Test
    fun `到期自动恢复，带图成功立刻清除`() {
        val c = ImageUnsupportedCache()
        c.mark("qwen_office", t0)
        assertTrue(c.isUnsupported("qwen_office", t0 + ImageUnsupportedCache.TTL_MS - 1))
        assertFalse(c.isUnsupported("qwen_office", t0 + ImageUnsupportedCache.TTL_MS))
        c.mark("qwen_office", t0); c.clear("qwen_office")
        assertFalse(c.isUnsupported("qwen_office", t0))
    }

    @Test
    fun `只有明确指向图片的失败才算不支持图片`() {
        val c = ImageUnsupportedCache()
        assertTrue(c.looksLikeImageFailure("Image preprocessing failed"))
        assertTrue(c.looksLikeImageFailure("image input is not supported"))
        assertTrue(c.looksLikeImageFailure("图片处理失败"))
        // 泛化错误不算，避免把临时故障的渠道误标
        assertFalse(c.looksLikeImageFailure("All models failed"))
        assertFalse(c.looksLikeImageFailure("上游未返回内容"))
        assertFalse(c.looksLikeImageFailure("HTTP 429"))
    }
}
