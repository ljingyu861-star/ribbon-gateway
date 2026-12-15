package com.ribbon.gateway.channel.auth

import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * TRAE 授权登录（www.trae.cn）。
 *
 * 三条通道，按优先级：
 * 1. loopback 回调 `http://127.0.0.1:<port>/authorize?refreshToken=…`
 * 2. SSO 中转 `https://www.trae.cn/sso-callback?refreshToken|data|userJwt=…`
 * 3. cookie 兜底：拿 www.trae.cn 的登录 Cookie 调 GetRefreshToken 换票
 *
 * 拿到 refreshToken 后统一走 ExchangeToken → GetUserInfo。
 */
object TraeLogin {

    private const val PROVIDER = "trae"
    private const val CONSOLE = "https://www.trae.cn"
    private const val CONSOLE_API = "https://api.trae.cn"
    private const val OAUTH_HOST = "https://api.trae.com.cn"
    private const val CLIENT_ID = "en1oxy7wnw8j9n"
    private const val DEVICE_BRAND = "Apple"
    private const val DEVICE_TYPE = "macos"

    /** 默认回调端口。被占用时自动换一个。 */
    const val CALLBACK_PORT = 18080

    /** 回调路径。 */
    const val CALLBACK_PATH = "/authorize"

    /** 默认回调前缀。实际用 [sessionCallbackPrefix]。 */
    const val CALLBACK_PREFIX = "http://127.0.0.1:18080/authorize"

    /** SSO 中转页 host。 */
    const val SSO_CALLBACK_HOST = "www.trae.cn"

    /** SSO 中转页 path。 */
    const val SSO_CALLBACK_PATH = "/sso-callback"

    /** SSO 中转可能带票的三个 query 键。 */
    const val SSO_TICKET_KEYS = "refreshToken,data,userJwt"

    /** cookie 兜底要抓的域。 */
    const val COOKIE_EVIDENCE_HOST = "https://www.trae.cn"

    /** WebView cookie 兜底回传的前缀（与 WebLoginActivity.COOKIE_EVIDENCE_PREFIX 一致）。 */
    private const val COOKIE_EVIDENCE_PREFIX = "trae-cookie:"

    /** 授权页是否用桌面 UA；默认移动 UA。 */
    fun webDesktopUa(): Boolean = false

    /** 本次会话的设备指纹（start() 生成）；cookie 校验器换票要用同一套。 */
    @Volatile private var sessionMachineId: String = ""
    @Volatile private var sessionDeviceId: String = ""

    /** 本会话已换到的账号；同串 cookie 的重复换票直接复用，不重复消耗一次性 refreshToken。 */
    @Volatile private var sessionAccount: Account? = null
    @Volatile private var sessionAccountCookie: String = ""

    /** 用网页登录态换账号（CookieLoginChannel 入口）；未 start() 过时补一套设备指纹。 */
    fun loginFromWebPayload(raw: String, ua: String = ""): Account? {
        val cookie = if (raw.startsWith(COOKIE_EVIDENCE_PREFIX)) {
            raw.removePrefix(COOKIE_EVIDENCE_PREFIX).trim()
        } else CookieCredential.split(raw).cookie
        if (cookie.isBlank()) return null
        sessionAccount?.let { if (cookie == sessionAccountCookie) return it }
        var mid = sessionMachineId
        var did = sessionDeviceId
        if (mid.isEmpty() || did.isEmpty()) {
            mid = OAuthLoopback.randomHex(32)
            did = OAuthLoopback.randomHex(32)
        }
        val acc = loginFromCookie(cookie, mid, did, ua)
        if (acc != null) {
            sessionAccount = acc
            sessionAccountCookie = cookie
        }
        return acc
    }

    /** cookie 换票端点路径。 */
    private const val EP_GET_REFRESH = "/cloudide/api/v3/trae/oauth/GetRefreshToken"

    /** ExchangeToken 端点路径（与 TraeChannel.EP_OAUTH 同值）。 */
    private const val EP_EXCHANGE = "/cloudide/api/v3/trae/oauth/ExchangeToken"

    /** GetUserInfo 端点路径。 */
    private const val EP_USERINFO = "/cloudide/api/v3/trae/GetUserInfo"

    private const val PLUGIN_VERSION = "2.3.62834"
    private const val IDE_VERSION = "0.1.52"
    private const val UA = "Trae/0.1.52"
    private const val OS_VERSION = "macOS 15.7.4"

