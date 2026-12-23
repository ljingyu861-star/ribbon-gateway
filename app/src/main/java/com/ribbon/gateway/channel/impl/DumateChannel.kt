package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelErrors
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.CreditsResult
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.auth.CookieLoginChannel
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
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
 * 百度 Dumate（搭子）。
 *
 * 端点：额度 / 签到 / 换 token 在 `dumate.baidu.com`，
 * 对话与模型表在 `dumate-svc.baidu.com`。
 * 鉴权用整串 Cookie，Bearer 由 `/api/dumate/app/token/get` 换出来。
 */
object DumateChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel, OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(
            daily = true,
            repeatable = false,
            activityScoped = false,
        ),
        refresh = RefreshCapability(
            supported = true,
            oneShot = false,
            lifespanMs = 24L * 60 * 60 * 1000,
            renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.FIXED,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "积分",
    )

    override val id = "dumate"
    override val displayName = "Dumate 搭子"
    override val vendor = "百度"
    override val brandColor = 0xFF2932E1
    override val loginKind = Channel.LoginKind.OAUTH
    override val defaultModel = "glm-5"

    /** 网页域名：额度 / 签到 / 换 token / 成长计划。 */
    private const val WEB = "https://dumate.baidu.com"

    /** 对话网关域名：对话与模型表。 */
    private const val GATEWAY = "https://dumate-svc.baidu.com"

    private const val EP_CREDITS = "/api/dumate/points/quota_overview"

    private const val EP_CHECKIN_INFO = "/api/dumate/points/loginBonusInfo"

    private const val EP_CHECKIN_CLAIM = "/api/dumate/points/loginBonus"

    /** 换 Bearer 的端点。 */
    private const val EP_TOKEN = "/api/dumate/app/token/get"

    private const val EP_CHAT = "/gateway/apis/v1/chat/completions"

    private const val EP_MODELS = "/gateway/apis/v1/models"

    private const val EP_TASKS = "/api/dumate/activity/growth-plan/tasks"

    private const val EP_TASK_COMPLETE = "/api/dumate/activity/growth-plan/task/complete"

    private const val EP_ACTIVITY_STATUS = "/api/dumate/activity/status"

    private const val ACTIVITY_ID = "growth_plan_2026"

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** 百度云统一登录页，登录完回落到控制台。 */
    fun loginPageUrl(): String =
        "https://login.bce.baidu.com/?redirect=" +
            "https%3A%2F%2Fconsole.bce.baidu.com%2F"

    /** 登录态所在域。 */
    fun cookieDomain(): String = "https://console.bce.baidu.com"

    /** 业务成功码：code == 0。 */
    private const val OK_CODE = 0

    /** 对话默认 max_tokens。 */
    private const val DEFAULT_MAX_TOKENS = 65536

    private val JSON_MEDIA = "application/json".toMediaType()

    private val WEB_ORIGIN: String
        get() = runCatching {
            val u = java.net.URI(WEB)
            u.scheme + "://" + u.host
        }.getOrNull() ?: "https://dumate.baidu.com"

    private val WEB_REFERER: String get() = WEB_ORIGIN + "/app/"

    /** 网页端全套浏览器头。 */
    private fun browserHeaders(): Map<String, String> = mapOf(
        "Origin" to WEB_ORIGIN,
        "Referer" to WEB_REFERER,
        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
        "Sec-Fetch-Site" to "same-origin",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Dest" to "empty",
        "sec-ch-ua" to "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
    )

    /** 网页接口头：cookie 鉴权。 */
    private fun webHeaders(account: Account): Map<String, String> =
        browserHeaders() + mapOf(
            "Cookie" to cookieOf(account),
            "Accept" to "application/json, text/plain, */*",
            "User-Agent" to UA,
            // 上游按客户端类型做版本门禁：缺这个头，签到领取一律回
            // 业务码 410105「您当前版本无法参加此活动，请更新成最新版本」。
            "X-Dumate-Client-Type" to "web",
        )

    /** 对话网关头：Bearer + cookie。 */
    private fun gwHeaders(token: String, cookie: String): Map<String, String> {
        val base = browserHeaders() +
            mapOf(
                "Sec-Fetch-Site" to "same-site",
                "Content-Type" to "application/json",
                "Authorization" to "Bearer " + token,
                "X-Dumate-Client-Type" to "web",
                "User-Agent" to UA,
            )
        return if (cookie.isEmpty()) base else base + mapOf("Cookie" to cookie)
    }

    /** 第三方统计 cookie，上游不认，发出去会污染请求头。 */
    private val FOREIGN_COOKIE_DENY = listOf("hm_lvt_", "hm_lpvt_", "hmaccount", "ymgcid")

    private fun cookieOf(account: Account): String =
        filterCookie(account.refreshToken.ifEmpty { account.accessToken })

    /** 切掉捕获体尾段、压平换行、剔掉统计 cookie。 */
    private fun filterCookie(raw: String): String {
        val flat = raw.substringBefore("---STORAGE---")
            .substringBefore("---REQUESTS---")
            .replace("\r", "; ")
            .replace("\n", "; ")
        val out = ArrayList<String>()
        for (kv in flat.split(";")) {
            val t = kv.trim()
            if (t.isEmpty()) continue
            // 没有等号的是 Bearer 串，不是 cookie
            if (!t.contains('=')) continue
            val key = t.substringBefore('=').trim().lowercase()
            if (key.isEmpty()) continue
            if (FOREIGN_COOKIE_DENY.any { key.startsWith(it) }) continue
            out.add(t)
        }
        return out.joinToString("; ")
    }

    /** 最近一次换 token 失败的原因。成功时为空串。 */
    @Volatile
    var lastTokenError: String = ""
        private set

    /**
     * 最近一次取 token 失败是不是「网络/解析类」（没拿到上游的明确答复）。
     * true = 断网、超时、非 JSON——Cookie 可能是好的，调用方不该标凭据失效。
     */
    @Volatile
    var lastTokenFailureTransient: Boolean = false
        private set

    /** 最近一次网页接口失败的原因。成功时为空串。 */
    @Volatile
    private var lastCallError: String = ""
    /** 最近一次 web 请求的 HTTP 码（0 = 还没请求 / 非 HTTP 失败）。 */
    private var lastCallHttpCode: Int = 0

    /** Cookie 换 Bearer：GET /api/dumate/app/token/get。 */
    private fun fetchToken(account: Account): Pair<String, Long>? {
        // 登录探测用的临时账号不往错误面板写，避免留下假账号条目
        val reportUid = if (account.uid == "dumate-probe") null else account.uid
        fun report(msg: String) {
            if (reportUid != null) ChannelErrors.reportFor(id, reportUid, ChannelErrors.REFRESH, msg)
        }
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) {
            lastTokenError = "Cookie 为空"
            lastTokenFailureTransient = false
            return null
        }
        val req = Request.Builder()
            .url(WEB + EP_TOKEN)
            .headers(webHeaders(account).toHeaders())
            .get()
            .build()
        return try {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                lastTokenError = "取 token 失败 HTTP " + code + " " + text.take(120)
                // 5xx 是上游临时故障；4xx 是上游明确拒绝（cookie 失效等）
                lastTokenFailureTransient = code >= 500
                report(lastTokenError)
                return null
            }
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root == null) {
                lastTokenError = "取 token 返回非 JSON：" + text.take(120)
                lastTokenFailureTransient = true
                report(lastTokenError)
                return null
            }
            if (root.has("code") && !root.isNull("code") &&
                root.optInt("code", OK_CODE) != OK_CODE
            ) {
                // 业务码非 0 是上游明确答复，不算瞬时
                lastTokenFailureTransient = false
                lastTokenError = "取 token 业务码 " + root.optInt("code") + "：" +
                    root.optString("message").take(80)
                report(lastTokenError)
                return null
            }
            val r = root.optJSONObject("result")
            val token = r?.optString("token").orEmpty()
            if (token.isEmpty()) {
                lastTokenError = "取 token 响应里没有 result.token：" + text.take(120)
                lastTokenFailureTransient = true
                report(lastTokenError)
                return null
            }
            lastTokenError = ""
            lastTokenFailureTransient = false
            token to isoEpochMs(r?.optString("expired_at").orEmpty())
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            lastTokenError = "取 token 异常：" + (e.message ?: e.javaClass.simpleName)
            lastTokenFailureTransient = true
            report(lastTokenError)
            RLog.e("Dumate", "取 token 异常", e)
            null
        }
    }

    /** ISO 时间串转毫秒；解析不了返回 0。 */
    private fun isoEpochMs(raw: String): Long {
        val t = raw.trim()
        if (t.isEmpty()) return 0L
        runCatching {
            return java.time.OffsetDateTime.parse(t).toInstant().toEpochMilli()
        }
        runCatching {
            return java.time.Instant.parse(t).toEpochMilli()
        }
        runCatching {
            return java.time.LocalDateTime.parse(t.substringBefore('.').removeSuffix("Z"))
                .toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
        }
        return 0L
    }

    /** 账号级换票锁对象：同账号并发只发一次换票请求。 */
    private val tokenLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** 取可用的 Bearer：缓存未过期用缓存；换新票后原子写回账号池。 */
    private fun ensureToken(account: Account, force: Boolean): String? {
        val skew = 5 * 60_000L
        fun fresh(a: Account): Boolean =
            a.accessToken.isNotEmpty() && a.expiresAtMs - skew > TimeSource.millis()
        if (!force && fresh(account)) return account.accessToken
        val lock = tokenLocks.computeIfAbsent(account.uid) { Any() }
        return synchronized(lock) {
            // 双重检查：等锁期间并发请求可能已换好票
            val pool = com.ribbon.gateway.ui.adapter.UiBridge.pool
            val latest = pool.get(id, account.uid) ?: account
            if (!force && fresh(latest)) return@synchronized latest.accessToken
            val (token, expiresAt) = fetchToken(latest) ?: return@synchronized null
            // 原子读-改-写：只更新 token 与有效期，同值不落盘
            pool.update(id, account.uid) { acc ->
                if (acc.accessToken == token && acc.expiresAtMs == expiresAt) acc
                else acc.copy(accessToken = token, expiresAtMs = expiresAt)
            }
            token
        }
    }

    // ── 对话 ────────────────────────────────────────────────────────

    /** 不同模型的 max_tokens 上限。 */
    private val MODEL_MAX_TOKENS = mapOf(
        "deepseek-v41-flash" to 384000,
        "dm-auto-model/text.L0" to 393216,
        "model-text" to 393216,
        "dm-auto-model/mm.L0" to 393216,
        "dm-auto-model/mm.L2" to 393216,
        "dm-auto-model/text.L1" to 2000000,
        "dm-auto-model/text.L2" to 131072,
    )

    /** 上游要求的默认参数。 */
    private fun applyDefaults(body: JSONObject) {
        if (!body.has("max_tokens") && !body.has("max_completion_tokens")) {
            body.put(
                "max_tokens",
                MODEL_MAX_TOKENS[body.optString("model")] ?: DEFAULT_MAX_TOKENS,
            )
        }
        body.put("stream", true)
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) { chatOnce(account, body) }

    /** 发一次对话，401 时换 token 重试一次。 */
    private suspend fun chatOnce(account: Account, body: JSONObject): ChatResult {
        applyDefaults(body)
        var attempt = 0
        while (true) {
            val token = ensureToken(account, force = attempt > 0)
            if (token == null) {
                // 网络/解析类失败：Cookie 可能是好的，不能标凭据失效（断网时尤其）
                if (lastTokenFailureTransient) {
                    return ChatResult.Failed(
                        code = -1,
                        kind = ErrorKind.Unknown,
                        message = lastTokenError.ifEmpty { "取 token 失败" },
                    )
                }
                return ChatResult.Failed(
                    code = 401,
                    kind = ErrorKind.AuthInvalid,
                    message = lastTokenError.ifEmpty { "取 token 失败，Cookie 可能已失效" },
                )
            }
            val headers = gwHeaders(token, cookieOf(account)) +
                mapOf("Accept" to "text/event-stream")
            val req = Request.Builder()
                .url(GATEWAY + EP_CHAT)
                .headers(headers.toHeaders())
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
            val resp = try {
                Http.chatClient.newCall(req).executeCancellable()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                RLog.e("Dumate", "对话请求失败", e)
                return ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
            }
            if (resp.isSuccessful) {
                val ctype = resp.header("Content-Type").orEmpty()
                // 200 但非 SSE：可能是业务错误 JSON，判错后再交出
                if (!ctype.contains("event-stream", ignoreCase = true)) {
                    val text = resp.readTextCancellable()
                    val o = runCatching { JSONObject(text) }.getOrNull()
                    if (o != null && (o.has("error") || o.has("error_code") ||
                            (o.has("code") && !o.has("choices")))
                    ) {
                        return ChatResult.Failed(
                            code = 200, kind = classifyBiz(200, text),
                            message = text.take(200), raw = text)
                    }
                    return ChatResult.Streaming(
                        stream = text.byteInputStream(Charsets.UTF_8),
                        contentType = ctype,
                        headers = resp.headers.toMap(),
                    )
                }
                val stream = resp.body?.byteStream()
                if (stream == null) {
                    resp.close()
                    return ChatResult.Failed(resp.code, ErrorKind.Unknown, "上游没有响应体")
                }
                return ChatResult.Streaming(
                    stream = stream,
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            }
            val err = resp.readTextCancellable()
            val code = resp.code
            val retryAfter = resp.header("Retry-After")
            // 401 多为 token 过期，换一次 token 重试
            if (code == 401 && attempt < 1) {
                attempt++
                continue
            }
            return ChatResult.Failed(
                code = code,
                kind = classifyBiz(code, err),
                message = "HTTP " + code + ": " + err.take(200),
                raw = err,
                retryAfter = retryAfter,
            )
        }
    }

    /** 上游业务码 → ErrorKind；无业务码走通用分类器。 */
    private fun classifyBiz(http: Int, text: String): ErrorKind {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val rawCode = o?.opt("code") ?: o?.optJSONObject("error")?.opt("code")
        val strCode = (rawCode as? String)?.trim()?.lowercase().orEmpty()
        val numCode = when (rawCode) {
            is Number -> rawCode.toInt()
            is String -> rawCode.trim().toIntOrNull()
            else -> null
        }
        return when {
            strCode == "points_exceeded" || numCode == -1001 -> ErrorKind.Quota
            strCode == "invalid_model" || numCode == -1002 -> ErrorKind.ModelGone
            strCode == "invalid_api_key" || numCode == -1003 || numCode == 10001 -> ErrorKind.AuthInvalid
            strCode == "invalid_request" || numCode == -1004 -> ErrorKind.ParamError
            http == 402 -> ErrorKind.Quota
            http == 429 -> ErrorKind.ModelRateLimited
            http == 401 -> ErrorKind.AuthInvalid
            http == 403 -> ErrorKind.PolicyBlocked
            else -> ErrorClassifier.classify(http, text)
        }
    }

    // ── 模型列表 ────────────────────────────────────────────────────

    private val HIDDEN_PREFIX = listOf("model-", "dm-auto-model/")
    private val HIDDEN_KEYWORDS = listOf("embedding", "reranker", "ocr", "mock")
    private val HIDDEN_EXACT = setOf("dumate-image0.1", "llm-mock")

    /** 内部模型不上界面。 */
    private fun isInternalModel(mid: String): Boolean {
        val low = mid.lowercase()
        if (HIDDEN_EXACT.contains(low)) return true
        if (HIDDEN_PREFIX.any { low.startsWith(it) }) return true
        return HIDDEN_KEYWORDS.any { low.contains(it) }
    }

    /** 把内部模型 id 转成可读展示名：品牌词映射 + 版本号点分 + 缩写大写。 */
    private fun prettyName(id: String): String {
        val brands = mapOf(
            "deepseek" to "DeepSeek", "glm" to "GLM", "kimi" to "Kimi",
            "qwen" to "Qwen", "doubao" to "豆包", "ernie" to "文心",
            "hunyuan" to "混元", "minimax" to "MiniMax", "mimo" to "MiMo",
            "step" to "Step", "space" to "Space", "qianfan" to "千帆",
            "dm" to "DM", "mm" to "多模态", "text" to "文本", "image" to "图像",
        )
        val acronyms = setOf("vl", "ocr", "ai", "gui", "ppt", "tm", "sft", "api", "id", "url")
        val merged = id.replace(Regex("-(\\d)-(\\d)(?=-|$)"), "-$1.$2")
        val parts = merged.split('-', '/').filter { it.isNotEmpty() }
        val out = parts.map { raw ->
            val t = raw.lowercase()
            brands[t]?.let { return@map it }
            if (t.contains('.')) {
                val head = t.substringBefore('.')
                val tail = raw.substringAfter('.')
                brands[head]?.let { return@map "$it ${tail.uppercase()}" }
            }
            if (t in acronyms) return@map t.uppercase()
            for ((k, v) in brands) {
                if (t.startsWith(k) && t.length > k.length && t[k.length].isDigit()) {
                    val rest = raw.substring(k.length)
                    val fixed = if (rest.all { it.isDigit() } && rest.length == 2)
                        "${rest[0]}.${rest[1]}" else rest
                    return@map "$v$fixed"
                }
            }
            Regex("^v(\\d)(\\d)$").find(t)?.let { m ->
                return@map "V${m.groupValues[1]}.${m.groupValues[2]}"
            }
            Regex("^v(\\d+)$").find(t)?.let { m ->
                return@map "V${m.groupValues[1]}"
            }
            Regex("^([a-z])(\\d)(\\d)$").find(t)?.let { m ->
                return@map "${m.groupValues[1].uppercase()}${m.groupValues[2]}.${m.groupValues[3]}"
            }
            Regex("^([a-z])(\\d+)([a-z]+)$").find(t)?.let { m ->
                return@map m.groupValues[1].uppercase() + m.groupValues[2] +
                    m.groupValues[3].uppercase()
            }
            Regex("^(\\d+)([a-z]+)$").find(t)?.let { m ->
                return@map m.groupValues[1] + m.groupValues[2].uppercase()
            }
            if (t.length == 2 && t.all { it.isDigit() }) {
                return@map "${t[0]}.${t[1]}"
            }
            when {
                raw.isEmpty() -> raw
                raw[0].isUpperCase() -> raw
                raw[0].isDigit() -> raw
                else -> raw[0].uppercase() + raw.drop(1)
            }
        }
        return out.joinToString(" ")
    }

    override suspend fun fetchModels(account: Account): List<String> =
        withContext(Dispatchers.IO) {
            val token = ensureToken(account, force = false)
            if (token == null) {
                ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                    lastTokenError.ifEmpty { "取 token 失败" })
                return@withContext emptyList()
            }
            val headers = gwHeaders(token, cookieOf(account)) +
                mapOf("Accept" to "application/json")
            val req = Request.Builder()
                .url(GATEWAY + EP_MODELS)
                .headers(headers.toHeaders())
                .get()
                .build()
            try {
                val resp = Http.client.newCall(req).execute()
                val text = resp.body?.string().orEmpty()
                val code = resp.code
                resp.close()
                if (code !in 200..299) {
                    ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                        "HTTP " + code + " " + text.take(120))
                    return@withContext emptyList()
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                val arr = root?.optJSONArray("data")
                if (arr == null) {
                    ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                        "响应里没有 data：" + text.take(120))
                    return@withContext emptyList()
                }
                val out = LinkedHashSet<String>()
                val meta = mutableListOf<JSONObject>()
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val mid = m.optString("id")
                    if (mid.isEmpty() || isInternalModel(mid) || !out.add(mid)) continue
                    val o = JSONObject().put("id", mid).put("name", prettyName(mid))
                    m.optJSONObject("limit")?.let { lim ->
                        lim.optInt("input", 0).takeIf { it > 0 }?.let { o.put("max_input_tokens", it) }
                        lim.optInt("output", 0).takeIf { it > 0 }?.let { o.put("max_output_tokens", it) }
                    }
                    val mode = m.optJSONObject("thinking")?.optString("mode")?.trim()?.lowercase().orEmpty()
                    if (mode in setOf("auto", "enabled", "on", "true", "always", "required")) {
                        o.put("supports_reasoning", true)
                    }
                    m.optJSONObject("modalities")?.optJSONArray("input")?.let { ins ->
                        for (j in 0 until ins.length()) {
                            if (ins.optString(j) == "image") o.put("supports_images", true)
                        }
                    }
                    meta.add(o)
                }
                if (meta.isNotEmpty()) {
                    com.ribbon.gateway.data.ModelCatalog.put(
                        com.ribbon.gateway.data.ModelCatalog.beginFetch(id), meta)
                }
                out.toList()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                    "异常：" + (e.message ?: e.javaClass.simpleName))
                RLog.e("Dumate", "模型列表失败", e)
                emptyList()
            }
        }

    // ── 额度 ────────────────────────────────────────────────────────

    /** 数字或字符串都转 Double。 */
    private fun numOf(o: JSONObject, key: String): Double? {
        if (!o.has(key) || o.isNull(key)) return null
        return when (val v = o.opt(key)) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        }
    }

    /** 网页接口 GET，返回 result 对象。 */
    private fun webGet(account: Account, url: String, operation: String): JSONObject? {
        val req = Request.Builder()
            .url(url)
            .headers(webHeaders(account).toHeaders())
            .get()
            .build()
        return executeWeb(account, req, operation)
    }

    /** 网页接口 POST，返回 result 对象。 */
    private fun webPost(
        account: Account,
        url: String,
        body: JSONObject,
        operation: String,
    ): JSONObject? {
        val headers = webHeaders(account) + mapOf("Content-Type" to "application/json")
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        return executeWeb(account, req, operation)
    }

    /** 发请求并校验 HTTP / 业务码。 */
    private fun executeWeb(
        account: Account,
        req: Request,
        operation: String,
    ): JSONObject? {
        return try {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            lastCallHttpCode = code
            if (code !in 200..299) {
                lastCallError = "HTTP " + code + " " + text.take(120)
                ChannelErrors.reportFor(id, account.uid, operation, lastCallError)
                return null
            }
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root == null) {
                lastCallError = "响应不是 JSON：" + text.take(120)
                ChannelErrors.reportFor(id, account.uid, operation, lastCallError)
                return null
            }
            if (root.optInt("code", OK_CODE) != OK_CODE ||
                !root.optBoolean("success", true)
            ) {
                val msg = root.optString("message").ifEmpty { root.optString("msg") }
                lastCallError = "业务码 " + root.optInt("code") + "：" + msg.take(80)
                ChannelErrors.reportFor(id, account.uid, operation, lastCallError)
                return null
            }
            lastCallError = ""
            root.optJSONObject("result") ?: root
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            lastCallError = e.message ?: e.javaClass.simpleName
            ChannelErrors.reportFor(id, account.uid, operation, lastCallError)
            RLog.e("Dumate", operation + " 失败", e)
            null
        }
    }

    /** 额度：金额是字符串，剩余 = totalPoints - usedPoints。 */
    override suspend fun credits(account: Account): CreditsResult = withContext<CreditsResult>(Dispatchers.IO) {
        val r = webGet(account, WEB + EP_CREDITS, ChannelErrors.CREDITS)
            ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
        val total = numOf(r, "totalPoints")
        val used = numOf(r, "usedPoints")
        val remain = when {
            total != null && used != null -> (total - used).coerceAtLeast(0.0)
            total != null -> total
            else -> null
        }
        if (remain == null) {
            // 401 = 凭据失效（搭子的额度接口对失效 cookie 回 401）；其它按「查不到」
            val http = lastCallHttpCode
            return@withContext if (http == 401) {
                CreditsResult.Failed(ErrorKind.AuthInvalid, "HTTP $http")
            } else {
                CreditsResult.Failed(ErrorKind.Unknown, if (http > 0) "HTTP $http" else "额度查询未返回数据")
            }
        }

        val packages = mutableListOf<CreditPackage>()
        r.optJSONArray("incremental")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val pTotal = numOf(p, "totalPoints") ?: continue
                val pUsed = numOf(p, "usedPoints") ?: 0.0
                val pRemain = (pTotal - pUsed).coerceAtLeast(0.0)
                if (pRemain <= 0) continue
                val src = p.optString("source")
                packages.add(
                    CreditPackage(
                        name = when (src) {
                            "login_bonus" -> "签到积分"
                            "growth_plan_2026_bonus" -> "活动奖励"
                            else -> src.ifEmpty { "积分包" }
                        },
                        remaining = pRemain,
                        total = pTotal,
                        used = pUsed,
                        unit = "积分",
                    )
                )
            }
        }
        if (packages.isEmpty()) {
            packages.add(CreditPackage("可用积分", remain, total ?: remain, used ?: 0.0, "积分"))
        }
        CreditsResult.Ok(Credits(total = remain, unit = "积分", packages = packages))
    }

    // ── 签到 ────────────────────────────────────────────────────────

    /**
     * 领取请求体。上游对领取做风控：body 里没有 riskContext 字段时同样按版本门禁拦
     * （410105）；带上了但内容不合法（缺风控 SDK 票据的指纹字段）则回 410207
     * 「您的账号异常，暂时无法参与活动」。网页端 riskContext 由风控 SDK 现算，
     * 空对象实测可正常领取，且不带任何指纹字段时风控不拦。
     */
    private fun checkinBody(): JSONObject =
        JSONObject().put("riskContext", JSONObject())

    /** 签到：先查状态，再领取，最后回查确认。 */
    override suspend fun checkin(account: Account): CheckinResult? =
        withContext(Dispatchers.IO) {
            val before = webGet(account, WEB + EP_CHECKIN_INFO, ChannelErrors.CHECKIN)
                ?: return@withContext CheckinResult.Failed(
                    lastCallError.ifEmpty { "查签到状态失败" },
                )
            if (before.optBoolean("hasIssued", false)) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            val beforePoints = numOf(before, "totalPoints")

            webPost(account, WEB + EP_CHECKIN_CLAIM, checkinBody(), ChannelErrors.CHECKIN)
                ?: return@withContext CheckinResult.Failed(
                    lastCallError.ifEmpty { "签到请求失败" },
                )

            val after = webGet(account, WEB + EP_CHECKIN_INFO, ChannelErrors.CHECKIN)
                ?: return@withContext CheckinResult.Failed("签到已提交，但状态回查失败")
            if (!after.optBoolean("hasIssued", false)) {
                return@withContext CheckinResult.Failed("签到已提交，但上游状态未变更")
            }
            val afterPoints = numOf(after, "totalPoints") ?: beforePoints
            CheckinResult.Claimed(
                credit = if (beforePoints != null && afterPoints != null) (afterPoints - beforePoints).coerceAtLeast(0.0) else 0.0,
                unit = "积分",
            )
        }

    // ── 续期 ────────────────────────────────────────────────────────

    override fun expiresAt(account: Account): Long = account.expiresAtMs

    /** 续期：Cookie 换新 Bearer，Cookie 原样保留。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) return@withContext null
        val got = fetchToken(account)
            ?: throw RefreshFailure.Other(lastTokenError.ifEmpty { "续期失败" })
        account.copy(
            refreshToken = cookie,
            accessToken = got.first,
            expiresAtMs = got.second,
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }

    // ── 网页登录 ────────────────────────────────────────────────────

    /** OAuth 入口：打开 dumate 登录页，上游不回调本机，登录靠用户关闭授权页后完成。 */
    override suspend fun start(): OAuthStart = OAuthStart(
        authUrl = WEB,
        callbackPrefix = "",
        waitForCallback = false,
    )

    /** OAuth 完成：用捕获的 cookie 串换账号。 */
    override suspend fun complete(payload: String?): Account? =
        loginFromCookie(payload.orEmpty(), displayName)

    /**
     * 网页登录捕获体 → 账号。
     *
     * 整串 cookie 存 refreshToken，accessToken 是换出来的 Bearer。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val clean = filterCookie(raw)
            if (clean.isEmpty()) return@withContext null
            val probe = Account(
                uid = "dumate-probe",
                provider = id,
                nickname = "",
                accessToken = "",
                refreshToken = clean,
            )
            val got = fetchToken(probe) ?: return@withContext null
            // cookie 里自带展示名（实测 bce-login-display-name=A201172350），
            // 优先用它；没有再退到调用方给的昵称，最后才是哈希指纹。
            val displayName = cookieValueOf(clean, "bce-login-display-name")
            Account(
                uid = stableUidOf(clean),
                provider = id,
                nickname = nickname.ifEmpty { displayName }
                    .ifEmpty { "搭子 " + sha256Prefix(clean).take(6) },
                accessToken = got.first,
                refreshToken = clean,
                expiresAtMs = got.second,
                issuedAtMs = TimeSource.millis(),
                extra = JSONObject()
                    .put("login_via", "cookie")
                    .put("account_id", cookieValueOf(clean, "bce-login-accountid")
                        .ifEmpty { cookieValueOf(clean, "bce-login-userid") })
                    .apply { putCookieProfile(clean) },
            )
        }

    /**
     * 把 cookie 里的账号画像落进 extra。
     *
     * 实测 cookie 带这些业务键：bce-login-display-name / bce-login-domain-account /
     * bce-login-type / bce-login-expire-time / bce-user-info。
     * 登录过期时间取 bce-login-expire-time 的 ISO 部分（值形如 "2026-11-17T13:01:00Z|签名"）。
     */
    private fun JSONObject.putCookieProfile(clean: String) {
        cookieValueOf(clean, "bce-login-display-name").takeIf { it.isNotEmpty() }
            ?.let { put("display_name", it) }
        cookieValueOf(clean, "bce-login-domain-account").takeIf { it.isNotEmpty() }
            ?.let { put("domain_account", it) }
        cookieValueOf(clean, "bce-login-type").takeIf { it.isNotEmpty() }
            ?.let { put("login_type", it) }
        cookieValueOf(clean, "bce-login-expire-time").takeIf { it.isNotEmpty() }
            ?.let { raw ->
                // "2026-11-17T13:01:00Z|<sig>" → 取竖线前的时间部分
                val iso = raw.substringBefore('|').trim().trim('"')
                runCatching { java.time.Instant.parse(iso).toEpochMilli() }.getOrNull()
                    ?.takeIf { it > 0 }?.let { put("cookie_expire_ms", it) }
            }
    }

    /** 稳定 uid：优先账号类 cookie，其次登录票据，最后用非易变键拼串。 */
    private fun stableUidOf(clean: String): String {
        val accountId = cookieValueOf(clean, "bce-login-accountid")
            .ifEmpty { cookieValueOf(clean, "bce-login-userid") }
        if (accountId.isNotEmpty()) return "dumate-" + sha256Prefix("acct=" + accountId)

        val bduss = cookieValueOf(clean, "BDUSS")
        if (bduss.isNotEmpty()) return "dumate-" + sha256Prefix("BDUSS=" + bduss)

        val stoken = cookieValueOf(clean, "STOKEN")
        if (stoken.isNotEmpty()) return "dumate-" + sha256Prefix("STOKEN=" + stoken)

        val sess = cookieValueOf(clean, "bce-long-term-sessionid")
        if (sess.isNotEmpty()) return "dumate-" + sha256Prefix("sess=" + sess)

        val stable = clean.split(";").mapNotNull { kv ->
            val t = kv.trim()
            val i = t.indexOf('=')
            if (i <= 0) return@mapNotNull null
            val k = t.substring(0, i).trim()
            val lower = k.lowercase()
            if (VOLATILE_KEYS.any { lower == it || lower.startsWith(it) }) return@mapNotNull null
            k to t.substring(i + 1).trim()
        }.sortedBy { it.first }

        if (stable.isEmpty()) return "dumate-" + sha256Prefix(clean)
        return "dumate-" + sha256Prefix(stable.joinToString(";") { it.first + "=" + it.second })
    }

    /** 取 cookie 里某个键的值（键名忽略大小写），取不到返回空串。 */
    private fun cookieValueOf(cookie: String, key: String): String {
        for (kv in cookie.split(";")) {
            val t = kv.trim()
            val i = t.indexOf('=')
            if (i <= 0) continue
            if (t.substring(0, i).trim().equals(key, ignoreCase = true)) {
                return t.substring(i + 1).trim()
            }
        }
        return ""
    }

    /** 会随访问变的 cookie，不能进 uid。 */
    private val VOLATILE_KEYS = setOf(
        "pstm", "h_ps_pssid", "__bsi", "baiduid_bfess", "bduss_bfess",
        "baiduid", "bce-long-term-sessionid", "bce-sessionid",
        "zdy", "hm_lvt_", "hm_lpvt_", "_ga", "_gid", "_gcl_au",
    )

    private fun sha256Prefix(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }

}
