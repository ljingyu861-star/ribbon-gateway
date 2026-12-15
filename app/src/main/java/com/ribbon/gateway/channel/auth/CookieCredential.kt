package com.ribbon.gateway.channel.auth

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.store.Account
import org.json.JSONObject
import java.security.MessageDigest

/**
 * 网页登录捕获体 → Account。
 *
 * 捕获体形状（见 `ui/WebLoginActivity` 的 dumpStorageThen / finishWithCaptured）：
 * ```
 * sso_sessionid=xxx; other=yyy
 * ---STORAGE---
 * ls:key=value
 * ---REQUESTS---
 * [...]
 * ```
 * 第一段是 cookie，后面两段可选。本文件只做解析，不发请求。
 */
object CookieCredential {

    /** 分段后的捕获体。 */
    data class Captured(
        val cookie: String,
        val storage: String,
        val requests: String,
    )

    /** cookie 本身就是凭据的渠道（accessToken 与 refreshToken 都存整串）。 */
    private val COOKIE_IS_TOKEN = setOf(
        "xfyun", "meoo", "dumate",
    )

    /** 优先当 accessToken 用的 cookie 键。 */
    private val TOKEN_KEYS = mapOf(
        "raccoon" to listOf("xhx_token", "raccoon_token", "access_token"),
        "qwen_office" to listOf("access_token", "qwenwork_token"),
    )

    /** 各渠道 cookie 所在域（带 scheme）。未列出的按登录页 host 推导。 */
    private val COOKIE_DOMAINS = mapOf(
        "trae" to "https://www.trae.cn",
        "buddy" to "https://copilot.tencent.com",
        "buddy_intl" to "https://www.workbuddy.ai",
        "loomy" to "https://loomyad.xunfei.cn",
        "raccoon" to "https://xiaohuanxiong.com",
        "qodercn" to "https://qoder.com.cn",
        "minimax" to "https://www.minimaxi.com",
        "dumate" to "https://console.bce.baidu.com",
        "xfyun" to "https://agent.xfyun.cn",
        "meoo" to "https://meoo.com",
        "qwen_office" to "https://qwenwork.cn",
    )

    /** cookie 域；未知渠道返回空串。 */
    fun cookieDomainOf(channelId: String): String = COOKIE_DOMAINS[channelId].orEmpty()

    /** 把捕获体切成 cookie / storage / requests 三段。 */
    fun split(raw: String): Captured {
        val text = raw.trim()
        val cookie = text.substringBefore("---STORAGE---")
            .substringBefore("---REQUESTS---")
            .substringBefore("---COOKIE---")
            .trim()
        val storage = if (text.contains("---STORAGE---")) {
            text.substringAfter("---STORAGE---").substringBefore("---REQUESTS---").trim()
        } else ""
        val requests = if (text.contains("---REQUESTS---")) {
            text.substringAfter("---REQUESTS---").trim()
        } else ""
        return Captured(cookie, storage, requests)
    }

    /** 判断回调体是不是 cookie 形态（不是 URL）。 */
    fun looksLikeCookiePayload(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        if (text.contains("://")) return false
        if (text.startsWith("{")) return false
        return text.contains('=')
    }

    /** 取 cookie 里某个键的值，取不到返回空串。 */
    fun cookieValue(cookie: String, key: String): String {
        for (kv in cookie.split(";")) {
            val t = kv.trim()
            val i = t.indexOf('=')
            if (i <= 0) continue
            if (!t.substring(0, i).trim().equals(key, ignoreCase = true)) continue
            val v = t.substring(i + 1).trim()
            if (v.isNotEmpty()) return v
        }
        return ""
    }

    /** 捕获体里任意位置的 JWT。 */
    fun jwtOf(captured: Captured): String {
        JWT.find(captured.requests)?.let { return it.value }
        for (line in captured.storage.split("\n")) {
            JWT.find(line)?.let { return it.value }
        }
        for (kv in captured.cookie.split(";")) {
            JWT.find(kv)?.let { return it.value }
        }
        return ""
    }

