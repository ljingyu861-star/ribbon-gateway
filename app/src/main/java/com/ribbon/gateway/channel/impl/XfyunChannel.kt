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
import com.ribbon.gateway.channel.auth.CookieCredential
import com.ribbon.gateway.channel.auth.CookieLoginChannel
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 讯飞星辰（xfyun）：工作台接口走 agent.xfyun.cn/xingchen-studio（cookie 鉴权），
 * 对话走 MAAS 网关（Bearer = 模型配置里的 api_key，cookie 一并带上）。
 * refreshToken 存整串 cookie，accessToken 存 api_key。
 */
object XfyunChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        // 每日登录积分走待领弹窗，一天一次
        checkin = CheckinCapability(daily = true, repeatable = false),
        refresh = RefreshCapability(
            supported = true,
            oneShot = false,
            lifespanMs = COOKIE_TTL_MS,
            renewAtPercent = 50,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "积分",
    )

    override val id = "xfyun"
    override val displayName = "讯飞星辰"
    override val vendor = "讯飞 · 星辰"
    override val brandColor = 0xFF1E6FFF

    /** cookie 登录：网页登录后用 cookie 换 api_key。 */
    override val loginKind = Channel.LoginKind.COOKIE

    /** 默认模型取 configs 里 is_current 的那条。 */
    override val defaultModel = "astronclaw-auto"

    /** 星辰工作台：额度 / 会员 / 模型配置 / 弹窗。 */
    private const val WORKSPACE = "https://agent.xfyun.cn/xingchen-studio"

    /** MAAS 网关：对话。与 WORKSPACE 不同域。 */
    private const val MAAS = "https://maas-api.cn-huabei-1.xf-yun.com"

    private const val EP_CREDITS = "/points/balance"

    private const val EP_MEMBERSHIP = "/membership/me"

    private const val EP_CHAT = "/v1/chat/completions"

    private const val EP_CONFIGS = "/bot/models/configs"

    private const val EP_USER_INFO = "/userInfo"

    private const val EP_POPUPS = "/client-popups/pending"

    private const val EP_POPUP_COMPLETE = "/client-popups/complete"

    private const val EP_PLAN_CONFIG = "/membership/plan-config"

    private const val EP_POINTS_DETAILS = "/points/details"

    private const val EP_DOWNLOAD_CLAIM = "/client-download-reward/claim"

    private const val STUDIO_VERSION = "3.4.4"

    private const val CLIENT_TYPE = "21"

    private const val UA = "AStudio/3.4.4"

    /** cookie 寿命。 */
    private const val COOKIE_TTL_MS = 365L * 24L * 60L * 60L * 1000L

    /** 成功码是数字 0，配合 flag=true。 */
    private const val OK_CODE = 0

    private const val CODE_QUOTA = 11200
    private const val CODE_SESSION_INVALID = 1002
    private const val CODE_SESSION_EXPIRED = 1005
    private const val CODE_LOGIN_ABNORMAL = 80000
    private const val CODE_PARAM_INVALID = 19901001

    /** 弹窗已不存在（今日已领 / 重复领取）。 */
    private const val CODE_POPUP_GONE = 11003001

    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    /** (账号 uid, 模型 id) → base_url，避免同渠道账号互相覆盖上游地址。 */
    private data class AccountModel(val uid: String, val model: String)

    @Volatile
    private var modelBaseUrls: Map<AccountModel, String> = emptyMap()

    private val modelBaseUrlsLock = Any()

    private fun cacheBaseUrls(account: Account, bases: Map<String, String>) {
        if (bases.isEmpty()) return
        synchronized(modelBaseUrlsLock) {
            modelBaseUrls = modelBaseUrls + bases.mapKeys { AccountModel(account.uid, it.key) }
        }
    }

    /** 上游调用失败：带 HTTP 码与业务码，供分类与幂等判断。 */
    private class WsError(val httpCode: Int, val bizCode: Int, message: String) : Exception(message)

    // ── cookie ────────────────────────────────────────────────────────

    /** 账号里的会话 cookie。 */
    private fun cookieOf(account: Account): String = canonicalCookie(account.refreshToken)

    /** 捕获体 → 规范 cookie：去掉分段与换行，补上 sso_sessionid 键。 */
    private fun canonicalCookie(raw: String): String {
        val clean = CookieCredential.split(raw).cookie.replace("\r", "").replace("\n", "").trim()
        if (clean.isEmpty()) return ""
        val sso = CookieCredential.cookieValue(clean, "ssoSessionId")
            .ifEmpty { CookieCredential.cookieValue(clean, "sso_sessionid") }
        if (sso.isEmpty()) return clean
        if (CookieCredential.cookieValue(clean, "sso_sessionid").isNotEmpty()) return clean
        return "sso_sessionid=$sso; $clean"
    }

    /** 稳定 uid 的种子：account_id 优先，其次会话 id。 */
    private fun seedOf(cookie: String): String =
        CookieCredential.cookieValue(cookie, "account_id")
            .ifEmpty { CookieCredential.cookieValue(cookie, "ssoSessionId") }
            .ifEmpty { CookieCredential.cookieValue(cookie, "sso_sessionid") }

    private fun uidOf(seed: String): String = "xfyun-" + sha256Prefix(seed)

    private fun sha256Prefix(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }

    /** accessToken 里误存了 cookie 时不当 Bearer 用。 */
    private fun looksLikeCookie(v: String): Boolean =
        v.contains("sso_sessionid", ignoreCase = true) ||
            v.contains("ssoSessionId", ignoreCase = true)

    // ── 工作台请求 ────────────────────────────────────────────────────

    /** 工作台通用头，cookie 鉴权。 */
    private fun workHeaders(cookie: String): Map<String, String> = mapOf(
        "Accept" to "application/json, text/plain, */*",
        "Cookie" to cookie,
        "clientType" to CLIENT_TYPE.ifEmpty { "21" },
        "X-Client-Type" to "web",
        "studioVersion" to STUDIO_VERSION.ifEmpty { "3.4.4" },
        "Lang-Code" to "zh",
        "User-Agent" to UA.ifEmpty { "AStudio/3.4.4" },
    )

    /** 弹窗类接口的头。 */
    private fun popupHeaders(cookie: String): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "Cookie" to cookie,
        "clientType" to "21",
        "X-Client-Type" to "web",
        "studioVersion" to STUDIO_VERSION.ifEmpty { "3.4.4" },
        "Lang-Code" to "zh",
        "User-Agent" to "AStudio/3.7.0",
    )

    private fun codeValue(v: Any?): Int = when (v) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull() ?: -1
        else -> -1
    }

    private fun descOf(root: JSONObject): String =
        root.optString("desc").ifEmpty { root.optString("message") }
            .ifEmpty { "code=" + root.opt("code") }

    /** 发一次工作台请求，失败抛 [WsError]。 */
    private fun wsCall(
        cookie: String,
        path: String,
        method: String,
        body: JSONObject?,
        headers: Map<String, String>,
    ): JSONObject {
        val post = method == "POST"
        var last: WsError? = null
        // GET 先 Cookie 鉴权，被拒再换 Authorization 头重试；POST 只用 Cookie
        for (mode in listOf("cookie", "header")) {
            if (post && mode == "header") break
            val h = if (mode == "cookie") headers
                else headers - "Cookie" + ("Authorization" to cookie)
            when (val r = wsCallOnce(path, method, body, h)) {
                is WsOutcome.Ok -> return r.root
                is WsOutcome.Err -> {
                    last = r.error
                    if (!authRejected(r.error)) break
                }
            }
        }
        throw last ?: WsError(-1, -1, "上游没有返回可用数据")
    }

    /** 单次工作台请求的结果。 */
    private sealed class WsOutcome {
        data class Ok(val root: JSONObject) : WsOutcome()
        data class Err(val error: WsError) : WsOutcome()
    }

    /** 单次请求；成功 Ok，失败 Err。 */
    private fun wsCallOnce(
        path: String,
        method: String,
        body: JSONObject?,
        headers: Map<String, String>,
    ): WsOutcome {
        val builder = try {
            Request.Builder().url(WORKSPACE + path).headers(headers.toHeaders())
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            return WsOutcome.Err(WsError(-1, -1, "请求构造失败：" + (e.message ?: e.javaClass.simpleName)))
        }
        if (method == "POST") {
            builder.post((body ?: JSONObject()).toString().toRequestBody(JSON_TYPE))
        } else {
            builder.get()
        }
        val got = try {
            Http.client.newCall(builder.build()).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            return WsOutcome.Err(WsError(-1, -1, "网络请求失败：" + (e.message ?: e.javaClass.simpleName)))
        }
        val (httpCode, text) = got
        if (httpCode !in 200..299) {
            return WsOutcome.Err(WsError(httpCode, -1, "HTTP $httpCode " + text.take(120)))
        }
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return WsOutcome.Err(WsError(httpCode, -1, "响应不是 JSON：" + text.take(120)))
        val biz = codeValue(root.opt("code"))
        if (biz != OK_CODE || (root.has("flag") && !root.optBoolean("flag", true))) {
            return WsOutcome.Err(WsError(httpCode, biz, descOf(root)))
        }
        return WsOutcome.Ok(root)
    }

    private fun wsGet(cookie: String, path: String): JSONObject =
        wsCall(cookie, path, "GET", null, workHeaders(cookie))

    private fun popupGet(cookie: String, path: String): JSONObject =
        wsCall(cookie, path, "GET", null, popupHeaders(cookie))

    private fun popupPost(cookie: String, path: String, body: JSONObject): JSONObject =
        wsCall(cookie, path, "POST", body, popupHeaders(cookie))

    /** 是否凭据失效类错误。 */
    private fun authRejected(e: WsError): Boolean =
        e.httpCode == 401 || e.httpCode == 403 ||
            e.bizCode == CODE_LOGIN_ABNORMAL || e.bizCode == CODE_SESSION_INVALID ||
            e.bizCode == CODE_SESSION_EXPIRED

    private fun msgOf(e: Exception): String = e.message ?: e.javaClass.simpleName

    private fun report(uid: String, category: String, message: String) {
        ChannelErrors.reportFor(id, uid, category, message)
    }

    // ── 模型配置 ──────────────────────────────────────────────────────

    /** 模型配置列表。 */
    private fun configList(cookie: String): List<JSONObject> {
        val arr = wsGet(cookie, EP_CONFIGS).optJSONArray("data") ?: return emptyList()
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        return out
    }

    /** 从配置列表取 api_key：当前模型优先，其次默认模型，最后任意一条。 */
    private fun bearerOf(list: List<JSONObject>): String {
        fun keyOf(o: JSONObject): String =
            o.optString("api_key").ifEmpty { o.optString("apiKey") }
        for (prefer in listOf(true, false)) {
            for (m in list) {
                val hit = if (prefer) {
                    m.optBoolean("is_current", false) || m.optBoolean("isCurrent", false)
                } else {
                    m.optBoolean("is_default", false) || m.optBoolean("isDefault", false)
                }
                if (!hit) continue
                val k = keyOf(m)
                if (k.isNotEmpty()) return k
            }
        }
        for (m in list) {
            val k = keyOf(m)
            if (k.isNotEmpty()) return k
        }
        return ""
    }

    /** 拉模型列表：缓存 base_url，把 name / point_multiplier 写进 ModelCatalog。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) {
            report(account.uid, ChannelErrors.MODELS, "账号没有 Cookie，请重新登录")
            return@withContext emptyList()
        }
        val list = try {
            configList(cookie)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            report(account.uid, ChannelErrors.MODELS, msgOf(e))
            return@withContext emptyList()
        }
        if (list.isEmpty()) {
            report(account.uid, ChannelErrors.MODELS, "模型配置为空")
            return@withContext emptyList()
        }
        // 元数据映射：name/display_name 取可读名，非默认模型加「· 按套餐可用」后缀，
        // point_multiplier → credits（x倍数）。
        val bases = HashMap<String, String>()
        val rows = ArrayList<Pair<Boolean, JSONObject>>(list.size)
        for (m in list) {
            val mid = m.optString("model").ifEmpty { m.optString("id") }
            if (mid.isEmpty()) continue
            val current = m.optBoolean("is_current", false) || m.optBoolean("isCurrent", false) ||
                m.optBoolean("is_default", false) || m.optBoolean("isDefault", false)
            val base = m.optString("base_url").ifEmpty { m.optString("baseUrl") }.trim()
            if (base.isNotEmpty()) bases[mid] = base
            val rawName = m.optString("name")
                .ifEmpty { m.optString("display_name") }
                .ifEmpty { m.optString("displayName") }
                .ifEmpty { m.optString("model_name") }
                .ifEmpty { m.optString("modelName") }
            val name = if (rawName.isBlank() || rawName == mid || rawName == mid.substringAfterLast('/')) {
                com.ribbon.gateway.data.ModelCatalog.prettyName(mid)
            } else rawName
            val o = JSONObject()
                .put("id", mid)
                .put("name", if (current) name else "$name · 按套餐可用")
            // point_multiplier 上游是 "x2.0" 字符串形态，剥前缀转数字
            val rateRaw = m.optString("point_multiplier")
                .ifEmpty { m.optString("pointMultiplier") }
                .trim().removePrefix("x").removePrefix("X")
            val rate = rateRaw.toDoubleOrNull() ?: -1.0
            if (rate > 0) {
                o.put("credits", if (rate == Math.floor(rate)) "x" + rate.toLong() else "x$rate")
            }
            rows.add(current to o)
        }
        cacheBaseUrls(account, bases)
        val sorted = rows.sortedByDescending { it.first }.map { it.second }
        com.ribbon.gateway.data.ModelCatalog.put(
            com.ribbon.gateway.data.ModelCatalog.beginFetch(id), sorted,
        )
        ChannelErrors.clearFor(id, account.uid, ChannelErrors.MODELS)
        sorted.map { it.optString("id") }
    }

    // ── 登录 ──────────────────────────────────────────────────────────

    /**
     * cookie → 可用账号：configs 取 api_key 当 Bearer，整串 cookie 存 refreshToken，
     * 昵称取 /userInfo；取不到 api_key 返回 null。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val cookie = canonicalCookie(raw)
            if (cookie.isEmpty()) return@withContext null
            val seed = seedOf(cookie)
            if (seed.isEmpty()) {
                RLog.w("Xfyun", "cookie 里没有 account_id / 会话 id")
                return@withContext null
            }
            val list = try {
                configList(cookie)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                report("", ChannelErrors.MODELS, msgOf(e))
                RLog.w("Xfyun", "模型配置获取失败：" + msgOf(e))
                return@withContext null
            }
            val bearer = bearerOf(list)
            if (bearer.isEmpty()) {
                report("", ChannelErrors.MODELS, "登录成功但模型配置里没有 api_key")
                RLog.w("Xfyun", "cookie 有效但模型配置里没有 api_key")
                return@withContext null
            }
            val info = runCatching {
                wsGet(cookie, EP_USER_INFO).optJSONObject("data")?.optJSONObject("userInfo")
            }.getOrNull()
            val nick = nickname.ifEmpty {
                info?.optString("nickname").orEmpty()
                    .ifEmpty { info?.optString("nickName").orEmpty() }
                    .ifEmpty { info?.optString("mobile").orEmpty() }
                    .ifEmpty { info?.optString("telephone").orEmpty() }
            }.ifEmpty { "星辰 " + seed.takeLast(6) }
            Account(
                uid = uidOf(seed),
                provider = id,
                nickname = nick,
                accessToken = bearer,
                refreshToken = cookie,
                expiresAtMs = TimeSource.millis() + COOKIE_TTL_MS,
                issuedAtMs = TimeSource.millis(),
            )
        }

    // ── 对话 ──────────────────────────────────────────────────────────

    /** 对话用的 api_key：账号里有就用，没有（导入的老账号）现取一次。 */
    private fun bearerFor(account: Account, cookie: String): String {
        val stored = account.accessToken
        if (stored.isNotEmpty() && !looksLikeCookie(stored)) return stored
        return runCatching { bearerOf(configList(cookie)) }.getOrDefault("")
    }

    /** 对话地址：configs 的 base_url 自带版本段，只补 chat/completions。 */
    private fun chatUrl(account: Account, model: String): String {
        val cached = modelBaseUrls[AccountModel(account.uid, model)]?.takeIf { it.isNotEmpty() }
        return if (cached != null) {
            cached.trimEnd('/') + "/chat/completions"
        } else {
            MAAS + EP_CHAT
        }
    }

    /** 出站请求体：强制流式，补默认模型，去掉本地缓存字段。 */
    private fun outgoingPayload(body: JSONObject): String = JSONObject(body.toString()).apply {
        remove("prompt_cache_key")
        remove("_ap_cache_session")
        put("stream", true)
        if (optString("model").isEmpty()) put("model", defaultModel)
    }.toString()

    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            val cookie = cookieOf(account)
            if (cookie.isEmpty()) {
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.AuthInvalid,
                    message = "账号没有 Cookie，请重新登录",
                )
            }
            val model = body.optString("model").ifEmpty { defaultModel }
            val bearer = bearerFor(account, cookie)
            if (bearer.isEmpty()) {
                report(account.uid, ChannelErrors.CHAT, "模型配置里没有 api_key，请重新登录")
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.AuthInvalid,
                    message = "取不到 api_key，请重新登录",
                )
            }
            // 当前账号当前模型缓存为空时补取，不读取其它账号的上游地址。
            if (modelBaseUrls[AccountModel(account.uid, model)] == null) {
                runCatching {
                    val bases = HashMap<String, String>()
                    for (m in configList(cookie)) {
                        val mid = m.optString("model").ifEmpty { m.optString("id") }
                        val base = m.optString("base_url").ifEmpty { m.optString("baseUrl") }.trim()
                        if (mid.isNotEmpty() && base.isNotEmpty()) bases[mid] = base
                    }
                    cacheBaseUrls(account, bases)
                }
            }
            val req = try {
                Request.Builder()
                    .url(chatUrl(account, model))
                    .headers(
                        mapOf(
                            "Authorization" to "Bearer $bearer",
                            "Cookie" to cookie,
                            "Content-Type" to "application/json",
                            "Accept" to "text/event-stream, application/json",
                            "Accept-Encoding" to "identity",
                        ).toHeaders()
                    )
                    .post(outgoingPayload(body).toRequestBody(JSON_TYPE))
                    .build()
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.Unknown,
                    message = "请求构造失败：" + msgOf(e),
                )
            }
            val resp = try {
                Http.chatClient.newCall(req).executeCancellable()
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                RLog.e("Xfyun", "对话请求失败", e)
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.Unknown, message = msgOf(e),
                )
            }
            if (!resp.isSuccessful) {
                val err = resp.readTextCancellable()
                val httpCode = resp.code
                val retryAfter = resp.header("Retry-After")
                report(account.uid, ChannelErrors.CHAT, "HTTP $httpCode " + err.take(120))
                return@withContext ChatResult.Failed(
                    code = httpCode,
                    kind = kindOf(httpCode, err),
                    message = "HTTP $httpCode: " + err.take(200),
                    raw = err,
                    retryAfter = retryAfter,
                )
            }
            val ctype = resp.header("Content-Type").orEmpty()
            if (ctype.contains("event-stream", ignoreCase = true)) {
                val stream = resp.body?.byteStream()
                if (stream == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游没有响应体",
                    )
                }
                ChannelErrors.clearFor(id, account.uid, ChannelErrors.CHAT)
                return@withContext ChatResult.Streaming(
                    stream = stream,
                    contentType = ctype,
                    headers = resp.headers.toMap(),
                )
            }
            // 200 但不是 SSE：整段 completion 转成 chunk，否则按错误处理。
            val text = resp.readTextCancellable()
            val sse = sseOfCompletion(text, model)
            if (sse != null) {
                ChannelErrors.clearFor(id, account.uid, ChannelErrors.CHAT)
                return@withContext ChatResult.Streaming(
                    stream = java.io.ByteArrayInputStream(sse.toByteArray(Charsets.UTF_8)),
                    contentType = "text/event-stream",
                    headers = resp.headers.toMap(),
                )
            }
            report(account.uid, ChannelErrors.CHAT, "上游返回非对话格式：" + text.take(120))
            ChatResult.Failed(
                code = resp.code,
                kind = kindOf(resp.code, text),
                message = "上游返回非对话格式：" + text.take(160),
                raw = text,
            )
        }

    /** 业务码优先的错误分类；裸 403 无业务码不判凭据失效，其余交统一分类器。 */
    private fun kindOf(httpCode: Int, text: String): ErrorKind {
        val biz = runCatching { codeValue(JSONObject(text).opt("code")) }.getOrDefault(-1)
        return when {
            biz == CODE_QUOTA || httpCode == 402 -> ErrorKind.Quota
            biz == CODE_LOGIN_ABNORMAL || biz == CODE_SESSION_INVALID ||
                biz == CODE_SESSION_EXPIRED -> ErrorKind.AuthInvalid
            biz == CODE_PARAM_INVALID -> ErrorKind.ParamError
            httpCode == 401 -> ErrorKind.AuthInvalid
            httpCode == 403 && biz < 0 -> ErrorKind.Unknown
            httpCode == 403 -> ErrorKind.AuthInvalid
            httpCode == 429 || biz == 429 -> ErrorKind.RateLimited
            httpCode == 400 || httpCode == 422 -> ErrorKind.ParamError
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }

    /** 非流式 completion → OpenAI chunk 序列。不是对话 JSON 时返回 null。 */
    private fun sseOfCompletion(text: String, requestedModel: String): String? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (root.optJSONObject("error") != null) return null
        val first = root.optJSONArray("choices")?.optJSONObject(0) ?: return null
        val id = root.optString("id").ifEmpty { "chatcmpl-xfyun" }
        val created = root.optLong("created", TimeSource.millis() / 1000)
        val model = root.optString("model").ifEmpty { requestedModel }
        val msg = first.optJSONObject("message") ?: JSONObject()

        val delta = JSONObject()
        (msg.opt("role") as? String)?.let { delta.put("role", it) }
        if (msg.has("content")) delta.put("content", msg.opt("content") ?: JSONObject.NULL)
        (msg.opt("reasoning_content") as? String)?.let { delta.put("reasoning_content", it) }
        val toolCalls = msg.optJSONArray("tool_calls")
        if (toolCalls != null && toolCalls.length() > 0) {
            val indexed = JSONArray()
            for (i in 0 until toolCalls.length()) {
                val call = toolCalls.optJSONObject(i) ?: continue
                indexed.put(JSONObject(call.toString())
                    .put("index", (call.opt("index") as? Number)?.toInt() ?: i))
            }
            if (indexed.length() > 0) delta.put("tool_calls", indexed)
        }

        fun head(): JSONObject = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", created)
            .put("model", model)

        val sb = StringBuilder()
        sb.append("data: ").append(head().put("choices", JSONArray().put(
            JSONObject().put("index", 0).put("delta", delta)
                .put("finish_reason", JSONObject.NULL))).toString()).append("\n\n")
        val reason = (first.opt("finish_reason") as? String)
            ?.takeIf { it.isNotEmpty() } ?: "stop"
        val finish = head().put("choices", JSONArray().put(
            JSONObject().put("index", 0).put("delta", JSONObject())
                .put("finish_reason", reason)))
        root.optJSONObject("usage")?.let { finish.put("usage", it) }
        sb.append("data: ").append(finish.toString()).append("\n\n")
        sb.append("data: [DONE]\n\n")
        return sb.toString()
    }

    // ── 额度 ──────────────────────────────────────────────────────────

    /**
     * 额度查询，cookie 鉴权。data 含 totalBalance / memberBalance / buyBalance /
     * activityBalance；分项列出：会员 / 购买 / 活动赠送 / 星火积分。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) {
            report(account.uid, ChannelErrors.CREDITS, "账号没有 Cookie，请重新登录")
            return@withContext null
        }
        val d = try {
            wsGet(cookie, EP_CREDITS).optJSONObject("data")
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            report(account.uid, ChannelErrors.CREDITS, msgOf(e))
            return@withContext null
        } ?: run {
            report(account.uid, ChannelErrors.CREDITS, "积分响应里没有 data")
            return@withContext null
        }
        // 通用与星火两套积分分开计；余额字段全缺判失败，不落 0
        val total = numOf(d, "totalBalance", "totalAmount")
        val spark = numOf(d, "sparkTotalBalance", "sparkTotalAmount")
        if (total == null && spark == null) {
            report(account.uid, ChannelErrors.CREDITS, "积分响应里没有可识别的余额字段")
            return@withContext null
        }
        val sum = (total ?: 0.0).coerceAtLeast(0.0) + (spark ?: 0.0).coerceAtLeast(0.0)
        val packages = mutableListOf<CreditPackage>()

        val member = d.optDouble("memberBalance", 0.0)
        if (member > 0) {
            packages.add(CreditPackage("会员额度", member, d.optDouble("memberTotal", member), 0.0, "积分"))
        }
        val buy = d.optDouble("buyBalance", 0.0)
        if (buy > 0) {
            packages.add(CreditPackage("购买额度", buy, d.optDouble("buyTotal", buy), 0.0, "积分"))
        }
        val activity = d.optDouble("activityBalance", 0.0)
        if (activity > 0) {
            packages.add(CreditPackage("活动赠送", activity, d.optDouble("activityTotal", activity), 0.0, "积分"))
        }
        if (spark != null && spark > 0) {
            packages.add(CreditPackage("星火积分", spark, numOf(d, "sparkTotalAmount") ?: spark, 0.0, "积分"))
        }
        if (packages.isEmpty() && sum > 0) {
            packages.add(CreditPackage("可用积分", sum, sum, 0.0, "积分"))
        }
        ChannelErrors.clearFor(id, account.uid, ChannelErrors.CREDITS)
        Credits(total = sum, unit = "积分", packages = packages)
    }

    /** 依次取第一个存在且有限的数字字段。 */
    private fun numOf(o: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            if (!o.has(k)) continue
            val v = o.optDouble(k, Double.NaN)
            if (!v.isNaN() && v.isFinite()) return v
        }
        return null
    }

    /** 余额标量（通用 + 星火），签到前后对比用。取不到返回 -1。 */
    private fun totalOf(cookie: String): Double = runCatching {
        val d = popupGet(cookie, EP_CREDITS).optJSONObject("data") ?: return@runCatching -1.0
        val total = numOf(d, "totalBalance", "totalAmount") ?: -1.0
        val spark = numOf(d, "sparkTotalBalance", "sparkTotalAmount") ?: -1.0
        if (total < 0 && spark < 0) -1.0
        else total.coerceAtLeast(0.0) + spark.coerceAtLeast(0.0)
    }.getOrDefault(-1.0)

    // ── 签到与一次性奖励 ──────────────────────────────────────────────

    /** 待领弹窗里的每日登录奖励。 */
    private fun dailyReward(pending: JSONObject): JSONObject? {
        val arr = pending.optJSONArray("data") ?: return null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("componentType") == "DAILY_REWARD_DIALOG") return o
        }
        return null
    }

    /** 每日登录积分：读待领弹窗 → 确认领取 → 对比余额。 */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) {
            return@withContext CheckinResult.Failed("账号没有 Cookie，请重新登录")
        }
        val pending = try {
            popupGet(cookie, EP_POPUPS)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            report(account.uid, ChannelErrors.CHECKIN, msgOf(e))
            return@withContext CheckinResult.Failed(msgOf(e))
        }
        val dialog = dailyReward(pending) ?: return@withContext CheckinResult.AlreadyClaimed
        val before = totalOf(cookie)
        try {
            popupPost(
                cookie, EP_POPUP_COMPLETE,
                JSONObject()
                    .put("popupId", dialog.optInt("popupId", 0))
                    .put("instanceKey", dialog.optString("instanceKey")),
            )
        } catch (e: WsError) {
            if (e.bizCode == CODE_POPUP_GONE) return@withContext CheckinResult.AlreadyClaimed
            report(account.uid, ChannelErrors.CHECKIN, msgOf(e))
            return@withContext CheckinResult.Failed(msgOf(e))
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            report(account.uid, ChannelErrors.CHECKIN, msgOf(e))
            return@withContext CheckinResult.Failed(msgOf(e))
        }
        val after = totalOf(cookie)
        ChannelErrors.clearFor(id, account.uid, ChannelErrors.CHECKIN)
        if (before < 0 || after < 0) {
            return@withContext CheckinResult.Failed(
                "已提交领取，但余额读取失败，无法确认是否到账，请稍后到积分页核对"
            )
        }
        val delta = after - before
        when {
            delta > 0 -> CheckinResult.Claimed(delta, "积分")
            delta == 0.0 -> CheckinResult.AlreadyClaimed
            else -> CheckinResult.Failed("余额异常下降，请到积分页核对")
        }
    }

    /** 一次性任务。claimed=null 表示查不到状态。 */
    data class RewardTask(
        val key: String,
        val title: String,
        val points: Int,
        val claimed: Boolean?,
    )

    /** 一次性任务列表：客户端下载奖励。 */
    suspend fun rewardTasks(account: Account): List<RewardTask>? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) {
            report(account.uid, ChannelErrors.CHECKIN, "账号没有 Cookie，请重新登录")
            return@withContext null
        }
        try {
            popupGet(cookie, EP_POPUPS)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            report(account.uid, ChannelErrors.CHECKIN, msgOf(e))
            return@withContext null
        }
        // 积分明细里出现过「下载奖励」即已领过；明细取不到时状态未知。
        val reasons = runCatching {
            val d = popupGet(cookie, EP_POINTS_DETAILS).optJSONObject("data")
            val items = d?.optJSONArray("items") ?: JSONArray()
            (0 until items.length()).mapNotNull { i ->
                items.optJSONObject(i)?.optString("reason")?.takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
        listOf(
            RewardTask(
                key = "download_reward",
                title = "客户端下载奖励",
                points = 1000,
                claimed = reasons?.any { it.contains("下载奖励") },
            )
        )
    }

    /** 领一次性任务，按领取前后余额差判定结果。 */
    suspend fun claimReward(account: Account, key: String): CheckinResult =
        withContext(Dispatchers.IO) {
            if (key != "download_reward") {
                return@withContext CheckinResult.Failed("未知任务：$key")
            }
            val cookie = cookieOf(account)
            if (cookie.isEmpty()) {
                return@withContext CheckinResult.Failed("账号没有 Cookie，请重新登录")
            }
            val before = totalOf(cookie)
            try {
                popupPost(cookie, EP_DOWNLOAD_CLAIM, JSONObject())
            } catch (e: WsError) {
                if (e.bizCode == CODE_POPUP_GONE) return@withContext CheckinResult.AlreadyClaimed
                report(account.uid, ChannelErrors.CHECKIN, msgOf(e))
                return@withContext CheckinResult.Failed(msgOf(e))
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                report(account.uid, ChannelErrors.CHECKIN, msgOf(e))
                return@withContext CheckinResult.Failed(msgOf(e))
            }
            val after = totalOf(cookie)
            ChannelErrors.clearFor(id, account.uid, ChannelErrors.CHECKIN)
            if (before < 0 || after < 0) {
                return@withContext CheckinResult.Failed(
                    "已提交领取，但余额读取失败，无法确认是否到账，请稍后到积分页核对"
                )
            }
            val delta = after - before
            when {
                delta > 0 -> CheckinResult.Claimed(delta, "积分")
                delta == 0.0 -> CheckinResult.AlreadyClaimed
                else -> CheckinResult.Failed("余额异常下降，请到积分页核对")
            }
        }

    /** 每日可领积分，按当前套餐取。 */
    suspend fun dailyPoints(account: Account): Int = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) return@withContext 0
        val planCode = runCatching {
            wsGet(cookie, EP_MEMBERSHIP).optJSONObject("data")?.optString("planCode").orEmpty()
        }.getOrDefault("")
        runCatching {
            val plans = popupGet(cookie, EP_PLAN_CONFIG).optJSONObject("data")
                ?.optJSONArray("plans") ?: return@runCatching 0
            var fallback = 0
            for (i in 0 until plans.length()) {
                val o = plans.optJSONObject(i) ?: continue
                val pts = o.optInt("dailyLoginPoints", 0)
                if (pts <= 0) continue
                val code = o.optString("planCode")
                if (planCode.isNotEmpty() && code.equals(planCode, ignoreCase = true)) {
                    return@runCatching pts
                }
                if (fallback == 0) fallback = pts
            }
            fallback
        }.getOrDefault(0)
    }

    // ── 续期 ──────────────────────────────────────────────────────────

    /** 续期：cookie 仍有效就重取 api_key 并顺延有效期。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) {
            throw RefreshFailure.TokenExpired("账号没有 Cookie，请重新登录")
        }
        val list = try {
            configList(cookie)
        } catch (e: WsError) {
            if (authRejected(e)) throw RefreshFailure.TokenExpired(msgOf(e))
            throw RefreshFailure.Other(msgOf(e))
        } catch (e: java.io.IOException) {
            throw RefreshFailure.Network(msgOf(e))
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw RefreshFailure.Other(msgOf(e))
        }
        val bearer = bearerOf(list)
        if (bearer.isEmpty()) {
            throw RefreshFailure.TokenExpired("模型配置里没有 api_key，请重新登录")
        }
        val bases = HashMap<String, String>()
        for (m in list) {
            val mid = m.optString("model").ifEmpty { m.optString("id") }
            val base = m.optString("base_url").ifEmpty { m.optString("baseUrl") }.trim()
            if (mid.isNotEmpty() && base.isNotEmpty()) bases[mid] = base
        }
        cacheBaseUrls(account, bases)
        account.copy(
            accessToken = bearer,
            refreshToken = cookie,
            expiresAtMs = TimeSource.millis() + COOKIE_TTL_MS,
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }
}