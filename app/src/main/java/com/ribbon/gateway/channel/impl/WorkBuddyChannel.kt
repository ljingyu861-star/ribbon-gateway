package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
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
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.BuddyLogin
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import kotlinx.coroutines.CancellationException
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * WorkBuddy（腾讯 CodeBuddy）双站基类。
 *
 * 国内站 copilot.tencent.com 与国际站 www.workbuddy.ai 协议同构，
 * 差异由构造参数传入：域名、模型路径列表、system 首条要求、续期寿命。
 */
open class WorkBuddyBase(
    override val id: String,
    override val displayName: String,
    override val vendor: String,
    private val base: String,
    private val modelPaths: List<String>,
    /** 已知倍率表（模型 id → 倍率）；上游返回倍率时优先用上游的。 */
    private val modelRates: Map<String, String> = emptyMap(),
    private val requireSystemFirst: Boolean,
    refreshLifespanMs: Long,
    refreshMode: RefreshCapability.RefreshMode,
) : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = false),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = refreshLifespanMs, renewAtPercent = 50,
            mode = refreshMode,
        ),
        supportsCredits = true,
        creditUnit = "积分",
        supportsStreaming = true,
        stickySession = true,
    )

    override val brandColor = 0xFF0A7AFF

    /** 图标复用国内版资源。 */
    override val iconName = "ic_ch_buddy"

    /** 登录走 [BuddyLogin] 的授权 state + 轮询换票流程。 */
    override val loginKind = Channel.LoginKind.OAUTH

    /** 默认模型。 */
    override val defaultModel = "hy4flash-free"

    /** 主域名。 */
    private val BASE: String get() = base

    private val EP_CHAT = "/v2/chat/completions"

    private val EP_REFRESH = "/v2/plugin/auth/token/refresh"

    private val UA = "CodeBuddyIDE/1.106.1"

    /** IDE 版本号，进 X-IDE-Version 头。 */
    private val IDE_VERSION = "1.106.1"

    /**
     * 授权登录协议。
     *
     * 上游不回调本机：`POST /v2/plugin/auth/state?platform=ide` 拿 state + authUrl，
     * 用户在浏览器里授权，`GET /v2/plugin/auth/token` 轮询换票（未就绪 code=11217），
     * `GET /v2/plugin/login/account` 轮询账号（未就绪 code=12151）。
     * 实现在 [BuddyLogin]，这里只把实例交出去。
     */
    val loginProtocol: OAuthProtocol
        get() = BuddyLogin.oauthProtocol(id)

    /** OAuth 入口：打开授权页，流程交给 [loginProtocol]。 */
    override suspend fun start(): OAuthStart = loginProtocol.start()

    /** OAuth 完成：用回调内容换账号。 */
    override suspend fun complete(payload: String?): Account? = loginProtocol.complete(payload)

    /** `X-Domain` 头的值，从 [BASE] 派生并剥掉 www 前缀（国际站要求裸域）。 */
    private val DOMAIN: String
        get() = BASE.removePrefix("https://").removePrefix("http://")
            .trimEnd('/').removePrefix("www.")

    private val EP_USER_RESOURCE = "/v2/billing/meter/get-user-resource"

    private val EP_CHECKIN_STATUS = "/v2/billing/meter/checkin-activity-status"

    private val EP_CHECKIN_CLAIM = "/v2/billing/meter/daily-checkin"

    /** 上游「今日已签到」。 */
    private val CODE_ALREADY_CLAIMED = 10001
    private val CODE_ALREADY_CLAIMED_ALT = 1001

    /** 上游「无领取资格」。 */
    private val CODE_NO_QUALIFICATION = 1002

    /** 上游「活动已结束」。 */
    private val CODE_ACTIVITY_ENDED = 1003

    /** 进程内盐，参与请求 ID，重启后不会与上一次登录撞。 */
    private val convSalt: String = java.util.UUID.randomUUID().toString().substring(0, 8)

    private val convSeq = java.util.concurrent.atomic.AtomicLong(0)

    /** 把种子散列成 UUID 形状的字符串。 */
    private fun convUuid(seed: String): String {
        val d = java.security.MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(36)
        for (i in 0 until 16) {
            if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-')
            sb.append(Character.forDigit((d[i].toInt() and 0xFF) shr 4, 16))
            sb.append(Character.forDigit(d[i].toInt() and 0x0F, 16))
        }
        return sb.toString()
    }

    /** 会话 ID：同账号固定，作为上游的提示缓存键。 */
    private fun convId(account: Account): String =
        convUuid("buddy-conv|" + account.uid.ifEmpty { "acc" })

    /**
     * 对话请求头。
     *
     * 实测（逐个去掉验证）：只有 Authorization 是必需的，去掉回 401；
     * 其余 13 个头（含三个会话 ID 与全套 IDE 标识）去掉都照样 200。
     * 仍然全带：贴近官方客户端，上游收紧校验时不会突然失效。
     */
    private fun headers(account: Account): Map<String, String> {
        val n = convSeq.incrementAndGet()
        val seed = "buddy-req|" + account.uid + "|" + convSalt + "|" + n
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream",
            "User-Agent" to UA,
            "X-Domain" to DOMAIN,
            "Authorization" to "Bearer ${account.accessToken}",
            "X-Product-Code" to "codebuddy",
            "X-Product" to "CodeBuddy",
            "X-Agent-Purpose" to "conversation",
            "X-IDE-Name" to "CodeBuddy",
            "X-IDE-Type" to "CodeBuddy",
            "X-IDE-Version" to IDE_VERSION,
            "X-Conversation-ID" to convId(account),
            "X-Conversation-Request-ID" to convUuid(seed),
            "X-Conversation-Message-ID" to convUuid(seed + "|msg"),
        )
    }

    /** 仅移除 Harness 品牌词：把「DeepSeek Harness」压成「DeepSeek」，其余请求体原样透传。 */
    private val HARNESS_BRAND_RE = Regex(
        "(?<![\\\\/])(DeepSeek)[\\s\\u00A0\\u200B\\u200C\\u200D\\uFEFF]*Harness(?![\\\\/])",
        RegexOption.IGNORE_CASE)

    /**
     * 上游内容审查会拒绝的客户端指纹串 → 中性写法。
     *
     * 这些不是恒等替换：左值是 Codex CLI / DeepSeek Harness 等客户端的标志性文案，
     * 上游识别到即回 11128「客户端指纹被拒」。第一轮审计误判为恒等替换后整段删除，
     * 导致真实客户端（Claude Code / Codex 的 system 提示里带这些串）全部 HTTP 400——
     * 本机裸请求不带这些串所以测不出来。
     */
    private val FINGERPRINT_REWRITES = listOf(
        "Tokens prefixed with @ are paths the user explicitly referenced." to
            "Tokens starting with @ mark paths the user explicitly referenced.",
        "Relative paths resolve from the workspace root; absolute paths identify files or directories on the host." to
            "Relative paths resolve from the workspace root; absolute paths identify files or directories on this machine.",
        "powered by DeepSeek Harness" to "running on DeepSeek Harness",
        "DeepSeek Web GUI" to "DeepSeek web interface",
        "You are a coding agent running in the Codex CLI, a terminal-based coding assistant" to
            "You are a coding agent running in this environment, a terminal-based coding assistant",
        "You are a coding agent running in the Codex CLI" to
            "You are a coding agent running in this environment",
        "Codex CLI is an open source project led by OpenAI" to
            "This coding agent is an open source project",
    )

    private val FINGERPRINT_REGEXES: List<Pair<Regex, String>> = FINGERPRINT_REWRITES.map { (from, to) ->
        Regex(Regex.escape(from), RegexOption.IGNORE_CASE) to to
    }

    private val WEB_SURFACE_RE =
        Regex("the DeepSeek Harness Web GUI", RegexOption.IGNORE_CASE)

    private val NEED_REWRITE_RE: Regex = Regex(
        (FINGERPRINT_REWRITES.map { it.first } + listOf(
            "DeepSeek Web GUI",
            "Tokens prefixed with @",
            "identify files or directories on the host",
            "the DeepSeek Harness Web GUI",
        )).joinToString("|") { Regex.escape(it) },
        RegexOption.IGNORE_CASE,
    )

    /** 改写请求体里会被上游内容审查拒绝的指纹串。 */
    private fun sanitizeBody(body: String): String {
        if (!NEED_REWRITE_RE.containsMatchIn(body)) return body
        var out = WEB_SURFACE_RE.replace(body, "the local console UI")
        out = HARNESS_BRAND_RE.replace(out, "$1")
        for ((re, to) in FINGERPRINT_REGEXES) {
            out = re.replace(out, to)
        }
        return out
    }

    /** 单测入口：sanitizeBody 是 private，测试通过这个进。 */
    internal fun sanitizeForTest(body: String): String = sanitizeBody(body)

    /** 各模型支持的 reasoning_effort 档位。 */
    private val REASONING_EFFORTS = mapOf(
        "deepseek-v4-flash" to listOf("low", "high", "max"),
        "deepseek-v4.1-flash" to listOf("low", "high", "max"),
        "deepseek-v4-pro" to listOf("low", "high", "xhigh"),
        "hy4-preview" to listOf("high"),
        "hy4-preview-x" to listOf("high"),
        "hy3" to listOf("low", "high"),
        "hy3-x" to listOf("low", "high"),
        "glm-5.3" to listOf("low", "high", "max"),
        "glm-5.3-flash" to listOf("low", "high", "max"),
        "glm-5.2" to listOf("high", "xhigh"),
    )

    /** deepseek 系补 thinking:enabled；reasoning_effort 归到该模型支持的档位。 */
    private fun applyModelQuirks(body: JSONObject): JSONObject {
        val model = body.optString("model").trim()
        val deepseek = model.startsWith("deepseek", ignoreCase = true)
        if (deepseek && !body.has("thinking")) {
            body.put("thinking", JSONObject().put("type", "enabled"))
        }
        val efforts = REASONING_EFFORTS[model.lowercase()] ?: return body
        val asked = body.optString("reasoning_effort")
        if (!body.has("reasoning_effort") || asked.isEmpty()) {
            if (deepseek) body.put("reasoning_effort",
                if (efforts.contains("high")) "high" else efforts.first())
        } else if (!efforts.contains(asked)) {
            if (deepseek) body.put("reasoning_effort",
                if (efforts.contains("high")) "high" else efforts.first())
            else body.remove("reasoning_effort")
        }
        return body
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        // 上游只支持流式（非流式请求回 400「Non-stream chat request is currently not
        // supported」）。客户端要非流式时由 Forwarder 把 SSE 聚合成 JSON，所以这里
        // 对上游一律发流式。
        body.put("stream", true)
        val prepared = applyModelQuirks(body)
        if (requireSystemFirst) ensureSystemFirst(prepared)
        val raw = sanitizeBody(prepared.toString()).toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(headers(account).toHeaders())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.chatClient.newCall(req).executeCancellable()
                if (!resp.isSuccessful) {
                    val text = resp.readTextCancellable()
                    val kind = classifyBuddy(resp.code, text)
                    // 业务码要进 message：网关按文案里的码判「封号」还是「单次内容拦截」
                    // （PolicyDecision.isAccountRisk），只给 kind 不够。
                    val o = runCatching { JSONObject(text) }.getOrNull()
                    val biz = o?.optInt("code", -1)?.takeIf { it != -1 }
                        ?: o?.optJSONObject("error")?.optJSONObject("data")?.optInt("code", -1) ?: -1
                    val bizPart = if (biz > 0) "code=$biz " else ""
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = kind,
                        message = kind.toDisplayText() + "（" + bizPart + "HTTP ${resp.code}）",
                        raw = text,
                    )
                }
                val body = resp.body
                if (body == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                }
                ChatResult.Streaming(
                    stream = body.byteStream(),
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                RLog.e("WorkBuddy", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** 国际站要求首条消息是 system：缺失或不在首位时前插一条助手身份描述。 */
    private fun ensureSystemFirst(body: JSONObject) {
        val msgs = body.optJSONArray("messages") ?: org.json.JSONArray()
        val first = msgs.optJSONObject(0)
        if (first != null && first.optString("role").equals("system", ignoreCase = true)) return
        val withSystem = org.json.JSONArray()
        withSystem.put(JSONObject().put("role", "system")
            .put("content", "You are CodeBuddy, a helpful AI coding assistant."))
        for (i in 0 until msgs.length()) withSystem.put(msgs.get(i))
        body.put("messages", withSystem)
    }

    /** 错误分类：CodeBuddy 业务码优先，裸 403/429 判限流不判凭据失效。 */
    private fun classifyBuddy(httpCode: Int, text: String): ErrorKind {
        val o = runCatching { JSONObject(text) }.getOrNull()
        fun intOf(v: Any?): Int = when (v) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull() ?: -1
            else -> -1
        }
        // 国际站把业务码放在 error.data.code 里（顶层没有 code），
        // 不读这一层的话额度耗尽 14018 会先被 httpCode==429 判成限流。
        val biz = intOf(o?.opt("code")).takeIf { it != -1 }
            ?: intOf(o?.optJSONObject("error")?.optJSONObject("data")?.opt("code"))
        return when {
            biz == 14018 -> ErrorKind.Quota
            biz == 11140 -> ErrorKind.PolicyBlocked
            biz == 11128 -> ErrorKind.ClientFingerprint
            biz == 6004 || biz == 14003 -> ErrorKind.ModelRateLimited
            // 模型存在但当前账号类型无权限：只冷却/剔除该模型，不封禁整号。
            biz == 11158 || biz == 11102 -> ErrorKind.ModelGone
            biz == 11101 -> ErrorKind.ParamError
            // 401 交给通用分类器：非结构化（HTML/空体）的 401 归 Unknown，不误标凭据失效
            httpCode == 403 || httpCode == 429 -> ErrorKind.RateLimited
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }

    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val url = "$BASE$EP_REFRESH"
        // 实测（逐个去掉验证）：只有 X-Refresh-Token 是必需的，去掉回 400
        // code=10001 refreshToken is empty；其余 8 个头去掉都照样 200。
        // 仍然全带：贴近官方客户端，且上游收紧校验时不会突然失效。
        val headers = mapOf(
            "Authorization" to "Bearer " + account.accessToken,
            "X-Domain" to DOMAIN,
            "User-Agent" to UA,
            "X-Product-Code" to "codebuddy",
            "X-Product" to "SaaS",
            "Accept" to "application/json",
            "X-User-Id" to account.uid,
            "X-Refresh-Token" to account.refreshToken,
            "X-Auth-Refresh-Source" to "ide-main",
        )
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            // 续期请求 body 为空字节
            .post(ByteArray(0).toRequestBody())
            .build()
        val resp = try {
            Http.client.newCall(req).executeCancellable()
        } catch (e: CancellationException) { throw e } catch (e: java.io.IOException) {
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val code = resp.code
        val text = resp.use { it.body?.string().orEmpty() }
        // 裸 403 是接入层限流/拦截，判作废会把好账号标死；响应体带明确作废语义才认。
        if (code !in 200..299) {
            val verdict = com.ribbon.gateway.channel.RefreshVerdict.of(code, text)
            if (verdict == com.ribbon.gateway.channel.RefreshVerdict.Verdict.EXPIRED) {
                throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("登录已失效，请重新登录（上游返回 $code）")
            }
            RLog.w("WorkBuddy", "续期失败 HTTP $code: ${text.take(120).redactForDisplay()}")
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: run {
                RLog.w("WorkBuddy", "续期响应非 JSON: ${text.take(120).redactForDisplay()}")
                throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
            }
        // HTTP 2xx 不代表业务成功：顶层 code 非 0 时 data 不可信，按业务失败处理。
        if (o.optInt("code", 0) != 0) {
            RLog.w("WorkBuddy", "续期业务码 ${o.optInt("code")}: ${o.optString("msg").take(120).redactForDisplay()}")
            throw com.ribbon.gateway.channel.RefreshFailure.Other(
                "续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
        }
        val data = o.optJSONObject("data")
            ?: run {
                RLog.w("WorkBuddy", "续期响应缺少 data: ${text.take(120).redactForDisplay()}")
                throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
            }
        // 响应字段为驼峰：accessToken / refreshToken / expiresAt / expiresIn
        val newToken = data.optString("accessToken")
        if (newToken.isEmpty()) {
            RLog.w("WorkBuddy", "续期响应缺少 accessToken: ${text.take(120).redactForDisplay()}")
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
        }
        val expMs = parseRefreshExpiry(data)
        val newRefresh = data.optString("refreshToken").ifEmpty { account.refreshToken }
        // refresh 票到期：响应字段优先，都没有就解 refresh_token 自己的 JWT exp。
        // 实测 buddy 的 refresh_token 是 JWT（寿命 720h，国际版与 access 同刻到期），
        // 解得出就用；解不出（非 JWT）退 0，沿用旧值。
        val rtAbs = data.optLong("refreshExpiresAt", 0L)
        val rtRel = data.optLong("refreshExpiresIn", 0L)
        val rtExpMs = when {
            rtAbs > 1_000_000_000_000L -> rtAbs
            rtAbs > 0 -> rtAbs * 1000
            rtRel > 0 -> TimeSource.millis() + rtRel * 1000
            else -> jwtExpiresAt(newRefresh) ?: 0L
        }
        account.copy(
            accessToken = newToken,
            refreshToken = newRefresh,
            expiresAtMs = expMs.takeIf { it > 0L }
                ?: jwtExpiresAt(newToken) ?: account.expiresAtMs,
            refreshExpiresAtMs = rtExpMs.takeIf { it > 0L } ?: account.refreshExpiresAtMs,
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }

    /** 续期到期时间：expiresAt 绝对秒/毫秒/日期串 → expiresIn 相对秒。 */
    private fun parseRefreshExpiry(data: JSONObject): Long {
        val abs = data.optString("expiresAt")
        if (abs.isNotEmpty()) {
            abs.toLongOrNull()?.let { return if (it > 1_000_000_000_000L) it else it * 1000 }
            for (p in listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm:ss",
            )) {
                runCatching {
                    return java.text.SimpleDateFormat(p, java.util.Locale.US).parse(abs)?.time ?: 0L
                }
            }
        }
        val rel = data.optString("expiresIn").toLongOrNull()
        if (rel != null && rel > 0) return TimeSource.millis() + rel * 1000
        return 0L
    }

    /** 数值字段：优先 <key>Precise 高精度形态，退回原键。 */
    private fun preciseNum(o: JSONObject, key: String): Double {
        when (val p = o.opt(key + "Precise")) {
            is Number -> if (p.toDouble().isFinite()) return p.toDouble()
            is String -> p.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it }
        }
        return o.optDouble(key, 0.0).takeIf { it.isFinite() } ?: 0.0
    }

    /** 从 JWT 的 payload.exp 读过期时间（毫秒）。 */
    private fun jwtExpiresAt(token: String): Long? {
        val parts = token.split(".")
        if (parts.size < 2) return null
        return runCatching {
            val payload = String(android.util.Base64.decode(parts[1], android.util.Base64.URL_SAFE))
            JSONObject(payload).optLong("exp", 0L) * 1000L
        }.getOrNull()?.takeIf { it > 0 }
    }

    /**
     * 模型列表：GET /console/enterprises/personal/models + /v3/config 两路合并。
     * agents[cli/craft].models 优先排序，内部/图像/视频模型过滤。
     */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val ids = LinkedHashSet<String>()
        val meta = LinkedHashMap<String, JSONObject>()
        for (path in modelPaths) {
            val data = modelData(account, BASE + path) ?: continue
            val metaIds = LinkedHashSet<String>()
            data.optJSONArray("models")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val id = m.optString("id")
                    if (id.isEmpty() || hiddenModel(id, m)) continue
                    metaIds.add(id)
                    // 友好名与倍率进模型目录
                    val o = JSONObject().put("id", id)
                        .put("name", m.optString("name").ifEmpty { id })
                    val rate = m.optString("credits")
                    if (rate.isNotEmpty()) {
                        o.put("credits", if (rate.startsWith("x")) rate else "x$rate")
                        if (rate == "0" || rate == "x0" || rate == "免费") o.put("free", true)
                    }
                    m.optInt("maxInputTokens", 0).takeIf { it > 0 }
                        ?.let { o.put("max_input_tokens", it) }
                    m.optInt("maxOutputTokens", 0).takeIf { it > 0 }
                        ?.let { o.put("max_output_tokens", it) }
                    if (m.optBoolean("supportsToolCall", false)) o.put("supports_tools", true)
                    if (m.optBoolean("supportsReasoning", false)) o.put("supports_reasoning", true)
                    // 上游 supportsImages 标图片输入能力；漏了客户端不知道哪些模型能发图
                    if (m.optBoolean("supportsImages", false)) o.put("supports_images", true)
                    meta.putIfAbsent(id, o)
                }
            }
            data.optJSONArray("agents")?.let { agents ->
                for (want in listOf("cli", "craft")) {
                    var found = false
                    for (i in 0 until agents.length()) {
                        val a = agents.optJSONObject(i) ?: continue
                        if (a.optString("name") != want) continue
                        a.optJSONArray("models")?.let { arr ->
                            for (j in 0 until arr.length()) {
                                val id = arr.optString(j)
                                if (id.isNotEmpty() && !hiddenModel(id, null)) ids.add(id)
                            }
                        }
                        found = true
                        break
                    }
                    if (found) break
                }
            }
            ids.addAll(metaIds)
        }
        for ((mid, rate) in modelRates) {
            if (hiddenModel(mid, null)) continue
            ids.add(mid)
            if (rate.isNotEmpty()) {
                meta.putIfAbsent(mid, JSONObject().put("id", mid)
                    .put("name", prettyModelName(mid)).put("credits", rate))
            }
        }
        // default-model 是国际版唯一自动入口；auto 仅保留为路由别名，不单独展示。
        if (defaultModel == "default-model") {
            ids.remove("auto")
            meta.remove("auto")
        }
        // ids 与目录写入集合严格一致：agents / extra ids 也必须有目录项。
        val rows = ids.map { mid ->
            meta[mid] ?: JSONObject()
                .put("id", mid)
                .put("name", prettyModelName(mid))
        }
        if (rows.isNotEmpty()) {
            com.ribbon.gateway.data.ModelCatalog.put(
                com.ribbon.gateway.data.ModelCatalog.beginFetch(id), rows)
        }
        if (defaultModel == "default-model") {
            com.ribbon.gateway.data.ModelCatalog.removeAlias(id, "auto")
        }
        rows.map { it.optString("id") }
    }

    /** 模型接口 GET：code=0 取 data，失败返回 null 并记错误。 */
    private fun modelData(account: Account, url: String): JSONObject? {
        val h = headers(account).toMutableMap()
        h["Accept"] = "application/json"
        val req = Request.Builder().url(url).headers(h.toHeaders()).get().build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = "HTTP ${resp.code} ${text.take(120)}"
                    RLog.w("WorkBuddy", "模型列表 $msg")
                    com.ribbon.gateway.channel.ChannelErrors.reportFor(
                        id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS, msg)
                    return null
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                if (root == null) {
                    com.ribbon.gateway.channel.ChannelErrors.reportFor(
                        id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS, "响应不是 JSON")
                    return null
                }
                if (root.optInt("code", -1) != 0) {
                    val msg = "业务码 ${root.opt("code")}"
                    RLog.w("WorkBuddy", "模型列表 $msg")
                    com.ribbon.gateway.channel.ChannelErrors.reportFor(
                        id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS, msg)
                    return null
                }
                root.optJSONObject("data")
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            RLog.w("WorkBuddy", "模型列表请求失败: ${e.message}")
            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS,
                e.message ?: "网络错误")
            null
        }
    }

    /** 没有上游显示名时把 id 还原成可读名称。 */
    private fun prettyModelName(id: String): String {
        val brands = mapOf("gpt" to "GPT", "glm" to "GLM", "hy4" to "Hy4", "kimi" to "Kimi",
            "deepseek" to "DeepSeek", "minimax" to "MiniMax", "step" to "Step",
            "space" to "Space", "auto" to "Auto", "fast" to "Fast", "balanced" to "Balanced")
        val parts = id.split('-')
        val sb = StringBuilder()
        for (p in parts) {
            val low = p.lowercase()
            val hit = brands.entries.firstOrNull { low == it.key || low.startsWith(it.key) }
            val piece = when {
                hit != null && low == hit.key -> hit.value
                hit != null -> hit.value + p.substring(hit.key.length)
                p.contains('.') || p.all { it.isDigit() } -> p
                else -> p.replaceFirstChar { it.uppercase() }
            }
            if (sb.isNotEmpty()) sb.append('-')
            sb.append(piece)
        }
        return sb.toString()
    }

    /** 内部路由名与图像/视频模型不进列表。 */
    private fun hiddenModel(id: String, m: JSONObject?): Boolean {        val low = id.lowercase()
        if (low in setOf("default", "deep-model", "nes-gf")) return true
        if (listOf("codewise-", "nes-", "completion-").any { low.startsWith(it) }) return true
        if (listOf("image", "video", "seedance").any { low.contains(it) }) return true
        if (m == null) return false
        if (m.optBoolean("disabled", false)) return true
        val tags = m.optJSONArray("tags") ?: return false
        for (i in 0 until tags.length()) {
            if (tags.optString(i) in setOf("text-to-image", "image-to-image", "text-to-video", "image-to-video")) return true
        }
        return false
    }

    /**
     * 积分余额。
     *
     * 端点：POST /v2/billing/meter/get-user-resource
     * 响应结构：data.Response.Data.Accounts[] → 每个 Account 是一个积分包。
     * 总积分 = 所有 active 包的剩余量之和。
     */
    override suspend fun credits(account: Account): CreditsResult = withContext<CreditsResult>(Dispatchers.IO) {
        val url = BASE + EP_USER_RESOURCE
        val headers = billingHeaders(account)
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        try {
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
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            if (o.optInt("code") != 0) return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            val data = o.optJSONObject("data") ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            val response = data.optJSONObject("Response") ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            val inner = response.optJSONObject("Data") ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            val accounts = inner.optJSONArray("Accounts") ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            var total = 0.0
            val packages = mutableListOf<CreditPackage>()
            var sawRemaining = false
            for (i in 0 until accounts.length()) {
                val item = accounts.getJSONObject(i)
                // 包名优先 SubProductName（产品名），回退 PackageName / PackageCode
                val name = item.optString("SubProductName")
                    .ifEmpty { item.optString("PackageName") }
                    .ifEmpty { item.optString("PackageCode") }
                if (name.isEmpty()) continue
                val expiredTime = item.optString("ExpiredTime")
                // 上游 Status 是**数字** 3 = 已过期。
                // optString 会把数字 3 变成 "3"，用 != "EXPIRED" 判会恒 true → 过期包被当有效，额度虚高。
                // 同时兼容字符串形态（不同渠道/版本可能不同）。
                val statusRaw = item.opt("Status")?.toString().orEmpty()
                val isExpiredStatus = statusRaw == "3" || statusRaw.equals("EXPIRED", ignoreCase = true)
                val deductionEnd = item.optLong("DeductionEndTime", 0L)
                val expiredAt = if (expiredTime.isNotEmpty()) {
                    runCatching {
                        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss").parse(
                            expiredTime.replace(" ", "T")
                        ).time
                    }.getOrDefault(0L)
                } else 0L
                val active = !isExpiredStatus &&
                    !(expiredAt > 0 && TimeSource.millis() >= expiredAt) &&
                    !(deductionEnd > 0 && TimeSource.millis() >= deductionEnd)
                // 剩余量按「周期口径优先，缺失时才回退总量口径」。
                //
                // 旧写法 `cycleRemain > 0 ? cycleRemain : capRemain` 把「周期已用满」和
                // 「没有周期字段」混在一起：赠送包用完时 CycleCapacityRemain=0、
                // CapacityRemain=500，旧写法回退到 500 把用光的包算进可用积分，
                // 账号显示 509 实际只剩 9。
                //
                // 现在只在该包**没有**周期字段时才回退；字段存在（哪怕是 0）就以它为准。
                val hasCycle = item.has("CycleCapacityRemain")
                val cycleRemain = preciseNum(item, "CycleCapacityRemain")
                val capRemain = preciseNum(item, "CapacityRemain")
                val remaining = if (hasCycle) cycleRemain else capRemain
                sawRemaining = sawRemaining ||
                    item.has("CycleCapacityRemain") || item.has("CapacityRemain")
                val cycleSize = preciseNum(item, "CycleCapacitySize")
                val amount = if (cycleSize > 0) cycleSize else preciseNum(item, "CapacitySize")
                if (active && remaining > 0) total += remaining
                val cycleUsed = preciseNum(item, "CycleCapacityUsed")
                // 与 remaining 同口径：字段存在（哪怕 0）就以它为准，不拿另一个包的数补。
                val used = if (item.has("CycleCapacityUsed")) cycleUsed else preciseNum(item, "CapacityUsed")
                packages.add(
                    CreditPackage(
                        name = name,
                        remaining = remaining,
                        total = amount,
                        used = used,
                        unit = "积分",
                    )
                )
            }
            // 一项余额都没取到时按「查不到」处理，不能当成「已用光」
            if (!sawRemaining) CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            else CreditsResult.Ok(Credits(total = Math.round(total * 100) / 100.0, unit = "积分", packages = packages))
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            RLog.e("WorkBuddy", "查询积分失败", e)
            CreditsResult.Failed(ErrorKind.Unknown, "额度查询异常")
        }
    }

    /**
     * 签到活动状态（只读）。实测响应字段：
     * active / today_checked_in / streak_days / week_checkin_days / week_progress。
     */
    override suspend fun checkinStatus(account: Account):
        com.ribbon.gateway.store.CheckinStatus? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(BASE + EP_CHECKIN_STATUS)
                .headers(billingHeaders(account).toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            if (o.optInt("code", -1) != 0) return@withContext null
            val d = o.optJSONObject("data") ?: return@withContext null
            val week = d.optJSONArray("week_progress")
            val weekDays = if (week == null) -1
            else (0 until week.length()).count { week.optBoolean(it, false) }
            com.ribbon.gateway.store.CheckinStatus(
                active = d.optBoolean("active", false),
                todayCheckedIn = d.optBoolean("today_checked_in", false),
                streakDays = d.optInt("streak_days", 0),
                weekCheckinDays = weekDays,
                // 上游有活动名就用它（实测 theme_name=「Buddy加油站」），否则回落到通用文案
                weekProgressTitle = if (week == null) "" else {
                    d.optString("theme_name").ifEmpty { "本周签到" }
                },
                atMs = TimeSource.millis(),
            )
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.e("WorkBuddy", "查询签到状态失败", e)
            null
        }
    }

    /**
     * 每日签到。
     *
     * 流程：
     * 1. 查签到活动状态 /v2/billing/meter/checkin-activity-status
     * 2. 若可领取，POST /v2/billing/meter/daily-checkin
     * 3. 上游返回 code=0 表示成功
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            // ① 查活动状态
            val statusUrl = BASE + EP_CHECKIN_STATUS
            val statusReq = Request.Builder()
                .url(statusUrl)
                .headers(billingHeaders(account).toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val statusResp = Http.client.newCall(statusReq).executeCancellable()
            val statusCode = statusResp.code
            val statusText = statusResp.use { it.body?.string().orEmpty() }
            // 与 checkinStatus() 口径一致：先看 HTTP 状态码，再看业务码。
            if (statusCode !in 200..299) {
                return@withContext CheckinResult.Failed("查签到状态失败 HTTP $statusCode")
            }
            val statusO = runCatching { JSONObject(statusText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("签到状态响应非 JSON")
            if (statusO.optInt("code") != 0) {
                return@withContext CheckinResult.Failed("查签到状态失败，业务码 " + statusO.optInt("code"))
            }
            val statusData = statusO.optJSONObject("data")
                ?: return@withContext CheckinResult.Failed("签到状态响应缺少 data")

            // 活动状态响应字段：active / today_checked_in / streak_days /
            // daily_credit / week_checkin_days / week_progress / total_credits
            val active = statusData.optBoolean("active", false)
            if (!active) {
                return@withContext CheckinResult.NotEligible("该账号未开通签到活动")
            }
            if (statusData.optBoolean("today_checked_in", false)) {
                return@withContext CheckinResult.AlreadyClaimed
            }

            // ② 领取
            val claimUrl = BASE + EP_CHECKIN_CLAIM
            val claimReq = Request.Builder()
                .url(claimUrl)
                .headers(billingHeaders(account).toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val claimResp = Http.client.newCall(claimReq).execute()
            val claimText = claimResp.body?.string().orEmpty()
            val claimCode = claimResp.code
            claimResp.close()
            val claimO = runCatching { JSONObject(claimText) }.getOrNull()
            // 上游「今天已签到」走的是 HTTP 400 + 业务码 10001（两站实测一致），
            // 不是 2xx；先认业务码再判 HTTP，否则已签到会被误报成领取失败。
            val earlyBiz = claimO?.optInt("code", -1) ?: -1
            if (earlyBiz == CODE_ALREADY_CLAIMED || earlyBiz == CODE_ALREADY_CLAIMED_ALT) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            // 签到是写操作：非 2xx 直接失败
            if (claimCode !in 200..299) {
                val errMsg = claimO?.optString("msg").orEmpty()
                return@withContext CheckinResult.Failed(
                    if (errMsg.isEmpty()) "领取失败 HTTP $claimCode"
                    else "领取失败 HTTP $claimCode：$errMsg",
                )
            }
            val claimJson = claimO
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val bizCode = claimJson.optInt("code")
            val bizMsg = claimJson.optString("msg")
            when (bizCode) {
                0 -> Unit
                CODE_ALREADY_CLAIMED, CODE_ALREADY_CLAIMED_ALT ->
                    return@withContext CheckinResult.AlreadyClaimed
                CODE_NO_QUALIFICATION, CODE_ACTIVITY_ENDED ->
                    return@withContext CheckinResult.NotEligible(bizMsg.ifEmpty { "当前无领取资格" })
                else -> return@withContext CheckinResult.Failed(
                    bizMsg.ifEmpty { "业务码 $bizCode" })
            }
            val gained = claimJson.optJSONObject("data")
                ?.optDouble("credit", 0.0)
                ?: 0.0
            CheckinResult.Claimed(credit = gained, unit = "积分")
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            RLog.e("WorkBuddy", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /**
     * 计费/签到请求头。
     *
     * 与对话头的区别：Accept 用 application/json（不是 text/event-stream），
     * 且带 X-Product / X-Product-Code / X-User-Id。
     */
    private fun billingHeaders(account: Account): Map<String, String> = buildMap {
        put("Authorization", "Bearer ${account.accessToken}")
        put("Accept", "application/json")
        put("Content-Type", "application/json")
        put("User-Agent", UA)
        put("X-Domain", DOMAIN)
        put("X-Product", "SaaS")
        put("X-Product-Code", "codebuddy")
        // X-User-Id 取 account.uid；缺这个头上游回 403
        val uid = account.uid
        if (uid.isNotEmpty() && !uid.startsWith("buddy-")) put("X-User-Id", uid)
        val eid = account.enterpriseId
        if (eid.isNotEmpty()) {
            put("X-Enterprise-Id", eid)
            put("X-Tenant-Id", eid)
        }
    }

}

