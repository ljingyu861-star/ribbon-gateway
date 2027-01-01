package com.ribbon.gateway.channel.impl

import org.json.JSONArray
import org.json.JSONObject

/**
 * TRAE 国内版 v5 主通道（`POST /api/agent/v5/generate`）。纯逻辑，可单独检查。
 *
 * 背景：上游在 12 月底把对话通道换成了 v5。旧通道 `llm_raw_chat`（v2）与
 * `llm_utils_chat`（v3）已被封严，对所有账号一律回 `4011 access_rejected [U002]`。
 * 官方维护者（Agent2API issue #1178）确认当前主通道是 v5（官方客户端 3.4.44）；
 * 本实现按实测可用口径发 3.4.38 / 20261216（见下方常量）。
 *
 * v5 是**单请求、无会话**：
 * - 一次 POST 直接拿到完整 SSE 流，不需要先建会话
 * - 没有并发会话名额限制（旧通道每账号只允许 2 个并发会话，占满就 409/429）
 * - `agent_type` 必须是 `solo_agent_remote`；`solo_agent_lite` 实测回 4011
 */
internal object TraeV5 {

    const val BASE_URL = "https://trae-api-cn.mchost.guru"
    const val URL = BASE_URL + "/api/agent/v5/generate"

    const val APP_VERSION = "3.4.38"
    const val VERSION_CODE = "20261216"

    /** 唯一实测可用的 agent_type。 */
    const val AGENT_TYPE = "solo_agent_remote"

    /**
     * v5 的身份头。
     *
     * 设备身份按 uid 确定性派生（15 位数字设备号 + 64 位 hex 机器指纹），
     * 与旧通道同一套派生规则，保证换 token 后身份不变。
     */
    fun headers(uid: String, token: String): Map<String, String> = buildMap {
        put("Accept", "text/event-stream")
        put("Content-Type", "application/json")
        put("User-Agent", "Trae/$APP_VERSION")
        put("Authorization", "Cloud-IDE-JWT $token")
        put("X-Cloudide-Token", token)
        put("X-Ide-Token", token)
        put("X-Uid", uid)
        put("X-Machine-Id", machineId(uid))
        put("X-Device-Id", deviceId(uid))
        put("X-App-Id", "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8")
        put("X-App-Version", APP_VERSION)
        put("X-Ide-Version", APP_VERSION)
        put("X-Ide-Version-Code", VERSION_CODE)
        put("X-App-Version-Code", VERSION_CODE)
        put("X-Ide-Version-Type", "stable")
        put("X-Device-Type", "windows")
        put("X-OS-Version", "Windows 11 Pro")
        put("Request-Traffic-Type", "prod")
        put("X-Trae-Request-ID", java.util.UUID.randomUUID().toString())
        put("X-Harness", "true")
    }

    /** 15 位数字设备号，按 uid 确定性派生。 */
    fun deviceId(uid: String): String {
        val out = StringBuilder(15)
        var counter = 0
        while (out.length < 15) {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update("devid:$uid".toByteArray(Charsets.UTF_8))
            md.update(byteArrayOf(
                ((counter shr 24) and 0xFF).toByte(),
                ((counter shr 16) and 0xFF).toByte(),
                ((counter shr 8) and 0xFF).toByte(),
                (counter and 0xFF).toByte()))
            for (b in md.digest()) {
                if (out.length >= 15) break
                out.append((b.toInt() and 0xFF) % 10)
            }
            counter++
        }
        return out.toString()
    }

