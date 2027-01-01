package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelErrors
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.redactForDisplay
import com.ribbon.gateway.channel.toDisplayText
import com.ribbon.gateway.channel.CreditsResult
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.auth.QwenworkCosy
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.channel.auth.Pkce
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.net.SseParser
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID

/**
 * 千问办公（阿里 · qwenwork）。
 *
 * 端点：
 * | 用途 | 域名 | 路径 |
 * |---|---|---|
 * | 对话 | `gateway.qwenwork.cn` | `/algo/api/v2/service/pro/sse/agent_chat_generation` |
 * | 模型列表 | `gateway.qwenwork.cn` | `/algo/api/v2/model/list?Encode=1` |
 * | 用户信息 | `qwenwork.cn` | `/user/info` |
 * | 设备授权 | `gateway.qwenwork.cn` | `/device/selectAccounts` |
 * | 令牌轮询 | `gateway.qwenwork.cn` | `/api/v1/deviceToken/poll` |
 * | 令牌刷新 | `gateway.qwenwork.cn` | `/api/v1/deviceToken/refresh` |
 *
 * 鉴权走 cosy 协议，细节见 [QwenworkCosy]。
 * 登录走设备授权流；续期用 refresh_token 换新的设备令牌；不签到；额度走网页端 /user/balance。
 */
object QwenOfficeChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = null,
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 604_800_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        creditUnit = "积分",
        supportsStreaming = true,
        supportsModelList = true,
        supportsTools = true,
        stickySession = false,
    )

    override val id = "qwen_office"

    /** 复用 ic_ch_qwen：本渠道与共用图标的那个是同一产品的不同区服。 */
    override val iconName = "ic_ch_qwen"
    override val displayName = "千问办公"
    override val vendor = "阿里"
    override val brandColor = 0xFF008F3A

    /** 登录方式：设备授权流，用户在网页里登录，本机轮询换设备令牌。 */
    override val loginKind = Channel.LoginKind.OAUTH
    override val defaultModel = "flash"

    /** 对话网关。 */
    private const val GATEWAY = "https://gateway.qwenwork.cn"

    /** 网页端域名，`/user/info` 在这，与 GATEWAY 不同。 */
    private const val WEB_HOST = "https://qwenwork.cn"

    private const val EP_CHAT =
        "/algo/api/v2/service/pro/sse/agent_chat_generation" +
            "?FetchKeys=llm_model_result&AgentId=agent_common&Encode=1"

    /** 模型列表：GET 且 body 为空，签名串的 body 段传空串。 */
    private const val EP_MODELS = "/algo/api/v2/model/list?Encode=1"

    private val JSON_TYPE = "application/json".toMediaType()

    /**
     * 业务码 101：签名验不过。
     *
     * 这是**我们自己的签名算法**（QwenworkCosy）没通过上游校验，属于协议/版本问题，
     * 与账号凭据无关。判成 AuthInvalid 会让网关先续期、失败即标死——
     * 签名算法一旦失效（上游改版本门禁、COSY_VERSION 过期），该渠道**全部账号**会被批量标死，
     * 而凭据完好。归 ClientFingerprint 让真实原因露出来，不动账号健康。
     */
    private const val BIZ_SIGNATURE_INVALID = 101

    /** 设备授权入口：用户在网页里登录并授权。 */
    private const val EP_DEVICE_SELECT = "/device/selectAccounts"

    /** 设备令牌轮询。 */
    private const val EP_DEVICE_POLL = "/api/v1/deviceToken/poll"

    /** 设备令牌刷新。 */
    private const val EP_DEVICE_REFRESH = "/api/v1/deviceToken/refresh"

    /** 设备授权的客户端标识。 */
    private const val OAUTH_CLIENT_ID = "e883ade2-e6e3-4d6d-adf7-f92ceff5fdcb"

    /** 设备授权的回调协议，网页授权完成后跳它。 */
    private const val OAUTH_REDIRECT = "qwenwork-cn://"

    private const val POLL_INTERVAL_MS = 1_000L

    private const val POLL_TIMEOUT_MS = 300_000L

    // ── 对话 ────────────────────────────────────────────────────────

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        return withContext(Dispatchers.IO) {
            val jwt = account.accessToken.trim()
            if (jwt.isEmpty()) {
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.AuthInvalid,
                    message = "千问办公账号没有登录态，请重新登录",
                )
            }

            val (uid, name, email) = QwenworkCosy.jwtClaims(jwt)
            val mid = machineIdOf(account)
            val model = body.optString("model").ifEmpty { defaultModel }

            val rid = UUID.randomUUID().toString()
            val sessionSeed = sessionSeedOf(body)
            val sessionId = stableUuid(sessionSeed)
            val tid = stableUuid(taskSeedOf(sessionSeed, body))

            val maxTokens = body.optInt(
                "max_tokens",
                body.optInt("max_completion_tokens", 32000),
            )
            val params = JSONObject()
                .put("enable_thinking", true)
                .put("max_tokens", maxTokens)
            val temp = body.optDouble("temperature", -1.0)
            if (temp >= 0) params.put("temperature", temp)
            val ctxLen = pickContextWindow(body, maxTokens)
            if (ctxLen > 0) params.put("context_length", ctxLen)

            val up = JSONObject()
                .put("request_id", rid)
                .put("request_set_id", tid)
                .put("chat_record_id", rid)
                .put("session_id", sessionId)
                .put("parameters", params)
                .put("business", JSONObject()
                    .put("product", "qoder_work")
                    .put("version", QwenworkCosy.COSY_VERSION)
                    .put("type", "agent")
                    .put("id", tid)
                    .put("name", "qwen-work"))
                .put("messages", buildMessages(body))
                .put("stream", true)

            val tools = buildTools(body)
            if (tools.length() > 0) up.put("tools", tools)
            // 已知限制：tool_choice 只认 "none"（不下发 tools），required 与
            // 「指定某个函数」的对象形式被忽略，上游按默认 auto 处理。
            // 客户端强制用工具时会拿到不调用的回答。
            // 没有透传是因为上游是否接受这个字段未经实测——透传后若被拒，
            // 会让原本可用的请求变成 400，代价大于收益。实测确认后再放开。

            val wire = QwenworkCosy.encodeBody(up.toString())
            val url = GATEWAY + EP_CHAT
            val headers = QwenworkCosy.headers(
                url = url, body = wire, machineId = mid,
                uid = uid, name = name, email = email, access = jwt,
                chat = true, modelKey = model,
            )

            val req = try {
                Request.Builder()
                    .url(url)
                    .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
                    .post(wire.toRequestBody(JSON_TYPE))
                    .build()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.Unknown,
                    message = "请求构造失败：" + (e.message ?: e.javaClass.simpleName),
                )
            }

            val resp = try {
                Http.chatClient.newCall(req).executeCancellable()
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                RLog.e("QwenOffice", "请求失败", e)
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.Unknown,
                    message = e.message ?: "网络错误",
                )
            }

            if (!resp.isSuccessful) {
                val err = resp.readTextCancellable()
                val httpCode = resp.code
                val kind = kindOf(httpCode, err)
                return@withContext ChatResult.Failed(
                    code = httpCode,
                    kind = kind,
                    message = kind.toDisplayText() + "（HTTP " + httpCode + "）",
                    raw = err,
                )
            }

            val okCode = resp.code
            val respHeaders = resp.headers.toMap()
            val stream = resp.body?.byteStream()
            if (stream == null) {
                resp.close()
                return@withContext ChatResult.Failed(
                    code = okCode, kind = ErrorKind.Unknown,
                    message = "上游没有响应体",
                )
            }
            // 上游 SSE 外层还包了一层 body 字符串，转成 OpenAI chunk 再交出
            ChatResult.Streaming(
                stream = openAiStream(stream),
                contentType = "text/event-stream",
                headers = respHeaders,
            )
        }
    }

    /** 会话种子：优先 prompt_cache_key，否则模型 + 前两条消息。 */
    private fun sessionSeedOf(body: JSONObject): String {
        val ck = body.optString("prompt_cache_key").trim()
        if (ck.isNotEmpty()) return ck
        val msgs = body.optJSONArray("messages") ?: return "empty-messages"
        val sb = StringBuilder(body.optString("model"))
        val n = minOf(msgs.length(), 2)
        for (i in 0 until n) {
            val m = msgs.optJSONObject(i) ?: continue
            sb.append("|").append(m.optString("role"))
            sb.append(":").append(m.opt("content")?.toString().orEmpty())
        }
        return sb.toString()
    }

    /** 任务种子：会话种子 + 最后一条 user 消息。 */
    private fun taskSeedOf(sessionSeed: String, body: JSONObject): String {
        val msgs = body.optJSONArray("messages") ?: return sessionSeed + "|no-user"
        for (i in msgs.length() - 1 downTo 0) {
            val m = msgs.optJSONObject(i) ?: continue
            if (m.optString("role") == "user") {
                return sessionSeed + "|u" + i + ":" + m.opt("content")?.toString().orEmpty()
            }
        }
        return sessionSeed + "|no-user"
    }

    /** 种子 → 稳定 UUID。 */
    private fun stableUuid(seed: String): String {
        val h = MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) +
            "-" + h.substring(16, 20) + "-" + h.substring(20, 32)
    }

    /** 设备 id：账号内固定（上游按它做设备识别）。 */
    private fun machineIdOf(account: Account): String {
        val stored = account.extra.optString("machine_id")
        if (stored.isNotEmpty()) return stored
        val h = MessageDigest.getInstance("MD5")
            .digest(("qwenwork-machine|" + account.uid).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) +
            "-" + h.substring(16, 20) + "-" + h.substring(20, 32)
    }

    /** OpenAI 消息 → 上游消息（content 为文本块数组，带 tool_calls / tool 角色）。 */
    private fun buildMessages(body: JSONObject): JSONArray {
        val msgs = body.optJSONArray("messages") ?: JSONArray()
        val out = JSONArray()
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            val role = m.optString("role").ifEmpty { "user" }

            if (role == "tool") {
                val callId = m.optString("tool_call_id").ifEmpty { m.optString("toolCallId") }
                var text = contentText(m.opt("content"))
                if (text.trim().isEmpty()) text = "(no output)"
                if (m.optBoolean("is_error", false) || m.optBoolean("isError", false)) {
                    text += "\n\n[error] 该工具执行失败"
                }
                out.put(JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", callId)
                    .put("content", text))
                continue
            }

            val tc = m.optJSONArray("tool_calls") ?: m.optJSONArray("toolCalls")
            if (role == "assistant" && tc != null && tc.length() > 0) {
                val calls = JSONArray()
                for (k in 0 until tc.length()) {
                    val c = tc.optJSONObject(k) ?: continue
                    val fn = c.optJSONObject("function")
                    val name = fn?.optString("name").orEmpty().ifEmpty { c.optString("name") }
                    if (name.isEmpty()) continue
                    val argsRaw = fn?.opt("arguments") ?: c.opt("arguments")
                    val args = if (argsRaw is String) argsRaw else (argsRaw?.toString() ?: "{}")
                    calls.put(JSONObject()
                        .put("id", c.optString("id").ifEmpty { "call_" + i + "_" + k })
                        .put("type", "function")
                        .put("function", JSONObject().put("name", name).put("arguments", args)))
                }
                if (calls.length() > 0) {
                    val turn = JSONObject().put("role", "assistant").put("tool_calls", calls)
                    val said = contentText(m.opt("content"))
                    val blocks = buildContentBlocks(m.opt("content"), said)
                    if (blocks.length() > 0) turn.put("content", blocks)
                    out.put(turn)
                    continue
                }
            }

            val text = contentText(m.opt("content"))
            if (text.isEmpty() && role != "user") continue
            val blocks = buildContentBlocks(m.opt("content"), text)
            out.put(JSONObject().put("role", role).put("content", blocks))
        }
        return out
    }

    /**
     * content 块数组。纯文本请求与原来一样只发一个 text 块；有图片块时一并带上，
     * 否则客户端按「支持图片」发了图，这里却静默丢掉。
     */
    private fun buildContentBlocks(raw: Any?, text: String): JSONArray {
        val out = JSONArray()
        if (text.isNotEmpty()) {
            out.put(JSONObject().put("type", "text").put("text", text))
        }
        if (raw is JSONArray) {
            for (i in 0 until raw.length()) {
                val b = raw.optJSONObject(i) ?: continue
                if (b.optString("type") == "image_url") out.put(b)
            }
        }
        return out
    }

    /** content 归一成纯文本（字符串 / 文本块数组 / 对象）。 */
    private fun contentText(c: Any?): String = when (c) {
        null -> ""
        is String -> c
        is JSONArray -> {
            val sb = StringBuilder()
            for (i in 0 until c.length()) {
                val b = c.optJSONObject(i)
                if (b == null) {
                    sb.append(c.optString(i))
                    continue
                }
                val t = b.optString("text")
                if (t.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append("\n")
                    sb.append(t)
                }
            }
            sb.toString()
        }
        is JSONObject -> c.optString("text").ifEmpty { c.optString("content") }
        else -> c.toString()
    }

    /** OpenAI tools → 上游 tools；tool_choice=none 时不下发。 */
    private fun buildTools(body: JSONObject): JSONArray {
        val choice = body.optString("tool_choice").ifEmpty { body.optString("toolChoice") }
        if (choice == "none") return JSONArray()
        val raw = body.optJSONArray("tools") ?: return JSONArray()
        val out = JSONArray()
        for (i in 0 until raw.length()) {
            val t = raw.optJSONObject(i) ?: continue
            val inner = t.optJSONObject("function")
            val name = (inner?.optString("name") ?: t.optString("name")).orEmpty().trim()
            if (name.isEmpty()) continue
            val desc = inner?.optString("description") ?: t.optString("description")
            val schema = inner?.opt("parameters") ?: t.opt("parameters")
            out.put(JSONObject()
                .put("type", "function")
                .put("function", JSONObject()
                    .put("name", name)
                    .put("description", desc)
                    .put("parameters", normalizeSchema(schema))))
        }
        return out
    }

    /** 参数结构补全 type / properties。 */
    private fun normalizeSchema(s: Any?): JSONObject {
        val o = when (s) {
            is JSONObject -> s
            is String -> runCatching { JSONObject(s) }.getOrNull()
            else -> null
        } ?: return JSONObject().put("type", "object").put("properties", JSONObject())
        if (!o.has("type")) o.put("type", "object")
        if (!o.has("properties")) o.put("properties", JSONObject())
        return o
    }

    /** 上下文长度：按消息 + 工具 + 回复预算挑最近的档位。 */
    private fun pickContextWindow(body: JSONObject, replyTokens: Int): Int {
        val need = try {
            val msgs = body.optJSONArray("messages")?.toString().orEmpty()
            val tools = body.optJSONArray("tools")?.toString().orEmpty()
            (msgs.length + tools.length) * 1L / 3L + replyTokens
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            0L
        }
        val windows = intArrayOf(200_000, 400_000, 1_000_000)
        for (w in windows) if (need <= w) return w
        return windows.last()
    }

    // ── SSE 转换 ────────────────────────────────────────────────────

    /** 上游 SSE → OpenAI chunk 流。 */
    private fun openAiStream(raw: InputStream): InputStream =
        QwenSseToOpenAi(SseParser().parse(raw).iterator(), raw)

    /** 逐帧转换；上游流在读完或 close 时关闭。 */
    private class QwenSseToOpenAi(
        private val events: Iterator<SseParser.Event>,
        private val source: InputStream,
    ) : InputStream() {

        private var buf = ByteArray(0)
        private var pos = 0
        private var finished = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= buf.size) {
                val next = nextFrame() ?: return -1
                buf = next
                pos = 0
            }
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        override fun close() {
            source.close()
        }

        private fun nextFrame(): ByteArray? {
            while (!finished && events.hasNext()) {
                val ev = events.next()
                if (ev.isDone) {
                    finished = true
                    return "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
                }
                val line = transformEvent(ev.data) ?: continue
                return ("data: " + line + "\n\n").toByteArray(Charsets.UTF_8)
            }
            return null
        }
    }

    /**
     * 单帧转换。
     *
     * 上游把结果再包一层 JSON 字符串放在 `body` 里（`statusCodeValue` 也在外层），
     * 这里拆开还原成 OpenAI chunk；错误帧还原成 `{"error":{...}}`。
     *
     * @return null 表示这帧不产出内容。
     */
    private fun transformEvent(data: String): String? {
        val raw = data.trim()
        if (raw.isEmpty()) return null
        if (raw == "[DONE]") return raw

        val outer = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val innerObj = outer.optString("body").let { s ->
            if (s.isEmpty()) outer else runCatching { JSONObject(s) }.getOrNull() ?: return null
        }

        val status = codeValue(outer.opt("statusCodeValue"))
            ?: codeValue(innerObj.opt("statusCodeValue")) ?: 200
        val nestedError = innerObj.optJSONObject("error") ?: outer.optJSONObject("error")
        if ((status !in 200..299) || nestedError != null ||
            (innerObj.has("code") && choicesAbsent(innerObj))
        ) {
            val code = codeValue(nestedError?.opt("code"))
                ?: codeValue(innerObj.opt("code"))
                ?: codeValue(outer.opt("code"))
                ?: status
            val message = nestedError?.optString("message").orEmpty()
                .ifEmpty { innerObj.optString("message") }
                .ifEmpty { outer.optString("message") }
                .ifEmpty { "上游返回 HTTP " + status }
            return JSONObject().put("error", JSONObject()
                .put("code", code)
                .put("message", message)
                .put("type", "upstream_error")).toString()
        }

        val choices = innerObj.optJSONArray("choices") ?: return null
        if (choices.length() == 0) {
            val hasUsage = innerObj.has("usage") && !innerObj.isNull("usage")
            return if (hasUsage) {
                JSONObject()
                    .put("id", innerObj.optString("id"))
                    .put("object", "chat.completion.chunk")
                    .put("created", innerObj.optLong("created", System.currentTimeMillis() / 1000))
                    .put("model", innerObj.optString("model"))
                    .put("choices", JSONArray())
                    .put("usage", innerObj.optJSONObject("usage"))
                    .toString()
            } else null
        }

        val ch = choices.optJSONObject(0) ?: return null
        val delta = ch.optJSONObject("delta") ?: JSONObject()
        val role = delta.opt("role") as? String
        val content = delta.opt("content") as? String
        val reasoning = delta.opt("reasoning_content") as? String
        val finish = ch.opt("finish_reason") as? String
        val toolCalls = delta.optJSONArray("tool_calls")
        val hasTools = toolCalls != null && toolCalls.length() > 0
        if (role.isNullOrEmpty() && content.isNullOrEmpty() && reasoning.isNullOrEmpty() &&
            finish.isNullOrEmpty() && !hasTools
        ) return null

        val out = JSONObject()
            .put("id", innerObj.optString("id"))
            .put("object", "chat.completion.chunk")
            .put("created", innerObj.optLong("created", System.currentTimeMillis() / 1000))
            .put("model", innerObj.optString("model"))
        // 上游偶发把 finish_reason 写成字面字符串 "null"，不是没结束
        val finishReason = finish?.takeIf { it != "null" }
        val newDelta = JSONObject()
        if (!role.isNullOrEmpty()) newDelta.put("role", role)
        if (content != null) newDelta.put("content", content)
        if (reasoning != null) newDelta.put("reasoning_content", reasoning)
        if (hasTools) newDelta.put("tool_calls", toolCalls)
        val newChoice = JSONObject().put("index", 0).put("delta", newDelta)
        if (!finishReason.isNullOrEmpty()) newChoice.put("finish_reason", finishReason)
        out.put("choices", JSONArray().put(newChoice))
        innerObj.optJSONObject("usage")?.let { out.put("usage", it) }
        return out.toString()
    }

    /** 数字或数字字符串 → Int；认不出返回 null。 */
    private fun codeValue(value: Any?): Int? = when (value) {
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull()
        else -> null
    }

    private fun choicesAbsent(o: JSONObject): Boolean = o.optJSONArray("choices") == null

    /** 失败分类：401 是凭据失效；101 是签名验不过（协议问题）；403/429 按账号级限流。 */
    private fun kindOf(httpCode: Int, text: String): ErrorKind {
        val biz = runCatching { JSONObject(text) }.getOrNull()?.let {
            codeValue(it.opt("code")) ?: codeValue(it.optJSONObject("error")?.opt("code"))
        }
        return when {
            biz == BIZ_SIGNATURE_INVALID -> {
                RLog.w("QwenOffice", "业务码 101 签名验不过：这是协议/版本问题，不是凭据失效")
                ErrorKind.ClientFingerprint
            }
            httpCode == 401 -> ErrorKind.AuthInvalid
            httpCode == 403 || httpCode == 429 -> ErrorKind.RateLimited
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }

    // ── 模型列表 ────────────────────────────────────────────────────

    /** 拉模型列表：取 `qwork[]` 的 key。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val jwt = account.accessToken.trim()
        val (uid, name, email) = QwenworkCosy.jwtClaims(jwt)
        val mid = machineIdOf(account)
        val url = GATEWAY + EP_MODELS
        // GET 请求 body 是空串，签名也用空串
        val headers = QwenworkCosy.headers(
            url = url, body = "", machineId = mid,
            uid = uid, name = name, email = email, access = jwt,
        )
        try {
            val req = Request.Builder()
                .url(url)
                .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                    "HTTP " + code + ": " + text.take(160))
                return@withContext emptyList()
            }
            val o = runCatching { JSONObject(text) }.getOrNull()
            val arr = o?.optJSONArray("qwork")
            if (arr == null) {
                ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                    "qwork 字段缺失：" + text.take(160))
                return@withContext emptyList()
            }
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val key = m.optString("key")
                    if (key.isNotEmpty()) add(key)
                }
            }
            // 元数据写目录：友好名 / 倍率 / 上下文 / 图片与推理能力
            val meta = mutableListOf<JSONObject>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val key = m.optString("key")
                if (key.isEmpty()) continue
                val o = JSONObject().put("id", key)
                    .put("name", m.optString("display_name").ifEmpty { key })
                val factor = m.optDouble("price_factor", Double.NaN)
                if (!factor.isNaN() && factor >= 0) {
                    o.put("credits", if (factor == Math.floor(factor))
                        "x" + factor.toLong() else "x$factor")
                }
                if (m.optBoolean("is_free", false)) o.put("free", true)
                m.optInt("max_input_tokens", 0).takeIf { it > 0 }
                    ?.let { o.put("max_input_tokens", it) }
                if (m.optBoolean("is_vl", false)) o.put("supports_images", true)
                if (m.optBoolean("is_reasoning", false)) o.put("supports_reasoning", true)
                meta.add(o)
            }
            if (meta.isNotEmpty()) {
                com.ribbon.gateway.data.ModelCatalog.put(
                    com.ribbon.gateway.data.ModelCatalog.beginFetch(id), meta)
            }
            ChannelErrors.clearFor(id, account.uid, ChannelErrors.MODELS)
            list
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.e("QwenOffice", "模型列表异常", e)
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                e.message ?: "网络错误")
            emptyList()
        }
    }

    // ── 额度 / 签到 / 续期 ──────────────────────────────────────────

    /** 额度：GET qwenwork.cn/user/balance，Bearer JWT。 */
    override suspend fun credits(account: Account): CreditsResult = withContext<CreditsResult>(Dispatchers.IO) {
        val jwt = account.accessToken.trim()
        if (jwt.isEmpty()) return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
        val req = Request.Builder()
            .url("$WEB_HOST/user/balance")
            .header("Authorization", "Bearer $jwt")
            .header("Accept", "application/json")
            .header("Referer", "$WEB_HOST/app/")
            .header("User-Agent", QwenworkCosy.WEB_UA)
            .get().build()
        try {
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val code = resp.code
                    return@withContext if (code == 401) {
                        CreditsResult.Failed(ErrorKind.AuthInvalid, "HTTP $code")
                    } else {
                        CreditsResult.Failed(ErrorKind.Unknown, "HTTP $code")
                    }
                }
                val root = runCatching {
                    JSONObject(resp.body?.string().orEmpty())
                }.getOrNull() ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
                val d = root.optJSONObject("data") ?: root
                val gross = firstNum(d, "balance", "total", "credits", "remaining")
                    ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
                val frozen = firstNum(d, "freeze_credit", "frozen_credits", "frozen") ?: 0.0
                val total = (gross - frozen).coerceAtLeast(0.0)
                val sub = firstNum(d, "subscription_credits", "subscriptionCredits")
                val topup = firstNum(d, "topup_credits", "topupCredits", "purchased_credits")
                val activity = firstNum(d, "activity_credits", "activityCredits",
                    "promo_credits", "bonus_credits")
                val pkgs = mutableListOf<CreditPackage>()
                if (sub != null) pkgs += CreditPackage(
                    name = "订阅积分", remaining = sub, total = sub, used = 0.0, unit = "积分")
                if (topup != null) pkgs += CreditPackage(
                    name = "增购积分", remaining = topup, total = topup, used = 0.0, unit = "积分")
                if (activity != null) pkgs += CreditPackage(
                    name = "活动积分", remaining = activity, total = activity, used = 0.0, unit = "积分")
                if (pkgs.isEmpty()) pkgs += CreditPackage(
                    name = "可用积分", remaining = total, total = total, used = 0.0, unit = "积分")
                CreditsResult.Ok(Credits(total = total, unit = "积分", packages = pkgs))
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.w("QwenOffice", "查积分失败: ${e.message}")
            CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
        }
    }

    /** 依次取第一个存在的数字字段。 */
    private fun firstNum(o: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (o.has(k) && !o.isNull(k)) {
                val v = o.optDouble(k, Double.NaN)
                if (!v.isNaN()) return v
            }
        }
        return null
    }

    /** 签到：上游没有接口。 */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /** 续期：用 refresh_token 换新的设备令牌，续期票一并换新。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        if (account.refreshToken.isEmpty()) {
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.REFRESH, "本机没有续期凭据，请重新登录")
            return@withContext null
        }
        val body = JSONObject()
            .put("refresh_token", account.refreshToken)
            .put("target", "c")
        val req = Request.Builder()
            .url(GATEWAY + EP_DEVICE_REFRESH)
            .header("Accept", "application/json")
            .header("X-QwenWork-Version", QwenworkCosy.APP_VERSION)
            .post(body.toString().toRequestBody(JSON_TYPE))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw RefreshFailure.Network(e.message ?: "续期网络错误")
        }
        resp.use {
            // 先把响应体读出来再判错：上游的真实原因（invalid_grant 等）要透出去，
            // 以前一律笼统报「续期凭据已失效」，排查时看不出是票被吊销还是参数不对。
            val text = it.body?.string().orEmpty()
            val root = runCatching { JSONObject(text) }.getOrNull()
            // 裸 403 是接入层限流/拦截，判作废会把好账号标死；响应体带明确作废语义才认。
            if (!it.isSuccessful) {
                val verdict = com.ribbon.gateway.channel.RefreshVerdict.of(it.code, text)
                if (verdict == com.ribbon.gateway.channel.RefreshVerdict.Verdict.EXPIRED) {
                    throw RefreshFailure.TokenExpired("登录已失效，请重新登录（上游返回 ${it.code}）")
                }
                RLog.w("QwenOffice", "续期失败 HTTP ${it.code}${upstreamReason(root)}: ${text.take(120).redactForDisplay()}")
                throw RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
            }
            val token = root?.optString("device_token").orEmpty()
                .ifEmpty { root?.optString("token").orEmpty() }
            if (token.isEmpty()) {
                RLog.w("QwenOffice", "续期响应缺少 token: ${text.take(120).redactForDisplay()}")
                throw RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
            }
            val expiresIn = root?.optLong("expires_in", 0L) ?: 0L
            account.copy(
                accessToken = token,
                refreshToken = root?.optString("refresh_token").orEmpty()
                    .ifEmpty { account.refreshToken },
                expiresAtMs = if (expiresIn > 0) TimeSource.millis() + expiresIn * 1000L else account.expiresAtMs,
                issuedAtMs = TimeSource.millis(),
                authInvalid = false,
            )
        }
    }

    /**
     * 从上游错误体里摘出原因，拼到续期失败信息后面。
     *
     * 网关的错误形如 `{"errorCode":..,"upstreamError":{"code":"invalid_grant","message":"令牌未激活或缺少用户ID"}}`，
     * 字段缺一就少拼一段，全部没有时返回空串。
     */
    private fun upstreamReason(root: JSONObject?): String {
        if (root == null) return ""
        val upstream = root.optJSONObject("upstreamError")
        val code = upstream?.optString("code").orEmpty().ifEmpty { root.optString("errorCode") }
        val msg = upstream?.optString("message").orEmpty().ifEmpty { root.optString("errorMessage") }
        if (code.isEmpty() && msg.isEmpty()) return ""
        return "（上游：" + code + (if (msg.isNotEmpty()) " " + msg else "") + "）"
    }

    // ── 设备授权登录 ────────────────────────────────────────────────

    /**
     * 一次设备授权的会话：start() 生成，complete() 拿它轮询。
     *
     * 按 nonce 存而不是单值：两次登录交错时，后一次 start() 不会覆盖前一次 complete() 要用的 flow。
     * [complete] 收到回调 payload 时从中解出 nonce 精确取；poll 型（payload 为空）取最近一次。
     */
    // 插入序 Map（淘汰按最老），访问放在 deviceFlowLock 内
    private val deviceFlowLock = Any()
    private val deviceFlows = LinkedHashMap<String, DeviceFlow>()

    /** 最近一次 start() 的 nonce，poll 型 complete() 没有回调可解析时用它。 */
    @Volatile private var latestFlowNonce: String = ""

    private class DeviceFlow(
        val verifier: String,
        val challenge: String,
        val nonce: String,
        val machineId: String,
    )

    /** 授权页地址：用户在网页里登录并授权，本机轮询换设备令牌。 */
    override suspend fun start(): OAuthStart {
        val (verifier, challenge) = Pkce.generate()
        val flow = DeviceFlow(verifier, challenge, UUID.randomUUID().toString(), UUID.randomUUID().toString())
        synchronized(deviceFlowLock) {
        deviceFlows[flow.nonce] = flow
        // 只保留最近若干个会话，避免长期运行下无限增长。
        // 按插入序淘汰最老的，不能按 nonce 字典序（随机 UUID，与时间无关，会误删在用的 flow）
        while (deviceFlows.size > 8) {
            val oldest = deviceFlows.keys.firstOrNull() ?: break
            if (oldest == latestFlowNonce && deviceFlows.size > 1) {
                // 最老的正好是最近的（只有一条时不会进这里）：跳过它删下一条
                val next = deviceFlows.keys.elementAtOrNull(1) ?: break
                deviceFlows.remove(next)
            } else {
                deviceFlows.remove(oldest)
            }
        }
        }
        latestFlowNonce = flow.nonce
        val query = "challenge=" + flow.challenge +
            "&challenge_method=S256" +
            "&nonce=" + flow.nonce +
            "&machine_id=" + flow.machineId +
            "&client_id=" + OAUTH_CLIENT_ID +
            "&redirect_uri=" + URLEncoder.encode(OAUTH_REDIRECT, "UTF-8")
        return OAuthStart(
            authUrl = GATEWAY + EP_DEVICE_SELECT + "?" + query,
            callbackPrefix = "",
            waitForCallback = false,
        )
    }

    /** 轮询设备令牌直到授权完成或超时。 */
    override suspend fun complete(payload: String?): Account? = withContext(Dispatchers.IO) {
        val flow = resolveFlow(payload) ?: throw IllegalStateException("请先打开授权页")
        val deadline = TimeSource.millis() + POLL_TIMEOUT_MS
        while (TimeSource.millis() < deadline) {
            val account = pollOnce(flow)
            if (account != null) {
                synchronized(deviceFlowLock) { deviceFlows.remove(flow.nonce) }
                if (latestFlowNonce == flow.nonce) latestFlowNonce = ""
                return@withContext account
            }
            delay(POLL_INTERVAL_MS)
        }
        throw IllegalStateException("等待授权超时，请在授权页完成登录后重试")
    }

    /** 从回调 URL 解出 nonce 精确取 flow；payload 为空（poll 型）时取最近一次 start() 的 flow。 */
    private fun resolveFlow(payload: String?): DeviceFlow? {
        if (!payload.isNullOrBlank()) {
            val nonce = Regex("[?&]nonce=([^&]+)").find(payload)?.groupValues?.get(1)
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            if (nonce != null) deviceFlows[nonce]?.let { return it }
        }
        val latest = latestFlowNonce
        return if (latest.isEmpty()) null else deviceFlows[latest]
    }

    /** 查一次设备令牌；网页还没授权时返回 null。 */
    private fun pollOnce(flow: DeviceFlow): Account? {
        val req = Request.Builder()
            .url(GATEWAY + EP_DEVICE_POLL + "?nonce=" + flow.nonce +
                "&verifier=" + flow.verifier + "&challenge_method=S256")
            .header("Accept", "application/json")
            .header("X-QwenWork-Version", QwenworkCosy.APP_VERSION)
            .get().build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                if (resp.code == 404) return null
                if (!resp.isSuccessful) throw IllegalStateException("授权查询失败：HTTP " + resp.code)
                val root = JSONObject(resp.body?.string().orEmpty())
                val token = root.optString("token").ifEmpty { root.optString("device_token") }
                if (token.isEmpty()) return null
                accountOf(root, token, flow.machineId)
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw IllegalStateException("授权查询失败：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    /** 轮询响应 → 账号；[machineId] 是本次授权会话的设备标识。 */
    private fun accountOf(root: JSONObject, token: String, machineId: String): Account {
        val identity = root.optString("user_id").ifEmpty { QwenworkCosy.jwtClaims(token).first }
        val uid = "qwen-" + MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }
        val expiresIn = root.optLong("expires_in", 0L)
        val now = TimeSource.millis()
        return Account(
            uid = uid,
            provider = id,
            nickname = root.optString("user_name").ifEmpty { displayName + " " + uid.takeLast(6) },
            accessToken = token,
            refreshToken = root.optString("refresh_token"),
            issuedAtMs = now,
            expiresAtMs = if (expiresIn > 0) now + expiresIn * 1000L else 0L,
            extra = JSONObject()
                .put("login_via", "device_code")
                .put("machine_id", machineId)
                .put("user_id", identity),
        )
    }
}