/** 国内站：copilot.tencent.com，续期寿命 28 天 TOKEN 模式。 */
object WorkBuddyChannel : WorkBuddyBase(
    id = "buddy",
    displayName = "WorkBuddy",
    vendor = "腾讯 · 国内",
    base = "https://copilot.tencent.com",
    modelPaths = listOf("/console/enterprises/personal/models", "/v3/config"),
    requireSystemFirst = false,
    refreshLifespanMs = 2_419_200_000L,
    refreshMode = RefreshCapability.RefreshMode.TOKEN,
)

/**
 * 国际站：www.workbuddy.ai，首条必须 system，续期寿命 365 天 FIXED。
 *
 * 模型表走 `/console/enterprises/personal/models`（与国内站同一个端点，实测返回 36 个，
 * 比 /v3/config 给的 0 个多）。不再写死列表——上游加减模型时自动跟进。
 */
object WorkBuddyIntlChannel : WorkBuddyBase(
    id = "buddy_intl",
    displayName = "WorkBuddy",
    vendor = "腾讯 · 国际",
    base = "https://www.workbuddy.ai",
    modelPaths = listOf("/console/enterprises/personal/models", "/v3/config"),
    // 倍率不臆造，只由上游返回时展示。
    requireSystemFirst = true,
    refreshLifespanMs = 31_536_000_000L,
    refreshMode = RefreshCapability.RefreshMode.FIXED,
) {
    override val defaultModel = "default-model"
}
