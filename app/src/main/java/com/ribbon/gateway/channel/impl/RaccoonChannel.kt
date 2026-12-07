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
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.CookieLoginChannel
import com.ribbon.gateway.channel.auth.SmsProtocol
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
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Raccoon（小浣熊）。
 *
 * ## 端点
 * - 对话：`POST https://xiaohuanxiong.com/api/web/llm/v2/chat/completions`
 * - 登录：`POST /api/web/auth/v1/send_sms` → `POST /api/web/auth/v1/login_with_sms`
 *
 * ## 关键约束
 * 1. **Bearer 鉴权**
 * 2. **JWT 过期时间**：从 access_token 的 payload.exp 读
 * 3. **手机号密文**：AES-128-CFB，base64(iv + 密文)
 */
object RaccoonChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel, SmsProtocol {

    override val capabilities = ChannelCapabilities(
        // 签到入口是每日登录奖励，不是一次性
        checkin = CheckinCapability(daily = true),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 86400_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        creditUnit = "积分",
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "raccoon"
    override val displayName = "Raccoon"
    override val vendor = "商汤 · 小浣熊"
    override val brandColor = 0xFF8B5CF6
    override val defaultModel = "sn-sensenova-6-8-flash-lite"
    // 网页登录：官网完成滑块+短信后下发 xhx_token cookie，捕获换账号。
    // 短信直连路径（SmsProtocol）保留给导入工具，界面不走它。
    override val loginKind = Channel.LoginKind.COOKIE

    /** 主域名。 */
    private const val BASE = "https://xiaohuanxiong.com"

    private const val EP_CHAT = "/api/web/llm/v2/chat/completions"

    private const val EP_MODELS = "/api/web/llm/v2/model_catalog"

    /** 发送短信验证码。 */
    private const val EP_SEND_SMS = "/api/web/auth/v1/send_sms"

    /** 短信验证码换凭据。 */
    private const val EP_LOGIN_SMS = "/api/web/auth/v1/login_with_sms"

    private const val EP_REFRESH = "/api/web/auth/v1/refresh"

    /** 网页初始化端点：带 available_points 余额与每日积分发放弹窗。 */
    private const val EP_SETTING_INFO = "/api/web/office/v3/setting_info"

    private const val EP_LOGIN_GRANT = "/api/web/desktop/v1/login/points/grant"

    private const val EP_LOGIN_TASKS = "/api/web/points/v1/tasks"

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val MOBILE_UA = "Raccoon/1.0.35 (Android)"

    /** 客户端 UA（对话与登录用）。 */
    private const val CLIENT_UA = "Raccoon Work/1.0.35 (Windows)"

    private const val CLIENT_PLATFORM = "desktop-windows"

    private const val CLIENT_VERSION = "v1.0.35"

    /** 手机号密文的 AES 密钥。 */
    private const val PHONE_SECRET = "senseraccoon2023"

    /** 阿里云滑块验证码参数，发码前由界面写入。 */
    @Volatile
    var captchaParamValue: String = ""

    override val requiresCaptcha: Boolean get() = true

    override fun setCaptchaParam(param: String) {
        captchaParamValue = param
    }

    /** 各任务的满额积分。上游不返回，用固定默认值。 */
    private val TASK_POINTS = mapOf(
        "register_pack" to 3000,
        "desktop_login" to 3000,
        "mobile_login" to 3000,
        "active_7d" to 1000,
        "first_payment" to 2000,
    )

    /** 对话请求头。 */
    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "application/json",
        "Authorization" to "Bearer ${account.accessToken}",
        "X-Org-Code" to account.enterpriseId,
        "X-Raccoon-Language" to "zh",
        "X-Client-Platform" to CLIENT_PLATFORM,
        "X-Client-Version" to CLIENT_VERSION,
        "User-Agent" to CLIENT_UA,
    )

