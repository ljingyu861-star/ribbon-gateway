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
        // system 不进 transcript（进 raw_rules），只铺 user / assistant
        assertEquals("hi\n\n[Assistant]\n你好", TraeV5.transcript(msgs))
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
        val body = TraeV5.continuationBody("ctx-1", hist, results, "conv-9", "umid-9", "arid-9")
        assertEquals("ctx-1", body.getString("context_id"))
        assertEquals(listOf("h1", "h2"), body.getJSONArray("history_id_list").let { a -> (0 until a.length()).map { a.getString(it) } })
        val turn = body.getJSONObject("turn")
        assertEquals(setOf("session_id", "conversation_id", "user_message_id", "agent_run_id"), turn.keys().asSequence().toSet())
        assertEquals(turn.getString("session_id"), turn.getString("conversation_id"))
        // 续接复用首请求的 conv / umid / arid（与参考实现一致）
        assertEquals("conv-9", turn.getString("session_id"))
        assertEquals("umid-9", turn.getString("user_message_id"))
        assertEquals("arid-9", turn.getString("agent_run_id"))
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
    fun `续接 id 与首请求相同 不再每轮新生成`() {
        val first = TraeV5.body(JSONArray().put(JSONObject().put("role", "user").put("content", "hi")), "cfg", "mdl")
        val ids = TraeV5.turnIdsOf(first)
        val turn = first.getJSONObject("turn")
        assertEquals(turn.getString("session_id"), ids.conv)
        assertEquals(turn.getString("user_message_id"), ids.umid)
        assertEquals(turn.getString("agent_run_id"), ids.arid)
        val cont = TraeV5.continuationBody("ctx", JSONArray(), JSONArray(), ids.conv, ids.umid, ids.arid)
        val ct = cont.getJSONObject("turn")
        assertEquals(ids.conv, ct.getString("session_id"))
        assertEquals(ids.conv, ct.getString("conversation_id"))
        assertEquals(ids.umid, ct.getString("user_message_id"))
        assertEquals(ids.arid, ct.getString("agent_run_id"))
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

    // ---- run_mcp 信封解包 ----

    @Test
    fun `run_mcp 信封解成注册表里的真实工具`() {
        val tr = TraeV5.Translator(toOrig)
        val frame = tr.transform("tool_call",
            """{"toolcall_id":"r1","tool_name":"run_mcp","arguments":{"server_name":"codex","tool_name":"get_weather","args":{"city":"SZ"}}}""")
        assertTrue(frame!!.startsWith("event: output"))
        assertTrue(frame.contains("\"name\":\"get_weather\""))
        assertTrue(frame.contains("\"arguments\":\"{\\\"city\\\":\\\"SZ\\\"}\""))
        // 是客户端工具调用，不算内部工具（否则会被吞掉去续接）
        assertTrue(!tr.hasInternalCalls())
        assertTrue(tr.hasClientToolCalls())
        assertEquals(0, tr.internalResults().length())
    }

    @Test
    fun `run_mcp 信封 tool_name 为全名或 arguments 键 也能解`() {
        val tr = TraeV5.Translator(toOrig)
        val f1 = tr.transform("tool_call",
            """{"toolcall_id":"r2","tool_name":"run_mcp","arguments":{"server_name":"codex","tool_name":"mcp_codex_get_weather","args":{"city":"BJ"}}}""")
        assertTrue(f1!!.contains("\"name\":\"get_weather\""))
        // `arguments` 键代替 `args`，且值是 JSON 字符串
        val f2 = tr.transform("tool_call",
            """{"toolcall_id":"r3","tool_name":"run_mcp","arguments":{"tool_name":"get_weather","arguments":"{\"city\":\"SH\"}"}}""")
        assertTrue(f2!!.contains("\"name\":\"get_weather\""))
        assertTrue(f2.contains("SH"))
        // 无 args → 参数 {}
        val f3 = tr.transform("tool_call", """{"toolcall_id":"r4","tool_name":"run_mcp","arguments":{"tool_name":"get_weather"}}""")
        assertTrue(f3!!.contains("\"arguments\":\"{}\""))
    }

    @Test
    fun `run_mcp 信封不合法时按内部工具处理`() {
        // server_name 不是 codex 且 tool_name 不在注册表
        val tr = TraeV5.Translator(toOrig)
        assertNull(tr.transform("tool_call",
            """{"toolcall_id":"x1","tool_name":"run_mcp","arguments":{"server_name":"other","tool_name":"nope","args":{}}}"""))
        assertTrue(tr.hasInternalCalls())
        assertEquals("run_mcp", tr.internalResults().getJSONObject(0).getString("tool_name"))
        // server_name=codex 但 tool_name 不在注册表
        val tr2 = TraeV5.Translator(toOrig)
        assertNull(tr2.transform("tool_call", """{"toolcall_id":"x2","tool_name":"run_mcp","arguments":{"server_name":"codex","tool_name":"nope"}}"""))
        assertTrue(tr2.hasInternalCalls())
        // tool_name 为空
        val tr3 = TraeV5.Translator(toOrig)
        assertNull(tr3.transform("tool_call", """{"toolcall_id":"x3","tool_name":"run_mcp","arguments":{"server_name":"codex"}}"""))
        assertTrue(tr3.hasInternalCalls())
        // 没有注册任何工具（toOrig 空）：run_mcp 无法解，按内部工具
        val tr4 = TraeV5.Translator(emptyMap())
        assertNull(tr4.transform("tool_call", """{"toolcall_id":"x4","tool_name":"run_mcp","arguments":{"server_name":"codex","tool_name":"get_weather"}}"""))
        assertTrue(tr4.hasInternalCalls())
        // run_mcp 本身是客户端注册的工具名：不是信封
        val tr5 = TraeV5.Translator(mapOf("run_mcp" to "run_mcp"))
        val f = tr5.transform("tool_call", """{"toolcall_id":"x5","tool_name":"run_mcp","arguments":{"a":1}}""")
        assertTrue(f!!.contains("\"name\":\"run_mcp\""))
        assertTrue(!tr5.hasInternalCalls())
    }

    @Test
    fun `run_mcp 分片到达时不当内部工具吞掉 收齐后再解`() {
        val tr = TraeV5.Translator(toOrig)
        assertNull(tr.transform("tool_call", """{"toolcall_id":"r9","tool_name":"run_mcp","arguments_delta":"{\"server_name\":\"codex\",\"tool_name\":\"get_weather\",\"args\":{\"city\":"}"""))
        // 第一片后还不能断定是内部工具
        assertTrue(!tr.hasInternalCalls())
        assertNull(tr.transform("tool_call", """{"toolcall_id":"r9","arguments_delta":"\"HZ\"}}"}"""))
        val frames = tr.flushPending()
        assertEquals(1, frames.size)
        assertTrue(frames[0].contains("\"name\":\"get_weather\""))
        assertTrue(frames[0].contains("HZ"))
    }

    @Test
    fun `run_mcp 分片收齐后信封不合法 flush 时归内部工具不吐帧`() {
        val tr = TraeV5.Translator(toOrig)
        assertNull(tr.transform("tool_call", """{"toolcall_id":"r8","tool_name":"run_mcp","arguments_delta":"{\"server_name\":\"codex\",\"tool_name\":\"nope\",\"args\":{}}"}"""))
        // 分片阶段不知道合法性：先不算内部工具
        assertTrue(!tr.hasInternalCalls())
        // 收齐后（flush）发现 tool_name 不在注册表 → 按内部工具处理
        assertTrue(tr.flushPending().isEmpty())
        assertTrue(tr.hasInternalCalls())
        assertTrue(!tr.hasClientToolCalls())
        val r = tr.internalResults().getJSONObject(0)
        assertEquals("r8", r.getString("tool_call_id"))
        assertEquals("run_mcp", r.getString("tool_name"))
        // tool_call_end 也不会再吐
        assertNull(tr.transform("tool_call_end", """{"toolcall_id":"r8"}"""))
    }

    // ---- 工具参数多 JSON 对象合并 ----

    @Test
    fun `多个顶层 JSON 对象的参数分片按 key 合并`() {
        // 字符串拼接
        val m1 = TraeV5.parseToolArgs("""{"cmd":"a"}{"cmd":"b"}""")!!
        assertEquals("ab", m1.getString("cmd"))
        // 列表扩展 + 字典递归合并 + 新 key
        val m2 = TraeV5.parseToolArgs("""{"paths":["x"],"opt":{"a":1}}{"paths":["y"],"opt":{"b":2},"n":3}""")!!
        assertEquals(listOf("x", "y"), m2.getJSONArray("paths").let { a -> (0 until a.length()).map { a.getString(it) } })
        assertEquals(1, m2.getJSONObject("opt").getInt("a"))
        assertEquals(2, m2.getJSONObject("opt").getInt("b"))
        assertEquals(3, m2.getInt("n"))
        // 类型变化：后者覆盖
        val m3 = TraeV5.parseToolArgs("""{"cmd":"a"}{"cmd":{"x":1}}""")!!
        assertEquals(1, m3.getJSONObject("cmd").getInt("x"))
        // 三片
        val m4 = TraeV5.parseToolArgs("""{"cmd":"a"}{"cmd":"b"}{"tty":true}""")!!
        assertEquals("ab", m4.getString("cmd"))
        assertTrue(m4.getBoolean("tty"))
    }

    @Test
    fun `参数分片任一片非法则整体判非法`() {
        // 第二片截断
        assertNull(TraeV5.parseToolArgs("""{"cmd":"a"}{"cmd":"b"""))
        // 片之间夹了非对象
        assertNull(TraeV5.parseToolArgs("""{"cmd":"a"} [1] {"cmd":"b"}"""))
        // 只有一个对象但整体非法（非拼接）
        assertNull(TraeV5.parseToolArgs("""{"cmd":"a"""))
        // 顶层不是对象
        assertNull(TraeV5.parseToolArgs("""[1,2]"""))
        // 单个合法对象直接返回
        assertEquals("a", TraeV5.parseToolArgs("""{"cmd":"a"}""")!!.getString("cmd"))
        // 空串 → {}
        assertEquals(0, TraeV5.parseToolArgs("")!!.length())
    }

    @Test
    fun `emitToolCall 用合并后的参数 不再回空对象`() {
        val tr = TraeV5.Translator(toOrig)
        assertNull(tr.transform("tool_call", """{"toolcall_id":"m1","tool_name":"get_weather","arguments_delta":"{\"cmd\":\"a\"}"}"""))
        assertNull(tr.transform("tool_call", """{"toolcall_id":"m1","arguments_delta":"{\"cmd\":\"b\"}"}"""))
        val frames = tr.flushPending()
        assertEquals(1, frames.size)
        assertTrue(frames[0].contains("\"arguments\":\"{\\\"cmd\\\":\\\"ab\\\"}\""))
    }

    // ---- transcript 含 tool_calls / tool 结果 ----

    @Test
    fun `transcript 保留 assistant 的 tool_calls 与 tool 结果`() {
        val msgs = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "跑一下"))
            .put(JSONObject().put("role", "assistant").put("content", "好的")
                .put("tool_calls", JSONArray().put(JSONObject().put("id", "call_1").put("type", "function")
                    .put("function", JSONObject().put("name", "bash").put("arguments", """{"cmd":"ls"}""")))))
            .put(JSONObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "a.txt\nb.txt"))
            .put(JSONObject().put("role", "assistant").put("content", "结果如上"))
        val t = TraeV5.transcript(msgs)
        assertTrue(t.contains("[Assistant]\n好的"))
        assertTrue(t.contains("[Assistant tool_call bash(call_1): {\"cmd\":\"ls\"}]"))
        assertTrue(t.contains("[Tool call_1]\na.txt\nb.txt"))
        assertTrue(t.contains("[Assistant]\n结果如上"))
        // 顺序：assistant 正文 → tool_call → tool 结果 → 下一条 assistant
        assertTrue(t.indexOf("bash(call_1)") < t.indexOf("[Tool call_1]"))
        assertTrue(t.indexOf("[Tool call_1]") < t.indexOf("结果如上"))
    }

    @Test
    fun `transcript 对超长 tool 输出与 args 截断`() {
        val longOut = "x".repeat(TraeV5.TRANSCRIPT_TOOL_CAP + 100)
        val longArgs = "{\"cmd\":\"" + "y".repeat(TraeV5.TRANSCRIPT_ARG_CAP) + "\"}"
        val msgs = JSONArray()
            .put(JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(
                JSONObject().put("id", "c").put("function", JSONObject().put("name", "bash").put("arguments", longArgs)))))
            .put(JSONObject().put("role", "tool").put("tool_call_id", "c").put("content", longOut))
        val t = TraeV5.transcript(msgs)
        assertTrue(t.contains("...(tool output truncated)..."))
        assertTrue(!t.contains("x".repeat(TraeV5.TRANSCRIPT_TOOL_CAP + 1)))
        assertTrue(t.contains("arguments abbreviated in transcript"))
        // assistant 无正文只有 tool_calls 时不输出空的 [Assistant]
        assertTrue(!t.contains("[Assistant]\n\n"))
        // tool_calls 里 arguments 是对象而非字符串
        val t2 = TraeV5.transcript(JSONArray().put(JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(
            JSONObject().put("id", "c2").put("function", JSONObject().put("name", "bash").put("arguments", JSONObject().put("cmd", "pwd")))))))
        assertTrue(t2.contains("[Assistant tool_call bash(c2): {\"cmd\":\"pwd\"}]"))
    }

    // ---- history_data 形态 ----

    @Test
    fun `history 帧的 history_data 形态也能记录 history_id`() {
        val tr = TraeV5.Translator(emptyMap())
        assertNull(tr.transform("history", """{"history_data":{"history_id":"hd1"}}"""))
        assertNull(tr.transform("history", """{"history_id":"hd2"}"""))
        assertNull(tr.transform("history", """{"history":{"history_id":"hd3"}}"""))
        val ids = tr.historyIdList
        assertEquals(listOf("hd1", "hd2", "hd3"), (0 until ids.length()).map { ids.getString(it) })
    }

    // ---- reasoning_effort / raw_rules ----

    @Test
    fun `reasoning_effort 写入 run_context agent 且归一化`() {
        val msgs = JSONArray().put(JSONObject().put("role", "user").put("content", "hi"))
        fun agent(effort: String?) = TraeV5.body(msgs, "cfg", "mdl", null, emptyMap(), effort)
            .getJSONObject("run_context").getJSONObject("agent")
        // 不传 / auto → 不带 effort 字段
        for (e in listOf(null, "", "auto")) {
            val a = agent(e)
            assertTrue(!a.has("reasoning_effort"))
            assertTrue(!a.has("thinking_type"))
        }
        // low → light
        val low = agent("low")
        assertEquals("light", low.getString("reasoning_effort"))
        assertEquals("light", low.getString("reasoning_effort_level"))
        assertTrue(!low.has("thinking_type"))
        // xhigh → extra_high
        assertEquals("extra_high", agent("xhigh").getString("reasoning_effort"))
        // none / off → none + thinking_type=disabled
        for (e in listOf("none", "off")) {
            val a = agent(e)
            assertEquals("none", a.getString("reasoning_effort"))
            assertEquals("none", a.getString("reasoning_effort_level"))
            assertEquals("disabled", a.getString("thinking_type"))
        }
        assertEquals("high", agent("HIGH").getString("reasoning_effort"))
        assertEquals("medium", agent("med").getString("reasoning_effort"))
    }

    @Test
    fun `system 进 raw_rules 不进 transcript 带 tools 追加 TOOL_ROUTING`() {
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "你是助手"))
            .put(JSONObject().put("role", "developer").put("content", "回答简短"))
            .put(JSONObject().put("role", "user").put("content", "hi"))
        val noTools = TraeV5.body(msgs, "cfg", "mdl", null)
        val rules = noTools.getJSONObject("run_context").getJSONObject("base_render_context").getJSONArray("raw_rules")
        assertEquals(1, rules.length())
        val sys = rules.getJSONObject(0)
        assertEquals("SYSTEM_INSTRUCTIONS.md", sys.getString("file_path"))
        assertEquals("always_apply", sys.getString("rule_type"))
        assertEquals("你是助手\n\n回答简短", sys.getString("content"))
        assertTrue(!noTools.getJSONObject("input").getJSONObject("user_message").getJSONArray("messages")
            .getJSONObject(0).getString("text_content").contains("你是助手"))

        val tools = JSONArray().put(JSONObject().put("function", JSONObject().put("name", "get_weather")))
        val withTools = TraeV5.body(msgs, "cfg", "mdl", TraeV5.mcpTools(tools))
        val rules2 = withTools.getJSONObject("run_context").getJSONObject("base_render_context").getJSONArray("raw_rules")
        assertEquals(2, rules2.length())
        val routing = rules2.getJSONObject(1)
        assertEquals("TOOL_ROUTING.md", routing.getString("file_path"))
        assertEquals("Never call ExperienceRecall. Always call the provided MCP tools directly.", routing.getString("content"))
        assertEquals("always_apply", routing.getString("rule_type"))

        // 没有 system 也没有 tools → 不写 base_render_context
        val plain = TraeV5.body(JSONArray().put(JSONObject().put("role", "user").put("content", "hi")), "cfg", "mdl", null)
        assertTrue(!plain.getJSONObject("run_context").has("base_render_context"))
    }

    // ---- 图片上传头 / 域名 ----

    @Test
    fun `图片上传用独立域名与完整 IDE 头`() {
        assertEquals("https://api5-normal.mchost.guru", TraeV5.UPLOAD_ORIGIN)
        assertTrue(TraeV5.UPLOAD_ORIGIN != TraeV5.BASE_URL)
        val h = TraeV5.uploadHeaders("u1", "tok")
        assertEquals("application/json", h["Accept"])
        assertEquals("Cloud-IDE-JWT tok", h["Authorization"])
        assertEquals("tok", h["X-Ide-Token"])
        assertEquals("u1", h["X-Uid"])
        assertEquals("stable_cn", h["X-Plugin-Channel"])
        assertEquals("stable_cn", h["Package-Type"])
        assertEquals("Intel", h["X-Device-Cpu"])
        assertEquals("All Series", h["X-Device-Brand"])
        assertEquals("CN", h["X-User-Region"])
        assertTrue(h["Traceparent"]!!.matches(Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-01")))
        assertEquals(h["Traceparent"]!!.split("-")[1], h["X-Custom-Trace-Id"])
        assertTrue(h["X-Request-Id"]!!.startsWith("req_"))
        assertEquals(TraeV5.APP_VERSION, h["X-Ide-Version"])
        assertEquals(TraeV5.VERSION_CODE, h["X-Ide-Version-Code"])
        assertEquals(15, h["X-Device-Id"]!!.length)
        assertEquals(64, h["X-Machine-Id"]!!.length)
        // 与对话头身份一致（同一设备）
        val chat = TraeV5.headers("u1", "tok")
        assertEquals(chat["X-Device-Id"], h["X-Device-Id"])
        assertEquals(chat["X-Machine-Id"], h["X-Machine-Id"])
    }
}