    private val WEB_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.6099.230 Mobile Safari/537.36"

    private val JSON = "application/json".toMediaType()

    @Volatile
    private var currentCallbackPort: Int = CALLBACK_PORT

    @Volatile
    private var currentCallbackPrefix: String = CALLBACK_PREFIX

    private val stateLock = Any()

    @Volatile
    private var pendingState: String? = null

    @Volatile
    private var pendingTraceId: String? = null

    /** 本次会话用的回调前缀。界面必须用它，不能用常量。 */
    fun sessionCallbackPrefix(): String = currentCallbackPrefix

    /** 本次会话绑定的 (state, loginTraceID)。 */
    fun sessionBinding(): Pair<String, String> = synchronized(stateLock) {
        (pendingState ?: "") to (pendingTraceId ?: "")
    }

    /**
     * 构造授权地址。
     *
     * @return (authUrl, machineId, deviceId)。machineId/deviceId 要随账号落盘，
     *         后续请求的设备指纹必须与登录时一致。
     */
    fun buildAuthUrl(): Triple<String, String, String> {
        val machineId = OAuthLoopback.randomHex(32)
        val deviceId = OAuthLoopback.randomHex(32)
        val state = OAuthLoopback.randomHex(32)
        val traceId = (machineId + deviceId).takeLast(16).padStart(16, '0')
        synchronized(stateLock) {
            pendingState = state
            pendingTraceId = traceId
        }

        val port = OAuthLoopback.pickCallbackPort(CALLBACK_PORT)
        currentCallbackPort = port
        currentCallbackPrefix = "http://127.0.0.1:$port$CALLBACK_PATH"
        if (port != CALLBACK_PORT) {
            RLog.w("TraeLogin", "本地回调端口 $CALLBACK_PORT 已被占用，本次改用 $port")
        }

        val q = listOf(
            "login_version" to "1",
            "auth_from" to "web",
            "login_channel" to "native_ide",
            "plugin_version" to PLUGIN_VERSION,
            "auth_type" to "local",
            "client_id" to CLIENT_ID,
            "redirect" to "0",
            "login_trace_id" to traceId,
            "state" to state,
            "auth_callback_url" to currentCallbackPrefix,
            "machine_id" to machineId,
            "device_id" to deviceId,
            "x_device_id" to deviceId,
            "x_machine_id" to machineId,
            "x_device_brand" to DEVICE_BRAND,
            "x_device_type" to DEVICE_TYPE,
            "x_os_version" to OS_VERSION,
            "x_app_version" to IDE_VERSION,
            "x_app_type" to "stable",
        ).joinToString("&") { "${it.first}=${enc(it.second)}" }

        return Triple("$CONSOLE/authorization?$q", machineId, deviceId)
    }

    /** 回调里解析出的凭据。 */
    data class CallbackData(
        val refreshToken: String,
        val userJwtToken: String,
        val userId: String,
        val screenName: String,
        val tenantId: String,
    )

    /** 回调分类。 */
    enum class CallbackKind { LOOPBACK, SSO_HOP, NONE }

    /** 判断回调属于哪条通道。 */
    fun classifyCallback(url: String): CallbackKind {
        if (url.isEmpty()) return CallbackKind.NONE
        if (OAuthLoopback.hostOf(url) == "127.0.0.1" &&
            OAuthLoopback.pathOf(url) == CALLBACK_PATH
        ) return CallbackKind.LOOPBACK
        if (OAuthLoopback.hostOf(url) == SSO_CALLBACK_HOST &&
            OAuthLoopback.pathOf(url) == SSO_CALLBACK_PATH &&
            (OAuthLoopback.queryParam(url, "code").isNotEmpty() || ssoCallbackHasTicket(url))
        ) return CallbackKind.SSO_HOP
        return CallbackKind.NONE
    }

    /** 换票结果（cookie 兜底通道）。 */
    sealed class CachedToken {
        data class Ok(val refreshToken: String, val expireAtMs: Long) : CachedToken()
        data class Fail(val message: String) : CachedToken()
    }

