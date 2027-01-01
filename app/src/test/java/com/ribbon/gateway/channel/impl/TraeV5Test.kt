package com.ribbon.gateway.channel.impl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TRAE v5 主通道。纯逻辑，CI 直接执行。 */
class TraeV5Test {

    @Test
    fun `请求体符合 v5 形状`() {
        val body = TraeV5.body(
            JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
            "DeepSeek-V4-Flash", "DeepSeek-V4-Flash__dev")
        assertEquals(0, body.getJSONArray("history_id_list").length())
        val turn = body.getJSONObject("turn")
        assertTrue(turn.getString("session_id").isNotEmpty())
        assertEquals(turn.getString("session_id"), turn.getString("conversation_id"))
        val agent = body.getJSONObject("run_context").getJSONObject("agent")
        assertEquals("solo_agent_remote", agent.getString("agent_type"))
        assertEquals("DeepSeek-V4-Flash", agent.getString("config_name"))
        val msg = body.getJSONObject("input").getJSONObject("user_message")
            .getJSONArray("messages").getJSONObject(0)
        assertEquals("text", msg.getString("type"))
        assertTrue(msg.getString("text_content").contains("hi"))
    }

    @Test
    fun `上下文按角色铺平并加前缀`() {
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "你是助手"))
            .put(JSONObject().put("role", "user").put("content", "hi"))
            .put(JSONObject().put("role", "assistant").put("content", "你好"))
        assertEquals("[System]\n你是助手\n\nhi\n\n[Assistant]\n你好", TraeV5.transcript(msgs))
    }

    @Test
    fun `content 为块数组时也能取出文本`() {
        val msgs = JSONArray().put(JSONObject().put("role", "user")
            .put("content", JSONArray().put(JSONObject().put("text", "hi"))))
        assertEquals("hi", TraeV5.transcript(msgs))
    }

    @Test
    fun `身份头含 v5 必需字段`() {
        val h = TraeV5.headers("u1", "tok")
        assertEquals("Cloud-IDE-JWT tok", h["Authorization"])
        assertEquals("tok", h["X-Ide-Token"])
        assertEquals("u1", h["X-Uid"])
        assertEquals("solo_agent_remote", TraeV5.AGENT_TYPE)
        assertTrue("设备号 15 位数字", h["X-Device-Id"]!!.length == 15 && h["X-Device-Id"]!!.all { it.isDigit() })
        assertEquals(64, h["X-Machine-Id"]!!.length)
    }

    @Test
    fun `设备身份按 uid 确定性派生`() {
        assertEquals(TraeV5.deviceId("u1"), TraeV5.deviceId("u1"))
        assertEquals(TraeV5.machineId("u1"), TraeV5.machineId("u1"))
        assertTrue(TraeV5.deviceId("u1") != TraeV5.deviceId("u2"))
    }

    @Test
    fun `v5 事件转成 SOLO 帧`() {
        val out = TraeV5.Translator.transform("output_text_delta", """{"delta":"hi"}""")
        assertTrue(out!!.startsWith("event: output"))
        assertTrue(out.contains("\"response\":\"hi\""))

        val think = TraeV5.Translator.transform("reasoning_delta", """{"delta":"嗯"}""")
        assertTrue(think!!.contains("reasoning_content"))

        assertTrue(TraeV5.Translator.transform("request_completion", """{"x":1}""")!!.startsWith("event: done"))
        assertTrue(TraeV5.Translator.transform("token_usage", """{"total_tokens":9}""")!!.startsWith("event: token_usage"))
        assertTrue(TraeV5.Translator.transform("error", """{"code":4011}""")!!.startsWith("event: error"))
    }

    @Test
    fun `request_completion 带失败状态转 error 帧而非 done`() {
        val ok = TraeV5.Translator.transform("request_completion", """{"status":"ok"}""")
        assertTrue(ok!!.startsWith("event: done"))
        val failed = TraeV5.Translator.transform("request_completion", """{"status":"failed","finish_reason":"error"}""")
        assertTrue(failed!!.startsWith("event: error"))
    }

    @Test
    fun `未知事件与空增量不产出帧`() {
        assertNull(TraeV5.Translator.transform("context_config", """{"context_id":"x"}"""))
        assertNull(TraeV5.Translator.transform("tool_schema_snapshot", "{}"))
        assertNull(TraeV5.Translator.transform("output_text_delta", """{"delta":""}"""))
    }
}
