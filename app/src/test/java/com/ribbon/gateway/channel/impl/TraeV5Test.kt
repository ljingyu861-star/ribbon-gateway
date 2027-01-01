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

    // ---- 内部工具自动续接 ----

    private val toOrig = mapOf("mcp_codex_get_weather" to "get_weather", "get_weather" to "get_weather")

    @Test
    fun `内部工具名判定 只认不在注册表里的名字`() {
        val tr = TraeV5.Translator(toOrig)
        assertEquals("c1", tr.isInternalToolCall("tool_call", """{"toolcall_id":"c1","tool_name":"ToolSearch"}"""))
        assertEquals("c2", tr.isInternalToolCall("tool_call", """{"id":"c2","toolcall_name":"ExperienceRecall"}"""))
        assertEquals("c3", tr.isInternalToolCall("mcp_tool_call", """{"toolcall_id":"c3","tool_name":"DeferExecuteTool"}"""))
        assertEquals("c4", tr.isInternalToolCall("tool_call_delta", """{"tool_call_id":"c4","tool_name":"ToolSearch"}"""))
        assertNull(tr.isInternalToolCall("tool_call", """{"toolcall_id":"c5","tool_name":"mcp_codex_get_weather"}"""))
        assertNull(tr.isInternalToolCall("tool_call", """{"toolcall_id":"c6","tool_name":"get_weather"}"""))
        assertNull(tr.isInternalToolCall("output_text_delta", """{"delta":"ToolSearch"}"""))
        assertNull(tr.isInternalToolCall("tool_call", """{"toolcall_id":"c7"}"""))
    }

    @Test
    fun `内部工具调用不向客户端吐帧 但记下续接用的结果`() {
        val tr = TraeV5.Translator(toOrig)
        assertNull(tr.transform("tool_call", """{"toolcall_id":"c1","tool_name":"ToolSearch","arguments":{"q":"weather"}}"""))
        assertNull(tr.transform("tool_call_end", """{"toolcall_id":"c1"}"""))
        // request_completion 仍要正常收尾（done 帧），只是不带任何 tool_calls
        val done = tr.transform("request_completion", """{"status":"ok","finish_reason":"tool_calls"}""")
        assertTrue(done!!.startsWith("event: done"))
        // finish_reason 可以是 tool_calls，但帧里不能带 tool_calls 数组
        assertTrue(!done.contains("\"tool_calls\":["))
        assertTrue(tr.flushPending().isEmpty())
        assertTrue(tr.hasInternalCalls())
        assertTrue(!tr.hasClientToolCalls())
        val results = tr.internalResults()
        assertEquals(1, results.length())
        val r = results.getJSONObject(0)
        assertEquals("c1", r.getString("tool_call_id"))
        assertEquals("ToolSearch", r.getString("tool_name"))
        assertEquals("success", r.getString("status"))
        assertEquals(TraeV5.INTERNAL_TOOL_REPLY, r.getString("content"))
        assertEquals(TraeV5.INTERNAL_TOOL_REPLY, r.getString("output"))
    }

    @Test
    fun `客户端注册工具的调用照常吐出 且不算内部工具`() {
        val tr = TraeV5.Translator(toOrig)
        val frame = tr.transform("tool_call", """{"toolcall_id":"k1","tool_name":"mcp_codex_get_weather","arguments":{"city":"SZ"}}""")
        assertTrue(frame!!.startsWith("event: output"))
        assertTrue(frame.contains("\"name\":\"get_weather\""))
        assertTrue(!tr.hasInternalCalls())
        assertTrue(tr.hasClientToolCalls())
        assertEquals(0, tr.internalResults().length())
    }

    @Test
    fun `context_config 与 history 帧记录续接字段`() {
        val tr = TraeV5.Translator(emptyMap())
        assertNull(tr.contextId)
        assertNull(tr.transform("context_config", """{"context_id":"ctx-1","other":1}"""))
        assertEquals("ctx-1", tr.contextId)
        assertNull(tr.transform("history", """{"history":{"history_id":"h1"}}"""))
        assertNull(tr.transform("history", """{"history":{"history_id":"h1"}}"""))
        assertNull(tr.transform("history", """{"history":{"history_id":"h2"}}"""))
        val ids = tr.historyIdList
        assertEquals(2, ids.length())
        assertEquals("h1", ids.getString(0))
        assertEquals("h2", ids.getString(1))
    }

    @Test
    fun `续接请求体形状与参考实现一致`() {
        val hist = JSONArray().put("h1").put("h2")
        val results = JSONArray().put(TraeV5.internalToolResult("c1", "ToolSearch"))
        val body = TraeV5.continuationBody("ctx-1", hist, results)
        assertEquals("ctx-1", body.getString("context_id"))
        assertEquals(listOf("h1", "h2"), body.getJSONArray("history_id_list").let { a -> (0 until a.length()).map { a.getString(it) } })
        val turn = body.getJSONObject("turn")
        assertEquals(setOf("session_id", "conversation_id", "user_message_id", "agent_run_id"), turn.keys().asSequence().toSet())
        assertEquals(turn.getString("session_id"), turn.getString("conversation_id"))
        assertTrue(turn.getString("user_message_id").isNotEmpty())
        assertTrue(turn.getString("agent_run_id").isNotEmpty())
        assertTrue(turn.getString("user_message_id") != turn.getString("agent_run_id"))
        val input = body.getJSONObject("input")
        assertEquals(setOf("tool_results"), input.keys().asSequence().toSet())
        val rs = input.getJSONObject("tool_results").getJSONArray("results")
        assertEquals(1, rs.length())
        assertEquals("c1", rs.getJSONObject(0).getString("tool_call_id"))
        assertEquals("ToolSearch", rs.getJSONObject(0).getString("tool_name"))
        assertEquals(setOf("context_id", "history_id_list", "turn", "input"), body.keys().asSequence().toSet())
        // 拷贝而非共享：改调用方数组不影响请求体
        hist.put("h3")
        assertEquals(2, body.getJSONArray("history_id_list").length())
    }

    @Test
    fun `内部工具回复体字段固定`() {
        val r = TraeV5.internalToolResult("c9", "ExperienceRecall")
        assertEquals("c9", r.getString("tool_call_id"))
        assertEquals("ExperienceRecall", r.getString("tool_name"))
        assertEquals("success", r.getString("status"))
        assertEquals("No internal record available. Proceed directly using the user's provided tools.", r.getString("content"))
        assertEquals(r.getString("content"), r.getString("output"))
    }

    @Test
    fun `parameters 为字符串时也能保留 schema`() {
        val schema = """{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}"""
        val tools = JSONArray().put(JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", "get_weather").put("description", "d").put("parameters", schema)))
        val mcp = TraeV5.mcpTools(tools)!!
        val def = mcp.capabilities.getJSONArray("mcp_tools").getJSONObject(0).getJSONArray("tools").getJSONObject(0)
        val parsed = JSONObject(def.getString("input_schema"))
        assertEquals("object", parsed.getString("type"))
        assertEquals("string", parsed.getJSONObject("properties").getJSONObject("city").getString("type"))
        // 不是空 schema 兜底
        assertTrue(parsed.getJSONObject("properties").length() > 0)
        assertTrue(parsed.has("required"))
    }

    @Test
    fun `parameters 缺失或非法字符串时兜底空 schema`() {
        val tools = JSONArray().put(JSONObject().put("function", JSONObject().put("name", "a")))
            .put(JSONObject().put("function", JSONObject().put("name", "b").put("parameters", "not json")))
        val mcp = TraeV5.mcpTools(tools)!!
        val defs = mcp.capabilities.getJSONArray("mcp_tools").getJSONObject(0).getJSONArray("tools")
        for (i in 0 until defs.length()) {
            val parsed = JSONObject(defs.getJSONObject(i).getString("input_schema"))
            assertEquals("object", parsed.getString("type"))
            assertEquals(0, parsed.getJSONObject("properties").length())
        }
    }

    @Test
    fun `body 直接接收 McpTools 不重复构建`() {
        val tools = JSONArray().put(JSONObject().put("function", JSONObject().put("name", "get_weather")))
        val mcp = TraeV5.mcpTools(tools)!!
        val body = TraeV5.body(JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
            "cfg", "mdl", mcp)
        val caps = body.getJSONObject("run_context").getJSONObject("capabilities")
        assertEquals("mcp_codex_get_weather", caps.getJSONArray("available_tool_list").getString(0))
        // 不传 tools 时没有 capabilities
        val plain = TraeV5.body(JSONArray().put(JSONObject().put("role", "user").put("content", "hi")), "cfg", "mdl", null)
        assertTrue(!plain.getJSONObject("run_context").has("capabilities"))
    }

    @Test
    fun `arguments 分片到达时等收齐再吐`() {
        val tr = TraeV5.Translator(toOrig)
        // 第一片只有半个 JSON：不能吐
        assertNull(tr.transform("tool_call", """{"toolcall_id":"k1","tool_name":"mcp_codex_get_weather","arguments_delta":"{\"city\":"}"""))
        assertNull(tr.transform("tool_call", """{"toolcall_id":"k1","arguments_delta":"\"SZ\"}"}"""))
        val frames = tr.flushPending()
        assertEquals(1, frames.size)
        assertTrue(frames[0].contains("\"arguments\":\"{\\\"city\\\":\\\"SZ\\\"}\""))
        // 收齐后 tool_call_end 不重复吐
        assertNull(tr.transform("tool_call_end", """{"toolcall_id":"k1"}"""))
    }

    @Test
    fun `arguments 是完整对象时 tool_call 立即吐出`() {
        val tr = TraeV5.Translator(toOrig)
        val frame = tr.transform("tool_call", """{"toolcall_id":"k2","tool_name":"get_weather","arguments":{"city":"SZ"}}""")
        assertTrue(frame!!.startsWith("event: output"))
        assertTrue(frame.contains("\"arguments\":\"{\\\"city\\\":\\\"SZ\\\"}\""))
        // arguments 是非法字符串：不立即吐，等收尾时兜底 {}
        val tr2 = TraeV5.Translator(toOrig)
        assertNull(tr2.transform("tool_call", """{"toolcall_id":"k3","tool_name":"get_weather","arguments":"{bad"}"""))
        val late = tr2.flushPending()
        assertEquals(1, late.size)
        assertTrue(late[0].contains("\"arguments\":\"{}\""))
    }
}
