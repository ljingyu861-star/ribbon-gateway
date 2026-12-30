package com.ribbon.gateway.channel.impl

import org.json.JSONArray
import org.json.JSONObject

/**
 * TRAE 国内版 v5 主通道（`POST /api/agent/v5/generate`）。纯逻辑，可单独检查。
 *
 * 背景：上游在 12 月底把对话通道换成了 v5。旧通道 `llm_raw_chat`（v2）与
 * `llm_utils_chat`（v3）已被封严，对所有账号一律回 `4011 access_rejected [U002]`。
 * 官方维护者（Agent2API issue #1178）确认当前主通道是 v5，版本 `3.4.44` / `20261222`。
 *
 * v5 是**单请求、无会话**：
 * - 一次 POST 直接拿到完整 SSE 流，不需要先建会话
 * - 没有并发会话名额限制（旧通道每账号只允许 2 个并发会话，占满就 409/429）
 * - `agent_type` 必须是 `solo_agent_remote`；`solo_agent_lite` 实测回 4011
 */
internal object TraeV5 {

    const val URL = "https://trae-api-cn.mchost.guru/api/agent/v5/generate"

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
    fun body(messages: JSONArray, configName: String, modelName: String): JSONObject {
        val conv = java.util.UUID.randomUUID().toString()
        val userMessageId = java.util.UUID.randomUUID().toString()
        val agentRunId = java.util.UUID.randomUUID().toString()
        return JSONObject()
            .put("history_id_list", JSONArray())
            .put("turn", JSONObject()
                .put("session_id", conv)
                .put("conversation_id", conv)
                .put("user_message_id", userMessageId)
                .put("agent_run_id", agentRunId))
            .put("input", JSONObject()
                .put("user_message", JSONObject()
                    .put("messages", JSONArray().put(
                        JSONObject().put("type", "text")
                            .put("text_content", transcript(messages))))))
            .put("run_context", JSONObject()
                .put("agent", JSONObject()
                    .put("agent_type", AGENT_TYPE)
                    .put("config_name", configName)
                    .put("model_name", modelName)))
    }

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
    object Translator {

        fun transform(type: String, data: String): String? {
            val o = runCatching { JSONObject(data) }.getOrNull() ?: return null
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
                "request_completion" -> sse("done", o.toString())
                "error" -> sse("error", o.toString())
                else -> null
            }
        }

        private fun sse(event: String, data: String): String = "event: $event\ndata: $data\n\n"
    }
}
