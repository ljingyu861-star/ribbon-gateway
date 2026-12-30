package com.ribbon.gateway.channel.impl

import org.json.JSONObject

/**
 * TRAE「远程会话」事件流 → SOLO SSE 帧。纯逻辑，可单独检查。
 *
 * 背景：上游已把对话从 `llm_raw_chat` 换成远程会话
 * （`POST /api/remote/v1/chat_sessions` → `GET .../events`），
 * 旧端点对所有账号一律回 `code=4011`，改请求格式无解。
 *
 * 产出的帧沿用既有 [TraeChannel] 消费的 SOLO 事件名
 * （`output` / `token_usage` / `done` / `error`），这样 OpenAI 转换层不用动。
 */
internal object TraeRemoteSession {

    /** 远程会话的 base（不含 `/chat_sessions`）。 */
    const val BASE = "https://trae-api-cn.mchost.guru/api/remote/v1"

    /**
     * 每个账号的并发会话上限。
     *
     * 上游按账号限制并发会话：实测同一账号连发 3 个后第 4 个就回
     * 429 solo_agent_parallel_limit；会话不读完会一直占着名额，占满后
     * 后续请求一律 409 operation_in_progress / 429。
     * 协议只有「建会话」和「读事件」两个端点，**没有关闭端点**——
     * 会话靠读事件流到 done 自然结束。所以这里限制并发并在流关闭时释放名额。
     *
     * 取 2 而不是 3：留一个余量，避免与上一条请求的收尾重叠时被判超限。
     */
    const val MAX_SESSIONS_PER_ACCOUNT = 2

    private val inflight = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.Semaphore>()

    /** 取该账号的会话名额；拿不到就返回 null（让调用方换号，而不是排队拖住 worker）。 */
    fun tryAcquire(uid: String): java.util.concurrent.Semaphore? {
        val sem = inflight.computeIfAbsent(uid) {
            java.util.concurrent.Semaphore(MAX_SESSIONS_PER_ACCOUNT)
        }
        return if (sem.tryAcquire()) sem else null
    }

    fun release(sem: java.util.concurrent.Semaphore?) {
        sem?.release()
    }

    /**
     * 结束上游会话的请求头。
     *
     * 实测 `DELETE /chat_sessions/{sid}` 返回 200 `{"code":0,"message":"success"}`，
     * 删掉后该账号立刻能再建会话（上游限制并发 2 个）。
     * 协议文档里**没写这个端点**——之前只读文档没实测，一直以为「没有关闭接口、
     * 只能等自然结束」，所以会话占满名额后该账号全部 409/429。
     *
     * 实际的 DELETE 调用在 TraeChannel（那里已 import okhttp），这里只出纯数据。
     */
    fun endHeaders(uid: String, token: String): Map<String, String> = buildMap {
        put("Authorization", "Cloud-IDE-JWT $token")
        put("X-Ide-Token", token)
        put("Content-Type", "application/json")
        put("Accept", "application/json")
        put("X-User-Region", "CN")
        put("X-Device-Id", deviceId(uid))
        put("X-Machine-Id", machineId(uid))
        put("X-App-Version", APP_VERSION)
        put("X-Ide-Version", APP_VERSION)
        put("X-Ide-Version-Code", VERSION_CODE)
        put("Package-Type", "stable_cn")
        put("X-Request-Id", "req_" + java.util.UUID.randomUUID())
        put("User-Agent", "TraeClient/TTNet")
    }

    const val APP_VERSION = "3.4.38"
    const val VERSION_CODE = "20261124"

    /** 15 位数字设备号（与对话路径同一派生规则）。 */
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
     * 建会话的请求体。
     *
     * `query` 是**字符串化的** JSON 数组；`common_params` 也是字符串化 JSON。
     * 上下文的拼接规则：按消息顺序铺平，system/developer 加 `[System]\n` 前缀、
     * assistant 加 `[Assistant]\n` 前缀，各段之间空一行。
     */
    fun createBody(
        uid: String,
        configName: String,
        modelName: String,
        agentType: String,
        messages: org.json.JSONArray,
        appVersion: String,
    ): JSONObject {
        val transcript = flatten(messages)
        val initial = JSONObject()
            .put("chat_session_id", "")
            .put("content", org.json.JSONArray())
            .put("query", JSONArrayOfText(transcript).toString())
            .put("model_name", modelName)
            .put("agent_type", agentType)
            .put("agent_id", agentType)
            .put("model_selection_strategy", "manual")
            .put("custom_model", JSONObject().put("config_name", configName).put("is_custom_model", false))
            .put("common_params", JSONObject()
                .put("user_unique_id", uid)
                .put("biz_user_id", uid)
                .put("region", "CN")
                .put("scope", "marscode-cn")
                .put("tenant", "marscode")
                .put("quality", "high")
                .put("app_version", appVersion)
                .put("is_privacy_mode", false)
                .put("privacy_mode", false)
                .put("solo_chat_mode", true)
                .toString())
        return JSONObject()
            .put("mode", "code")
            .put("environment_id", "default")
            .put("initial_message", initial)
            .put("env", "remote")
            .put("auto_create_project", false)
            .put("origin", "web")
    }

    /** `query` 字段的形状：`[{"type":"text","data":{"content":"..."}}]`。 */
    private fun JSONArrayOfText(content: String): org.json.JSONArray =
        org.json.JSONArray().put(
            JSONObject().put("type", "text")
                .put("data", JSONObject().put("content", content)))

    /** 按消息顺序铺平为一段文本。 */
    fun flatten(messages: org.json.JSONArray): String {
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
        is org.json.JSONArray -> {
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
     * 远程事件的增量跟踪：每个 `plan_item` 的 `thought` 是**累积**的，
     * 只发新增的后缀，保证每段文字恰好发一次。
     */
    class Translator(private val model: String) {

        private val sent = LinkedHashMap<String, Int>()

        /** 把一个远程事件转成 SOLO 帧；返回 null 表示这帧不产出内容。 */
        fun transform(type: String, data: String): String? {
            val o = runCatching { JSONObject(data) }.getOrNull() ?: return null
            return when (type) {
                "plan_item" -> planItem(o)
                "token_usage" -> sse("token_usage", o.toString())
                "done" -> sse("done", o.toString())
                "error" -> sse("error", o.toString())
                else -> null
            }
        }

        /**
         * `plan_item` 的正文在 `data.thought`（累积），思考在 `data.reasoning_content`。
         * 按 id 跟踪已发长度，只发新增后缀。
         */
        private fun planItem(item: JSONObject): String? {
            val inner = item.optJSONObject("data") ?: item
            val id = inner.optString("id").ifEmpty { item.optString("id") }
            if (id.isEmpty()) return null
            val thought = inner.optString("thought")
            val reasoning = inner.optString("reasoning_content")
            val delta = JSONObject()
            if (thought.isNotEmpty()) {
                val prev = sent[id] ?: 0
                if (thought.length > prev) {
                    delta.put("response", thought.substring(prev))
                    sent[id] = thought.length
                }
            }
            if (reasoning.isNotEmpty() && reasoning != "null") {
                delta.put("reasoning_content", reasoning)
            }
            return if (delta.length() > 0) sse("output", delta.toString()) else null
        }

        private fun sse(event: String, data: String): String = "event: $event\ndata: $data\n\n"
    }
}
