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
        // 签到能力暂时关闭：每日积分的领取已改成
        //   POST /api/web/points/v2/daily-claim/prepare {}            → 拿 claim_token
        //   POST /api/web/points/v2/daily-claim {claim_token, captcha_param}
        // 没有有效阿里云滑块结果时上游回 400 POINTS_DAILY_CLAIM_CAPTCHA_INVALID，
        // 而 GET setting_info 早已不再触发发放（2026-12-22 实测）—— 自动化领不了，
        // 留着声明只会在界面上摆一个必然失败的签到按钮。
        // 签到代码（checkin / checkinStatus）原样保留，拿到验证码方案后改回
        // CheckinCapability(daily = true)（记得补回 CheckinCapability 的 import）即可重新开。
        checkin = null,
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

    /**
     * 积分余额端点。
     *
     * [EP_SETTING_INFO]（v3）2026-12-22 实测对全部有效账号一律 403 空体（网页头、桌面头、
     * 无鉴权裸请求都试过，站点首页 200），是路径版本的问题而不是请求头指纹；
     * v2 同路径返回 200，`data` 里带 `available_points` 与 `daily_point_claim`。
     */
    private const val EP_SETTING_INFO_V2 = "/api/web/office/v2/setting_info"

    /** 积分余额兜底端点（旧注释说它被接入层 403 拦截，实测已恢复 200）。 */
    private const val EP_BALANCE = "/api/web/points/v1/balance"

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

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
     * 网页接口要带 Cookie，refreshToken 字段存的就是整串 cookie。
     */
    private fun webHeaders(account: Account): Map<String, String> = buildMap {
        put("Accept", "application/json")
        put("Authorization", "Bearer " + account.accessToken)
        val cookie = account.refreshToken.ifEmpty { account.accessToken }
        if (cookie.isNotEmpty()) put("Cookie", cookie)
        put("X-Client-Platform", "pc-web")
        put("User-Agent", DESKTOP_UA)
        put("Origin", BASE)
        put("Referer", BASE + "/")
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
        val resp = Http.client.newCall(req).executeCancellable()
        val httpCode = resp.code
        val text = resp.use { it.body?.string().orEmpty() }
        val o = runCatching { JSONObject(text) }.getOrNull()
        if (httpCode !in 200..299) {
            // 非 2xx 也读响应体业务码与消息
            val biz = o?.optInt("code", -1) ?: -1
            val msg = o?.optString("message").orEmpty()
            error(when {
                biz == 100006 -> "滑块验证校验失败，请重新完成滑块验证"
                msg.isNotEmpty() -> "发送失败：$msg(HTTP $httpCode)"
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
        val resp = Http.client.newCall(req).executeCancellable()
        val httpCode = resp.code
        val cookies = resp.headers.values("Set-Cookie")
            .mapNotNull { it.substringBefore(';').takeIf { c -> c.contains('=') } }
            .filterNot { it.startsWith("INGRESSCOOKIE=", ignoreCase = true) }
        val text = resp.use { it.body?.string().orEmpty() }
        val o = runCatching { JSONObject(text) }.getOrNull()
        if (httpCode !in 200..299) {
            // 非 2xx 也读响应体业务码与消息
            val biz = o?.optInt("code", -1) ?: -1
            val msg = o?.optString("message").orEmpty()
            error(when {
                biz == 200003 -> "登录态已过期，请重新登录"
                msg.isNotEmpty() -> "登录失败：$msg(HTTP $httpCode)"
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
        // 实测登录响应不带 user_id / user.id，uid 要从 access_token 的 sub 取
        // （形如 pu-01a13652-…）；读不到才退回手机号哈希。
        val uid = d.optString("user_id")
            .ifEmpty { d.optJSONObject("user")?.optString("id").orEmpty() }
            .ifEmpty { jwtSub(at) }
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
                    val kind = classifyRaccoon(resp.code, text)
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = kind,
                        message = kind.toDisplayText() + "(HTTP ${resp.code})",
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
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                RLog.e("Raccoon", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** 错误分类：委托给纯逻辑的 [RaccoonErrorKind]（可单独编译做检查）。 */
    private fun classifyRaccoon(httpCode: Int, text: String): ErrorKind =
        RaccoonErrorKind.classify(httpCode, text)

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
        for (k in listOf("temperature", "top_p", "stop", "tools", "tool_choice")) {
            if (req.has(k)) o.put(k, req.opt(k))
        }
        // max_completion_tokens 是 max_tokens 的新名字：两个都认，max_tokens 优先。
        // 只认 max_tokens 会把客户端显式设的上限静默丢掉（上游按自己的默认值回）。
        val maxT = if (req.has("max_tokens")) req.optInt("max_tokens")
            else req.optInt("max_completion_tokens")
        if (maxT > 0) o.put("max_tokens", maxT)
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
            val resp = Http.client.newCall(req).executeCancellable()
            val code = resp.code
            val text = resp.use { it.body?.string().orEmpty() }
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
                        // 上游用 tags 里的 vision 标视觉能力；漏了客户端不知道能发图
                        val tags = m.optJSONArray("tags")
                        if (tags != null) {
                            for (k in 0 until tags.length()) {
                                if (tags.optString(k).equals("vision", ignoreCase = true)) {
                                    o.put("supports_images", true)
                                    break
                                }
                            }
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
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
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
        // 返回 null 会被调度器当成「不需要续期」并无限退避重试；缺续期凭据按作废处理，要求重新登录。
        if (refreshValue.isEmpty()) throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("缺少续期凭据")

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
                throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("登录已失效，请重新登录(上游返回 $code)")
            }
            RLog.w("Raccoon", "续期失败 HTTP $code: ${text.take(120).redactForDisplay()}")
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: run {
                RLog.w("Raccoon", "续期响应非 JSON: ${text.take(120).redactForDisplay()}")
                throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
            }
        val bizCode = o.optInt("code", -1)
        if (bizCode != 0) {
            // 200003 = 登录态已过期，终态
            if (bizCode == 200003) {
                throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired(
                    "登录态已过期，需重新登录"
                )
            }
            RLog.w("Raccoon", "续期业务码 $bizCode: ${o.optString("message").take(120).redactForDisplay()}")
            throw com.ribbon.gateway.channel.RefreshFailure.Other(
                "续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录"
            )
        }
        val data = o.optJSONObject("data")
            ?: run {
                RLog.w("Raccoon", "续期响应缺少 data: ${text.take(120).redactForDisplay()}")
                throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
            }
        // 字段名有两种：access_token 或 token
        val newAccess = data.optString("access_token").ifEmpty { data.optString("token") }
        if (newAccess.isEmpty()) {
            RLog.w("Raccoon", "续期响应缺少 access_token: ${text.take(120).redactForDisplay()}")
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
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
            // 新 token 解不出 exp（非 JWT / 缺字段）时不能沿用旧过期时间（可能已过，会让续期判定失真），
            // 改按能力声明的寿命从现在起算。
            expiresAtMs = jwtExp(newAccess).takeIf { it > 0 }
                ?: (TimeSource.millis() + (capabilities.refresh?.lifespanMs ?: 0L)),
            // 实测 access 与 refresh 两个 token 的 exp 相同，续期后一并更新；
            // 只更新 access 会让 refresh_expires_at 一直是旧值（数据失真，不影响续期判定）。
            refreshExpiresAtMs = account.refreshToken
                .let { cookieValue(it, "raccoon_refresh_token").ifEmpty { newAccess } }
                .let { jwtExp(it) }.takeIf { it > 0 } ?: account.refreshExpiresAtMs,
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

    /**
     * 积分余额：读 office/v2/setting_info 的 available_points，失败再退到 points/v1/balance。
     *
     * v3 路径对全部账号 403 空体（恒查不到余额），v2 与 balance 2026-12-22 实测均 200。
     */
    override suspend fun credits(account: Account): CreditsResult = withContext<CreditsResult>(Dispatchers.IO) {
        val headers = webHeaders(account).toMutableMap()
        headers["Referer"] = "$BASE/work/home"
        // 任一端点回 401 即凭据失效（403 不算，与对话路径一致）；两个端点都因其它原因失败才算「查不到」
        var sawAuthInvalid = false
        for (path in listOf(EP_SETTING_INFO_V2, EP_BALANCE)) {
            try {
                val req = Request.Builder()
                    .url(BASE + path)
                    .headers(headers.toHeaders())
                    .get()
                    .build()
                val resp = Http.client.newCall(req).executeCancellable()
                val code = resp.code
                val text = resp.use { it.body?.string().orEmpty() }
                if (code !in 200..299) {
                    if (code == 401) sawAuthInvalid = true
                    warnCredits("HTTP $code")
                    continue
                }
                val parsed = parsePoints(text)
                if (parsed != null) return@withContext CreditsResult.Ok(parsed)
                warnCredits("响应里没有可用积分")
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                warnCredits(e.javaClass.simpleName)
            }
        }
        if (sawAuthInvalid) CreditsResult.Failed(ErrorKind.AuthInvalid, "HTTP 401")
        else CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
    }

    /** 两个端点响应同构：`code:0` + `data.available_points`；成功判据看业务码，不看 HTTP 200。 */
    private fun parsePoints(text: String): Credits? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (o.optInt("code", -1) != 0) {
            warnCredits("业务码 ${o.opt("code")}")
            return null
        }
        val data = o.optJSONObject("data") ?: return null
        if (!data.has("available_points")) return null
        val available = data.optDouble("available_points", -1.0)
        if (available < 0 || !available.isFinite()) return null
        return Credits(
            total = available, unit = "积分",
            packages = listOf(CreditPackage("可用积分", available, available, 0.0, "积分")),
        )
    }

    /** 积分查询失败汇总日志：60 秒窗口内最多一条，避免批量查询刷屏。 */
    @Volatile private var creditsWarnAt = 0L
    private val creditsFailCount = java.util.concurrent.atomic.AtomicInteger(0)

    private fun warnCredits(reason: String) {
        creditsFailCount.incrementAndGet()
        val now = System.currentTimeMillis()
        if (now - creditsWarnAt < 60_000L) return
        val n = creditsFailCount.getAndSet(0)
        creditsWarnAt = now
        RLog.w("Raccoon", "积分查询失败 $n 次（最近原因：$reason）")
    }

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
