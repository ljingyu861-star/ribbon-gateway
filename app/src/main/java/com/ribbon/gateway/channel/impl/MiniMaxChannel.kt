package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.redactForDisplay
import com.ribbon.gateway.channel.toDisplayText
import com.ribbon.gateway.channel.CreditsResult
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.auth.DeviceCodeProtocol
import com.ribbon.gateway.channel.auth.DeviceCodeSession
import com.ribbon.gateway.channel.auth.LoomyLogin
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
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.MessageDigest

/**
 * MiniMax Code。
 *
 * 双域名：`agent.minimax.cn` 走对话 / 额度 / 签到，`account.minimax.cn` 走设备码与续期。
 * 对话走 Anthropic Messages 协议，请求体由 OpenAI 格式转换，响应流转回 OpenAI chunk。
 * 登录是设备码 + PKCE，对外按 OAUTH 暴露。
 */
object MiniMaxChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = false),
        // token 寿命 12 小时，refresh_token 一次性
        refresh = RefreshCapability(
            supported = true, oneShot = true,
            lifespanMs = 43_200_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsModelList = true,
        supportsStreaming = true,
        supportsTools = true,
        supportsImages = true,
        supportsReasoningEffort = true,
        stickySession = false,
        creditUnit = "积分",
    )

    override val id = "minimax"
    override val displayName = "MiniMax Code"
    override val vendor = "MiniMax"
    override val brandColor = 0xFFE4007FL
    override val defaultModel = "MiniMax-M3"

    /** 设备码 + PKCE 登录流程，对外按 OAUTH 暴露。 */
    override val loginKind = Channel.LoginKind.DEVICE_CODE

    // ── 域名 ──────────────────────────────────────────────────────────

    /** agent 业务域名：对话 / 额度 / 签到。 */
    private const val BASE = "https://agent.minimax.cn"

    /** 账号域名：设备码申请与换票 / 续期。 */
    private const val ACCOUNT_BASE = "https://account.minimax.cn"

    // ── 端点 ──────────────────────────────────────────────────────────

    private const val EP_CHAT = "/mavis/api/v1/llm/v1/messages"

    private const val EP_MODELS = "/mavis/api/v1/models"

    private const val EP_CREDITS = "/minimax-cloud/api/v1/credit/details"

    private const val EP_SIGNIN_STATUS = "/minimax-cloud/api/v1/signin/status"

    private const val EP_SIGNIN_CLAIM = "/minimax-cloud/api/v1/signin/claim"

    /** 换票端点：续期与设备码轮询共用。 */
    private const val EP_TOKEN = "/oauth2/token"

    /** 设备码申请端点。 */
    private const val EP_DEVICE_CODE = "/oauth2/device/code"

    // ── 客户端标识 ────────────────────────────────────────────────────

    private const val CLIENT_ID = "mcode-public"

    private const val SCOPE = "agent.default"

    private const val AUDIENCE = "agent-backend"

    /** 对话 UA。 */
    private const val UA_AGENT = "MiniMaxAgent"

    /** 额度 / 签到 UA。 */
    private const val UA_BUSINESS = "MiniMaxCode"

    /** 设备码 / 续期 UA。 */
    private const val UA_LOGIN = "MiniMaxAgent"

    private const val ANTHROPIC_VERSION = "2023-06-01"

    /** mavis 网关的 agent id（对应请求头 X-Mavis-Agent-Id）。 */
    private const val MAVIS_AGENT_ID = "main"

    /** mavis 网关要求的占位 api key（对应请求头 x-api-key）。 */
    private const val MAVIS_API_KEY = "sk-xxx"

    private const val DEFAULT_MAX_TOKENS = 8192

    /** 对话默认模型。 */
    private val FALLBACK_MODEL = "MiniMax-M3"

    /** 签到面板状态：3 = 已领。 */
    private const val SIGNIN_CLAIMED = 3

    /** 签到领取结果：1 = 领取成功，2 = 今日已领。 */
    private const val CLAIM_CLAIMED = 1
    private const val CLAIM_ALREADY = 2

    /** 设备码轮询的等待上限与默认间隔。 */
    private const val LOGIN_DEADLINE_MS = 300_000L
    private const val LOGIN_DEFAULT_INTERVAL_SEC = 5

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val FORM_MEDIA = "application/x-www-form-urlencoded".toMediaType()

    // ── 请求头 ────────────────────────────────────────────────────────

    /** mavis 会话 id：客户端给的 prompt_cache_key 优先，否则按账号散列固定。 */
    private fun mavisSessionId(account: Account, body: JSONObject?): String {
        val fromClient = body?.optString("prompt_cache_key").orEmpty().trim()
        if (fromClient.isNotEmpty()) return fromClient
        val seed = account.uid.ifEmpty { account.extra.optString("uid") }
            .ifEmpty { "magpie-" + java.lang.Long.toHexString(TimeSource.millis()) }
        val d = MessageDigest.getInstance("MD5").digest("mavis-session|$seed".toByteArray(Charsets.UTF_8))
        return "magpie-" + d.joinToString("") { "%02x".format(it) }
    }

    /** 时区偏移秒数，进 X-Mavis-Timezone-Offset。 */
    private fun tzOffsetSeconds(): String =
        (java.util.TimeZone.getDefault().getOffset(TimeSource.millis()) / 1000).toString()

    /** mavis 网关公共头。 */
    private fun mavisHeaders(
        account: Account,
        sessionId: String,
    ): MutableMap<String, String> = mutableMapOf(
        "X-Mavis-Agent-Id" to MAVIS_AGENT_ID,
        "X-Mavis-Timezone-Offset" to tzOffsetSeconds(),
        "X-Mavis-Session-Id" to sessionId,
        "x-api-key" to MAVIS_API_KEY,
    )

    /** 对话请求头。 */
    private fun chatHeaders(account: Account, body: JSONObject): Map<String, String> {
        val h = mavisHeaders(account, mavisSessionId(account, body))
        h["Authorization"] = "Bearer ${account.accessToken}"
        h["Content-Type"] = "application/json"
        h["Accept"] = "text/event-stream, application/json"
        h["Accept-Encoding"] = "identity"
        h["anthropic-version"] = ANTHROPIC_VERSION
        h["User-Agent"] = UA_AGENT
        return h
    }

    /** 额度 / 签到查询的请求头。 */
    private fun bizHeaders(account: Account, ua: String): Map<String, String> {
        val h = mavisHeaders(account, mavisSessionId(account, null))
        h["Authorization"] = "Bearer ${account.accessToken}"
        h["Accept"] = "application/json"
        if (ua.isNotEmpty()) h["User-Agent"] = ua
        return h
    }

    /** 账号域名接口的请求头（设备码 / 换票 / 续期）。 */
    private fun loginHeaders(): Map<String, String> = buildMap {
        put("Accept", "application/json")
        put("Content-Type", "application/x-www-form-urlencoded")
        if (UA_LOGIN.isNotEmpty()) put("User-Agent", UA_LOGIN)
    }

    // ── 对话 ──────────────────────────────────────────────────────────

    /** 对话：OpenAI 体转 Anthropic Messages 体后发往 mavis 网关，响应流转回 OpenAI chunk。 */    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val model = body.optString("model", FALLBACK_MODEL)
        val anthropic = try {
            buildAnthropicBody(body, model)
        } catch (e: ParamReject) {
            return ChatResult.Failed(code = 400, kind = ErrorKind.ParamError, message = e.message ?: "参数错误")
        }
        val raw = anthropic.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(BASE + EP_CHAT)
            .headers(chatHeaders(account, body).toHeaders())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.chatClient.newCall(req).executeCancellable()
                val contentType = resp.header("Content-Type")
                if (resp.isSuccessful && (isSse(contentType) || contentType == null)) {
                    val stream = resp.body?.byteStream()
                    if (stream == null) {
                        resp.close()
                        return@withContext ChatResult.Failed(
                            code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                    }
                    return@withContext ChatResult.Streaming(
                        stream = AnthropicSseToOpenAi(
                            SseParser().parse(stream).iterator(), model, source = stream),
                        contentType = "text/event-stream",
                        headers = resp.headers.toMap(),
                    )
                }
                val text = resp.readTextCancellable()
                val code = resp.code
                val ok = resp.isSuccessful
                val kind = classifyBiz(if (ok) 400 else code, text)
                ChatResult.Failed(
                    code = if (ok) 400 else code,
                    kind = kind,
                    message = kind.toDisplayText() + "（HTTP $code）",
                    raw = text,
                )
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                RLog.e("MiniMax", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** base_resp.status_code / code 业务码优先；裸 403 判限流不判凭据失效。 */
    private fun classifyBiz(http: Int, text: String): ErrorKind {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val biz = o?.optJSONObject("base_resp")?.optInt("status_code", -1)
            ?.takeIf { it >= 0 } ?: o?.optInt("code", -1)?.takeIf { it >= 0 } ?: -1
            return when {
                biz == 402 || http == 402 -> ErrorKind.Quota
                biz == 2013 -> ErrorKind.ParamError
                biz == 429 || http == 429 -> ErrorKind.RateLimited
                biz == 401 || http == 401 -> ErrorKind.AuthInvalid
                // 403：模型级（无该模型权限）交给 ErrorClassifier 判 ModelGone；
                // 其余裸 403 是接入层限流/拦截，判限流不判凭据失效。
                http == 403 && "model" !in text.lowercase() -> ErrorKind.RateLimited
                else -> ErrorClassifier.classify(http, text)
            }
    }

    /** 请求体无法按协议转换（客户端参数错误），对话直接回 ParamError。 */
    private class ParamReject(message: String) : RuntimeException(message)

    private fun isSse(contentType: String?): Boolean =
        contentType?.lowercase()?.contains("text/event-stream") == true

    /** OpenAI 请求体 → Anthropic Messages 请求体。 */
    private fun buildAnthropicBody(openai: JSONObject, model: String): JSONObject {
        val out = JSONObject()
        out.put("model", model)
        // max_completion_tokens 是 max_tokens 的新名字：两个都认，max_tokens 优先。
        // 只认 max_tokens 会把客户端显式设的上限静默丢掉（上游按自己的默认值回）。
        val maxT = if (openai.has("max_tokens")) openai.optInt("max_tokens")
            else openai.optInt("max_completion_tokens")
        out.put("max_tokens", if (maxT > 0) maxT else DEFAULT_MAX_TOKENS)
        out.put("stream", true)

        val systemTexts = mutableListOf<String>()
        openai.optString("system").takeIf { it.isNotEmpty() }?.let { systemTexts.add(it) }

        val srcMsgs = openai.optJSONArray("messages") ?: JSONArray()
        val msgs = JSONArray()
        val pendingToolResults = JSONArray()

        fun flushToolResults() {
            if (pendingToolResults.length() == 0) return
            msgs.put(JSONObject()
                .put("role", "user")
                .put("content", JSONArray(pendingToolResults.toString())))
            while (pendingToolResults.length() > 0) pendingToolResults.remove(0)
        }

        for (i in 0 until srcMsgs.length()) {
            val m = srcMsgs.optJSONObject(i) ?: continue
            when (m.optString("role")) {
                "system" -> {
                    val c = contentToText(m.opt("content"))
                    if (c.isNotEmpty()) systemTexts.add(c)
                }
                "tool" -> pendingToolResults.put(JSONObject()
                    .put("type", "tool_result")
                    .put("tool_use_id", m.optString("tool_call_id"))
                    .put("content", contentToText(m.opt("content"))))
                "assistant" -> {
                    flushToolResults()
                    val blocks = JSONArray()
                    val text = contentToText(m.opt("content"))
                    if (text.isNotEmpty()) {
                        blocks.put(JSONObject().put("type", "text").put("text", text))
                    }
                    m.optJSONArray("tool_calls")?.let { tcs ->
                        for (j in 0 until tcs.length()) {
                            val tc = tcs.optJSONObject(j) ?: continue
                            val fn = tc.optJSONObject("function") ?: continue
                            val args = fn.optString("arguments")
                            val input = if (args.isEmpty()) JSONObject() else {
                                runCatching { JSONObject(args) }.getOrElse {
                                    throw ParamReject("tool_calls.arguments 非法 JSON")
                                }
                            }
                            blocks.put(JSONObject()
                                .put("type", "tool_use")
                                .put("id", tc.optString("id"))
                                .put("name", fn.optString("name"))
                                .put("input", input))
                        }
                    }
                    if (blocks.length() > 0) {
                        msgs.put(JSONObject().put("role", "assistant").put("content", blocks))
                    }
                }
                else -> {
                    flushToolResults()
                    val blocks = contentBlocks(m.opt("content"))
                    if (blocks.length() > 0) {
                        msgs.put(JSONObject().put("role", "user").put("content", blocks))
                    }
                }
            }
        }
        flushToolResults()

        // system 用块数组形态写入，缓存标记才能打到 system 上
        if (systemTexts.isNotEmpty()) out.put(
            "system",
            JSONArray().put(JSONObject().put("type", "text").put("text",
                systemTexts.joinToString("\n\n")))
        )
        out.put("messages", msgs)
        applyCacheControl(out, msgs)

        if (openai.has("temperature")) out.put("temperature", openai.optDouble("temperature"))
        if (openai.has("top_p")) out.put("top_p", openai.optDouble("top_p"))
        openai.opt("stop")?.let { st ->
            out.put("stop_sequences", if (st is JSONArray) st else JSONArray().put(st))
        }

        openai.optJSONArray("tools")?.let { tools ->
            val arr = JSONArray()
            for (i in 0 until tools.length()) {
                val fn = tools.optJSONObject(i)?.optJSONObject("function") ?: continue
                val params = fn.opt("parameters")
                arr.put(JSONObject()
                    .put("name", fn.optString("name"))
                    .put("description", fn.optString("description"))
                    .put("input_schema",
                        if (params is JSONObject) params else JSONObject().put("type", "object")))
            }
            if (arr.length() > 0) out.put("tools", arr)
        }
        applyToolChoice(out, openai)
        applyThinking(out, model, openai)
        return out
    }

    /** 给最后一条 system / 倒数第二条消息打缓存标记。 */
    private fun applyCacheControl(out: JSONObject, msgs: JSONArray) {
        val mark = JSONObject().put("type", "ephemeral")
        val sys = out.optJSONArray("system")
        if (sys != null && sys.length() > 0) {
            val last = sys.optJSONObject(sys.length() - 1)
            if (last != null && !last.has("cache_control")) last.put("cache_control", mark)
        }
        if (msgs.length() >= 2) {
            val prev = msgs.optJSONObject(msgs.length() - 2) ?: return
            val blocks = prev.optJSONArray("content") ?: return
            if (blocks.length() == 0) return
            val lastBlock = blocks.optJSONObject(blocks.length() - 1) ?: return
            if (!lastBlock.has("cache_control")) lastBlock.put("cache_control", mark)
        }
    }

    /** OpenAI tool_choice → Anthropic tool_choice。 */
    private fun applyToolChoice(out: JSONObject, openai: JSONObject) {
        val raw = if (openai.has("tool_choice")) openai.opt("tool_choice")
        else openai.opt("toolChoice")
        when (raw) {
            is String -> putToolChoice(out, raw.trim().lowercase(), "")
            is JSONObject -> {
                val type = raw.optString("type").trim().lowercase()
                val name = raw.optJSONObject("function")?.optString("name").orEmpty()
                    .ifEmpty { raw.optString("name") }
                putToolChoice(out, type, name)
            }
            else -> Unit
        }
    }

    private fun putToolChoice(out: JSONObject, type: String, name: String) {
        when (type) {
            "none" -> {
                out.remove("tools")
                out.put("tool_choice", JSONObject().put("type", "none"))
            }
            "auto", "required", "any" -> putChoiceIfTools(out, if (type == "required") "any" else type)
            "function", "tool" -> if (name.isNotEmpty()) putChoiceIfTools(out, "tool", name)
            else -> Unit
        }
    }

    private fun putChoiceIfTools(out: JSONObject, type: String, name: String = "") {
        val tools = out.optJSONArray("tools") ?: return
        if (tools.length() == 0) return
        val choice = JSONObject().put("type", type)
        if (name.isNotEmpty()) choice.put("name", name)
        out.put("tool_choice", choice)
    }

    /** 按模型把 reasoning_effort 翻成 thinking / output_config。 */
    private fun applyThinking(out: JSONObject, model: String, req: JSONObject) {
        // 档位表与上游 model list 的 effort_options 对齐，见 MiniMaxEffort。
        val effort = MiniMaxEffort.resolve(model, req.optString("reasoning_effort"))

        when {
            effort == "none" -> out.put("thinking", JSONObject().put("type", "disabled"))
            effort == "on" -> out.put("thinking", JSONObject().put("type", "adaptive"))
            model.startsWith(MiniMaxEffort.ADAPTIVE_ONLY_PREFIX) -> {
                out.put("thinking", JSONObject().put("type", "adaptive"))
                if (effort != null) out.put("output_config", JSONObject().put("effort", effort))
            }
            effort != null -> {
                out.put("thinking", JSONObject().put("type", "adaptive"))
                out.put("output_config", JSONObject().put("effort", effort))
            }
            else -> Unit
        }
    }

    private fun contentToText(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> buildString {
            for (i in 0 until content.length()) {
                val p = content.optJSONObject(i) ?: continue
                if (p.optString("type") == "text" && !p.isNull("text")) append(p.optString("text"))
            }
        }
        else -> ""
    }

    private fun contentBlocks(content: Any?): JSONArray {
        val out = JSONArray()
        when (content) {
            is String -> if (content.isNotEmpty()) {
                out.put(JSONObject().put("type", "text").put("text", content))
            }
            is JSONArray -> {
                for (i in 0 until content.length()) {
                    val p = content.optJSONObject(i) ?: continue
                    when (p.optString("type")) {
                        "text" -> out.put(JSONObject()
                            .put("type", "text").put("text", p.optString("text")))
                        "image_url" -> {
                            val url = p.optJSONObject("image_url")?.optString("url").orEmpty()
                            val parsed = parseDataUri(url) ?: continue
                            out.put(JSONObject()
                                .put("type", "image")
                                .put("source", JSONObject()
                                    .put("type", "base64")
                                    .put("media_type", parsed.first)
                                    .put("data", parsed.second)))
                        }
                        else -> Unit
                    }
                }
            }
            else -> Unit
        }
        return out
    }

    /** "data:<mediaType>;base64,<payload>" → (mediaType, payload)。 */
    private fun parseDataUri(uri: String): Pair<String, String>? {
        if (!uri.startsWith("data:")) return null
        val comma = uri.indexOf(',')
        if (comma < 0) return null
        val meta = uri.substring(5, comma)
        val data = uri.substring(comma + 1)
        return meta.substringBefore(';').ifEmpty { "image/png" } to data
    }

    /**
     * Anthropic SSE → OpenAI chunk 流。
     *
     * 逐帧转换：每读到一条上游事件就产出一帧，不整段缓存。
     */
    private class AnthropicSseToOpenAi(
        private val events: Iterator<SseParser.Event>,
        private val model: String,
        private val source: InputStream,
    ) : InputStream() {

        private val id = "chatcmpl-minimax-" + TimeSource.millis()
        private val created = TimeSource.millis() / 1000
        private val toolBlocks = HashMap<Int, Pair<String, String>>()
        private var buf = ByteArray(0)
        private var pos = 0
        private var finished = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        /** 关闭转换流时同时关闭上游网络流；之后的 read() 一律返回 -1。 */
        override fun close() {
            finished = true
            runCatching { source.close() }
            super.close()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= buf.size) {
                if (finished) return -1
                val next = nextFrame() ?: return -1
                buf = next
                pos = 0
            }
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        /** 上游断流：下游收到一帧明确的错误 chunk，而不是干净的 EOF。 */
        private fun errorFrame(message: String): ByteArray {
            val o = JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", model)
                .put("choices", JSONArray().put(JSONObject()
                    .put("index", 0)
                    .put("delta", JSONObject())
                    .put("finish_reason", JSONObject.NULL)))
                .put("error", JSONObject()
                    .put("message", message)
                    .put("type", "upstream_error"))
            return ("data: $o\n\n").toByteArray(Charsets.UTF_8)
        }

        private fun nextFrame(): ByteArray? {
            while (!finished) {
                val event = try {
                    if (!events.hasNext()) return null
                    events.next()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Sequence 迭代器会把底层 IOException 包成 RuntimeException 一并冒出，
                    // 这里按「上游断流」统一处理。
                    // 上游读流失败：产出错误帧后结束，让下游看到 upstream_error 而非 EOF。
                    RLog.e("MiniMax", "上游断流", e)
                    finished = true
                    runCatching { source.close() }
                    return errorFrame("上游断流")
                }
                if (event.isDone) {
                    finished = true
                    return "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
                }
                val text = transform(event) ?: continue
                return text.toByteArray(Charsets.UTF_8)
            }
            return null
        }

        private fun chunk(delta: JSONObject, finish: String?, usage: JSONObject? = null): String {
            val o = JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", model)
                .put("choices", JSONArray().put(JSONObject()
                    .put("index", 0)
                    .put("delta", delta)
                    .put("finish_reason", finish ?: JSONObject.NULL)))
            if (usage != null) o.put("usage", usage)
            return "data: $o\n\n"
        }

        private fun transform(e: SseParser.Event): String? {
            val obj = runCatching { JSONObject(e.data) }.getOrNull() ?: return null
            val type = e.type.ifEmpty { obj.optString("type") }
            when (type) {
                "content_block_start" -> {
                    val idx = obj.optInt("index", 0)
                    val block = obj.optJSONObject("content_block") ?: return null
                    if (block.optString("type") != "tool_use") return null
                    toolBlocks[idx] = block.optString("id") to block.optString("name")
                    return chunk(JSONObject().put("tool_calls", JSONArray().put(JSONObject()
                        .put("index", idx)
                        .put("id", block.optString("id"))
                        .put("type", "function")
                        .put("function", JSONObject()
                            .put("name", block.optString("name"))
                            .put("arguments", "")))), null)
                }
                "content_block_delta" -> {
                    val idx = obj.optInt("index", 0)
                    val d = obj.optJSONObject("delta") ?: return null
                    val delta = JSONObject()
                    when (d.optString("type")) {
                        "text_delta" -> delta.put("content", d.optString("text"))
                        "thinking_delta" -> delta.put("reasoning_content", d.optString("thinking"))
                        "input_json_delta" -> {
                            val pair = toolBlocks[idx] ?: ("" to "")
                            // 续片只带 index + arguments：首片（content_block_start）已经
                            // 带过 id/type/name，续片再带会让部分客户端把参数拼坏或重建工具调用。
                            delta.put("tool_calls", JSONArray().put(JSONObject()
                                .put("index", idx)
                                .put("function", JSONObject()
                                    .put("arguments", d.optString("partial_json")))))
                        }
                        else -> return null
                    }
                    return chunk(delta, null)
                }
                "message_delta" -> {
                    val d = obj.optJSONObject("delta") ?: return null
                    val finish = when (d.optString("stop_reason")) {
                        "end_turn", "stop_sequence" -> "stop"
                        "max_tokens" -> "length"
                        "tool_use" -> "tool_calls"
                        else -> "stop"
                    }
                    val usage = obj.optJSONObject("usage")?.let { u ->
                        val pt = u.optInt("input_tokens", -1)
                        val ct = u.optInt("output_tokens", -1)
                        if (pt < 0 && ct < 0) null else JSONObject().apply {
                            if (pt >= 0) put("prompt_tokens", pt)
                            if (ct >= 0) put("completion_tokens", ct)
                            if (pt >= 0 && ct >= 0) put("total_tokens", pt + ct)
                        }
                    }
                    return chunk(JSONObject(), finish, usage)
                }
                "message_stop" -> {
                    finished = true
                    return "data: [DONE]\n\n"
                }
                "error" -> {
                    finished = true
                    val err = obj.optJSONObject("error")
                    val upstreamType = err?.optString("type").orEmpty()
                    val code = when (upstreamType) {
                        "invalid_request_error" -> 2013
                        "authentication_error" -> 401
                        "permission_error" -> 403
                        "rate_limit_error" -> 429
                        "overloaded_error" -> 503
                        else -> err?.optInt("code", 0) ?: 0
                    }
                    val o = JSONObject()
                        .put("choices", JSONArray())
                        .put("error", JSONObject()
                            .put("message", err?.optString("message").orEmpty())
                            .put("type", upstreamType.ifEmpty { "upstream_error" })
                            .put("code", code))
                    return "data: $o\n\n"
                }
                else -> return null
            }
        }
    }

    // ── 模型列表 ──────────────────────────────────────────────────────

    /** GET /mavis/api/v1/models?region=cn&buildEnv=prod，取 providers[minimax].config.models 的键。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val url = BASE + EP_MODELS + "?region=cn&buildEnv=prod"
        try {
            val req = Request.Builder()
                .url(url)
                .headers(bizHeaders(account, UA_AGENT).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext emptyList()
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext emptyList()
            val models = parseModels(root)
            if (models.isNotEmpty()) {
                com.ribbon.gateway.data.ModelCatalog.put(
                    com.ribbon.gateway.data.ModelCatalog.beginFetch(id), models)
            }
            models.map { it.optString("id") }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.e("MiniMax", "拉取模型列表失败", e)
            emptyList()
        }
    }

    /** providers[minimax].config.models → 模型元数据，按 model_order 排序。 */
    private fun parseModels(root: JSONObject): List<JSONObject> {
        val providers = root.optJSONArray("providers") ?: return emptyList()
        var found: JSONObject? = null
        for (i in 0 until providers.length()) {
            val p = providers.optJSONObject(i) ?: continue
            if (p.optString("providerId") == "minimax") {
                found = p.optJSONObject("config")
                break
            }
        }
        val cfg = found ?: return emptyList()
        val models = cfg.optJSONObject("models") ?: return emptyList()
        val out = mutableListOf<JSONObject>()
        val keys = models.keys()
        while (keys.hasNext()) {
            val mid = keys.next()
            out.add(modelEntry(mid, models.optJSONObject(mid)))
        }
        val order = cfg.optJSONArray("model_order") ?: return out
        val rank = HashMap<String, Int>()
        for (i in 0 until order.length()) rank[order.optString(i)] = i
        return out.sortedBy { rank[it.optString("id")] ?: Int.MAX_VALUE }
    }

    /** 单个模型的元数据：上下文 / 输出上限 / 图片 / 推理档位。 */
    private fun modelEntry(mid: String, raw: JSONObject?): JSONObject {
        val o = JSONObject().put("id", mid)
            .put("name", raw?.optString("name").orEmpty().ifEmpty { mid })
        val lim = raw?.optJSONObject("limit")
        val ctx = lim?.optInt("context_window", 0)?.takeIf { it > 0 }
            ?: lim?.optInt("context", 0)?.takeIf { it > 0 }
            ?: lim?.optInt("context_length", 0)?.takeIf { it > 0 }
            ?: 0
        if (ctx > 0) o.put("max_input_tokens", ctx)
        lim?.optInt("output", 0)?.takeIf { it > 0 }?.let { o.put("max_output_tokens", it) }
        raw?.optJSONObject("modalities")?.optJSONArray("input")?.let { ins ->
            for (i in 0 until ins.length()) {
                if (ins.optString(i) == "image") o.put("supports_images", true)
            }
        }
        val efforts = raw?.optJSONArray("effort_options")
        val mode = raw?.optJSONObject("thinking_config")?.optString("mode").orEmpty()
        if ((efforts != null && efforts.length() > 0) || mode == "switchable") {
            o.put("supports_reasoning", true)
        }
        return o
    }

    // ── 额度 ──────────────────────────────────────────────────────────

    /**
     * GET /minimax-cloud/api/v1/credit/details
     *
     * 响应：`{"total_count":24,"base_resp":{"status_code":0},"details":[{...}]}`，
     * 金额字段是字符串。
     */
    override suspend fun credits(account: Account): CreditsResult = withContext<CreditsResult>(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(BASE + EP_CREDITS)
                .headers(bizHeaders(account, UA_BUSINESS).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                // 401 = 凭据失效；403 在对话路径是限流/策略拦截，这里同样不标失效；其它状态码也不算
                return@withContext if (code == 401) {
                    CreditsResult.Failed(ErrorKind.AuthInvalid, "HTTP $code")
                } else {
                    CreditsResult.Failed(ErrorKind.Unknown, "HTTP $code")
                }
            }
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            // base_resp.status_code != 0 表示业务失败；没有 base_resp 时不拦
            val bizCode = root.optJSONObject("base_resp")?.optInt("status_code", 0)
            if (bizCode != null && bizCode != 0) return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            val data = root.optJSONObject("data") ?: root
            val details = data.optJSONArray("details") ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            val now = TimeSource.millis()

            var totalRemain = 0.0
            val packages = mutableListOf<CreditPackage>()
            for (i in 0 until details.length()) {
                val item = details.optJSONObject(i) ?: continue
                val remain = item.optString("remaining_amount").toDoubleOrNull() ?: continue
                val granted = item.optString("granted_amount").toDoubleOrNull() ?: remain
                val consumed = item.optString("consumed_amount").toDoubleOrNull() ?: 0.0
                val expire = item.optLong("expire_at_ms", 0L)
                // 已过期的包不计入可用额度
                if (expire > 0 && now >= expire) continue
                totalRemain += remain
                packages.add(CreditPackage(
                    name = if (expire > 0) "积分包 " + formatDate(expire) else "积分包",
                    remaining = remain,
                    total = granted,
                    used = consumed,
                    unit = "积分",
                ))
            }
            // 走到这里说明响应结构合法（HTTP 2xx、base_resp 正常、details 数组存在），
            // 包为空只可能是「全部过期」或「本来就无可用包」——那是**额度为 0**，
            // 不是「查不到」。返回 Failed 会让 AccountStore 保留 6 小时前的旧额度，
            // 0 额度的号按旧额度继续被选中、白撞上游。
            if (packages.isEmpty()) {
                RLog.w("MiniMax", "额度响应里没有可用的积分包，按额度 0 处理")
                return@withContext CreditsResult.Ok(Credits(
                    total = 0.0, unit = "积分",
                    packages = listOf(CreditPackage("可用积分", 0.0, 0.0, 0.0, "积分")),
                ))
            }
            CreditsResult.Ok(Credits(
                total = Math.round(totalRemain * 100) / 100.0,
                unit = "积分",
                packages = packages,
            ))
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.e("MiniMax", "查询积分失败", e)
            CreditsResult.Failed(ErrorKind.Unknown, "额度查询异常")
        }
    }

    // ── 签到 ──────────────────────────────────────────────────────────

    /**
     * 签到：GET signin/status?timezone_id=… → POST signin/claim?timezone_id=…
     *
     * 参数名是 `timezone_id`，写错返回 status_code 1406010011（HTTP 仍是 200）。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            val statusReq = Request.Builder()
                .url(BASE + EP_SIGNIN_STATUS + "?timezone_id=" + timezoneId())
                .headers(bizHeaders(account, UA_BUSINESS).toHeaders())
                .get()
                .build()
            val statusResp = Http.client.newCall(statusReq).execute()
            val statusText = statusResp.body?.string().orEmpty()
            val statusCode = statusResp.code
            statusResp.close()
            if (statusCode !in 200..299) {
                return@withContext CheckinResult.Failed("查状态失败 HTTP $statusCode")
            }
            val statusRoot = runCatching { JSONObject(statusText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            statusRoot.optJSONObject("base_resp")?.let { br ->
                if (br.optInt("status_code", 0) != 0) {
                    val msg = br.optString("status_msg").ifEmpty { "业务错误" }
                    return@withContext CheckinResult.Failed(msg)
                }
            }
            val statusData = statusRoot.optJSONObject("data") ?: statusRoot
            if (isTodayClaimed(statusData)) return@withContext CheckinResult.AlreadyClaimed

            val claimReq = Request.Builder()
                .url(BASE + EP_SIGNIN_CLAIM + "?timezone_id=" + timezoneId())
                .headers(bizHeaders(account, UA_BUSINESS).toHeaders())
                .post("{}".toRequestBody(JSON_MEDIA))
                .build()
            val claimResp = Http.client.newCall(claimReq).execute()
            val claimText = claimResp.body?.string().orEmpty()
            val claimCode = claimResp.code
            claimResp.close()
            if (claimCode !in 200..299) {
                return@withContext CheckinResult.Failed("领取失败 HTTP $claimCode")
            }
            val claimRoot = runCatching { JSONObject(claimText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            claimRoot.optJSONObject("base_resp")?.let { br ->
                if (br.optInt("status_code", 0) != 0) {
                    return@withContext CheckinResult.Failed(
                        br.optString("status_msg").ifEmpty { "业务错误" })
                }
            }
            val claimData = claimRoot.optJSONObject("data") ?: claimRoot
            when (claimData.optInt("claim_result", -1)) {
                CLAIM_ALREADY -> CheckinResult.AlreadyClaimed
                CLAIM_CLAIMED -> CheckinResult.Claimed(
                    credit = looseAmount(claimData.opt("points")) ?: 0.0,
                    unit = "积分",
                )
                else -> CheckinResult.Failed("签到响应缺少有效的 claim_result")
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.e("MiniMax", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /** 今日是否已领：days[] 里 is_today=true 那格的 status == 3。 */
    private fun isTodayClaimed(statusData: JSONObject): Boolean {
        val days = statusData.optJSONArray("days") ?: return false
        for (i in 0 until days.length()) {
            val day = days.optJSONObject(i) ?: continue
            if (day.optBoolean("is_today", false)) return day.optInt("status", 0) == SIGNIN_CLAIMED
        }
        return false
    }

    /** 本地时区 ID，URL 编码后作为 timezone_id。 */
    private fun timezoneId(): String = runCatching {
        java.net.URLEncoder.encode(java.util.TimeZone.getDefault().id, "UTF-8")
    }.getOrDefault("Asia%2FShanghai")

    // ── 续期 ──────────────────────────────────────────────────────────

    /**
     * POST account.minimax.cn/oauth2/token
     *
     * form-urlencoded：grant_type=refresh_token&refresh_token=…&client_id=…&scope=…&audience=…
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val rt = account.refreshToken
        if (rt.isEmpty()) {
            RLog.w("MiniMax", "无 refresh_token，跳过续期")
            return@withContext null
        }
        val form = formOf(
            "grant_type" to "refresh_token",
            "refresh_token" to rt,
            "client_id" to CLIENT_ID,
            "scope" to SCOPE,
            "audience" to AUDIENCE,
        )
        val req = Request.Builder()
            .url(ACCOUNT_BASE + EP_TOKEN)
            .headers(loginHeaders().toHeaders())
            .post(form.toRequestBody(FORM_MEDIA))
            .build()

        val resp = try {
            Http.client.newCall(req).executeCancellable()
        } catch (e: CancellationException) { throw e } catch (e: java.io.IOException) {
            throw RefreshFailure.Network(e.message ?: "网络错误")
        }
        val code = resp.code
        val text = resp.use { it.body?.string().orEmpty() }
        // 实测：无效 refresh_token 回 400 + invalid_grant（不是 401/403）；
        // 裸 403 是接入层限流/拦截，判成作废会把好账号标死（一次性票渠道尤其致命）。
        if (code !in 200..299) {
            val verdict = com.ribbon.gateway.channel.RefreshVerdict.of(code, text)
            if (verdict == com.ribbon.gateway.channel.RefreshVerdict.Verdict.EXPIRED) {
                throw RefreshFailure.TokenExpired("登录已失效，请重新登录（上游返回 $code）")
            }
            RLog.w("MiniMax", "续期失败 HTTP $code: ${text.take(120).redactForDisplay()}")
            throw RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
        }

        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw RefreshFailure.Other("响应非 JSON")
        val newAccess = o.optString("access_token")
        // 2xx 却没给 access_token：一次性 refresh_token 已被本次消费，重试只会再消费一次，
        // 所以按「票已作废」处理（不可重试），需要用户重新登录。
        if (newAccess.isEmpty()) throw RefreshFailure.TokenExpired("票已消费但响应缺 access_token")
        val expiresIn = o.optLong("expires_in", 0L)
        val newRefresh = o.optString("refresh_token").ifEmpty { rt }
        // refresh_token 到期：绝对时间优先，其次相对秒；上游不给就沿用旧值
        val now = TimeSource.millis()
        val rtExpAbs = o.optLong("refresh_token_expires_at", 0L)
        val rtExpIn = o.optLong("refresh_token_expires_in", 0L)
        val rtExpMs = when {
            rtExpAbs > 1_000_000_000_000L -> rtExpAbs
            rtExpAbs > 0 -> rtExpAbs * 1000
            rtExpIn > 0 -> now + rtExpIn * 1000
            else -> 0L
        }
        account.copy(
            accessToken = newAccess,
            refreshToken = newRefresh,
            expiresAtMs = if (expiresIn > 0) now + expiresIn * 1000
            else jwtExp(newAccess).takeIf { it > 0L } ?: account.expiresAtMs,
            refreshExpiresAtMs = rtExpMs.takeIf { it > 0L } ?: account.refreshExpiresAtMs,
            issuedAtMs = now,
            authInvalid = false,
        )
    }

    // ── 设备码登录 ────────────────────────────────────────────────────

    /** 一次设备码会话。 */
    private data class DeviceFlow(
        val deviceCode: String,
        val userCode: String,
        val verifyUri: String,
        val verifyUriComplete: String,
        val intervalSec: Int,
        val expiresInSec: Int,
        val verifier: String,
    )

    /** 轮询结果。 */
    private sealed class Poll {
        data class Ok(val account: Account) : Poll()
        data object Pending : Poll()

        /** 上游要求放慢轮询间隔。 */
        data object SlowDown : Poll()
        data class Fail(val message: String) : Poll()
    }

    @Volatile private var pendingFlow: DeviceFlow? = null

    /** 最近一次申请到的用户码，界面需要展示时读它。 */
    @Volatile var lastUserCode: String = ""
        private set

    /** 最近一次申请到的授权地址，界面需要展示时读它。 */
    @Volatile var lastVerifyUrl: String = ""
        private set

    /**
     * POST account.minimax.cn/oauth2/device/code
     *
     * body（form）：client_id / scope / audience / code_challenge / code_challenge_method=S256
     */
    private suspend fun startDeviceAuthorization(): DeviceFlow {
        val pkce = createPkce()
        val form = formOf(
            "client_id" to CLIENT_ID,
            "scope" to SCOPE,
            "audience" to AUDIENCE,
            "code_challenge" to pkce.second,
            "code_challenge_method" to "S256",
        )
        val req = Request.Builder()
            .url(ACCOUNT_BASE + EP_DEVICE_CODE)
            .headers(loginHeaders().toHeaders())
            .post(form.toRequestBody(FORM_MEDIA))
            .build()

        val resp = try {
            Http.client.newCall(req).executeCancellable()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw IllegalStateException("设备码申请失败：" + (e.message ?: e.javaClass.simpleName))
        }
        val code = resp.code
        val text = resp.use { it.body?.string().orEmpty() }
        if (code !in 200..299) throw IllegalStateException("设备码申请失败（HTTP $code）")

        val o = runCatching { JSONObject(text) }.getOrElse {
            throw IllegalStateException("设备码响应不是 JSON")
        }
        val deviceCode = o.optString("device_code")
        if (deviceCode.isEmpty()) throw IllegalStateException("设备码响应缺少 device_code")
        val verifyUri = o.optString("verification_uri")
            .ifEmpty { o.optString("verification_url") }
        if (verifyUri.isEmpty()) throw IllegalStateException("设备码响应缺少 verification_uri")

        val flow = DeviceFlow(
            deviceCode = deviceCode,
            userCode = o.optString("user_code"),
            verifyUri = verifyUri,
            verifyUriComplete = o.optString("verification_uri_complete").ifEmpty { verifyUri },
            intervalSec = o.optInt("interval", LOGIN_DEFAULT_INTERVAL_SEC)
                .coerceIn(1, 60),
            expiresInSec = o.optInt("expires_in", 600),
            verifier = pkce.first,
        )
        pendingFlow = flow
        lastUserCode = flow.userCode
        lastVerifyUrl = flow.verifyUriComplete
        return flow
    }

    /**
     * POST account.minimax.cn/oauth2/token
     *
     * body（form）：grant_type=urn:ietf:params:oauth:grant-type:device_code
     * / device_code / client_id / code_verifier
     */
    private suspend fun pollDeviceToken(flow: DeviceFlow): Poll {
        val form = formOf(
            "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
            "device_code" to flow.deviceCode,
            "client_id" to CLIENT_ID,
            "code_verifier" to flow.verifier,
        )
        val req = Request.Builder()
            .url(ACCOUNT_BASE + EP_TOKEN)
            .headers(loginHeaders().toHeaders())
            .post(form.toRequestBody(FORM_MEDIA))
            .build()

        val resp = try {
            Http.client.newCall(req).executeCancellable()
        } catch (e: CancellationException) { throw e } catch (e: java.io.IOException) {
            return Poll.Pending
        } catch (e: Exception) {
            return Poll.Fail("网络错误：" + (e.message ?: e.javaClass.simpleName))
        }
        val code = resp.code
        val text = resp.use { it.body?.string().orEmpty() }

        val o = runCatching { JSONObject(text) }.getOrNull() ?: JSONObject()
        val status = o.optString("status")
        val error = o.optString("error")
        return when {
            status == "pending" || error == "authorization_pending" -> Poll.Pending
            status == "slow_down" || error == "slow_down" -> Poll.SlowDown
            status == "denied" || status == "access_denied" -> Poll.Fail("已取消授权")
            status == "expired" || status == "expired_token" -> Poll.Fail("设备码已过期，请重新登录")
            code !in 200..299 -> {
                val detail = listOf("error_code", "error", "error_msg", "error_description", "message")
                    .map { o.optString(it) }
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
                Poll.Fail("授权失败 HTTP $code" + if (detail.isEmpty()) "" else " · $detail")
            }
            else -> {
                val at = o.optString("access_token")
                if (at.isEmpty()) return Poll.Fail("响应缺少 access_token")
                val rt = o.optString("refresh_token")
                if (rt.isEmpty()) return Poll.Fail("响应缺少 refresh_token")
                val upstreamUid = o.optString("account_id").trim()
                    .ifEmpty { o.optString("user_id").trim() }
                    .ifEmpty { o.optString("uid").trim() }
                val uid = upstreamUid.ifEmpty { jwtUid(at) }
                val loginNow = TimeSource.millis()
                val rtExpAbs = o.optLong("refresh_token_expires_at", 0L)
                val rtExpIn = o.optLong("refresh_token_expires_in", 0L)
                val rtExpMs = when {
                    rtExpAbs > 1_000_000_000_000L -> rtExpAbs
                    rtExpAbs > 0 -> rtExpAbs * 1000
                    rtExpIn > 0 -> loginNow + rtExpIn * 1000
                    else -> 0L
                }
                Poll.Ok(
                    Account(
                        uid = uid,
                        provider = id,
                        nickname = LoomyLogin.nicknameFallback(displayName, uid),
                        accessToken = at,
                        refreshToken = rt,
                        expiresAtMs = o.optLong("expires_in", 0L)
                            .let { s -> if (s > 0L) loginNow + s * 1000 else jwtExp(at) },
                        refreshExpiresAtMs = rtExpMs,
                        issuedAtMs = loginNow,
                        extra = JSONObject()
                            .put("login_via", "device_code")
                            .put("user_id", upstreamUid)
                            .put("scope", o.optString("scope")),
                    )
                )
            }
        }
    }

    /** 打开授权页：上游不回本机，轮询在 [complete] 里做。 */
    override suspend fun start(): OAuthStart = withContext(Dispatchers.IO) {
        val flow = try {
            startDeviceAuthorization()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw IllegalStateException(e.message ?: "MiniMax 登录初始化失败")
        }
        OAuthStart(
            authUrl = flow.verifyUriComplete,
            callbackPrefix = "",
            waitForCallback = false,
        )
    }

    /** 用户在授权页确认后轮询换票，直到拿到账号或超时。 */
    override suspend fun complete(payload: String?): Account? = withContext(Dispatchers.IO) {
        // 捕获本次会话的 flow：期间若有新的 start()，pendingFlow 会被覆盖，
        // 本协程只清理自己的 flow，不动新会话的。
        val flow = pendingFlow ?: throw IllegalStateException("授权流程未启动")
        val waitMs = minOf(flow.expiresInSec * 1000L, LOGIN_DEADLINE_MS)
        val deadline = TimeSource.millis() + (if (waitMs > 0) waitMs else LOGIN_DEADLINE_MS)
        var intervalSec = flow.intervalSec
        while (TimeSource.millis() < deadline) {
            when (val r = pollDeviceToken(flow)) {
                is Poll.Fail -> throw IllegalStateException(r.message)
                is Poll.SlowDown -> intervalSec = (intervalSec + 5).coerceAtMost(120)
                is Poll.Pending -> Unit
                is Poll.Ok -> {
                    if (pendingFlow === flow) pendingFlow = null
                    return@withContext r.account
                }
            }
            delay(intervalSec * 1000L)
        }
        throw IllegalStateException("授权超时，请重试")
    }

    /** 设备码面板用的协议实例：界面要显示 user_code 并自己轮询时用它。 */
    val deviceLogin: DeviceCodeProtocol = object : DeviceCodeProtocol {
        override suspend fun start(): DeviceCodeSession {
            val flow = withContext(Dispatchers.IO) { startDeviceAuthorization() }
            return DeviceCodeSession(
                userCode = flow.userCode,
                verifyUrl = flow.verifyUriComplete,
                intervalSec = flow.intervalSec,
                poll = {
                    withContext(Dispatchers.IO) {
                        when (val r = pollDeviceToken(flow)) {
                            is Poll.Fail -> throw IllegalStateException(r.message)
                            is Poll.Pending, is Poll.SlowDown -> null
                            is Poll.Ok -> r.account
                        }
                    }
                },
            )
        }
    }

    // ── 工具 ──────────────────────────────────────────────────────────

    /** 生成 PKCE：verifier = base64url(随机 32 字节)，challenge = base64url(SHA-256(verifier))。 */
    private fun createPkce(): Pair<String, String> {
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        val verifier = Pkce.b64url(bytes)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return verifier to Pkce.b64url(digest)
    }

    /** form-urlencoded 拼接。 */
    private fun formOf(vararg pairs: kotlin.Pair<String, String>): String =
        pairs.joinToString("&") { (k, v) ->
            k + "=" + java.net.URLEncoder.encode(v, "UTF-8")
        }

    /** JWT payload，解析失败返回 null。 */
    private fun jwtPayload(token: String): JSONObject? = runCatching {
        val parts = token.split('.')
        if (parts.size != 3 || parts[1].isEmpty()) return null
        val p = parts[1]
        val padded = p + "=".repeat((4 - p.length % 4) % 4)
        JSONObject(String(android.util.Base64.decode(padded,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP), Charsets.UTF_8))
    }.getOrNull()

    /** JWT exp（毫秒），拿不到返回 0。 */
    private fun jwtExp(token: String): Long =
        jwtPayload(token)?.optLong("exp", 0L)?.let { if (it > 0) it * 1000 else 0L } ?: 0L

    /** 从 JWT 取账号 id，拿不到返回按 token 散列的值。 */
    private fun jwtUid(token: String): String {
        jwtPayload(token)?.let { p ->
            for (k in listOf("sub", "user_id", "account_id", "uid")) {
                val v = p.optString(k).trim()
                if (v.isNotEmpty()) return v
            }
        }
        val d = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return id + "-" + d.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** 金额字段兼容字符串与数字。 */
    private fun looseAmount(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> v.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    /** 毫秒时间戳 → yyyy-MM-dd。 */
    private fun formatDate(ms: Long): String = runCatching {
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(ms))
    }.getOrDefault("")
}
