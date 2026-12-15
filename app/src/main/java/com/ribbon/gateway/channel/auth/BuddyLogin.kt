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
import java.util.concurrent.ConcurrentHashMap

/**
 * WorkBuddy / CodeBuddy 授权登录（腾讯 copilot.tencent.com）。
 *
 * 流程：
 * 1. `POST /v2/plugin/auth/state?platform=ide` 拿 state + authUrl
 * 2. 用户在浏览器完成授权
 * 3. `GET /v2/plugin/auth/token?state=…` 轮询换 token（未授权时 code=11217）
 * 4. `GET /v2/plugin/login/account?state=…` 轮询账号信息（未就绪 code=12151）
 */
object BuddyLogin {

    /** 按 provider 分派的上游地址。 */
    private val ENDPOINT_BY_PROVIDER = mapOf(
        "buddy" to "https://copilot.tencent.com",
        "buddy_intl" to "https://www.workbuddy.ai",
    )

    /** 按 provider 分派的 User-Agent。 */
    private val UA_BY_PROVIDER = mapOf(
        "buddy" to "CodeBuddyIDE/1.106.1",
        "buddy_intl" to "CodeBuddyIDE/1.106.1",
    )

    /** 按 provider 分派的平台标识。 */
    private val PLATFORM_BY_PROVIDER = mapOf(
        "buddy" to "ide",
        "buddy_intl" to "ide",
    )

    /** 没在分派表里的 provider 的兜底值。 */
    private const val ENDPOINT_DEFAULT = "https://copilot.tencent.com"
    private const val DOMAIN_DEFAULT = "copilot.tencent.com"
    private const val UA_DEFAULT = "CodeBuddyIDE/1.106.1"
    private const val PLATFORM_DEFAULT = "ide"

    /** 上游「token 还没好」的业务码。 */
    private const val CODE_TOKEN_NOT_READY = 11217

    /** 上游「账号信息还没好」的业务码。 */
    private const val CODE_ACCOUNT_NOT_READY = 12151

    /** 轮询总时长与间隔：最多等 5 分钟。 */
    private const val POLL_DEADLINE_MS = 300_000L
    private const val POLL_INTERVAL_MS = 3_000L

    private const val H_DOMAIN = "X-Domain"
    private const val H_NO_AUTH = "X-No-Authorization"
    private const val H_NO_UID = "X-No-User-Id"
    private const val H_NO_ENT = "X-No-Enterprise-Id"
    private const val H_NO_DEPT = "X-No-Department-Info"

    private val JSON = "application/json".toMediaType()

    /** 每个渠道最近一次登录的 state，供轮询阶段使用。 */
    private val pendingState = ConcurrentHashMap<String, String>()

    /** 启动结果。 */
    sealed class Start {
        data class Ok(val state: String, val authUrl: String) : Start()
        data class Fail(val message: String) : Start()
    }

    /** 换票结果。 */
    sealed class TokenResult {
        data class Ok(
            val accessToken: String,
            val refreshToken: String,
            val expiresAt: Long,
            val refreshExpiresAt: Long,
            val domain: String,
        ) : TokenResult()

        data object Pending : TokenResult()

        data class Fail(val message: String) : TokenResult()
    }

    /** 账号信息。 */
    data class AccountInfo(
        val uid: String,
        val nickname: String,
        val enterpriseId: String,
        val accountType: String,
    )

    /** 账号信息结果。 */
    sealed class AccountResult {
        data class Ok(val info: AccountInfo) : AccountResult()
        data object Pending : AccountResult()
        data class Fail(val message: String) : AccountResult()
    }