    /** 用网页登录 Cookie 换 refreshToken。 */
    fun refreshTokenFromCookie(cookie: String, ua: String = ""): CachedToken {
        if (cookie.isBlank()) return CachedToken.Fail("没有拿到 www.trae.cn 的登录 Cookie")
        val body = JSONObject().put("clientID", CLIENT_ID)
        val req = try {
            Request.Builder()
                .url(CONSOLE_API + EP_GET_REFRESH)
                .headers(Headers.Builder()
                    .add("Content-Type", "application/json")
                    .add("Accept", "application/json")
                    .add("User-Agent", ua.ifBlank { WEB_UA })
                    .add("Origin", CONSOLE)
                    .add("Referer", "$CONSOLE/authorization")
                    .add("Cookie", cookie)
                    .build())
                .post(body.toString().toRequestBody(JSON))
                .build()
        } catch (e: Exception) {
            return CachedToken.Fail("换票请求构造失败: ${e.javaClass.simpleName}")
        }
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return CachedToken.Fail("换取 refreshToken 失败 HTTP ${resp.code}")
                }
                val root = JSONObject(text)
                val r = root.optJSONObject("Result") ?: root.optJSONObject("result")
                    ?: return CachedToken.Fail("响应缺少 Result")
                val rt = r.optString("RefreshToken")
                if (rt.isEmpty()) return CachedToken.Fail("响应缺少 RefreshToken")
                val exp = r.optString("RefreshExpireAt").toLongOrNull() ?: 0L
                CachedToken.Ok(rt, if (exp > 1_000_000_000_000L) exp else exp * 1000)
            }
        } catch (e: Exception) {
            CachedToken.Fail("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** 解析 loopback 回调。state / loginTraceID 不匹配或已消费时返回 null。 */
    fun parseCallback(url: String): CallbackData? {
        if (OAuthLoopback.hostOf(url) != "127.0.0.1") return null
        if (OAuthLoopback.portOf(url) != currentCallbackPort) return null
        if (OAuthLoopback.pathOf(url) != CALLBACK_PATH) return null

        val callbackState = OAuthLoopback.queryParam(url, "state")
        val callbackTrace = OAuthLoopback.queryParam(url, "loginTraceID")
        val accepted = synchronized(stateLock) {
            val expectedState = pendingState
            val expectedTrace = pendingTraceId
            val stateOk = !expectedState.isNullOrEmpty() &&
                callbackState.isNotEmpty() && callbackState == expectedState
            val traceOk = !expectedTrace.isNullOrEmpty() &&
                callbackTrace.isNotEmpty() && callbackTrace == expectedTrace
            if (stateOk || traceOk) {
                pendingState = null
                pendingTraceId = null
                true
            } else false
        }
        if (!accepted) {
            RLog.w("TraeLogin", "TRAE 登录回调 state/loginTraceID 不匹配或已使用")
            return null
        }

        var refreshToken = OAuthLoopback.queryParam(url, "refreshToken")
        var jwtToken = ""
        var userId = ""
        var screenName = ""
        var tenantId = ""

        OAuthLoopback.queryParam(url, "userJwt").takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching {
                val o = JSONObject(raw)
                jwtToken = o.optString("Token")
                o.optString("RefreshToken").takeIf { it.isNotEmpty() }?.let {
                    if (refreshToken.isEmpty()) refreshToken = it
                }
            }.onFailure { RLog.e("TraeLogin", "解析登录响应失败", it) }
        }
        OAuthLoopback.queryParam(url, "userInfo").takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching {
                val o = JSONObject(raw)
                userId = o.optString("UserID")
                screenName = o.optString("ScreenName")
                tenantId = o.optString("TenantID")
            }.onFailure { RLog.e("TraeLogin", "解析租户信息失败", it) }
        }

        // 只有 access token（userJwt.Token）时不当 refreshToken 存池，续期必失败。
        if (refreshToken.isEmpty()) {
            RLog.w("TraeLogin", "TRAE 回调只给了 userJwt.Token，没有 RefreshToken")
            return null
        }
        return CallbackData(refreshToken, jwtToken, userId, screenName, tenantId)
    }

    /** SSO 中转是否带票。 */
    fun ssoCallbackHasTicket(url: String): Boolean {
        if (OAuthLoopback.hostOf(url) != SSO_CALLBACK_HOST) return false
        if (OAuthLoopback.pathOf(url) != SSO_CALLBACK_PATH) return false
        if (OAuthLoopback.queryParam(url, "refreshToken").isNotEmpty()) return true
        if (OAuthLoopback.queryParam(url, "data").isNotEmpty()) return true
        return OAuthLoopback.queryParam(url, "userJwt").isNotEmpty()
    }

    /** 解析 SSO 中转回调。 */
    fun parseSsoCallback(url: String): CallbackData? {
        if (!ssoCallbackHasTicket(url)) return null
        var refreshToken = OAuthLoopback.queryParam(url, "refreshToken")
            .ifEmpty { OAuthLoopback.queryParam(url, "data") }
        var jwtToken = ""
        var userId = ""
        var screenName = ""
        var tenantId = ""

        OAuthLoopback.queryParam(url, "userJwt").takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching {
                val o = JSONObject(raw)
                jwtToken = o.optString("Token")
                o.optString("RefreshToken").takeIf { it.isNotEmpty() }?.let {
                    if (refreshToken.isEmpty()) refreshToken = it
                }
            }.onFailure { RLog.e("TraeLogin", "解析 SSO userJwt 失败", it) }
        }
        OAuthLoopback.queryParam(url, "userInfo").takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching {
                val o = JSONObject(raw)
                userId = o.optString("UserID")
                screenName = o.optString("ScreenName")
                tenantId = o.optString("TenantID")
            }.onFailure { RLog.e("TraeLogin", "解析 SSO userInfo 失败", it) }
        }

        if (refreshToken.isEmpty()) {
            RLog.w("TraeLogin", "TRAE SSO 回调只给了 userJwt.Token，没有 RefreshToken")
            return null
        }

        val callbackTrace = OAuthLoopback.queryParam(url, "loginTraceID")
            .ifEmpty { OAuthLoopback.queryParam(url, "loginTraceId") }
        val callbackState = OAuthLoopback.queryParam(url, "state")
        val bound = synchronized(stateLock) {
            val expectedState = pendingState
            val expectedTrace = pendingTraceId
            val stateOk = !expectedState.isNullOrEmpty() &&
                callbackState.isNotEmpty() && callbackState == expectedState
            val traceOk = !expectedTrace.isNullOrEmpty() &&
                callbackTrace.isNotEmpty() && callbackTrace == expectedTrace
            if (stateOk || traceOk) {
                pendingState = null
                pendingTraceId = null
                true
            } else false
        }
        if (!bound) {
            RLog.w("TraeLogin", "TRAE SSO 中转未回传我方 state，仍按票处理，由 exchange 校验真伪")
        }
        return CallbackData(refreshToken, jwtToken, userId, screenName, tenantId)
    }

    /** cookie 兜底登录：先换 refreshToken，再走 [exchange]。 */
    fun loginFromCookie(
        cookie: String,
        machineId: String,
        deviceId: String,
        ua: String = "",
    ): Account? = when (val t = refreshTokenFromCookie(cookie, ua)) {
        is CachedToken.Fail -> {
            RLog.w("TraeLogin", "cookie 换票失败：" + t.message)
            null
        }
        is CachedToken.Ok -> {
            RLog.i("TraeLogin", "TRAE 网页登录态换票成功，refreshToken 长度=${t.refreshToken.length}")
            exchange(
                data = CallbackData(t.refreshToken, "", "", "", ""),
                machineId = machineId,
                deviceId = deviceId,
                loginVia = "cookie",
                refreshExpiresAtMs = t.expireAtMs,
            )
        }
    }

    /**
     * refreshToken → accessToken + 用户信息。
     *
     * 端点：
     * - `POST $OAUTH_HOST/cloudide/api/v3/trae/oauth/ExchangeToken`
     * - `POST $OAUTH_HOST/cloudide/api/v3/trae/GetUserInfo`
     */
    fun exchange(
        data: CallbackData,
        machineId: String,
        deviceId: String,
        loginVia: String = "oauth",
        refreshExpiresAtMs: Long = 0L,
    ): Account? {
        val body1 = JSONObject()
            .put("ClientID", CLIENT_ID)
            .put("RefreshToken", data.refreshToken)
            .put("ClientSecret", "-")
            .put("UserID", "")
        val req1 = try {
            Request.Builder()
                .url(OAUTH_HOST + EP_EXCHANGE)
                .headers(Headers.Builder()
                    .add("Content-Type", "application/json")
                    .add("Accept", "application/json")
                    .add("User-Agent", UA)
                    .build())
                .post(body1.toString().toRequestBody(JSON))
                .build()
        } catch (e: Exception) {
            RLog.e("TraeLogin", "换票请求构造失败", e)
            return null
        }

        val r1 = try {
            Http.client.newCall(req1).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    RLog.e("TraeLogin", "换取凭据失败 HTTP ${resp.code}")
                    return null
                }
                JSONObject(text)
            }
        } catch (e: Exception) {
            RLog.e("TraeLogin", "换票异常", e)
            return null
        }

        val result = r1.optJSONObject("Result") ?: r1.optJSONObject("result") ?: return null
        val accessToken = result.optString("Token")
        if (accessToken.isEmpty()) return null
        val newRefresh = result.optString("RefreshToken").ifEmpty { data.refreshToken }

        val expireAt = result.optLong("TokenExpireAt", 0L)
        val expireDur = result.optLong("TokenExpireDuration", 0L)
        val expMs = when {
            expireAt > 1_000_000_000_000L -> expireAt
            expireAt > 0 -> expireAt * 1000
            expireDur > 0 -> TimeSource.millis() + expireDur * 1000
            else -> jwtExpMs(accessToken)
        }

        var uid = data.userId
        var nick = data.screenName
        var entId = data.tenantId
        // GetUserInfo 的完整 Result，落 extra 用（头像/地区/注册时间等）
        var userInfo: JSONObject? = null
        try {
            val body2 = JSONObject()
                .put("ReqSource", "IDE")
                .put("IDEVersion", IDE_VERSION)
            val req2 = Request.Builder()
                .url(OAUTH_HOST + EP_USERINFO)
                .headers(Headers.Builder()
                    .add("Content-Type", "application/json")
                    .add("Accept", "application/json")
                    .add("User-Agent", UA)
                    .add("X-Cloudide-Token", accessToken)
                    .build())
                .post(body2.toString().toRequestBody(JSON))
                .build()
            Http.client.newCall(req2).execute().use { resp ->
                if (resp.isSuccessful) {
                    val o = JSONObject(resp.body?.string().orEmpty())
                    val r = o.optJSONObject("Result") ?: o.optJSONObject("result")
                    if (r != null) {
                        r.optString("UserID").takeIf { it.isNotEmpty() }?.let { uid = it }
                        r.optString("ScreenName").takeIf { it.isNotEmpty() }?.let { nick = it }
                        // 实测上游字段是 TenantID；EnterpriseID 不存在，读它恒为空
                        (r.optString("EnterpriseID").takeIf { it.isNotEmpty() }
                            ?: r.optString("TenantID").takeIf { it.isNotEmpty() })
                            ?.let { entId = it }
                        userInfo = r
                    }
                }
            }
        } catch (e: Exception) {
            RLog.e("TraeLogin", "拉取用户信息失败", e)
        }

        if (uid.isBlank()) {
            RLog.e("TraeLogin", "已换取凭据但未获取到权威 UserID，账号未添加")
            return null
        }
        uid = uid.trim()
        if (nick.isEmpty()) nick = LoomyLogin.nicknameFallback("Trae", uid)

        return Account(
            uid = uid,
            provider = PROVIDER,
            nickname = nick,
            accessToken = accessToken,
            refreshToken = newRefresh,
            expiresAtMs = expMs,
            refreshExpiresAtMs = refreshExpiresAtMs,
            issuedAtMs = TimeSource.millis(),
            enterpriseId = entId,
            extra = JSONObject()
                .put("machine_id", machineId)
                .put("device_id", deviceId)
                .put("login_via", loginVia)
                .apply { putUserInfo(userInfo) },
        )
    }

    /**
     * 把 GetUserInfo 的 Result 落进 extra。
     *
     * 实测返回 16 个字段：UserID / ScreenName / TenantID / AvatarUrl / Description /
     * Gender / Region / AIRegion / RegisterTime / LastLoginTime / LastLoginType /
     * NonPlainTextEmail / NonPlainTextMobile / MigrateToSG / AuditInfo / UtmInfo。
     * 只留有信息量的；AuditInfo/UtmInfo 是内部审计与投放归因，不存。
     */
    private fun JSONObject.putUserInfo(r: JSONObject?) {
        if (r == null) return
        r.optString("AvatarUrl").takeIf { it.isNotEmpty() }?.let { put("avatar_url", it) }
        r.optString("Description").takeIf { it.isNotEmpty() }?.let { put("description", it) }
        r.optString("Gender").takeIf { it.isNotEmpty() && it != "0" }?.let { put("gender", it) }
        r.optString("Region").takeIf { it.isNotEmpty() }?.let { put("region", it) }
        r.optString("AIRegion").takeIf { it.isNotEmpty() }?.let { put("ai_region", it) }
        // 上游给的是 ISO8601 带时区，原样存，界面自己格式化
        r.optString("RegisterTime").takeIf { it.isNotEmpty() }?.let { put("register_time", it) }
        r.optString("LastLoginTime").takeIf { it.isNotEmpty() }?.let { put("last_login_time", it) }
        r.optString("LastLoginType").takeIf { it.isNotEmpty() }?.let { put("last_login_type", it) }
        // 上游已脱敏（193******24），可以直接存
        r.optString("NonPlainTextEmail").takeIf { it.isNotEmpty() }?.let { put("email_masked", it) }
        r.optString("NonPlainTextMobile").takeIf { it.isNotEmpty() }?.let { put("mobile_masked", it) }
        r.optString("TenantID").takeIf { it.isNotEmpty() }?.let { put("tenant_id", it) }
    }

    /**
     * 给渠道用的授权协议实例。
     *
     * [OAuthProtocol.complete] 依次尝试：loopback 回调 → SSO 中转 → cookie 兜底。
     */
    fun oauthProtocol(): OAuthProtocol = object : OAuthProtocol {

        private var machineId = ""
        private var deviceId = ""

        /** 已换票成功的账号；同一会话重复 complete 直接复用，不重复消耗一次性 refreshToken。 */
        @Volatile private var cachedAccount: Account? = null

        override suspend fun start(): OAuthStart {
            val (url, mid, did) = buildAuthUrl()
            machineId = mid
            deviceId = did
            sessionMachineId = mid
            sessionDeviceId = did
            cachedAccount = null
            sessionAccount = null
            sessionAccountCookie = ""
            return OAuthStart(
                authUrl = url,
                callbackPrefix = sessionCallbackPrefix(),
                waitForCallback = true,
            )
        }

        override suspend fun complete(payload: String?): Account? {
            val p = payload.orEmpty()
            if (p.isEmpty()) return cachedAccount ?: sessionAccount
            // WebView cookie 兜底：剥掉交付前缀再换票（同串 cookie 复用已换账号）
            if (p.startsWith(COOKIE_EVIDENCE_PREFIX)) {
                return loginFromWebPayload(p)?.also { cachedAccount = it }
            }
            // cookie 形态（WebView 抓到的登录态）
            if (CookieCredential.looksLikeCookiePayload(p) ||
                p.contains("---STORAGE---") || p.contains("---REQUESTS---")
            ) {
                return loginFromWebPayload(p)?.also { cachedAccount = it }
            }
            return when (classifyCallback(p)) {
                CallbackKind.SSO_HOP -> parseSsoCallback(p)
                    ?.let { exchange(it, machineId, deviceId) }?.also { cachedAccount = it }
                CallbackKind.LOOPBACK -> parseCallback(p)
                    ?.let { exchange(it, machineId, deviceId) }?.also { cachedAccount = it }
                CallbackKind.NONE -> {
                    // 只记 host/path，回调 query 里可能带票，不落日志
                    RLog.w("TraeLogin", "回调既不是 loopback 也不是 SSO 中转：host=" +
                        OAuthLoopback.hostOf(p) + " path=" + OAuthLoopback.pathOf(p))
                    null
                }
            }
        }
    }

    private fun enc(v: String): String = java.net.URLEncoder.encode(v, "UTF-8")

    /** 从 JWT payload 取 exp（毫秒）；解不出返回 0。 */
    private fun jwtExpMs(token: String): Long {
        val parts = token.split(".")
        if (parts.size < 2) return 0L
        return runCatching {
            val p = parts[1]
            val padded = p + "=".repeat((4 - p.length % 4) % 4)
            val payload = JSONObject(String(android.util.Base64.decode(padded,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)))
            val sec = payload.optLong("exp", 0L)
            if (sec > 0) sec * 1000L else 0L
        }.getOrDefault(0L)
    }
}