    /**
     * 解析网页登录捕获体。
     *
     * 取不到任何凭据返回 null。
     */
    fun accountFrom(channel: Channel, raw: String): Account? {
        val captured = split(raw)
        val cookie = captured.cookie
        if (cookie.isEmpty()) return null
        val token = tokenOf(channel.id, captured)
        if (token.isEmpty()) return null
        val identity = identityOf(cookie)
        val uid = uidOf(channel.id, cookie, token)
        return Account(
            uid = uid,
            provider = channel.id,
            nickname = nicknameOf(cookie).ifEmpty { channel.displayName + " " + uid.takeLast(6) },
            accessToken = token,
            refreshToken = cookie,
            extra = JSONObject()
                .put("login_via", "cookie")
                .put("user_id", identity),
        )
    }

    /** 该渠道用哪个值当 accessToken。 */
    private fun tokenOf(channelId: String, captured: Captured): String {
        val cookie = captured.cookie
        TOKEN_KEYS[channelId].orEmpty().forEach { key ->
            val v = cookieValue(cookie, key)
            if (v.isNotEmpty()) return v
        }
        if (channelId in COOKIE_IS_TOKEN) return cookie
        return jwtOf(captured).ifEmpty {
            val cand = cookieValue(cookie, "token").ifEmpty {
                cookieValue(cookie, "access_token")
            }
            cand.ifEmpty { cookie }
        }
    }

    /** 上游账号标识：只认账号类 cookie 键，会话票据类不算。 */
    private fun identityOf(cookie: String): String = USER_ID_KEYS.firstNotNullOfOrNull { key ->
        cookieValue(cookie, key).takeIf { it.isNotEmpty() }
    }.orEmpty()

    /** 稳定 uid：取身份类 cookie 键，取不到用整串 cookie。 */
    private fun uidOf(channelId: String, cookie: String, token: String): String {
        val identity = IDENTITY_KEYS.firstNotNullOfOrNull { key ->
            cookieValue(cookie, key).takeIf { it.isNotEmpty() }
        }
        val seed = identity ?: if (token.contains('.')) token else cookie
        val prefix = when (channelId) {
            "qwen_office" -> "qwen"
            "xfyun" -> "xfyun"
            "dumate" -> "dumate"
            else -> channelId
        }
        return prefix + "-" + sha256Hex(seed)
    }

    /** 账号类 cookie 键：值是上游账号标识本身。 */
    private val USER_ID_KEYS = listOf(
        "account_id", "bce-login-accountid", "bce-login-userid", "user_id", "userId", "uid",
    )

    /** 身份类 cookie 键：账号类加上会话票据，用于派生稳定 uid。 */
    private val IDENTITY_KEYS = USER_ID_KEYS + listOf(
        "BDUSS", "STOKEN", "sso_sessionid", "ssoSessionId", "oneday_sid",
        "xhx_token", "raccoon_token",
    )

    private fun nicknameOf(cookie: String): String {
        for (kv in cookie.split(";")) {
            val k = kv.substringBefore('=').trim().lowercase()
            val v = kv.substringAfter('=', "").trim()
            if (v.isEmpty()) continue
            if (k in listOf("username", "user_name", "nickname", "nick", "display_name")) {
                return runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            }
        }
        return ""
    }

    private val JWT = Regex("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}")

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }
}

/**
 * 支持「网页 cookie 登录」的渠道。
 *
 * 实现方负责把捕获体换成可用账号：cookie 型渠道要顺带换票，
 * 只做本地解析的渠道直接用 [CookieCredential.accountFrom]。
 */
interface CookieLoginChannel {
    /**
     * 解析网页登录捕获体。
     *
     * @param raw WebLoginActivity 回传的字符串（cookie 串，可能带
     *            `---STORAGE---` / `---REQUESTS---` 段）。
     * @return 可用账号；拿不到凭据返回 null。
     */
    suspend fun loginFromCookie(raw: String, nickname: String): Account?

    companion object {
        /** 按渠道取实现，不支持的渠道返回 null。 */
        fun of(channel: Channel): CookieLoginChannel? = channel as? CookieLoginChannel
    }
}
