package com.ribbon.gateway.server

import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream

/** 非流式聚合对工具调用分片的拼接：同 id 续拼、不同 id 才开新段。 */
class ForwarderToolAggregateTest {

    @Test
    fun `工具分片重复带同一 id 时续拼参数而不拆段`() = runBlocking {
        val sse = listOf(
            """data: {"id":"c1","model":"m","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{\"city\":"}}]}}]}""",
            """data: {"id":"c1","model":"m","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"arguments":"\"北京\"}"}}]}}]}""",
            """data: {"id":"c1","model":"m","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_2","type":"function","function":{"name":"get_time","arguments":"{}"}}]}}]}""",
            """data: {"id":"c1","model":"m","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]",
            "",
        ).joinToString("\n\n")

        val channel = object : ChatChannel {
            override val id: String = "fake"
            override val displayName: String = "fake"
            override val vendor: String = "test"
            override suspend fun chat(account: Account, body: JSONObject): ChatResult =
                ChatResult.Streaming(sse.toByteArray(Charsets.UTF_8).inputStream(), "text/event-stream")
        }

        val sink = ByteArrayOutputStream()
        val body = JSONObject().put("model", "m").put("stream", false)
        val outcome = Forwarder().forward(
            channel, Account(uid = "u", provider = "fake", accessToken = "t"), body,
            BufferedOutputStream(sink),
        )
        assertTrue("聚合应成功: ${outcome.reason}", outcome.ok)
        val raw = sink.toString(Charsets.UTF_8)
        val json = raw.substringAfter("\r\n\r\n")
        val msg = JSONObject(json).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val calls = msg.getJSONArray("tool_calls")
        assertEquals(2, calls.length())
        assertEquals("call_1", calls.getJSONObject(0).getString("id"))
        val args0 = calls.getJSONObject(0).getJSONObject("function").getString("arguments")
        assertEquals("北京", JSONObject(args0).getString("city"))
        assertEquals("call_2", calls.getJSONObject(1).getString("id"))
    }

    @Test
    fun `只有 usage 帧没有 choices 时按失败收口`() = runBlocking {
        val sse = listOf(
            """data: {"id":"c1","model":"m","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":0,"total_tokens":10}}""",
            "data: [DONE]",
            "",
        ).joinToString("\n\n")
        val channel = object : ChatChannel {
            override val id: String = "fake"
            override val displayName: String = "fake"
            override val vendor: String = "test"
            override suspend fun chat(account: Account, body: JSONObject): ChatResult =
                ChatResult.Streaming(sse.toByteArray(Charsets.UTF_8).inputStream(), "text/event-stream")
        }
        val sink = ByteArrayOutputStream()
        val body = JSONObject().put("model", "m").put("stream", false)
        val outcome = Forwarder().forward(
            channel, Account(uid = "u", provider = "fake", accessToken = "t"), body,
            BufferedOutputStream(sink),
        )
        // 退化流不能写出 choices:[] 的「成功」补全
        assertTrue("空 choices 必须失败", !outcome.ok)
        assertEquals(502, outcome.httpCode)
    }

    @Test
    fun `非流式 JSON 转 SSE 时工具调用补 index 字段`() = runBlocking {
        // 上游回的是普通 chat.completion JSON，但客户端要 stream=true：
        // message 转成 delta 时 tool_calls 必须带 index（流式协议按它归并分片）
        val json = """{"id":"c1","object":"chat.completion","created":1,"model":"m","choices":[
            {"index":0,"message":{"role":"assistant","content":"","tool_calls":[
            {"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{}"}}]},
            "finish_reason":"tool_calls"}]}"""
        val channel = object : ChatChannel {
            override val id: String = "fake"
            override val displayName: String = "fake"
            override val vendor: String = "test"
            override suspend fun chat(account: Account, body: JSONObject): ChatResult =
                ChatResult.Streaming(json.toByteArray(Charsets.UTF_8).inputStream(), "application/json")
        }
        val sink = ByteArrayOutputStream()
        val body = JSONObject().put("model", "m").put("stream", true)
        val outcome = Forwarder().forward(
            channel, Account(uid = "u", provider = "fake", accessToken = "t"), body,
            BufferedOutputStream(sink),
        )
        assertTrue("非流式转流应成功: ${outcome.reason}", outcome.ok)
        val raw = sink.toString(Charsets.UTF_8)
        val dataLine = raw.split("\n").first { it.startsWith("data: {") }
        val chunk = JSONObject(dataLine.removePrefix("data: "))
        assertEquals("chat.completion.chunk", chunk.getString("object"))
        val delta = chunk.getJSONArray("choices").getJSONObject(0).getJSONObject("delta")
        val call = delta.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals(0, call.getInt("index"))
        assertEquals("call_1", call.getString("id"))
        assertTrue(raw.contains("data: [DONE]"))
    }
}