    /** 取登录 state 与授权地址。 */
    fun fetchState(provider: String): Start {
        val url = endpointOf(provider) + "/v2/plugin/auth/state?platform=" + platformOf(provider)
        val headers = Headers.Builder()
            .add(H_DOMAIN, domainOf(provider))
            .add(H_NO_AUTH, "true")
            .add(H_NO_UID, "true")
            .add(H_NO_ENT, "true")
            .add(H_NO_DEPT, "true")
            .add("User-Agent", userAgentOf(provider))
            .build()
        val req = Request.Builder()
            .url(url).headers(headers)
            .post(ByteArray(0).toRequestBody(JSON))
            .build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    // 非 2xx 时透出业务码与消息，指导下一步
                    val o = runCatching { JSONObject(text) }.getOrNull()
                    val biz = o?.optInt("code", -1) ?: -1
                    val msg = o?.optString("msg").orEmpty()
                        .ifEmpty { o?.optString("message").orEmpty() }
                    return Start.Fail(
                        "获取授权地址失败 HTTP ${resp.code}" +
                            (if (biz >= 0) " code=$biz" else "") +
                            (if (msg.isNotEmpty()) "：$msg" else "，请检查网络后重试")
                    )
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                    ?: return Start.Fail("上游响应不是 JSON，请稍后重试")
                val biz = root.optInt("code", 0)
                if (biz != 0) {
                    val msg = root.optString("msg").ifEmpty { root.optString("message") }
                    return Start.Fail("获取授权地址被拒 code=$biz $msg".trim())
                }
                val data = root.optJSONObject("data")
                    ?: return Start.Fail("响应缺少 data")
                val state = data.optString("state")
                val authUrl = data.optString("authUrl")
                if (state.isEmpty()) return Start.Fail("响应缺少 state")
                if (authUrl.isEmpty()) return Start.Fail("响应缺少 authUrl")
                pendingState[provider] = state
                Start.Ok(state, authUrl)
            }
        } catch (e: Exception) {
            Start.Fail(networkFail(e))
        }
    }

    /** 轮询换 token。 */
    fun pollToken(state: String, provider: String = "buddy"): TokenResult {
        val url = endpointOf(provider) +
            "/v2/plugin/auth/token?state=" + enc(state)
        val headers = Headers.Builder()
            .add(H_DOMAIN, domainOf(provider))
            .add(H_NO_AUTH, "true")
            .add("User-Agent", userAgentOf(provider))
            .build()
        val req = Request.Builder().url(url).headers(headers).get().build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val code = runCatching { JSONObject(text).optInt("code", -1) }.getOrDefault(-1)
                    return if (code == CODE_TOKEN_NOT_READY) TokenResult.Pending
                    else TokenResult.Fail("HTTP ${resp.code} code=$code")
                }
                val root = runCatching { JSONObject(text) }.getOrElse {
                    return TokenResult.Fail("响应不是 JSON")
                }
                val code = root.optInt("code", 0)
                if (code == CODE_TOKEN_NOT_READY) return TokenResult.Pending
                if (code != 0) {
                    val msg = root.optString("msg").ifEmpty { root.optString("message") }
                    return TokenResult.Fail("code=$code $msg".trim())
                }
                val data = root.optJSONObject("data")
                    ?: return TokenResult.Fail("响应缺少 data")
                val at = data.optString("accessToken")
                if (at.isEmpty()) return TokenResult.Fail("响应缺少 accessToken")
                val rt = data.optString("refreshToken")
                if (rt.isEmpty()) return TokenResult.Fail("响应缺少 refreshToken")
                TokenResult.Ok(
                    accessToken = at,
                    refreshToken = rt,
                    expiresAt = absExpiry(data, "expiresAt", "expiresIn", at),
                    // 实测 buddy 的 refresh_token 是 JWT，absExpiry 的 JWT 兜底对它有效
                    refreshExpiresAt = absExpiry(data, "refreshExpiresAt", "refreshExpiresIn", rt),
                    domain = data.optString("domain"),
                )
            }
        } catch (e: java.io.IOException) {
            TokenResult.Pending
        } catch (e: Exception) {
            TokenResult.Fail(networkFail(e))
        }
    }

    /** 轮询账号信息。 */
    fun pollAccount(
        state: String,
        token: TokenResult.Ok,
        provider: String = "buddy",
    ): AccountResult {
        val domain = token.domain.ifEmpty { domainOf(provider) }
        val url = endpointOf(provider) + "/v2/plugin/login/account?state=" + enc(state)
        val headers = Headers.Builder()
            .add(H_DOMAIN, domain)
            .add("Authorization", "Bearer " + token.accessToken)
            .add(H_NO_UID, "true")
            .add(H_NO_ENT, "true")
            .add("User-Agent", userAgentOf(provider))
            .build()
        val req = Request.Builder().url(url).headers(headers).get().build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val code = runCatching { JSONObject(text).optInt("code", -1) }.getOrDefault(-1)
                    return if (code == CODE_ACCOUNT_NOT_READY) AccountResult.Pending
                    else AccountResult.Fail("HTTP ${resp.code} code=$code")
                }
                val root = runCatching { JSONObject(text) }.getOrElse {
                    return AccountResult.Fail("响应不是 JSON")
                }
                val code = root.optInt("code", 0)
                if (code == CODE_ACCOUNT_NOT_READY) return AccountResult.Pending
                if (code != 0) {
                    val msg = root.optString("msg").ifEmpty { root.optString("message") }
                    return AccountResult.Fail("code=$code $msg".trim())
                }
                val data = root.optJSONObject("data")
                    ?: return AccountResult.Fail("响应缺少 data")
                AccountResult.Ok(
                    AccountInfo(
                        uid = data.optString("uid"),
                        nickname = data.optString("nickname"),
                        enterpriseId = data.optString("enterpriseId"),
                        accountType = data.optString("type").ifEmpty { "personal" },
                    )
                )
            }
        } catch (e: Exception) {
            AccountResult.Fail(networkFail(e))
        }
    }

    /** 折成账号。uid 三级兜底：上游 uid → JWT sub → 失败。 */
    fun build(token: TokenResult.Ok, info: AccountInfo?, provider: String): Account? {
        if (token.accessToken.isEmpty()) return null
        if (token.refreshToken.isEmpty()) return null
        val uid = info?.uid?.takeIf { it.isNotEmpty() } ?: jwtSubject(token.accessToken)
        if (uid.isEmpty()) return null
        val nick = info?.nickname?.takeIf { it.isNotEmpty() }
            ?: jwtNickname(token.accessToken)
            ?: LoomyLogin.nicknameFallback("WorkBuddy", uid)
        return Account(
            uid = uid,
            provider = provider,
            nickname = nick,
            accessToken = token.accessToken,
            refreshToken = token.refreshToken,
            expiresAtMs = token.expiresAt,
            issuedAtMs = TimeSource.millis(),
            refreshExpiresAtMs = token.refreshExpiresAt,
            enterpriseId = info?.enterpriseId.orEmpty(),
            extra = JSONObject()
                .put("login_via", "oauth")
                .put("domain", token.domain)
                .put("account_type", info?.accountType.orEmpty())
                .apply { putJwtClaims(token.accessToken) },
        )
    }

    /**
     * 把 JWT 里对排查/展示有用的 claim 落进 extra。
     *
     * 实测 buddy 的 access/refresh 两个 token 的 claim 完全一致（除 exp/jti/typ），
     * 所以只解 access_token。上游共 28 个 claim，这里只留有信息量的；
     * `exp`/`iat` 已有专门字段，`jti`/`aud`/`iss`/`azp`/`acr` 这类每 token 变或无用的不存。
     */
    private fun JSONObject.putJwtClaims(accessToken: String) {
        val p = jwtPayload(accessToken) ?: return
        // 登录方式与登录账号：界面展示「手机号登录」一类，也便于排查
        p.optString("login_method").takeIf { it.isNotEmpty() }?.let { put("login_method", it) }
        p.optString("preferred_username").takeIf { it.isNotEmpty() }
            ?.let { put("preferred_username", it) }
        p.optString("email").takeIf { it.isNotEmpty() }?.let { put("email", it) }
        p.optBoolean("email_verified", false).takeIf { it }?.let { put("email_verified", true) }
        // 登录环境
        p.optString("platform").takeIf { it.isNotEmpty() }?.let { put("platform", it) }
        p.optString("terminal_type").takeIf { it.isNotEmpty() }?.let { put("terminal_type", it) }
        p.optString("app_type").takeIf { it.isNotEmpty() }?.let { put("app_type", it) }
        p.optString("token_source").takeIf { it.isNotEmpty() }?.let { put("token_source", it) }
        // 会话：同一登录会话共享 sid，续期后不变，可用来判断是否同一会话
        p.optString("sid").takeIf { it.isNotEmpty() }?.let { put("sid", it) }
        // 认证时刻（秒 → 毫秒），与 issuedAt 区分：这是上游记的登录时间
        p.optLong("auth_time", 0L).takeIf { it > 0 }?.let { put("auth_time_ms", it * 1000L) }
        // 权限范围与角色
        p.optString("scope").takeIf { it.isNotEmpty() }?.let { put("scope", it) }
        p.optJSONObject("realm_access")?.optJSONArray("roles")?.let { roles ->
            val out = org.json.JSONArray()
            for (i in 0 until roles.length()) {
                roles.optString(i).takeIf { it.isNotEmpty() }?.let { out.put(it) }
            }
            if (out.length() > 0) put("roles", out)
        }
        // 登录来源 IP：上游放在 ctx.client_host
        p.optJSONObject("ctx")?.optString("client_host")?.takeIf { it.isNotEmpty() }
            ?.let { put("client_host", it) }
    }

    /**
     * 给渠道用的授权协议实例。
     *
     * 上游不回调本机（授权完成只在上游页面里体现），所以
     * `waitForCallback = false`，由 [OAuthProtocol.complete] 轮询换票。
     */
    fun oauthProtocol(provider: String): OAuthProtocol = object : OAuthProtocol {

        override suspend fun start(): OAuthStart {
            return when (val r = fetchState(provider)) {
                is Start.Ok -> OAuthStart(
                    authUrl = r.authUrl,
                    callbackPrefix = "",
                    waitForCallback = false,
                )
                is Start.Fail -> throw IllegalStateException(r.message)
            }
        }

        override suspend fun complete(payload: String?): Account? {
            val state = pendingState[provider]
                ?: throw IllegalStateException("授权流程未启动")
            val deadline = TimeSource.millis() + POLL_DEADLINE_MS
            while (TimeSource.millis() < deadline) {
                when (val t = pollToken(state, provider)) {
                    is TokenResult.Fail -> throw IllegalStateException(t.message)
                    is TokenResult.Pending -> Unit
                    is TokenResult.Ok -> {
                        val info = when (val a = pollAccount(state, t, provider)) {
                            is AccountResult.Fail -> throw IllegalStateException(a.message)
                            is AccountResult.Pending -> null
                            is AccountResult.Ok -> a.info
                        }
                        val acc = build(t, info, provider)
                        if (acc != null) {
                            pendingState.remove(provider)
                            return acc
                        }
                        RLog.w("BuddyLogin", "$provider 换到 token 但没有稳定 uid，继续轮询")
                    }
                }
                kotlinx.coroutines.delay(POLL_INTERVAL_MS)
            }
            throw IllegalStateException("授权超时，请重试")
        }
    }

    // ── 内部 ──────────────────────────────────────────────────────────

    /** 按 provider 取平台标识，表里没有用兜底值。 */
    private fun platformOf(provider: String): String =
        PLATFORM_BY_PROVIDER[provider] ?: PLATFORM_DEFAULT

    /** 按 provider 取 User-Agent，表里没有用兜底值。 */
    private fun userAgentOf(provider: String): String =
        UA_BY_PROVIDER[provider] ?: UA_DEFAULT

    private fun endpointOf(provider: String): String =
        ENDPOINT_BY_PROVIDER[provider] ?: ENDPOINT_DEFAULT

    private fun domainOf(provider: String): String = runCatching {
        // 国际站 X-Domain 用裸域 workbuddy.ai，不带 www 前缀
        java.net.URI(endpointOf(provider)).host.orEmpty().removePrefix("www.")
    }.getOrDefault("").ifEmpty { DOMAIN_DEFAULT }

    private fun enc(v: String): String = java.net.URLEncoder.encode(v, "UTF-8")

    private fun networkFail(e: Exception): String = when (e) {
        is java.net.SocketTimeoutException ->
            "请求上游超时（${e.message ?: "read timeout"}），请检查网络后重试"
        is java.net.UnknownHostException ->
            "连不上上游（域名解析失败：${e.message ?: ""}），请检查网络或代理"
        is java.net.ConnectException ->
            "连不上上游（${e.message ?: "connection refused"}），请检查网络或代理"
        is java.io.IOException ->
            "网络异常（${e.javaClass.simpleName}: ${e.message ?: ""}），请检查网络后重试"
        else -> "请求失败（${e.javaClass.simpleName}: ${e.message ?: ""}）"
    }

    /** 绝对到期时间：绝对秒/毫秒 → 相对秒 → JWT exp，取第一个有效的。 */
    private fun absExpiry(o: JSONObject, absKey: String, relKey: String, token: String): Long {
        val abs = o.optLong(absKey, 0L)
        if (abs > 0) return if (abs > 1_000_000_000_000L) abs else abs * 1000
        val rel = o.optLong(relKey, 0L)
        if (rel > 0) return TimeSource.millis() + rel * 1000
        return jwtExp(token) ?: 0L
    }

    private fun jwtPayload(token: String): JSONObject? = runCatching {
        val parts = token.split(".")
        if (parts.size < 2) return null
        val p = parts[1]
        val padded = p + "=".repeat((4 - p.length % 4) % 4)
        JSONObject(String(android.util.Base64.decode(padded,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)))
    }.getOrNull()

    private fun jwtSubject(token: String): String =
        jwtPayload(token)?.optString("sub").orEmpty()

    private fun jwtNickname(token: String): String? = jwtPayload(token)?.let { p ->
        p.optString("nickname").takeIf { it.isNotEmpty() }
            ?: p.optString("name").takeIf { it.isNotEmpty() }
    }

    private fun jwtExp(token: String): Long? =
        jwtPayload(token)?.optLong("exp", 0L)?.takeIf { it > 0 }?.times(1000)
}