    /** 64 位 hex 机器指纹。 */
    fun machineId(uid: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest("trae-chat-machine:$uid".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * v5 请求体。
     *
     * 整段对话压成一个 `text_content`（v5 只接受单条 user_message，
     * 历史靠 `history_id_list` 续接，首次请求为空）。
     * 按角色加前缀铺平，与官方实现的 `## Conversation Transcript` 约定一致。
     */
    /**
     * 请求体。
     *
     * 对话按角色铺平成 `text_content`；客户端的 `tools` 经 [mcpTools] 映射成
     * `run_context.capabilities.mcp_tools`（与 trae2api-hub 实测口径一致：
     * 工具名经 [safeToolName] 规范化，前缀 `mcp_codex_`，`available_tool_list`
     * 列全名）。调用方建一次 [McpTools] 同时用于反查，这里不再重复构建；
     * 当前这轮 user 消息里的 `image_url` 块转成 `{"type":"image","image_id"}`，
     * `image_id` 由调用方先经 [uploadImage] 换得。
     */
    fun body(
        messages: JSONArray,
        configName: String,
        modelName: String,
        mcp: McpTools? = null,
        imageIdsByMessage: Map<Int, List<String>> = emptyMap(),
    ): JSONObject {
        val conv = java.util.UUID.randomUUID().toString()
        val userMessageId = java.util.UUID.randomUUID().toString()
        val agentRunId = java.util.UUID.randomUUID().toString()
        val userMessages = JSONArray()
            .put(JSONObject().put("type", "text").put("text_content", transcript(messages)))
        // 图片块按出现顺序追加在文本之后（v5 的 user_message.messages 支持多块）
        val lastIndex = messages.length() - 1
        imageIdsByMessage[lastIndex]?.forEach { id ->
            userMessages.put(JSONObject().put("type", "image").put("image_id", id))
        }
        val runContext = JSONObject()
            .put("agent", JSONObject()
                .put("agent_type", AGENT_TYPE)
                .put("config_name", configName)
                .put("model_name", modelName))
        mcp?.let { runContext.put("capabilities", it.capabilities) }
        return JSONObject()
            .put("history_id_list", JSONArray())
            .put("turn", JSONObject()
                .put("session_id", conv)
                .put("conversation_id", conv)
                .put("user_message_id", userMessageId)
                .put("agent_run_id", agentRunId))
            .put("input", JSONObject().put("user_message", JSONObject().put("messages", userMessages)))
            .put("run_context", runContext)
    }

    const val MCP_SERVER = "codex"
    const val MCP_PREFIX = "mcp_${MCP_SERVER}_"
    private val SAFE_NAME_RE = Regex("[^A-Za-z0-9_]+")

    /** OpenAI 工具名 → MCP 安全标识（非法字符换 `_`，超长截断加 hash，重名加序号）。 */
    fun safeToolName(raw: String, used: MutableSet<String>): String {
        var base = SAFE_NAME_RE.replace(raw.ifEmpty { "tool" }, "_").trim('_').ifEmpty { "tool" }
        if (base.length > 48) base = base.take(41) + "_" + sha1Short(raw)
        var cand = base
        var n = 2
        while (cand in used) { cand = base.take(44) + "_" + n; n++ }
        used.add(cand)
        return cand
    }

    private fun sha1Short(s: String): String =
        java.security.MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
            .take(3).joinToString("") { "%02x".format(it) }

    /**
     * OpenAI `tools` → v5 `capabilities`；无 tools 返回 null。
     * 返回的 [McpTools] 同时给出 原名→全名 映射，回传 tool_call 时要反查。
     */
    class McpTools(val capabilities: JSONObject, val toFull: Map<String, String>, val toOrig: Map<String, String>)

    /**
     * 工具参数 schema：OpenAI 的 `parameters` 正常是 JSON 对象，但部分客户端会把它
     * 序列化成字符串发过来；字符串能解析成对象就直接用，否则兜底空 schema（不丢工具）。
     */
    private fun parameterSchema(fn: JSONObject): JSONObject {
        fn.optJSONObject("parameters")?.let { return it }
        val raw = fn.optString("parameters").takeIf { it.isNotEmpty() && it != "null" } ?: return emptySchema()
        return runCatching { JSONObject(raw) }.getOrNull() ?: emptySchema()
    }

    private fun emptySchema(): JSONObject = JSONObject().put("type", "object").put("properties", JSONObject())

    fun mcpTools(tools: JSONArray?): McpTools? {
        if (tools == null || tools.length() == 0) return null
        val used = HashSet<String>()
        val defs = JSONArray()
        val toFull = HashMap<String, String>()
        val toOrig = HashMap<String, String>()
        val names = JSONArray()
        val avail = JSONArray()
        for (i in 0 until tools.length()) {
            val t = tools.optJSONObject(i) ?: continue
            val fn = t.optJSONObject("function") ?: t
            val orig = fn.optString("name").trim()
            if (orig.isEmpty() || orig in toFull) continue
            val safe = safeToolName(orig, used)
            val full = MCP_PREFIX + safe
            toFull[orig] = full
            toOrig[full] = orig
            toOrig.putIfAbsent(safe, orig)
            val params = parameterSchema(fn)
            defs.put(JSONObject()
                .put("name", safe)
                .put("label", safe)
                .put("full_label", full)
                .put("description", fn.optString("description"))
                .put("input_schema", params.toString()))
            names.put(safe)
            avail.put(full)
        }
        if (defs.length() == 0) return null
        val caps = JSONObject()
            .put("available_tool_list", avail)
            .put("mcp_tool_names", JSONObject().put(MCP_SERVER, names))
            .put("mcp_tools", JSONArray().put(JSONObject()
                .put("server_name", MCP_SERVER)
                .put("server_label", MCP_SERVER)
                .put("defer_loading", false)
                .put("tools", defs)))
        return McpTools(caps, toFull, toOrig)
    }

    /**
     * 内部工具自动续接（与 trae2api-hub 实测口径一致）。
     *
     * 背景：带 `tools` 的请求发到 v5，模型可能先调 Trae 自己的延迟加载器
     * （`ToolSearch` / `DeferExecuteTool`）或记忆工具（`ExperienceRecall`），
     * 这些名字不在 [mcpTools] 注册的 `mcp_codex_*` 映射里，客户端也不认识。
     * 转换层若直接过滤，客户端只会收到 `finish_reason: tool_calls` + 空 `tool_calls`。
     * 处理：对每个内部 tool_call 回一条固定的 tool_result，用首帧拿到的
     * `context_id` + `history_id_list` 向同一端点再发一轮，模型就会转调真正注册的工具。
     */

    /** 回给内部工具的固定文案。 */
    const val INTERNAL_TOOL_REPLY = "No internal record available. Proceed directly using the user's provided tools."

    /**
     * 续接请求体：`context_id` + `history_id_list` 来自首帧，`turn` 四个 id 与首请求
     * 同一语义（session/conversation 相同，user_message/agent_run 各自新生成）。
     * [historyIdList] 与 [results] 都做拷贝，不与调用方共享可变对象。
     */
    fun continuationBody(contextId: String, historyIdList: JSONArray, results: JSONArray): JSONObject {
        val conv = java.util.UUID.randomUUID().toString()
        return JSONObject()
            .put("context_id", contextId)
            .put("history_id_list", JSONArray(historyIdList.toString()))
            .put("turn", JSONObject()
                .put("session_id", conv)
                .put("conversation_id", conv)
                .put("user_message_id", java.util.UUID.randomUUID().toString())
                .put("agent_run_id", java.util.UUID.randomUUID().toString()))
            .put("input", JSONObject().put("tool_results", JSONObject().put("results", JSONArray(results.toString()))))
    }

    /** 单条内部 tool_call 的固定回复。 */
    fun internalToolResult(id: String, name: String): JSONObject = JSONObject()
        .put("tool_call_id", id)
        .put("tool_name", name)
        .put("status", "success")
        .put("content", INTERNAL_TOOL_REPLY)
        .put("output", INTERNAL_TOOL_REPLY)

    /** 按角色铺平为一段文本。 */
    fun transcript(messages: JSONArray): String {
        val parts = mutableListOf<String>()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val role = m.optString("role", "user").lowercase()
            val text = textOf(m.opt("content"))
            if (text.isEmpty()) continue
            parts.add(
                when (role) {
                    "system", "developer" -> "[System]\n$text"
                    "assistant" -> "[Assistant]\n$text"
                    else -> text
                }
            )
        }
        return parts.joinToString("\n\n")
    }

    /** content 可能是字符串或 `[{text:...}]` 块数组。 */
    private fun textOf(raw: Any?): String = when (raw) {
        is String -> raw
        is JSONArray -> {
            val sb = StringBuilder()
            for (i in 0 until raw.length()) {
                val b = raw.optJSONObject(i) ?: continue
                sb.append(b.optString("text", ""))
            }
            sb.toString()
        }
        else -> ""
    }

    /**
     * v5 事件 → SOLO 帧。
     *
     * v5 的事件名与旧 SOLO 不同（`output_text_delta` / `reasoning_delta` /
     * `token_usage` / `request_completion`），这里转成既有转换层消费的 SOLO 事件
     * （`output` / `token_usage` / `done` / `error`），OpenAI 层不用动。
     */
    /**
     * v5 事件 → SOLO 帧。有状态：同一 toolcall_id 的 arguments 片段要拼起来，
     * 收齐后一次吐出；MCP 名要反查回客户端给的原名。
     */
    class Translator(private val toOrig: Map<String, String> = emptyMap()) {

        private val toolArgs = LinkedHashMap<String, StringBuilder>()
        private val toolNames = HashMap<String, String>()
        private val emitted = HashSet<String>()
        /** 内部工具调用：toolcall_id → 上游工具名。不向客户端吐帧，只用于续接。 */
        private val internalCalls = LinkedHashMap<String, String>()
        /** `context_config` 帧里的 context_id；续接必需。 */
        var contextId: String? = null
            private set
        /** `history` 帧里的 history_id，按出现顺序去重。 */
        private val historyIds = LinkedHashSet<String>()

        /** 当前已记录的 history_id 列表（拷贝）。 */
        val historyIdList: JSONArray
            get() = JSONArray().also { arr -> historyIds.forEach { arr.put(it) } }

        /** 是否看到过内部工具调用。 */
        fun hasInternalCalls(): Boolean = internalCalls.isNotEmpty()

        /** 是否看到过客户端注册工具的调用（含只有参数片段还没吐出的）。 */
        fun hasClientToolCalls(): Boolean = toolNames.isNotEmpty() || toolArgs.isNotEmpty()

        /** 已记录的内部 tool_call 对应的 tool_results 数组。 */
        fun internalResults(): JSONArray = JSONArray().also { arr ->
            internalCalls.forEach { (id, name) -> arr.put(internalToolResult(id, name)) }
        }

        /**
         * 判断一帧是否是 Trae 内部工具调用；是则返回其 toolcall_id，否则 null。
         *
         * 判定口径：工具名（去掉 `mcp_codex_` 前缀后）在 [mcpTools] 的反查表里
         * 找不到，即不是客户端注册的工具——`ToolSearch` / `DeferExecuteTool` /
         * `ExperienceRecall` 等都落在这里。只看 tool_call 类事件，其它事件一律 null。
         */
        fun isInternalToolCall(type: String, data: String): String? {
            val o = runCatching { JSONObject(data) }.getOrNull() ?: return null
            return internalCallId(type, o)
        }

        private fun internalCallId(type: String, o: JSONObject): String? {
            if (type !in TOOL_CALL_EVENTS) return null
            // tool_call 用 toolcall_id/id，tool_call_delta 用 tool_call_id/id（与参考实现一致）
            val id = o.optString("toolcall_id").ifEmpty { o.optString("tool_call_id") }.ifEmpty { o.optString("id") }
            val mapped = o.optString("tool_name").ifEmpty { o.optString("toolcall_name") }
            if (id.isEmpty() || mapped.isEmpty()) return null
            return if (isInternalName(mapped)) id else null
        }

        private fun isInternalName(mapped: String): Boolean {
            val stripped = mapped.removePrefix(MCP_PREFIX)
            return toOrig[mapped] == null && toOrig[stripped] == null && stripped !in toOrig.values
        }

        /** v5 的 tool_call 是整段到达（非流式切片）：每个 id 只吐一次。 */
        fun transform(type: String, data: String): String? {
            val o = runCatching { JSONObject(data) }.getOrNull() ?: return null
            // 续接要用的上下文：只记录，不产出帧
            when (type) {
                "context_config" -> {
                    o.optString("context_id").trim().takeIf { it.isNotEmpty() }?.let { contextId = it }
                    return null
                }
                "history" -> {
                    val hid = o.optJSONObject("history")?.optString("history_id").orEmpty()
                        .ifEmpty { o.optString("history_id") }.trim()
                    if (hid.isNotEmpty()) historyIds.add(hid)
                    return null
                }
            }
            // 内部工具：记下来供续接回复，不向客户端吐 tool_calls
            internalCallId(type, o)?.let { id ->
                internalCalls[id] = o.optString("tool_name").ifEmpty { o.optString("toolcall_name") }
                return null
            }
            return when (type) {
                "tool_call", "mcp_tool_call" -> {
                    val id = o.optString("toolcall_id").ifEmpty { o.optString("id") }
                        .ifEmpty { "call_" + java.util.UUID.randomUUID().toString().replace("-", "").take(24) }
                    val mapped = o.optString("tool_name").ifEmpty { o.optString("toolcall_name") }
                    if (mapped.isNotEmpty()) toolNames[id] = restoreToolName(mapped)
                    var frag = o.opt("arguments")
                    val explicitComplete = frag != null && frag != JSONObject.NULL
                    if (!explicitComplete) frag = o.opt("arguments_delta")
                    val argStr = when (frag) {
                        is JSONObject -> frag.toString()
                        is String -> frag
                        else -> ""
                    }
                    if (argStr.isNotEmpty()) toolArgs.getOrPut(id) { StringBuilder() }.append(argStr)
                    // 只有参数已完整（整段 arguments 且能解析成 JSON 对象，或上游明确标记 is_final/finished）
                    // 才立即吐；arguments 分片（arguments_delta 或半截字符串）等 tool_call_end / request_completion / 流结束。
                    // 否则第一片就把截断的 JSON 吐给客户端。
                    val complete = explicitComplete && toolArgs[id]?.toString().orEmpty().let { a -> runCatching { JSONObject(a) }.isSuccess } ||
                        o.optBoolean("is_final", false) || o.has("finished") && o.optBoolean("finished")
                    if (!complete || id in emitted) null else emitToolCall(id)
                }
                "tool_call_end", "tool_call_done" -> {
                    val id = o.optString("toolcall_id").ifEmpty { o.optString("id") }
                    // 内部工具的结束帧没有工具名，不能当成未知工具吐出
                    if (id.isEmpty() || id in emitted || id in internalCalls) null else emitToolCall(id)
                }
                else -> transformSimple(type, o)
            }
        }

        /** request_completion 时把还没吐的 tool_call 都吐出来。 */
        fun flushPending(): List<String> =
            toolArgs.keys.filter { it !in emitted }.mapNotNull { emitToolCall(it) }

        private fun emitToolCall(id: String): String? {
            // 累积的参数必须是完整 JSON 对象；收齐后仍解析不了（上游截断/非法）就回 {}，
            // 不能把半截 JSON 吐给客户端
            val args = toolArgs[id]?.toString().orEmpty()
                .takeIf { it.isNotEmpty() && runCatching { JSONObject(it) }.isSuccess } ?: "{}"
            val name = toolNames[id] ?: "tool"
            if (id in emitted) return null
            emitted.add(id)
            val call = JSONObject()
                .put("index", emitted.size - 1)
                .put("id", id)
                .put("type", "function")
                .put("function", JSONObject().put("name", name).put("arguments", args))
            return sse("output", JSONObject().put("tool_calls", JSONArray().put(call)).toString())
        }

        private fun restoreToolName(mapped: String): String {
            toOrig[mapped]?.let { return it }
            val stripped = mapped.removePrefix(MCP_PREFIX)
            return toOrig[stripped] ?: stripped
        }

        private fun transformSimple(type: String, o: JSONObject): String? {
            return when (type) {
                "output_text_delta" -> {
                    val delta = o.optString("delta")
                    if (delta.isEmpty()) null
                    else sse("output", JSONObject().put("response", delta).toString())
                }
                "reasoning_delta" -> {
                    val delta = o.optString("delta")
                    if (delta.isEmpty()) null
                    else sse("output", JSONObject().put("reasoning_content", delta).toString())
                }
                "token_usage" -> sse("token_usage", o.toString())
                // request_completion 不等于成功：上游可能带 status=failed / finish_reason=error。
                // 这种情况要转成 error 帧让网关记失败、不写粘性，而不是补 [DONE] 伪装成完整回答。
                "request_completion" -> {
                    val status = o.optString("status").lowercase()
                    val finish = o.optString("finish_reason").lowercase()
                    val failed = status == "failed" || status == "error" ||
                        finish == "error" || finish == "failed"
                    if (failed) sse("error", o.toString()) else sse("done", o.toString())
                }
                "error" -> sse("error", o.toString())
                else -> null
            }
        }

        private fun sse(event: String, data: String): String = "event: $event\ndata: $data\n\n"

        companion object {
            /** 可能携带工具调用的 v5 事件名（含流式切片形态，与参考实现一致）。 */
            private val TOOL_CALL_EVENTS = setOf("tool_call", "mcp_tool_call", "tool_call_delta")

            /** 无状态便捷入口（测试与无 tools 场景用）。 */
            fun transform(type: String, data: String): String? =
                Translator().transform(type, data)
        }
    }
}
