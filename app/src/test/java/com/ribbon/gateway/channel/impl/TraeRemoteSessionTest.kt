package com.ribbon.gateway.channel.impl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 远程会话请求体与事件转换。纯逻辑，CI 直接执行。 */
class TraeRemoteSessionTest {

    @Test
    fun `建会话请求体符合抓包形状`() {
        val body = TraeRemoteSession.createBody(
            uid = "u1", configName = "DeepSeek-V4-Flash", modelName = "DeepSeek-V4-Flash__dev",
            agentType = "solo_agent_remote",
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
            appVersion = "3.4.38",
        )
        assertEquals("code", body.optString("mode"))
        assertEquals("remote", body.optString("env"))
        assertEquals("web", body.optString("origin"))
        val init = body.getJSONObject("initial_message")
        assertEquals("solo_agent_remote", init.optString("agent_type"))
        assertEquals("manual", init.optString("model_selection_strategy"))
        assertEquals("DeepSeek-V4-Flash", init.getJSONObject("custom_model").optString("config_name"))
        // query 与 common_params 都是**字符串化**的 JSON
        val query = init.optString("query")
        assertTrue("query 必须是 JSON 字符串：$query", query.startsWith("["))
        assertTrue(query.contains("\"content\":\"hi\""))
        val cp = JSONObject(init.optString("common_params"))
        assertEquals("u1", cp.optString("user_unique_id"))
        assertEquals("CN", cp.optString("region"))
        assertEquals("marscode-cn", cp.optString("scope"))
    }

    @Test
    fun `上下文按角色铺平并加前缀`() {
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "你是助手"))
            .put(JSONObject().put("role", "user").put("content", "hi"))
            .put(JSONObject().put("role", "assistant").put("content", "你好"))
        val t = TraeRemoteSession.flatten(msgs)
        assertEquals("[System]\n你是助手\n\nhi\n\n[Assistant]\n你好", t)
    }

    @Test
    fun `content 为块数组时也能取出文本`() {
        val msgs = JSONArray().put(JSONObject().put("role", "user")
            .put("content", JSONArray().put(JSONObject().put("text", "hi"))))
        assertEquals("hi", TraeRemoteSession.flatten(msgs))
    }

    @Test
    fun `query 超限时保留最新内容，不切碎多字节字符`() {
        // 实测 3KB 成功、4KB 起上游回 429/409
        assertEquals(100, TraeRemoteSession.clampQuery("x".repeat(100)).length)
        val long = "x".repeat(5000)
        val cut = TraeRemoteSession.clampQuery(long)
        assertTrue("要截到上限内：${cut.toByteArray().size}", cut.toByteArray().size <= 3000)
        assertTrue("截断后仍是合法字符串", cut.all { it == 'x' })
    }

    @Test
    fun `截断不切碎中文`() {
        val zh = "中".repeat(2000)  // 每字 3 字节，共 6000 字节
        val cut = TraeRemoteSession.clampQuery(zh)
        assertTrue("不能切出半个字", cut.toByteArray(Charsets.UTF_8).size <= 3000)
        // 重新解码不报错即说明边界落在字符上
        val back = String(cut.toByteArray(Charsets.UTF_8), Charsets.UTF_8)
        assertEquals(cut, back)
        assertTrue("应保留后面的内容", cut.endsWith("中"))
    }

    @Test
    fun `未超限的原样返回`() {
        val s = "hi 你好"
        assertEquals(s, TraeRemoteSession.clampQuery(s))
    }

    @Test
    fun `累积的 thought 只发新增后缀`() {
        val tr = TraeRemoteSession.Translator("m")
        val f1 = tr.transform("plan_item", """{"id":"p1","thought":"He"}""")
        assertTrue("第一帧应发全文：$f1", f1!!.contains("\"response\":\"He\""))
        val f2 = tr.transform("plan_item", """{"id":"p1","thought":"Hello"}""")
        assertTrue("第二帧只发新增后缀：$f2", f2!!.contains("\"response\":\"llo\""))
        // 重复的同长度 thought 不再发
        assertNull(tr.transform("plan_item", """{"id":"p1","thought":"Hello"}"""))
    }

    @Test
    fun `不同 id 的条目各自独立跟踪`() {
        val tr = TraeRemoteSession.Translator("m")
        tr.transform("plan_item", """{"id":"a","thought":"A"}""")
        val f = tr.transform("plan_item", """{"id":"b","thought":"B"}""")
        assertTrue(f!!.contains("\"response\":\"B\""))
    }

    @Test
    fun `done 与 error 原样转成 SOLO 帧`() {
        val tr = TraeRemoteSession.Translator("m")
        assertTrue(tr.transform("done", """{"finish_reason":"stop"}""")!!.startsWith("event: done"))
        assertTrue(tr.transform("error", """{"code":4011,"message":"x"}""")!!.startsWith("event: error"))
        // 未知事件忽略
        assertNull(tr.transform("status_changed", """{"new_status":3}"""))
    }
}
