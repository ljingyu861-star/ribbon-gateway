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
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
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
            claimableTasks = true,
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
    override val vendor = "百度 · 搭子"
    override val brandColor = 0xFF2932E1
    override val loginKind = Channel.LoginKind.OAUTH
    override val defaultModel = "deepseek-v41-flash"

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

    /** 最近一次网页接口失败的原因。成功时为空串。 */
    @Volatile
    private var lastCallError: String = ""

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
                report(lastTokenError)
                return null
            }
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root == null) {
                lastTokenError = "取 token 返回非 JSON：" + text.take(120)
                report(lastTokenError)
                return null
            }
            if (root.has("code") && !root.isNull("code") &&
                root.optInt("code", OK_CODE) != OK_CODE
            ) {
                lastTokenError = "取 token 业务码 " + root.optInt("code") + "：" +
                    root.optString("message").take(80)
                report(lastTokenError)
                return null
            }
            val r = root.optJSONObject("result")
            val token = r?.optString("token").orEmpty()
            if (token.isEmpty()) {
                lastTokenError = "取 token 响应里没有 result.token：" + text.take(120)
                report(lastTokenError)
                return null
            }
            lastTokenError = ""
            token to isoEpochMs(r?.optString("expired_at").orEmpty())
        } catch (e: Exception) {
            lastTokenError = "取 token 异常：" + (e.message ?: e.javaClass.simpleName)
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
            } catch (e: Exception) {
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
            } catch (e: Exception) {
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
        } catch (e: Exception) {
            lastCallError = e.message ?: e.javaClass.simpleName
            ChannelErrors.reportFor(id, account.uid, operation, lastCallError)
            RLog.e("Dumate", operation + " 失败", e)
            null
        }
    }

    /** 额度：金额是字符串，剩余 = totalPoints - usedPoints。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val r = webGet(account, WEB + EP_CREDITS, ChannelErrors.CREDITS)
            ?: return@withContext null
        val total = numOf(r, "totalPoints")
        val used = numOf(r, "usedPoints")
        val remain = when {
            total != null && used != null -> (total - used).coerceAtLeast(0.0)
            total != null -> total
            else -> null
        }
        if (remain == null) return@withContext null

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
        Credits(total = remain, unit = "积分", packages = packages)
    }

    // ── 签到 ────────────────────────────────────────────────────────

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
            val beforePoints = numOf(before, "totalPoints") ?: 0.0

            webPost(account, WEB + EP_CHECKIN_CLAIM, JSONObject(), ChannelErrors.CHECKIN)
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
                credit = (afterPoints - beforePoints).coerceAtLeast(0.0),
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
            Account(
                uid = stableUidOf(clean),
                provider = id,
                nickname = nickname.ifEmpty { "搭子 " + sha256Prefix(clean).take(6) },
                accessToken = got.first,
                refreshToken = clean,
                expiresAtMs = got.second,
                issuedAtMs = TimeSource.millis(),
            )
        }

    /** 稳定 uid：优先账号类 cookie，其次登录票据，最后用非易变键拼串。 */
    private fun stableUidOf(clean: String): String {
        fun valueOf(key: String): String {
            for (kv in clean.split(";")) {
                val t = kv.trim()
                val i = t.indexOf('=')
                if (i <= 0) continue
                if (t.substring(0, i).trim().equals(key, ignoreCase = true)) {
                    return t.substring(i + 1).trim()
                }
            }
            return ""
        }

        val accountId = valueOf("bce-login-accountid").ifEmpty { valueOf("bce-login-userid") }
        if (accountId.isNotEmpty()) return "dumate-" + sha256Prefix("acct=" + accountId)

        val bduss = valueOf("BDUSS")
        if (bduss.isNotEmpty()) return "dumate-" + sha256Prefix("BDUSS=" + bduss)

        val stoken = valueOf("STOKEN")
        if (stoken.isNotEmpty()) return "dumate-" + sha256Prefix("STOKEN=" + stoken)

        val sess = valueOf("bce-long-term-sessionid")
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

    // ── 成长计划任务 ────────────────────────────────────────────────

    /** 一个终端上的任务进度。 */
    data class TaskProgress(val done: Int, val repeat: Int)

    /** 成长计划任务，四终端合并后的结果。 */
    data class ActivityTask(
        val taskId: Int,
        val title: String,
        val subTitle: String,
        val groupName: String,
        val groupCode: String,
        val taskType: String,
        val rewardPoints: Int,
        val rewardDraws: Int,
        val done: Int,
        val repeat: Int,
        /** 出现过的终端。 */
        val sources: Set<String> = emptySet(),
        /** 每个终端各自的进度。 */
        val sourceProgress: Map<String, TaskProgress> = emptyMap(),
    ) {
        /** 可自动上报：未完成且在白名单里。 */
        val automatable: Boolean
            get() = done < repeat && taskType in AUTOMATABLE_TYPES

        /** 上报用进度最高的终端，同进度优先 web。 */
        val reportSource: String
            get() = sourceProgress.entries.maxWithOrNull(
                compareBy<Map.Entry<String, TaskProgress>> { it.value.done }
                    .thenBy { DEVICES.indexOf(it.key).let { i -> if (i < 0) DEVICES.size else i } }
            )?.key ?: sources.firstOrNull() ?: "web"

        companion object {
            /** 可自动上报的任务类型白名单。 */
            val AUTOMATABLE_TYPES = setOf(
                "QUERY_INPUT", "USE_SKILL", "CREATE_SCHEDULED_TASK",
                "FIRST_CREATE_SCHEDULED_TASK", "CODE_MODE",
                "MEDIA_SUITE_CREATION", "SUITE",
                "PC_PUSH", "MOBILE_PUSH",
            )

            /** 查询任务时遍历的终端。 */
            val DEVICES = listOf("web", "pc", "android", "ios")
        }
    }

    /** 上报结果。 */
    data class TaskCompletion(
        val taskId: Int,
        val accepted: Boolean,
        val verified: Boolean,
        val message: String = "",
    )

    /** 最近一次成长计划调用的失败原因。成功时为空串。 */
    @Volatile
    var lastTaskError: String = ""
        private set

    /** 任务查询缓存：25 秒内复用；写操作成功后定点更新对应账号。 */
    private data class TaskCacheEntry(val fetchedAtMs: Long, val tasks: List<ActivityTask>)

    private val taskCache = java.util.concurrent.ConcurrentHashMap<String, TaskCacheEntry>()

    private const val TASK_CACHE_TTL_MS = 25_000L

    /** 一轮 4 端并行查询的总超时。 */
    private const val TASKS_FETCH_TIMEOUT_MS = 30_000L

    /** 强制失效某账号任务缓存，下次查询直打上游。 */
    fun invalidateTaskCache(uid: String) {
        taskCache.remove(uid)
    }

    /**
     * 拉取成长计划任务。
     *
     * web / pc / android / ios 并行请求，按 task_id 合并；命中短缓存直接返回。
     */
    suspend fun fetchActivityTasks(account: Account): List<ActivityTask>? =
        withContext(Dispatchers.IO) {
            val cached = taskCache[account.uid]
            if (cached != null && TimeSource.millis() - cached.fetchedAtMs < TASK_CACHE_TTL_MS) {
                return@withContext cached.tasks
            }
            val merged = LinkedHashMap<Int, ActivityTask>()
            var succeeded = 0
            val errors = mutableListOf<String>()
            // 4 端并行，各自独立错误隔离；总超时取消协程（异常向上传播，不伪装成功）
            kotlinx.coroutines.withTimeout(TASKS_FETCH_TIMEOUT_MS) {
                val results = kotlinx.coroutines.coroutineScope {
                    ActivityTask.DEVICES.map { dev ->
                        this.async {
                            dev to activityCall(account, WEB + EP_TASKS + "?device=" + dev, null)
                        }
                    }.let { kotlinx.coroutines.awaitAll(*it.toTypedArray()) }
                }
                // 按固定 device 顺序合并，无并发 map 竞态
                for ((dev, r) in results) {
                    if (r == null) {
                        errors.add(dev + ": " + lastTaskError)
                        continue
                    }
                    succeeded++
                    mergeDeviceTasks(merged, dev, r)
                }
            }
            lastTaskError = if (succeeded == 0) errors.joinToString("；") else ""
            if (succeeded == 0) return@withContext null
            val tasks = merged.values.toList()
            taskCache[account.uid] = TaskCacheEntry(TimeSource.millis(), tasks)
            tasks
        }

    /** 把单端响应的 groups/tasks 合并进总表。 */
    private fun mergeDeviceTasks(merged: LinkedHashMap<Int, ActivityTask>, dev: String, r: JSONObject) {
        val groups = r.optJSONArray("groups") ?: return
        for (i in 0 until groups.length()) {
            val g = groups.optJSONObject(i) ?: continue
            val gname = g.optString("group_name")
            val gcode = g.optString("group_code")
            val tasks = g.optJSONArray("tasks") ?: continue
            for (j in 0 until tasks.length()) {
                val t = tasks.optJSONObject(j) ?: continue
                val tid = t.optInt("task_id", 0)
                if (tid == 0) continue
                val done = t.optInt("completed_count", 0)
                val repeat = t.optInt("repeat_count", 1)
                val progress = TaskProgress(done, repeat)
                val old = merged[tid]
                if (old == null) {
                    merged[tid] = ActivityTask(
                        taskId = tid,
                        title = t.optString("title"),
                        subTitle = t.optString("sub_title"),
                        groupName = gname.ifEmpty { gcode },
                        groupCode = gcode,
                        taskType = t.optString("task_type"),
                        rewardPoints = t.optInt("reward_points", 0),
                        rewardDraws = t.optInt("reward_count", 0),
                        done = done,
                        repeat = repeat,
                        sources = setOf(dev),
                        sourceProgress = mapOf(dev to progress),
                    )
                } else {
                    val best = if (done > old.done) {
                        old.copy(done = done, repeat = repeat)
                    } else {
                        old
                    }
                    merged[tid] = best.copy(
                        rewardPoints = maxOf(old.rewardPoints, t.optInt("reward_points", 0)),
                        rewardDraws = maxOf(old.rewardDraws, t.optInt("reward_count", 0)),
                        sources = old.sources + dev,
                        sourceProgress = old.sourceProgress + (dev to progress),
                    )
                }
            }
        }
    }

    /** 在单端响应里定位某个任务的进度。 */
    private fun findTaskProgress(root: JSONObject, taskId: Int): TaskProgress? {
        val groups = root.optJSONArray("groups") ?: return null
        for (i in 0 until groups.length()) {
            val tasks = groups.optJSONObject(i)?.optJSONArray("tasks") ?: continue
            for (j in 0 until tasks.length()) {
                val t = tasks.optJSONObject(j) ?: continue
                if (t.optInt("task_id", 0) != taskId) continue
                return TaskProgress(t.optInt("completed_count", 0), t.optInt("repeat_count", 1))
            }
        }
        return null
    }

    /** 上报一个任务，并回查进度确认真的增加。 */
    suspend fun completeTask(account: Account, task: ActivityTask): TaskCompletion =
        withContext(Dispatchers.IO) {
            if (!task.automatable) {
                val why = if (task.done >= task.repeat) "任务已完成" else "该任务类型不在自动白名单"
                return@withContext TaskCompletion(task.taskId, false, false, why)
            }
            // 写操作前预检活动状态：未开放/未开始/已结束都不上报
            activityInactiveReason(account)?.let { why ->
                return@withContext TaskCompletion(task.taskId, false, false, why)
            }
            val body = JSONObject()
                .put("task_id", task.taskId)
                .put("source", task.reportSource)
            val resp = activityCall(account, WEB + EP_TASK_COMPLETE, body)
                ?: return@withContext TaskCompletion(
                    task.taskId, false, false, lastTaskError.ifEmpty { "上报请求失败" },
                )
            riskBlocked(resp)?.let { blocked ->
                return@withContext TaskCompletion(
                    task.taskId, true, false, "上游风控拦下了这次上报：" + blocked,
                )
            }
            // 只回查上报终端，定位该任务的真实进度，不拉 4 端全表
            val verifyRoot = activityCall(
                account, WEB + EP_TASKS + "?device=" + task.reportSource, null,
            )
            val progress = verifyRoot?.let { findTaskProgress(it, task.taskId) }
                ?: return@withContext TaskCompletion(
                    task.taskId, true, false, "上报已接受，但回查未找到该任务",
                )
            if (progress.done <= task.done || progress.done > progress.repeat) {
                return@withContext TaskCompletion(
                    task.taskId, true, false,
                    "上报已接受，但进度未从 " + task.done + " 增加（当前 " +
                        progress.done + "/" + progress.repeat + "）",
                )
            }
            // 成功后定点更新该账号缓存，不污染其它账号
            taskCache.computeIfPresent(account.uid) { _, entry ->
                entry.copy(tasks = entry.tasks.map { t ->
                    if (t.taskId == task.taskId) t.copy(done = progress.done, repeat = progress.repeat)
                    else t
                })
            }
            TaskCompletion(task.taskId, true, true)
        }

    /** 活动不可写的原因；可写或状态取不到时返回 null（不拦）。 */
    private fun activityInactiveReason(account: Account): String? {
        val r = webGet(account,
            WEB + EP_ACTIVITY_STATUS + "?activity_id=" + ACTIVITY_ID + "&activity_version=2",
            ChannelErrors.CHECKIN) ?: return null
        if (!r.optBoolean("enabled", false)) return "活动未开放"
        val now = TimeSource.millis()
        activityTimeMs(r.optString("start_time"))?.let { if (now < it) return "活动尚未开始" }
        activityTimeMs(r.optString("end_time"))?.let { if (now > it) return "活动已结束" }
        return null
    }

    private fun activityTimeMs(raw: String): Long? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        return runCatching { java.time.Instant.parse(t).toEpochMilli() }.getOrElse {
            runCatching { java.time.OffsetDateTime.parse(t).toInstant().toEpochMilli() }.getOrNull()
        }
    }

    /** 响应里的风控提示。 */
    private fun riskBlocked(root: JSONObject): String? {
        val notice = root.optJSONObject("notice")
            ?: root.optJSONObject("result")?.optJSONObject("notice")
            ?: return null
        val code = notice.optString("code").lowercase()
        val blocked = code.contains("antibot") || code.contains("risk") ||
            code.contains("blocked") || code.contains("forbidden")
        if (!blocked) return null
        return notice.optString("message").ifEmpty { code }
    }

    /** 成长计划接口调用，返回 result 对象。 */
    private fun activityCall(
        account: Account,
        url: String,
        body: JSONObject?,
    ): JSONObject? {
        val headers = webHeaders(account) +
            mapOf("Accept" to "application/json, text/plain, */*")
        val builder = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
        val req = if (body == null) {
            builder.get().build()
        } else {
            builder.post(body.toString().toRequestBody(JSON_MEDIA)).build()
        }
        return try {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                lastTaskError = "HTTP " + code + " " + text.take(120)
                RLog.w("Dumate", "成长计划失败 " + lastTaskError)
                return null
            }
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root == null) {
                lastTaskError = "响应不是 JSON"
                return null
            }
            if (root.optInt("code", OK_CODE) != OK_CODE ||
                !root.optBoolean("success", true)
            ) {
                lastTaskError = root.optString("message").ifEmpty {
                    "code=" + root.optInt("code")
                }
                RLog.w("Dumate", "成长计划失败 " + lastTaskError)
                return null
            }
            lastTaskError = ""
            root.optJSONObject("result") ?: root
        } catch (e: Exception) {
            lastTaskError = e.message ?: e.javaClass.simpleName
            RLog.e("Dumate", "成长计划请求异常", e)
            null
        }
    }

    // ── 抽奖 ────────────────────────────────────────────────────────

    /** 单次抽奖奖品。prizeValue 是积分/权益数量，上游未给时为 -1。 */
    data class LotteryResult(
        val prizeName: String,
        val prizeType: String,
        val prizeValue: Int,
        val remaining: Int,
    )

    /** 抽奖单抽结果。 */
    sealed class LotteryOutcome {
        /** 抽中。 */
        data class Won(val prize: LotteryResult) : LotteryOutcome()

        /** 剩余次数已用完。 */
        data class Exhausted(val remaining: Int) : LotteryOutcome()

        /** 上游风控拦下或活动不可写。 */
        data class Blocked(val reason: String) : LotteryOutcome()

        /** 请求失败或响应不合预期。 */
        data class Failed(val reason: String) : LotteryOutcome()
    }

    /** 批量抽奖结果：won 保留每次真实奖品，失败即停不伪装。 */
    data class LotteryBatch(
        val won: List<LotteryResult>,
        val remaining: Int,
        val message: String = "",
    )

    private const val EP_DRAW = "/api/dumate/activity/growth-plan/draw"

    private const val EP_DRAW_STATUS = "/api/dumate/activity/growth-plan/draw/status"

    /** 批量抽奖单次上限与间隔。 */
    private const val DRAW_MAX_PER_BATCH = 20

    private const val DRAW_INTERVAL_MS = 1200L

    /** 每账号抽奖互斥锁：同号并发只发一次抽奖请求序列。 */
    private val drawLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    /** 查剩余抽奖次数；取不到返回 -1。 */
    suspend fun drawRemaining(account: Account): Int = withContext(Dispatchers.IO) {
        val r = activityCall(account, WEB + EP_DRAW_STATUS + "?source=web", null)
        if (r == null || !r.has("remaining_draws")) return@withContext -1
        r.optInt("remaining_draws", -1)
    }

    /** 单抽一次；次数、奖品、剩余全部来自上游响应。 */
    suspend fun drawLottery(account: Account): LotteryOutcome = withContext(Dispatchers.IO) {
        val lock = drawLocks.computeIfAbsent(account.uid) { kotlinx.coroutines.sync.Mutex() }
        lock.withLock { drawLotteryLocked(account) }
    }

    /** 抽奖本体；调用方已持有该账号互斥锁。 */
    private fun drawLotteryLocked(account: Account): LotteryOutcome {
        activityInactiveReason(account)?.let { return LotteryOutcome.Blocked(it) }
        val resp = activityCall(account, WEB + EP_DRAW, JSONObject()
            .put("source", "web")
            .put("x-bce-request-id", java.util.UUID.randomUUID().toString()))
            ?: return LotteryOutcome.Failed(lastTaskError.ifEmpty { "抽奖请求失败" })
        riskBlocked(resp)?.let { return LotteryOutcome.Blocked("上游风控拦下了这次抽奖：" + it) }
        if (!resp.has("remaining_draws")) {
            return LotteryOutcome.Failed("抽奖响应缺少 remaining_draws：" + resp.toString().take(150))
        }
        val remaining = resp.optInt("remaining_draws", -1)
        val prizeName = resp.optString("prize_name")
        if (prizeName.isEmpty()) {
            return LotteryOutcome.Failed("抽奖响应缺少 prize_name：" + resp.toString().take(150))
        }
        val prize = LotteryResult(
            prizeName = prizeName,
            prizeType = resp.optString("prize_type"),
            prizeValue = if (resp.isNull("prize_value")) -1 else resp.optInt("prize_value", -1),
            remaining = remaining,
        )
        // 任务奖励随抽奖消耗变化，清掉该账号任务缓存
        taskCache.remove(account.uid)
        return LotteryOutcome.Won(prize)
    }

    /**
     * 批量抽奖：剩余次数来自 draw/status 上游值，抽到用完或失败即停；
     * 任一次失败时已中的奖品如实返回，message 带原因。
     */
    suspend fun drawLotteryAll(account: Account, max: Int = DRAW_MAX_PER_BATCH): LotteryBatch =
        withContext(Dispatchers.IO) {
            val lock = drawLocks.computeIfAbsent(account.uid) { kotlinx.coroutines.sync.Mutex() }
            lock.withLock {
                val left0 = drawRemaining(account)
                if (left0 < 0) {
                    return@withLock LotteryBatch(emptyList(), -1, "查询剩余次数失败：" + lastTaskError)
                }
                if (left0 == 0) return@withLock LotteryBatch(emptyList(), 0, "抽奖次数已用完")
                val won = mutableListOf<LotteryResult>()
                var left = left0
                var message = ""
                while (left > 0 && won.size < max) {
                    when (val r = drawLotteryLocked(account)) {
                        is LotteryOutcome.Won -> {
                            won.add(r.prize)
                            left = r.prize.remaining
                        }
                        is LotteryOutcome.Exhausted -> {
                            left = 0
                            message = "抽奖次数已用完"
                        }
                        is LotteryOutcome.Blocked -> {
                            message = r.reason
                            return@withLock LotteryBatch(won.toList(), left, message)
                        }
                        is LotteryOutcome.Failed -> {
                            message = r.reason
                            return@withLock LotteryBatch(won.toList(), left, message)
                        }
                    }
                    if (left > 0 && won.size < max) delay(DRAW_INTERVAL_MS)
                }
                LotteryBatch(won.toList(), left, message)
            }
        }
}
