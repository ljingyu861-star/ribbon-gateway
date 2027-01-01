package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.redactForDisplay
import com.ribbon.gateway.channel.toDisplayText
import com.ribbon.gateway.channel.CreditsResult
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.ChannelErrors
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.channel.auth.QoderCosy
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.data.ModelCatalog
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.net.SseParser
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.MessageDigest

/**
 * Qoder 国内版（阿里云）。
 *
 * 对话走 cosy 加密信封（Encode=1），登录走 PKCE 设备轮询（qoder.cn/device/selectAccounts
 * + openapi deviceToken/poll），额度/签到/续期走 openapi SASH 接口。
 */
object QoderCNChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = true, activityScoped = true),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 2592000000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        creditUnit = "积分",
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "qodercn"
    override val displayName = "Qoder"
    override val vendor = "阿里云 · 国内"
    override val brandColor = 0xFF7A6CF0
    override val iconName = "ic_ch_qoder"
    override val loginKind = Channel.LoginKind.OAUTH
    override val defaultModel = "qfmodel"

    private const val OPENAPI = "https://openapi.qoder.com.cn"
    private const val GATEWAY = "https://gateway.qoder.com.cn"
    private const val WEBSITE = "https://qoder.cn"

    private const val EP_SELECT_ACCOUNTS = "/device/selectAccounts"
    private const val EP_DEVICE_POLL = "/api/v1/deviceToken/poll"
    private const val EP_DEVICE_REFRESH = "/api/v1/deviceToken/refresh"
    private const val EP_USERINFO = "/api/v1/userinfo"
    private const val EP_QUOTA = "/api/v2/quota/usage"
    private const val EP_MODELS = "/algo/api/v2/model/list?Encode=1"
    private const val EP_CHAT = "/algo/api/v2/service/pro/sse/agent_chat_generation" +
        "?FetchKeys=llm_model_result&AgentId=agent_common&Encode=1"
    private const val EP_CAMPAIGNS = "/sash/api/v1/me/campaigns"
    private const val EP_CAMPAIGN_CLAIM = "/sash/api/v1/me/campaigns/%s/claim"

    private const val CLIENT_ID_PRIMARY = "e883ade2-e6e3-4d6d-adf7-f92ceff5fdcb"
    private const val CLIENT_ID_FALLBACK = "732aef47-9cf2-46a2-95fe-4cebb5d0d1fa"
    private const val SIGNIN_CLIENT_TYPE = "10"
    private const val CHALLENGE_METHOD = "S256"
    private const val PKCE_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    // ── cosy 会话 ──────────────────────────────────────────────────────

    private class Session(val info: String, val cosyKey: String)

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()

    private fun session(acc: Account): Session {
        sessions.keys.removeIf { it.startsWith(acc.uid + "@") && it != acc.uid + "@" + acc.accessToken }
        val key = acc.uid + "@" + acc.accessToken
        // computeIfAbsent 对同一 key 原子，避免 getOrPut 的「先查后放」让两个协程各建一份临时密钥。
        return sessions.computeIfAbsent(key) {
            val tk = QoderCosy.tempKey()
            val identity = mapOf<String, Any?>(
                "name" to acc.nickname,
                "aid" to acc.uid,
                "uid" to acc.uid,
                "yx_uid" to "",
                "organization_id" to acc.enterpriseId.substringBefore('|'),
                "organization_name" to acc.enterpriseId.substringAfter('|', ""),
                "user_type" to QoderCosy.DEFAULT_USER_TYPE,
                "security_oauth_token" to acc.accessToken,
                "refresh_token" to acc.refreshToken,
            )
            Session(QoderCosy.cosyInfo(identity, tk), QoderCosy.cosyKey(tk))
        }
    }

    private fun invalidateSession(acc: Account) {
        sessions.remove(acc.uid + "@" + acc.accessToken)
    }

    private class CosyRequest(val headers: Headers, val encodedBody: String)

    private fun cosyRequest(
        acc: Account, rawUrl: String, encodedBody: String,
        modelKey: String = "", sse: Boolean = true, accept: String = "text/event-stream",
    ): CosyRequest {
        val s = session(acc)
        val fp = QoderCosy.deviceFingerprint(acc.uid)
        val date = QoderCosy.newDate()
        val payloadB64 = QoderCosy.cosyPayload(s.info)
        val bearer = QoderCosy.sign(encodedBody, rawUrl, date, payloadB64, s.cosyKey)
        val map = QoderCosy.cosyHeaders(acc.uid, fp, s.cosyKey, date, bearer, modelKey, sse, accept)
        val b = Headers.Builder()
        map.forEach { (k, v) -> b.add(k, v) }
        return CosyRequest(b.build(), encodedBody)
    }

    private fun openApiHeaders(
        acc: Account, skipAuth: Boolean = false, extra: Map<String, String> = emptyMap(),
        ua: String = QoderCosy.SASH_UA, withMachine: Boolean = false,
    ): Headers {
        val b = Headers.Builder()
            .add("Content-Type", "application/json")
            .add("Accept", "application/json, text/plain, */*")
            .add("User-Agent", ua)
            .add("X-Request-ID", QoderCosy.openApiRequestId(acc.uid))
            .add("X-Machine-ID", QoderCosy.deviceFingerprint(acc.uid).cosyMachineId)
            .add("X-Session-ID", deriveSessionId(acc.uid))
        if (!skipAuth) b.add("Authorization", "Bearer ${acc.accessToken}")
        if (withMachine) {
            val fp = QoderCosy.deviceFingerprint(acc.uid)
            b.add("Cosy-MachineToken", fp.cosyMachineToken)
            b.add("Cosy-MachineType", fp.machineType)
        }
        extra.forEach { (k, v) -> b.add(k, v) }
        return b.build()
    }

    private fun deriveSessionId(uid: String): String =
        MessageDigest.getInstance("MD5").digest("session:$uid".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(36)

    // ── 对话 ──────────────────────────────────────────────────────────

    override suspend fun chat(account: Account, body: JSONObject): ChatResult = withContext(Dispatchers.IO) {
        val model = body.optString("model", defaultModel)
        val raw = runCatching { buildChatBody(body, model).toString() }
            .getOrElse { return@withContext ChatResult.Failed(-1, ErrorKind.ParamError, it.message ?: "构造请求体失败") }
        val encoded = runCatching { QoderCosy.qoderEncode(raw.toByteArray(Charsets.UTF_8)) }
            .getOrElse { return@withContext ChatResult.Failed(-1, ErrorKind.Unknown, it.message ?: "编码失败") }
        val url = GATEWAY + EP_CHAT
        val cr = runCatching { cosyRequest(account, url, encoded, modelKey = model, sse = true) }
            .getOrElse { return@withContext ChatResult.Failed(-1, ErrorKind.Unknown, it.message ?: "签名失败") }
        val req = Request.Builder().url(url).headers(cr.headers).post(cr.encodedBody.toRequestBody(JSON)).build()
        try {
            val resp = Http.chatClient.newCall(req).executeCancellable()
            if (resp.isSuccessful) {
                val stream = resp.body?.byteStream()
                if (stream == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(resp.code, ErrorKind.Unknown, "上游返回空响应体")
                }
                ChatResult.Streaming(
                    stream = EnvelopeSseToOpenAi(SseParser().parse(stream).iterator(), stream),
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } else {
                val text = resp.readTextCancellable()
                val code = resp.code
                val kind = classifyQoder(code, text)
                ChatResult.Failed(
                    code = code,
                    kind = kind,
                    message = briefUpstreamError(code, text, kind),
                    raw = text,
                    retryAfter = resp.header("Retry-After"),
                )
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.e("QoderCN", "对话请求失败", e)
            ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
        }
    }

    /** 错误分类：110/402 额度、10605 排队、403 签名类拒绝判限流不判凭据失效。 */
    private fun classifyQoder(httpCode: Int, text: String): ErrorKind {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val biz = when (val c = o?.opt("code") ?: o?.optJSONObject("error")?.opt("code")) {
            is Number -> c.toInt()
            is String -> c.trim().toIntOrNull() ?: -1
            else -> o?.optInt("statusCodeValue", -1) ?: -1
        }
        return when {
            biz == 110 || biz == 402 || httpCode == 402 -> ErrorKind.Quota
            // 112：实测回 403 带 pricingUrl（跳转定价页），是额度耗尽不是限流
            biz == 112 -> ErrorKind.Quota
            biz == 10605 -> ErrorKind.Queued
            biz == 401 -> ErrorKind.AuthInvalid
            biz in setOf(418, 500, 502, 503, 504) ||
                httpCode in setOf(418, 500, 502, 503, 504) -> ErrorKind.Unknown
            biz == 429 || httpCode == 429 -> ErrorKind.ModelRateLimited
            // 403：模型级（无该模型权限）交给 ErrorClassifier 判 ModelGone；其余是签名/限流类拒绝。
            (biz == 403 || httpCode == 403) && "model" !in text.lowercase() -> ErrorKind.RateLimited
            httpCode == 403 -> ErrorClassifier.classify(httpCode, text)
            httpCode == 401 -> ErrorKind.AuthInvalid
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }

    /** 把 OpenAI 请求体转成 cosy agent_chat_generation 形态并净化消息序列。 */
    private fun buildChatBody(body: JSONObject, model: String): JSONObject {
        val q = JSONObject()
        q.put("messages", sanitizeMessages(body.optJSONArray("messages") ?: JSONArray()))
        q.put("model", model)
        q.put("stream", true)
        q.put("agent_id", "agent_common")
        for (k in listOf("tools", "tool_choice", "temperature", "top_p", "stop",
            "presence_penalty", "frequency_penalty", "response_format")) {
            if (body.has(k) && body.opt(k) != null) q.put(k, body.opt(k))
        }
        val params = JSONObject()
        val maxT = if (body.has("max_tokens")) body.optInt("max_tokens") else body.optInt("max_completion_tokens")
        if (maxT > 0) params.put("max_tokens", maxT)
        val effort = body.optString("reasoning_effort").ifEmpty {
            body.optJSONObject("reasoning")?.optString("effort").orEmpty()
        }
        if (effort.isNotEmpty()) params.put("reasoning_effort", effort)
        if (params.length() > 0) q.put("parameters", params)
        return q
    }

    private fun hasCalls(m: JSONObject): Boolean = (m.optJSONArray("tool_calls")?.length() ?: 0) > 0

    private fun isBlankMsg(m: JSONObject): Boolean {
        if (hasCalls(m)) return false
        return when (val c = m.opt("content")) {
            is JSONArray -> c.length() == 0
            is String -> c.isBlank()
            else -> c == null || c == JSONObject.NULL
        }
    }

    private fun flattenTextParts(m: JSONObject): String? {
        val arr = m.optJSONArray("content") ?: return null
        if (arr.length() == 0) return null
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: return null
            if (p.optString("type") != "text") return null
            sb.append(if (p.isNull("text")) "" else p.optString("text"))
        }
        return sb.toString()
    }

    private fun normalizeToolCalls(m: JSONObject) {
        val calls = m.optJSONArray("tool_calls") ?: return
        val kept = JSONArray()
        for (j in 0 until calls.length()) {
            val tc = calls.optJSONObject(j) ?: continue
            val fn = tc.optJSONObject("function") ?: continue
            if (tc.optString("id").isEmpty() || fn.optString("name").isEmpty()) continue
            if (fn.optString("arguments").isEmpty()) fn.put("arguments", "{}")
            kept.put(tc)
        }
        if (kept.length() > 0) m.put("tool_calls", kept) else m.remove("tool_calls")
    }

    private fun mergeContent(a: JSONObject, b: JSONObject) {
        val ca = a.opt("content"); val cb = b.opt("content")
        val sa = if (ca is String) ca else ""; val sb = if (cb is String) cb else ""
        if (ca is JSONArray || cb is JSONArray) {
            val arr = JSONArray()
            fun addAll(src: JSONArray?) {
                if (src == null) return
                for (i in 0 until src.length()) src.opt(i)?.let { arr.put(it) }
            }
            if (ca is JSONArray) addAll(ca) else if (sa.isNotEmpty()) arr.put(JSONObject().put("type", "text").put("text", sa))
            if (cb is JSONArray) addAll(cb) else if (sb.isNotEmpty()) arr.put(JSONObject().put("type", "text").put("text", sb))
            a.put("content", arr)
        } else {
            a.put("content", when { sa.isEmpty() -> sb; sb.isEmpty() -> sa; else -> sa + "\n\n" + sb })
        }
    }

    /** 净化消息序列：合法角色、tool 配对、合并同角色、丢弃空消息。 */
    private fun sanitizeMessages(src: JSONArray): JSONArray {
        val norm = ArrayList<JSONObject>(src.length())
        for (i in 0 until src.length()) {
            val raw = src.optJSONObject(i) ?: continue
            val m = runCatching { JSONObject(raw.toString()) }.getOrNull() ?: continue
            var role = m.optString("role").trim().lowercase()
            if (role == "developer") role = "system"
            if (role != "system" && role != "user" && role != "assistant" && role != "tool") continue
            m.put("role", role)
            if (!m.has("content") || m.isNull("content")) m.put("content", "")
            flattenTextParts(m)?.let { m.put("content", it) }
            if (role == "assistant") normalizeToolCalls(m)
            if (role != "tool" && isBlankMsg(m)) continue
            norm.add(m)
        }
        val declared = HashSet<String>()
        val answered = HashSet<String>()
        val paired = ArrayList<JSONObject>(norm.size)
        for (m in norm) {
            when (m.optString("role")) {
                "assistant" -> {
                    paired.add(m)
                    val calls = m.optJSONArray("tool_calls") ?: continue
                    for (j in 0 until calls.length()) {
                        val id = calls.optJSONObject(j)?.optString("id").orEmpty()
                        if (id.isNotEmpty()) declared.add(id)
                    }
                }
                "tool" -> {
                    val cid = m.optString("tool_call_id")
                    if (cid.isEmpty() || !declared.contains(cid) || answered.contains(cid)) continue
                    answered.add(cid); paired.add(m)
                }
                else -> paired.add(m)
            }
        }
        val pruned = ArrayList<JSONObject>(paired.size)
        for (m in paired) {
            if (m.optString("role") == "assistant") {
                val calls = m.optJSONArray("tool_calls")
                if (calls != null && calls.length() > 0) {
                    val live = JSONArray()
                    for (j in 0 until calls.length()) {
                        val tc = calls.optJSONObject(j) ?: continue
                        if (answered.contains(tc.optString("id"))) live.put(tc)
                    }
                    if (live.length() > 0) m.put("tool_calls", live) else m.remove("tool_calls")
                }
                if (isBlankMsg(m)) continue
            }
            pruned.add(m)
        }
        val merged = ArrayList<JSONObject>(pruned.size)
        for (m in pruned) {
            val role = m.optString("role")
            val prev = merged.lastOrNull()
            if (prev != null && prev.optString("role") == role &&
                (role == "system" || role == "user" || role == "assistant") &&
                !hasCalls(prev) && !hasCalls(m)
            ) {
                mergeContent(prev, m); continue
            }
            merged.add(m)
        }
        val out = JSONArray()
        for (m in merged) out.put(m)
        return out
    }

    private fun briefUpstreamError(httpStatus: Int, raw: String): String =
        briefError(httpStatus, raw, ErrorClassifier.classify(httpStatus, raw))

    /** 对话失败文案：渠道名 + HTTP 码 + 业务码，后半句按 ErrorKind 给用户能理解的原因。 */
    private fun briefUpstreamError(httpStatus: Int, raw: String, kind: ErrorKind): String =
        briefError(httpStatus, raw, kind)

    // ── 工具函数 ──────────────────────────────────────────────────────

    private fun briefError(httpStatus: Int, raw: String, kind: ErrorKind): String {
        val head = "Qoder 渠道返回 $httpStatus"
        val o = runCatching { JSONObject(raw) }.getOrNull()
            ?: return "$head：${kind.toDisplayText()}"
        val err = o.optJSONObject("error")
        fun first(vararg keys: String): String {
            for (k in keys) {
                val v = o.opt(k)?.toString()?.trim().orEmpty()
                if (v.isNotEmpty() && v != "null") return v
                val n = err?.opt(k)?.toString()?.trim().orEmpty()
                if (n.isNotEmpty() && n != "null") return n
            }
            return ""
        }
        val code = first("code", "error_code", "errCode")
        val msg = first("message", "msg", "error_msg", "detail").replace(Regex("\\s+"), " ")
        val parts = mutableListOf<String>()
        if (code.isNotEmpty()) parts.add("code=$code")
        if (msg.isNotEmpty()) RLog.w("QoderCN", "对话失败 HTTP $httpStatus code=$code msg=${msg.take(120).redactForDisplay()}")
        val reason = when (kind) {
            ErrorKind.Queued -> "排队中，稍后重试"
            ErrorKind.RateLimited, ErrorKind.ModelRateLimited -> "请求过于频繁，稍后重试"
            ErrorKind.Quota -> "额度用尽"
            ErrorKind.AuthInvalid -> "凭据失效，请重新登录"
            ErrorKind.PolicyBlocked -> "账号被限制"
            ErrorKind.ClientFingerprint -> "客户端指纹被拒"
            ErrorKind.ModelGone -> "模型不可用"
            ErrorKind.ParamError -> "请求参数有误"
            ErrorKind.Unknown -> "上游临时故障，稍后重试"
        }
        val codePart = if (code.isNotEmpty()) "（code=$code）" else ""
        return "$head$codePart：$reason"
    }

    /** 把 cosy 信封 SSE（statusCodeValue + body 内嵌 OpenAI chunk）逐帧转成 OpenAI SSE。 */
    private class EnvelopeSseToOpenAi(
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
                if (finished) return -1
                val next = nextFrame() ?: return -1
                buf = next; pos = 0
            }
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        /** 关闭转换流时同时关闭上游网络流；之后的 read() 一律返回 -1。 */
        override fun close() {
            finished = true
            runCatching { source.close() }
            super.close()
        }

        /** 上游断流：下游收到一帧明确的错误 chunk，而不是干净的 EOF。 */
        private fun errorFrame(message: String): ByteArray {
            val o = JSONObject()
                .put("id", "chatcmpl-qodercn-" + TimeSource.millis())
                .put("object", "chat.completion.chunk")
                .put("created", TimeSource.millis() / 1000)
                .put("model", "")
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
                val e = try {
                    if (!events.hasNext()) return null
                    events.next()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Sequence 迭代器会把底层 IOException 包成 RuntimeException 一并冒出。
                    RLog.e("QoderCN", "上游断流", e)
                    finished = true
                    runCatching { source.close() }
                    return errorFrame("上游断流")
                }
                if (e.isDone) {
                    finished = true
                    return "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
                }
                val text = transform(e.data) ?: continue
                if (text == "[DONE]") {
                    finished = true
                    return "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
                }
                return "data: $text\n\n".toByteArray(Charsets.UTF_8)
            }
            return null
        }

        private fun transform(data: String): String? {
            val t = data.trim()
            if (t.isEmpty()) return null
            if (t == "[DONE]") return t
            val outer = runCatching { JSONObject(t) }.getOrElse { return null }
            val status = when (val v = outer.opt("statusCodeValue")) {
                is Number -> v.toInt()
                is String -> v.toIntOrNull() ?: 502
                null -> 200
                else -> 502
            }
            if (status != 200) {
                val detail = outer.optString("body").ifEmpty { t }
                return errorPayload(status, detail)
            }
            val inner = outer.optString("body")
            if (inner.isEmpty()) return null
            if (inner == "[DONE]") return inner
            if (inner == "null") return null
            val io = runCatching { JSONObject(inner) }.getOrElse { return null }
            if (io.length() == 0) return null
            if (io.optJSONObject("error") != null ||
                (io.has("code") && io.optJSONArray("choices") == null)
            ) return errorPayload(status, inner)
            io.optJSONArray("choices")?.let { choices ->
                for (i in 0 until choices.length()) {
                    val d = choices.optJSONObject(i)?.optJSONObject("delta") ?: continue
                    for (k in listOf("extra_fields", "refusal", "reasoning_content")) {
                        val v = d.opt(k)
                        if (v == null || v == "" || v == false || v == JSONObject.NULL) d.remove(k)
                    }
                    val calls = d.optJSONArray("tool_calls")
                    if (calls != null && calls.length() == 0) d.remove("tool_calls")
                }
            }
            return io.toString()
        }

        private fun errorPayload(status: Int, detail: String): String {
            val root = runCatching { JSONObject(detail) }.getOrNull()
            val nested = root?.optJSONObject("error")
            val rawCode = nested?.opt("code") ?: root?.opt("code")
            val bizCode = when (rawCode) {
                is Number -> rawCode.toInt()
                is String -> rawCode.trim().toIntOrNull() ?: -1
                else -> root?.optInt("statusCodeValue", -1) ?: -1
            }
            val code = if (bizCode >= 0) bizCode else status
            val type = when (code) {
                110, 402 -> "insufficient_quota"
                10605 -> "queued"
                429 -> "model_concurrency_limit_exceeded"
                401 -> "authentication_error"
                403 -> "rate_limit_error"
                else -> "qoder_upstream_error"
            }
            return JSONObject().put("error", JSONObject()
                .put("message", QoderCNChannel.briefError(status, detail, ErrorClassifier.classify(status, detail)))
                .put("type", type)
                .put("code", code)).toString()
        }
    }

    // ── 模型表 ─────────────────────────────────────────────────────────

    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val url = GATEWAY + EP_MODELS
        val signBody = QoderCosy.qoderEncode(ByteArray(0))
        val cr = runCatching { cosyRequest(account, url, signBody, sse = false, accept = "application/json") }
            .getOrElse {
                ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS, "签名失败：${it.message}")
                return@withContext emptyList()
            }
        val req = Request.Builder().url(url).headers(cr.headers).get().build()
        try {
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS, "HTTP ${resp.code}")
                    return@withContext emptyList()
                }
                val root = JSONObject(resp.body?.string().orEmpty())
                val chat = root.optJSONArray("chat") ?: return@withContext emptyList()
                val out = mutableListOf<JSONObject>()
                for (i in 0 until chat.length()) {
                    val m = chat.optJSONObject(i) ?: continue
                    val key = m.optString("key")
                    if (key.isEmpty()) continue
                    val o = JSONObject().put("id", key).put("name", m.optString("display_name", key))
                    if (m.opt("price_factor") is Number) {
                        o.put("credits", "x" + m.optDouble("price_factor").toString().removeSuffix(".0"))
                    }
                    if (m.optBoolean("is_free", false)) o.put("free", true)
                    m.optInt("max_input_tokens", 0).takeIf { it > 0 }?.let { o.put("max_input_tokens", it) }
                    m.optInt("max_output_tokens", 0).takeIf { it > 0 }?.let { o.put("max_output_tokens", it) }
                    if (m.optBoolean("is_vl", false)) o.put("supports_images", true)
                    if (m.optBoolean("is_reasoning", false)) o.put("supports_reasoning", true)
                    if (m.opt("supportsToolCall") == true) o.put("supports_tools", true)
                    out.add(o)
                }
                if (out.isNotEmpty()) {
                    ModelCatalog.put(ModelCatalog.beginFetch(id), out)
                    ChannelErrors.clearFor(id, account.uid, ChannelErrors.MODELS)
                }
                out.map { it.optString("id") }
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS, e.message ?: "模型列表解析失败")
            emptyList()
        }
    }

    // ── 登录（PKCE 设备轮询）─────────────────────────────────────────────

    private class LoginFlow(val verifier: String, val nonce: String, val machineId: String, val clientId: String)

    @Volatile private var pendingFlow: LoginFlow? = null

    private fun pkcePair(): Pair<String, String> {
        val bytes = ByteArray(64)
        java.security.SecureRandom().nextBytes(bytes)
        val verifier = bytes.joinToString("") { PKCE_ALPHABET[(it.toInt() and 0xFF) % PKCE_ALPHABET.length].toString() }
        val sha = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = android.util.Base64.encodeToString(
            sha, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        return verifier to challenge
    }

    override suspend fun start(): OAuthStart = withContext(Dispatchers.IO) {
        val (verifier, challenge) = pkcePair()
        val nonce = java.util.UUID.randomUUID().toString()
        val machineId = QoderCosy.loginMachineId()
        pendingFlow = LoginFlow(verifier, nonce, machineId, CLIENT_ID_PRIMARY)
        val query = listOf(
            "challenge" to challenge,
            "challenge_method" to CHALLENGE_METHOD,
            "nonce" to nonce,
            "client_id" to CLIENT_ID_PRIMARY,
            "machine_id" to machineId,
        ).joinToString("&") { (k, v) -> "$k=${java.net.URLEncoder.encode(v, "UTF-8")}" }
        OAuthStart(
            authUrl = "$WEBSITE$EP_SELECT_ACCOUNTS?$query",
            callbackPrefix = "",
            waitForCallback = false,
        )
    }

    override suspend fun complete(payload: String?): Account? = withContext(Dispatchers.IO) {
        val flow = pendingFlow ?: error("登录态丢失，请重新发起")
        // 连续 IOException 计数：网络断了不能无限当 Pending 等到超时。
        var ioStreak = 0
        val deadline = TimeSource.millis() + 300_000L
        var clientId = flow.clientId
        var triedFallback = false
        while (TimeSource.millis() < deadline) {
            when (val r = pollOnce(flow.nonce, flow.verifier, clientId, flow.machineId)) {
                is Poll.Ok -> {
                    // 只清理本次会话的 flow；期间若有新 start()，不动新会话。
                    if (pendingFlow === flow) pendingFlow = null
                    return@withContext r.account
                }
                is Poll.Pending -> ioStreak = 0
                is Poll.Fail -> {
                    ioStreak = 0
                    if (!triedFallback && r.message.contains("client", ignoreCase = true)) {
                        triedFallback = true; clientId = CLIENT_ID_FALLBACK; continue
                    }
                    error(r.message)
                }
                is Poll.IoError -> {
                    ioStreak++
                    if (ioStreak >= 3) error("网络错误")
                }
            }
            delay(5000L)
        }
        error("授权超时，请重试")
    }

    private sealed class Poll {
        data class Ok(val account: Account) : Poll()
        data object Pending : Poll()
        data class Fail(val message: String) : Poll()
        /** 网络层异常（DNS / 连接 / 读失败），与「上游说还没授权」的 Pending 区分。 */
        data object IoError : Poll()
    }

    private suspend fun pollOnce(nonce: String, verifier: String, clientId: String, machineId: String): Poll {
        val url = "$OPENAPI$EP_DEVICE_POLL?nonce=${enc(nonce)}&verifier=${enc(verifier)}" +
            "&challenge_method=$CHALLENGE_METHOD"
        val req = Request.Builder().url(url)
            .headers(Headers.Builder().add("Accept", "application/json").add("User-Agent", QoderCosy.CLIENT_UA).build())
            .get().build()
        return try {
            Http.client.newCall(req).executeCancellable().use { resp ->
                if (resp.code == 202 || resp.code == 404) return Poll.Pending
                // 只有 400 / 401 才可能是 clientId 不被接受；其它非 2xx 按普通失败报，不触发 clientId 回退。
                if (resp.code == 400 || resp.code == 401) {
                    return Poll.Fail("clientId 轮询失败 HTTP ${resp.code}")
                }
                if (!resp.isSuccessful) return Poll.Fail("轮询失败 HTTP ${resp.code}")
                val root = JSONObject(resp.body?.string().orEmpty())
                val token = root.optString("token").ifEmpty { root.optString("device_token") }
                    .ifEmpty { root.optString("access_token") }
                if (token.isEmpty()) return Poll.Pending
                val refresh = root.optString("refresh_token").ifEmpty { root.optString("refreshToken") }
                val expiresAtMs = expiryMsOf(root.opt("expires_at") ?: root.opt("expiresAt"))
                val pollUserId = root.optString("user_id").ifEmpty { root.optString("userId") }
                val provisionalUid = pollUserId.ifEmpty { token.take(16) }
                val provisional = Account(
                    uid = provisionalUid, provider = id,
                    nickname = root.optString("user_name").ifEmpty { root.optString("userName") }.ifEmpty { "Qoder" },
                    accessToken = token, refreshToken = refresh, expiresAtMs = expiresAtMs,
                )
                val info = fetchUserinfo(provisional)
                // 实测 userinfo 返回 id / name / username；user_id / user_name 不存在，
                // 读旧字段名会恒空，uid 只能退到 token 前 16 位（不是稳定标识）。
                val infoUserId = (info?.optString("id")?.takeIf { it.isNotEmpty() }
                    ?: info?.optString("user_id")?.takeIf { it.isNotEmpty() }
                    ?: info?.optString("userId")?.takeIf { it.isNotEmpty() }).orEmpty()
                val uid = infoUserId.ifEmpty { provisional.uid }.ifEmpty { token.take(16) }
                val nick = (info?.optString("name")?.takeIf { it.isNotEmpty() }
                    ?: info?.optString("user_name")?.takeIf { it.isNotEmpty() }
                    ?: info?.optString("userName")?.takeIf { it.isNotEmpty() }).orEmpty()
                    .ifEmpty { provisional.nickname }
                val orgId = info?.optString("organization_id").orEmpty()
                val orgName = info?.optString("organization_name").orEmpty()
                Poll.Ok(Account(
                    uid = uid, provider = id, nickname = nick,
                    accessToken = token, refreshToken = refresh, expiresAtMs = expiresAtMs,
                    issuedAtMs = TimeSource.millis(),
                    enterpriseId = if (orgId.isNotEmpty() || orgName.isNotEmpty()) "$orgId|$orgName" else "",
                    extra = JSONObject()
                        .put("login_via", "device_code")
                        .put("machine_id", machineId)
                        .put("user_id", infoUserId.ifEmpty { pollUserId })
                        .put("organization_id", orgId)
                        .put("organization_name", orgName)
                        .apply { putQoderUserInfo(info) },
                ))
            }
        } catch (e: CancellationException) { throw e } catch (e: java.io.IOException) {
            Poll.IoError
        } catch (e: Exception) {
            Poll.Fail(e.message ?: "网络错误")
        }
    }

    private fun enc(v: String): String = java.net.URLEncoder.encode(v, "UTF-8")

    private fun fetchUserinfo(acc: Account): JSONObject? = runCatching {
        val req = Request.Builder().url(OPENAPI + EP_USERINFO).headers(openApiHeaders(acc)).get().build()
        Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            JSONObject(resp.body?.string().orEmpty())
        }
    }.getOrNull()

    /**
     * 把 userinfo 的补充字段落进 extra。
     *
     * 实测返回 16 个字段：id / name / username / avatar / source / current_sign_in_at /
     * created_at / register_ip / organization_id / organization_name /
     * is_privacy_policy_modifiable / is_highest_tier / third_party_identities / security_mobile。
     * security_mobile 是明文手机号，只存脱敏形式。
     */
    private fun JSONObject.putQoderUserInfo(info: JSONObject?) {
        if (info == null) return
        info.optString("username").takeIf { it.isNotEmpty() }?.let { put("username", it) }
        info.optString("avatar").takeIf { it.isNotEmpty() }?.let { put("avatar_url", it) }
        info.optString("source").takeIf { it.isNotEmpty() }?.let { put("login_source", it) }
        info.optString("created_at").takeIf { it.isNotEmpty() }?.let { put("created_at", it) }
        info.optString("register_ip").takeIf { it.isNotEmpty() }?.let { put("register_ip", it) }
        if (info.optBoolean("is_highest_tier", false)) put("is_highest_tier", true)
        // current_sign_in_at 是 {seconds, nanos} 结构，取秒
        info.optJSONObject("current_sign_in_at")?.optLong("seconds", 0L)
            ?.takeIf { it > 0 }?.let { put("last_sign_in_ms", it * 1000L) }
        // 第三方身份：只留 provider 与 open_id 的后 4 位，避免存完整标识
        info.optJSONArray("third_party_identities")?.let { arr ->
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val provider = it.optString("provider")
                if (provider.isEmpty()) continue
                out.put(JSONObject().put("provider", provider)
                    .put("open_id_tail", it.optString("open_id").takeLast(4)))
            }
            if (out.length() > 0) put("third_party_identities", out)
        }
        // 明文手机号脱敏后存：上游给了 18632777163，只留前 3 后 4
        info.optString("security_mobile").takeIf { it.length >= 11 }
            ?.let { put("mobile_masked", it.take(3) + "****" + it.takeLast(4)) }
    }

    private fun expiryMsOf(v: Any?): Long {
        when (v) {
            null, JSONObject.NULL -> return 0L
            is Number -> {
                val d = v.toDouble()
                if (d <= 0) return 0L
                return if (d < 1e12) (d * 1000).toLong() else d.toLong()
            }
            is String -> {
                val t = v.trim()
                if (t.isEmpty()) return 0L
                t.toLongOrNull()?.let { if (it <= 0) return 0L; return if (it < 1e12) it * 1000 else it }
                runCatching { java.time.Instant.parse(t).toEpochMilli() }.onSuccess { return it }
                runCatching { java.time.OffsetDateTime.parse(t).toInstant().toEpochMilli() }.onSuccess { return it }
                return 0L
            }
        }
        return 0L
    }

    // ── 续期 ──────────────────────────────────────────────────────────

    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        if (account.refreshToken.isEmpty()) {
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.REFRESH, "本机没有续期凭据，请重新登录")
            return@withContext null
        }
        val body = JSONObject().put("refresh_token", account.refreshToken)
        val req = Request.Builder().url(OPENAPI + EP_DEVICE_REFRESH)
            .headers(openApiHeaders(account, skipAuth = true, ua = QoderCosy.REFRESH_UA))
            .post(body.toString().toRequestBody(JSON)).build()
        val resp = try {
            Http.client.newCall(req).executeCancellable()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw RefreshFailure.Network(e.message ?: "续期网络错误")
        }
        resp.use {
            // 裸 403 是接入层限流/拦截，判作废会把好账号标死；响应体带明确作废语义才认。
            if (!it.isSuccessful) {
                val body = runCatching { it.body?.string().orEmpty() }.getOrDefault("")
                val verdict = com.ribbon.gateway.channel.RefreshVerdict.of(it.code, body)
                if (verdict == com.ribbon.gateway.channel.RefreshVerdict.Verdict.EXPIRED) {
                    throw RefreshFailure.TokenExpired("续期凭据已失效，请重新登录")
                }
                RLog.w("QoderCN", "续期失败 HTTP ${it.code}: ${body.take(120).redactForDisplay()}")
                throw RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
            }
            val root = JSONObject(it.body?.string().orEmpty())
            val token = root.optString("token").ifEmpty { root.optString("access_token") }
                .ifEmpty { root.optString("device_token") }
            if (token.isEmpty()) {
                RLog.w("QoderCN", "续期响应缺少 token")
                throw RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
            }
            val refresh = root.optString("refresh_token").ifEmpty { root.optString("refreshToken") }
                .ifEmpty { account.refreshToken }
            val expMs = expiryMsOf(root.opt("expires_at") ?: root.opt("expiresAt"))
            val rtExpMs = expiryMsOf(root.opt("refresh_token_expires_at"))
            invalidateSession(account)
            account.copy(
                accessToken = token, refreshToken = refresh,
                expiresAtMs = if (expMs > 0) expMs else account.expiresAtMs,
                refreshExpiresAtMs = if (rtExpMs > 0) rtExpMs else account.refreshExpiresAtMs,
                issuedAtMs = TimeSource.millis(),
                authInvalid = false,
            )
        }
    }

    // ── 额度 ──────────────────────────────────────────────────────────

    override suspend fun credits(account: Account): CreditsResult = withContext<CreditsResult>(Dispatchers.IO) {
        val req = Request.Builder().url(OPENAPI + EP_QUOTA).headers(openApiHeaders(account)).get().build()
        try {
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val code = resp.code
                    ChannelErrors.reportFor(id, account.uid, ChannelErrors.CREDITS, "HTTP $code")
                    // 401 = 凭据失效；403 在对话路径是策略拦截，这里同样不标失效
                    return@withContext if (code == 401) {
                        CreditsResult.Failed(ErrorKind.AuthInvalid, "HTTP $code")
                    } else {
                        CreditsResult.Failed(ErrorKind.Unknown, "HTTP $code")
                    }
                }
                val root = JSONObject(resp.body?.string().orEmpty())
                val data = root.optJSONObject("data") ?: root
                // 企业账号不计积分：返回 -1 表示「不适用」，不当作失败常驻红标。
                if (data.optString("displayMode") == "enterprise") {
                    ChannelErrors.clearFor(id, account.uid, ChannelErrors.CREDITS)
                    return@withContext CreditsResult.Ok(Credits(total = -1.0, unit = "积分"))
                }
                var cycle = 0.0
                val pkgs = mutableListOf<CreditPackage>()
                for ((key, label) in listOf("userQuota" to "基础额度", "addOnQuota" to "赠送额度")) {
                    val q = data.optJSONObject(key) ?: continue
                    val remain = looseAmount(q.opt("remaining")) ?: looseAmount(q.opt("available")) ?: continue
                    cycle += remain
                    pkgs.add(CreditPackage(label, remain, looseAmount(q.opt("total")) ?: remain,
                        looseAmount(q.opt("used")) ?: 0.0, "积分"))
                }
                data.optJSONArray("dedicatedResourcePackages")?.let { packs ->
                    for (i in 0 until packs.length()) {
                        val p = packs.optJSONObject(i) ?: continue
                        val name = p.optString("name")
                        val remain = looseAmount(p.opt("remaining"))
                        if (name.isEmpty() || remain == null) continue
                        cycle += remain
                        pkgs.add(CreditPackage(name, remain, looseAmount(p.opt("total")) ?: remain,
                            looseAmount(p.opt("used")) ?: 0.0, "积分"))
                    }
                }
                if (pkgs.isEmpty()) return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
                ChannelErrors.clearFor(id, account.uid, ChannelErrors.CREDITS)
                CreditsResult.Ok(Credits(total = cycle, unit = "积分", packages = pkgs))
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.CREDITS, e.message ?: "额度查询失败")
            CreditsResult.Failed(ErrorKind.Unknown, "额度查询异常")
        }
    }

    private fun looseAmount(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> v.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    // ── 签到（活动灰度）──────────────────────────────────────────────────

    private fun fetchCampaigns(acc: Account): JSONObject? {
        val req = Request.Builder().url(OPENAPI + EP_CAMPAIGNS)
            .headers(openApiHeaders(acc, extra = mapOf("cosy-clienttype" to SIGNIN_CLIENT_TYPE), withMachine = true))
            .get().build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    ChannelErrors.reportFor(id, acc.uid, ChannelErrors.CHECKIN, "HTTP ${resp.code} ${text.take(120)}")
                    return null
                }
                val root = JSONObject(text)
                ChannelErrors.clearFor(id, acc.uid, ChannelErrors.CHECKIN)
                root
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            ChannelErrors.reportFor(id, acc.uid, ChannelErrors.CHECKIN, e.message ?: "网络错误")
            null
        }
    }

    /**
     * 只读签到状态：GET campaigns 判积分活动是否已领，不 POST claim。
     *
     * 只认「窗口内 + benefit.kind == CREDITS」的活动：兑换码/展示位领没领都与积分签到无关，
     * 把它们算成「今日已签」会让批量签到跳过还没领积分的账号。判定见 [QoderCampaign]。
     */
    override suspend fun checkinStatus(account: Account): com.ribbon.gateway.store.CheckinStatus? =
        withContext(Dispatchers.IO) {
            val root = fetchCampaigns(account) ?: return@withContext null
            val now = TimeSource.millis()
            val nowSec = now / 1000
            if (!QoderCampaign.hasCreditsCampaign(root, nowSec)) {
                return@withContext com.ribbon.gateway.store.CheckinStatus(
                    active = false, todayCheckedIn = false, atMs = now)
            }
            com.ribbon.gateway.store.CheckinStatus(
                active = true,
                todayCheckedIn = QoderCampaign.claimedCredits(root, nowSec),
                atMs = now)
        }

    override suspend fun checkin(account: Account): CheckinResult = withContext(Dispatchers.IO) {
        val root = fetchCampaigns(account)
            ?: return@withContext CheckinResult.Failed(
                "签到状态获取失败：" + (ChannelErrors.lastFor(id, account.uid, ChannelErrors.CHECKIN) ?: "网络错误"))
        if (QoderCampaign.arrayOf(root) == null) {
            return@withContext CheckinResult.Failed("签到状态获取失败：响应缺少 campaigns 数组")
        }
        val nowSec = TimeSource.millis() / 1000
        // 只领积分活动：展示位/兑换码领取后上游不发积分，界面却会报「领到 0 积分」。
        val campaign = QoderCampaign.claimableCredits(root, nowSec).firstOrNull()
        if (campaign == null) {
            return@withContext when {
                QoderCampaign.claimedCredits(root, nowSec) -> CheckinResult.AlreadyClaimed
                !QoderCampaign.hasCreditsCampaign(root, nowSec) ->
                    CheckinResult.NotEligible("当前没有可领取的积分活动")
                else -> {
                    val reason = QoderCampaign.blockedReason(root, nowSec)
                    if (reason.isNotEmpty()) CheckinResult.NotEligible("当前签到不可领取（$reason）")
                    else CheckinResult.NotEligible("本期积分活动不可领取")
                }
            }
        }
        val cid = campaign.optString("campaignId").ifEmpty { campaign.optString("id") }
        if (cid.isEmpty()) return@withContext CheckinResult.Failed("活动缺少 campaignId")
        val req = Request.Builder().url(OPENAPI + EP_CAMPAIGN_CLAIM.format(cid))
            .headers(openApiHeaders(account, extra = mapOf("cosy-clienttype" to SIGNIN_CLIENT_TYPE), withMachine = true))
            .post(JSONObject().toString().toRequestBody(JSON)).build()
        try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    ChannelErrors.reportFor(id, account.uid, ChannelErrors.CHECKIN, "领取 HTTP ${resp.code} ${text.take(120)}")
                    return@withContext CheckinResult.Failed("领取失败：HTTP ${resp.code}")
                }
                val d = JSONObject(text)
                val status = d.optString("status")
                // 只有 CREDITS 权益才给数；上游没回积分数时不去读 credit / rewardCredits 之类
                // 不存在的字段兜底出一个假的「0 积分」。
                val reward = QoderCampaign.rewardOf(d)
                val result = when {
                    d.optBoolean("replayed", false) -> CheckinResult.AlreadyClaimed
                    status == "BLOCKED" && d.optString("failureCode") == QoderCampaign.FAILURE_SAME_PERSON ->
                        CheckinResult.AlreadyClaimed
                    status == "BLOCKED" -> CheckinResult.Failed("领取被拒（${d.optString("failureCode", "BLOCKED")}）")
                    reward != null -> CheckinResult.Claimed(reward, "积分")
                    // 0 = 上游没告知具体数值（CheckinResult.Claimed 的约定），单位留空不写「积分」。
                    else -> CheckinResult.Claimed(0.0, "")
                }
                ChannelErrors.clearFor(id, account.uid, ChannelErrors.CHECKIN)
                result
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.CHECKIN, "领取 ${e.message ?: "网络错误"}")
            CheckinResult.Failed("领取失败：${e.message ?: "网络错误"}")
        }
    }
}