    /** 无账号的登录请求头。 */
    private fun loginHeaders(): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "application/json",
        "User-Agent" to CLIENT_UA,
        "X-Client-Platform" to CLIENT_PLATFORM,
    )

    /**
     * 网页接口请求头。
     *
     * 任务与领取接口要带 Cookie，refreshToken 字段存的就是整串 cookie。
     */
    private fun webHeaders(account: Account, platform: String = "desktop"): Map<String, String> {
        val mobile = platform == "mobile"
        return buildMap {
            put("Accept", "application/json")
            put("Authorization", "Bearer " + account.accessToken)
            val cookie = account.refreshToken.ifEmpty { account.accessToken }
            if (cookie.isNotEmpty()) put("Cookie", cookie)
            put("X-Client-Platform", if (mobile) "mobile-android" else "pc-web")
            put("User-Agent", if (mobile) MOBILE_UA else DESKTOP_UA)
            put("Origin", BASE)
            put("Referer", BASE + "/")
        }
    }

    /** 新用户任务，领取资格以响应里的 claimable 为准。 */
    data class LoginTask(
        val key: String,
        val status: String,
        val points: Int,
        val claimable: Boolean,
    ) {
        /** 是否已领取。 */
        val claimed: Boolean get() = status.equals("completed", ignoreCase = true) ||
            status.equals("claimed", ignoreCase = true)
    }

    /**
     * 查询新用户任务状态。
     *
     * 响应：`{data:{new_user_task_states:[{key,status,claimable}],invite:{...}}}`
     */
    suspend fun fetchLoginTasks(account: Account): List<LoginTask>? =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(BASE + EP_LOGIN_TASKS)
                .headers(webHeaders(account).toHeaders())
                .get()
                .build()
            try {
                val resp = Http.client.newCall(req).executeCancellable()
                val text = resp.readTextCancellable()
                val code = resp.code
                if (code !in 200..299) {
                    lastTaskError = "HTTP " + code
                    return@withContext null
                }
                val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
                if (o.optInt("code", -1) != 0) {
                    lastTaskError = o.optString("message").ifEmpty { "业务码 " + o.optInt("code") }
                    return@withContext null
                }
                val arr = o.optJSONObject("data")?.optJSONArray("new_user_task_states")
                    ?: return@withContext null
                lastTaskError = ""
                buildList {
                    for (i in 0 until arr.length()) {
                        val t = arr.optJSONObject(i) ?: continue
                        val key = t.optString("key")
                        if (key.isEmpty()) continue
                        add(LoginTask(
                            key = key,
                            status = t.optString("status", "unknown"),
                            points = TASK_POINTS[key] ?: 0,
                            claimable = t.optBoolean("claimable", false),
                        ))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastTaskError = e.message.orEmpty()
                RLog.e("Raccoon", "查询登录任务失败", e)
                null
            }
        }

    /** 最近一次任务调用的失败原因。 */
    @Volatile
    var lastTaskError: String = ""
        private set

    /**
     * 领取指定平台的登录奖励。
     *
     * desktop 和 mobile 是两个独立奖励，各能领一次。
     * `granted:false` 表示本次没有发放，不能作为成功结果。
     */
    suspend fun claimLoginReward(account: Account, platform: String): CheckinResult =
        withContext(Dispatchers.IO) {
            val mobile = platform == "mobile"
            val url = BASE + "/api/web/" + platform + "/v1/login/points/grant"
            val req = Request.Builder()
                .url(url)
                .headers(webHeaders(account, platform).toHeaders())
                .post(ByteArray(0).toRequestBody("application/json".toMediaType()))
                .build()
            try {
                val resp = Http.client.newCall(req).executeCancellable()
                val text = resp.readTextCancellable()
                val code = resp.code
                if (code !in 200..299) {
                    return@withContext CheckinResult.Failed("领取失败 HTTP " + code)
                }
                val o = runCatching { JSONObject(text) }.getOrNull()
                    ?: return@withContext CheckinResult.Failed("响应非 JSON")
                if (o.optInt("code", -1) != 0) {
                    return@withContext CheckinResult.Failed(
                        o.optString("message").ifEmpty { "业务码 " + o.optInt("code") }
                    )
                }
                val data = o.optJSONObject("data")
                if (data?.optBoolean("granted", false) != true) {
                    return@withContext CheckinResult.Failed("上游未发放奖励")
                }
                val points = data.optJSONObject("popup")?.optDouble("points", 0.0) ?: 0.0
                CheckinResult.Claimed(credit = points, unit = "积分")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RLog.e("Raccoon", "领取登录奖励失败", e)
                CheckinResult.Failed(e.message ?: "未知错误")
            }
        }

    /** 手机号 AES-128-CFB 加密，输出 base64(iv + 密文)。 */
    private fun encryptPhone(phone: String): String {
        val key = PHONE_SECRET.toByteArray(Charsets.UTF_8).copyOf(16)
        val iv = ByteArray(16)
        java.security.SecureRandom().nextBytes(iv)
        val cipher = Cipher.getInstance("AES/CFB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val enc = cipher.doFinal(phone.toByteArray(Charsets.UTF_8))
        return android.util.Base64.encodeToString(
            iv + enc, android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
    }

    /** 发送短信验证码。captcha_param + nation_code + 加密手机号。 */
    override suspend fun sendCode(phone: String): Unit = withContext(Dispatchers.IO) {
        // 空滑块结果前置拦截，不发必失败的请求
        if (captchaParamValue.isBlank()) {
            error("请先完成滑块验证并填入结果，再发送验证码")
        }
        val body = JSONObject()
            .put("captcha_param", captchaParamValue)
            .put("nation_code", "86")
            .put("phone", encryptPhone(phone))
            .toString()
        val req = Request.Builder()
            .url(BASE + EP_SEND_SMS)
            .headers(loginHeaders().toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val resp = Http.client.newCall(req).execute()
        val text = resp.body?.string().orEmpty()
        val httpCode = resp.code
        resp.close()
        val o = runCatching { JSONObject(text) }.getOrNull()
        if (httpCode !in 200..299) {
            // 非 2xx 也读响应体业务码与消息
            val biz = o?.optInt("code", -1) ?: -1
            val msg = o?.optString("message").orEmpty()
            error(when {
                biz == 100006 -> "滑块验证校验失败，请重新完成滑块验证"
                msg.isNotEmpty() -> "发送失败：$msg（HTTP $httpCode）"
                else -> "发送失败 HTTP $httpCode，请稍后重试"
            })
        }
        if (o == null) error("响应不是 JSON")
        val biz = o.optInt("code", -1)
        if (biz != 0) {
            error(if (biz == 100006) "滑块验证校验失败，请重新完成滑块验证"
                  else o.optString("message").ifEmpty { "发送失败 code=$biz" })
        }
    }

    /** 手机号打码成 155****2989 形态，不落明文。 */
    private fun maskPhone(p: String): String =
        if (p.length >= 7) p.take(3) + "****" + p.takeLast(4) else "****"

    /** 用验证码换账号。refresh_token 缺失时存 Set-Cookie 整串。 */
    override suspend fun submit(phone: String, code: String): Account = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("nation_code", "86")
            .put("phone", encryptPhone(phone))
            .put("sms_code", code)
            .toString()
        val req = Request.Builder()
            .url(BASE + EP_LOGIN_SMS)
            .headers(loginHeaders().toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val resp = Http.client.newCall(req).execute()
        val text = resp.body?.string().orEmpty()
        val httpCode = resp.code
        val cookies = resp.headers.values("Set-Cookie")
            .mapNotNull { it.substringBefore(';').takeIf { c -> c.contains('=') } }
            .filterNot { it.startsWith("INGRESSCOOKIE=", ignoreCase = true) }
        resp.close()
        val o = runCatching { JSONObject(text) }.getOrNull()
        if (httpCode !in 200..299) {
            // 非 2xx 也读响应体业务码与消息
            val biz = o?.optInt("code", -1) ?: -1
            val msg = o?.optString("message").orEmpty()
            error(when {
                biz == 200003 -> "登录态已过期，请重新登录"
                msg.isNotEmpty() -> "登录失败：$msg（HTTP $httpCode）"
                else -> "登录失败 HTTP $httpCode，请稍后重试"
            })
        }
        if (o == null) error("响应不是 JSON")
        val biz = o.optInt("code", -1)
        if (biz != 0) {
            error(o.optString("message").ifEmpty { "登录失败 code=$biz" })
        }
        val d = o.optJSONObject("data") ?: error("响应缺少 data")
        val at = d.optString("access_token")
        if (at.isEmpty()) error("响应缺少 access_token")
        val rt = d.optString("refresh_token")
            .ifEmpty { d.optString("refreshToken") }
            .ifEmpty { cookies.joinToString("; ") }
        val uid = d.optString("user_id")
            .ifEmpty { d.optJSONObject("user")?.optString("id").orEmpty() }
            .ifEmpty {
                "phone-" + java.security.MessageDigest.getInstance("SHA-256")
                    .digest(phone.toByteArray(Charsets.UTF_8))
                    .take(8).joinToString("") { "%02x".format(it) }
            }
        val nick = d.optString("nickname").ifEmpty { maskPhone(phone) }
        Account(
            uid = uid,
            provider = id,
            nickname = nick,
            accessToken = at,
            refreshToken = rt,
            expiresAtMs = jwtExp(at),
            issuedAtMs = TimeSource.millis(),
            enterpriseId = d.optString("office_identity"),
        )
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = BASE + EP_CHAT
        val raw = toRaccoonBody(body).toString().toByteArray(Charsets.UTF_8)
        // chat 用 SSE Accept；业务接口（积分/模型表）才用 json Accept
        val h = headers(account).toMutableMap()
        h["Accept"] = "text/event-stream"
        val req = Request.Builder()
            .url(url)
            .headers(h.toHeaders())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.chatClient.newCall(req).executeCancellable()
                if (!resp.isSuccessful) {
                    val text = resp.readTextCancellable()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = classifyRaccoon(resp.code, text),
                        message = "HTTP ${resp.code}: ${text.take(200)}",
                        raw = text,
                        retryAfter = resp.header("Retry-After"),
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
            } catch (e: Exception) {
                RLog.e("Raccoon", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** 错误分类：402 额度、200003 凭据过期、200108 限流；403 判 PolicyBlocked（有时限自恢复）。 */
    private fun classifyRaccoon(httpCode: Int, text: String): ErrorKind {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val biz = when (val c = o?.opt("code")) {
            is Number -> c.toInt()
            is String -> c.trim().toIntOrNull() ?: -1
            else -> o?.optJSONObject("error")?.optInt("code", -1) ?: -1
        }
        return when {
            httpCode == 402 || biz == 402 -> ErrorKind.Quota
            biz == 200003 -> ErrorKind.AuthInvalid
            biz == 200108 -> ErrorKind.RateLimited
            // 200109 风控封禁（非官方客户端/异常调用），不是普通限流
            biz == 200109 -> ErrorKind.PolicyBlocked
            httpCode == 401 -> ErrorKind.AuthInvalid
            httpCode == 403 -> ErrorKind.PolicyBlocked
            httpCode == 429 -> ErrorKind.RateLimited
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }

    /** 显示名归一到上游 id：小写、空格转连字符，无 sn- 前缀补上。 */
    private fun normalizeModelId(raw: String): String {
        val s = raw.trim().lowercase().replace(Regex("\\s+"), "-")
        if (s.isEmpty()) return defaultModel
        if (s.startsWith("sn-")) return s
        return "sn-$s"
    }

    /** 上游对话请求体：system 并入 messages，思考档位放 extra_body。 */
    private fun toRaccoonBody(req: JSONObject): JSONObject {
        val o = JSONObject()
        o.put("model", normalizeModelId(req.optString("model")))
        o.put("stream", true)
        val msgs = org.json.JSONArray()
        val sys = req.optString("system")
        if (sys.isNotEmpty()) msgs.put(JSONObject().put("role", "system").put("content", sys))
        req.optJSONArray("messages")?.let { src ->
            for (i in 0 until src.length()) src.optJSONObject(i)?.let { msgs.put(it) }
        }
        o.put("messages", msgs)
        for (k in listOf("temperature", "top_p", "max_tokens", "stop", "tools", "tool_choice")) {
            if (req.has(k)) o.put(k, req.opt(k))
        }
        req.opt("thinking")?.let { th ->
            o.put("extra_body", JSONObject().put("thinking", th))
        } ?: req.optString("reasoning_effort").takeIf { it.isNotEmpty() }?.let {
            o.put("extra_body", JSONObject().put("thinking",
                JSONObject().put("type", if (it == "none") "disabled" else "enabled")))
        }
        return o
    }

    /** 模型表：只取 chat 分类里 visible 的 name。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val hb = headers(account).toMutableMap()
        hb["Accept"] = "application/json"
        hb["X-Client-Version"] = CLIENT_VERSION
        val req = Request.Builder()
            .url(BASE + EP_MODELS)
            .headers(hb.toHeaders())
            .get()
            .build()
        try {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext emptyList<String>()
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext emptyList<String>()
            if (root.optInt("code", -1) != 0) return@withContext emptyList<String>()
            val cats = root.optJSONObject("data")?.optJSONArray("categories")
                ?: return@withContext emptyList<String>()
            val meta = mutableListOf<JSONObject>()
            val ids = buildList {
                for (i in 0 until cats.length()) {
                    val c = cats.optJSONObject(i) ?: continue
                    if (c.optString("type") != "chat") continue
                    val models = c.optJSONArray("models") ?: continue
                    for (j in 0 until models.length()) {
                        val m = models.optJSONObject(j) ?: continue
                        if (!m.optBoolean("visible", true)) continue
                        val mid = m.optString("name")
                        if (mid.isEmpty()) continue
                        add(mid)
                        // 友好名与倍率进模型目录
                        val o = JSONObject().put("id", mid)
                            .put("name", m.optString("description").ifEmpty {
                                m.optString("display_name").ifEmpty { mid }
                            })
                        val eff = m.optDouble("billing_effective_multiplier", Double.NaN)
                        val base = m.optDouble("billing_multiplier", Double.NaN)
                        if (!eff.isNaN()) {
                            val rate = when {
                                eff == 0.0 -> "x0"
                                !base.isNaN() && base > eff -> "x$base→x$eff"
                                else -> "x$eff"
                            }
                            o.put("credits", rate)
                            if (eff == 0.0) o.put("free", true)
                        }
                        m.optJSONObject("params")?.let { p ->
                            p.optInt("context_window", 0).takeIf { it > 0 }
                                ?.let { o.put("max_input_tokens", it) }
                            p.optInt("max_tokens", 0).takeIf { it > 0 }
                                ?.let { o.put("max_output_tokens", it) }
                        }
                        meta.add(o)
                    }
                }
            }
            if (meta.isNotEmpty()) {
                com.ribbon.gateway.data.ModelCatalog.put(
                    com.ribbon.gateway.data.ModelCatalog.beginFetch(id), meta)
            }
            ids
        } catch (e: Exception) {
            RLog.e("Raccoon", "拉取模型表失败", e)
            emptyList()
        }
    }

    /**
     * 续期：POST /api/web/auth/v1/refresh。
     * 续期值取 cookie 里的 raccoon_refresh_token 键，缺失用 accessToken（= xhx_token）；
     * 整串 cookie 当 token 发会 400 params_invalid_error。
     * refreshToken 是 cookie 串（含 =）时同时发 Cookie 头。
     * 响应 {code:0, data:{access_token|token, refresh_token}}；token 未过期时 access_token 不变、refresh_token 换新。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        // 续期值优先级：raccoon_refresh_token 键 → xhx_token 键 → accessToken。
        // 首段 cookie 可能是 registration_source=web 一类非凭据键，不能当续期值。
        val fromCookie = cookieValue(account.refreshToken, "raccoon_refresh_token")
            .ifEmpty { cookieValue(account.refreshToken, "xhx_token") }
        val refreshValue = fromCookie.ifEmpty { account.accessToken }
        if (refreshValue.isEmpty()) return@withContext null

        val body = JSONObject().put("refresh_token", refreshValue).toString()
        val hb = mutableMapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "User-Agent" to CLIENT_UA,
            "X-Client-Platform" to CLIENT_PLATFORM,
            "Authorization" to "Bearer " + account.accessToken,
        )
        if (account.refreshToken.contains('=')) {
            hb["Cookie"] = account.refreshToken
        }

        val req = Request.Builder()
            .url(BASE + EP_REFRESH)
            .headers(hb.toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()

        if (code == 401 || code == 403) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP " + code)
        }
        if (code !in 200..299) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败 HTTP " + code)
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        val bizCode = o.optInt("code", -1)
        if (bizCode != 0) {
            // 200003 = 登录态已过期，终态
            if (bizCode == 200003) {
                throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired(
                    "登录态已过期，需重新登录"
                )
            }
            throw com.ribbon.gateway.channel.RefreshFailure.Other(
                "业务码 " + bizCode + ": " + o.optString("message")
            )
        }
        val data = o.optJSONObject("data")
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 data")
        // 字段名有两种：access_token 或 token
        val newAccess = data.optString("access_token").ifEmpty { data.optString("token") }
        if (newAccess.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 access_token")
        }
        account.copy(
            accessToken = newAccess,
            refreshToken = data.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { newRt ->
                // refreshToken 存的是整串 cookie：新票只替换其中 raccoon_refresh_token 一项
                val old = account.refreshToken
                when {
                    old.isEmpty() -> "raccoon_refresh_token=$newRt"
                    old.contains("raccoon_refresh_token=") -> old.split(";").joinToString(";") { part ->
                        if (part.trim().startsWith("raccoon_refresh_token=")) " raccoon_refresh_token=$newRt"
                        else part
                    }
                    else -> "$old; raccoon_refresh_token=$newRt"
                }
            } ?: account.refreshToken,
            expiresAtMs = jwtExp(newAccess).takeIf { it > 0 } ?: account.expiresAtMs,
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }

    /**
     * 网页登录拿到的捕获体 → 可用账号。
     *
     * 凭据优先取 cookie 里的 `xhx_token`，其次捕获体里的 access_token。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? {
        val cookie = raw.substringBefore("---STORAGE---")
            .substringBefore("---REQUESTS---")
            .substringBefore("---COOKIE---").trim()
        val fromCookie = cookieValue(cookie, "xhx_token")
            .ifEmpty { cookieValue(cookie, "raccoon_token") }
        val token = fromCookie.ifEmpty {
            Regex("\"access_token\"\\s*:\\s*\"([^\"]+)\"")
                .find(raw)?.groupValues?.get(1).orEmpty()
        }
        if (token.isEmpty()) return null
        // uid 取 JWT sub（与短信登录的 user_id 同源），同一账号两条登录路径不双开
        val uid = jwtSub(token).ifEmpty {
            "raccoon-" + java.security.MessageDigest.getInstance("SHA-256")
                .digest(token.toByteArray(Charsets.UTF_8))
                .take(6).joinToString("") { "%02x".format(it) }
        }
        return Account(
            uid = uid,
            provider = id,
            nickname = nickname.ifEmpty { "小浣熊 " + uid.takeLast(6) },
            accessToken = token,
            refreshToken = cookie,
            expiresAtMs = jwtExp(token),
        )
    }

    private fun cookieValue(raw: String, key: String): String {
        if (raw.isEmpty()) return ""
        for (part in raw.split(';')) {
            val kv = part.trim()
            val eq = kv.indexOf('=')
            if (eq <= 0) continue
            if (kv.substring(0, eq).trim() == key) {
                return kv.substring(eq + 1).trim()
            }
        }
        return ""
    }

    /** JWT 的 exp 转毫秒。解析失败返回 0。 */
    private fun jwtExp(token: String): Long = runCatching {
        val seg = token.split(".")[1]
        val padded = seg + "=".repeat((4 - seg.length % 4) % 4)
        val json = String(
            android.util.Base64.decode(padded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
        )
        JSONObject(json).optLong("exp", 0L) * 1000
    }.getOrDefault(0L)

    /** JWT 的 sub（用户标识）。解析失败返回空串。 */
    private fun jwtSub(token: String): String = runCatching {
        val seg = token.split(".")[1]
        val padded = seg + "=".repeat((4 - seg.length % 4) % 4)
        val json = String(
            android.util.Base64.decode(padded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
        )
        JSONObject(json).optString("sub")
    }.getOrDefault("")

    /** 积分余额：读 setting_info 的 available_points（points/v1/balance 被接入层 403 拦截）。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val headers = webHeaders(account).toMutableMap()
        headers["Referer"] = "$BASE/work/home"
        try {
            val req = Request.Builder()
                .url(BASE + EP_SETTING_INFO)
                .headers(headers.toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                warnCredits("HTTP $code")
                return@withContext null
            }
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            // 成功判据：数字 code:0（HTTP 200 不代表业务成功）
            if (o.optInt("code", -1) != 0) {
                warnCredits("业务码 ${o.opt("code")}")
                return@withContext null
            }
            val data = o.optJSONObject("data") ?: return@withContext null
            if (!data.has("available_points")) return@withContext null
            val available = data.optDouble("available_points", -1.0)
            if (available < 0 || !available.isFinite()) return@withContext null
            Credits(
                total = available, unit = "积分",
                packages = listOf(CreditPackage("可用积分", available, available, 0.0, "积分")),
            )
        } catch (e: Exception) {
            warnCredits(e.javaClass.simpleName)
            null
        }
    }

    /** 积分查询失败汇总日志：60 秒窗口内最多一条，避免批量查询刷屏。 */
    @Volatile private var creditsWarnAt = 0L
    @Volatile private var creditsFailCount = 0

    private fun warnCredits(reason: String) {
        creditsFailCount++
        val now = System.currentTimeMillis()
        if (now - creditsWarnAt < 60_000L) return
        val n = creditsFailCount
        creditsFailCount = 0
        creditsWarnAt = now
        RLog.w("Raccoon", "积分查询失败 $n 次（最近原因：$reason）")
    }

    /**
     * 桌面端登录奖励（每账号一次）。
     *
     * 端点：POST /api/web/desktop/v1/login/points/grant
     * 响应：`{data:{granted:true, popup:{points:N}}}`
     * granted != true 表示本次未发放，由调用方刷新任务状态核对。
     */
    /**
     * 每日积分：GET office/v3/setting_info 触发网页登录初始化并发放，
     * 从 point_grant_popups 取 source=daily 的到账积分。
     * 客户端 login/points/grant 端点不触发发放，只返回 granted:false。
     */
    override suspend fun checkin(account: Account): CheckinResult? =
        withContext(Dispatchers.IO) {
            val headers = webHeaders(account).toMutableMap()
            headers["User-Agent"] =
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/142.0.0.0 Safari/537.36"
            headers["Referer"] = "$BASE/work/home"
            val req = Request.Builder()
                .url(BASE + EP_SETTING_INFO)
                .headers(headers.toHeaders())
                .get()
                .build()
            try {
                val resp = Http.client.newCall(req).executeCancellable()
                val text = resp.readTextCancellable()
                val code = resp.code
                if (code !in 200..299) {
                    return@withContext CheckinResult.Failed("网页登录初始化失败 HTTP $code")
                }
                val o = runCatching { JSONObject(text) }.getOrNull()
                    ?: return@withContext CheckinResult.Failed("响应非 JSON")
                if (o.optInt("code", -1) != 0) {
                    return@withContext CheckinResult.Failed(
                        o.optString("message").ifEmpty { "业务码 " + o.optInt("code") })
                }
                val popups = o.optJSONObject("data")?.optJSONArray("point_grant_popups")
                if (popups != null) {
                    for (i in 0 until popups.length()) {
                        val p = popups.optJSONObject(i) ?: continue
                        if (p.optString("source") != "daily") continue
                        return@withContext CheckinResult.Claimed(
                            credit = p.optDouble("points", 0.0), unit = "积分")
                    }
                }
                // 没有弹窗：查账单确认今日是否已发放
                val st = checkinStatus(account)
                if (st?.todayCheckedIn == true) CheckinResult.AlreadyClaimed
                else CheckinResult.Failed("网页登录已初始化，上游未返回每日积分")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RLog.e("Raccoon", "每日网页登录失败", e)
                CheckinResult.Failed(e.message ?: "未知错误")
            }
        }

    /** 只读查询每日登录奖励状态：读积分账单判断今日是否已发放。 */
    override suspend fun checkinStatus(account: Account): com.ribbon.gateway.store.CheckinStatus? =
        withContext(Dispatchers.IO) {
            val now = TimeSource.millis()
            val req = Request.Builder()
                .url(BASE + "/api/web/points/v2/bills?paging.limit=30&type=income")
                .headers(webHeaders(account).toHeaders())
                .get()
                .build()
            try {
                val resp = Http.client.newCall(req).executeCancellable()
                val text = resp.readTextCancellable()
                if (!resp.isSuccessful) return@withContext null
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
                if (root.optInt("code", -1) != 0) return@withContext null
                val items = root.optJSONObject("data")?.optJSONArray("items")
                    ?: return@withContext null
                val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                fmt.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                val day = fmt.format(java.util.Date())
                var latest = 0.0
                var today = false
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    if (item.optString("biz_type") != "daily_grant") continue
                    if (latest <= 0.0) {
                        latest = item.optJSONObject("popup")?.optDouble("points", 0.0)
                            ?: item.optDouble("points", 0.0)
                    }
                    val at = item.optString("grant_at").ifEmpty { item.optString("created_at") }
                    if (at.startsWith(day)) { today = true; break }
                }
                com.ribbon.gateway.store.CheckinStatus(
                    active = true,
                    todayCheckedIn = today,
                    streakDays = 0,
                    atMs = now,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RLog.e("Raccoon", "查询签到状态失败", e)
                null
            }
        }
}
