package com.ribbon.gateway.channel.auth

import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import okhttp3.Headers.Companion.toHeaders
import okhttp3.Request
import org.json.JSONObject

/**
 * 浏览器登录通用件：ticket 轮询换凭据（[pollForCredential]）与设备码 PKCE 会话。
 * 渠道只提供端点常量和响应解析，不重复写轮询循环。
 */
object BrowserLogin {

    /** ticket 轮询登录：按 [intervalMs] 间隔最多轮 [maxAttempts] 次，拿到凭据即返回，超时返回 null。 */
    suspend fun pollForCredential(
        credentialUrl: String,
        ticketId: String,
        secret: String,
        pluginName: String,
        pluginVersion: String,
        maxAttempts: Int = 120,
        intervalMs: Long = 1000L,
    ): JSONObject? {
        val url = "$credentialUrl?ticket_id=$ticketId&secret=$secret"
        val headers = mapOf(
            "Content-Type" to "application/json;charset=UTF-8",
            "plugin-name" to pluginName,
            "plugin-version" to pluginVersion,
        )
        repeat(maxAttempts) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(intervalMs)
            try {
                val req = Request.Builder().url(url).headers(headers.toHeaders()).get().build()
                // 用 use 包住响应：之前是「先读 body 再 close」，读体抛 IO 异常时 close 被跳过，
                // 每失败一轮泄漏一个连接。
                val got = Http.client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    resp.isSuccessful to text
                }
                val ok = got.first
                val text = got.second
                if (!ok) return@repeat
                val data = runCatching { JSONObject(text) }.getOrNull() ?: return@repeat
                val cred = parseCredential(data)
                if (cred != null) return cred
            } catch (e: Exception) {
                // 网络抖动继续轮询，不中断
                RLog.w("BrowserLogin", "轮询失败 第 ${attempt + 1} 次: ${e.message}")
            }
        }
        RLog.e("BrowserLogin", "登录超时，$maxAttempts 次轮询未拿到凭据")
        return null
    }

    /**
     * 解析凭据响应，支持两种上游格式：
     * - `{credential: {access, secret, securitytoken, expires_at}}`
     * - `{result: {accessKeyId, secretAccessKey, securityToken, expiration}}`
     *
     * 统一输出华为云三元组 + 用户信息。
     */
    fun parseCredential(data: JSONObject): JSONObject? {
        data.optJSONObject("credential")?.let { c ->
            val access = c.optString("access")
            val st = c.optString("securitytoken").ifEmpty { c.optString("securityToken") }
            if (access.isNotEmpty() && st.isNotEmpty()) {
                return JSONObject()
                    .put("access_key_id", access)
                    .put("secret_access_key", c.optString("secret"))
                    .put("security_token", st)
                    .put("expires_at", c.optString("expires_at").ifEmpty { c.optString("expiresAt") })
                    .put("domain_id", data.optString("domain_id"))
                    .put("user_id", data.optString("user_id"))
                    .put("user_name", data.optString("user_name"))
            }
        }
        data.optJSONObject("result")?.let { r ->
            val ak = r.optString("accessKeyId")
            val st = r.optString("securityToken")
            if (ak.isNotEmpty() && st.isNotEmpty()) {
                return JSONObject()
                    .put("access_key_id", ak)
                    .put("secret_access_key", r.optString("secretAccessKey"))
                    .put("security_token", st)
                    .put("expires_at", r.optString("expiration").ifEmpty { r.optString("expiresAt") })
            }
        }
        return null
    }

    /** 从凭据读到期时间（ISO 串）；解析失败按一天后兜底。 */
    fun expiresAt(cred: JSONObject): Long {
        val raw = cred.optString("expires_at")
        if (raw.isNotEmpty()) {
            val parsed = runCatching {
                java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return TimeSource.millis() + 86_400_000L
    }
}

/**
 * 设备码登录流程：生成 PKCE 对 → 打开授权页 → 轮询 token。
 */
object DeviceCodeFlow {

    /** PKCE 对。 */
    data class Pkce(val verifier: String, val challenge: String)

    /** 生成 PKCE S256 对：verifier = base64url(随机 48 字节)，challenge = SHA-256(verifier)。 */
    fun createPkce(length: Int = 64): Pkce {
        val pair = com.ribbon.gateway.channel.auth.Pkce.generate()
        return Pkce(pair.verifier, pair.challenge)
    }

    /** 设备码会话。 */
    data class Session(
        val pkce: Pkce,
        val nonce: String,
        val machineId: String,
    ) {
        companion object {
            fun create(): Session = Session(
                pkce = createPkce(),
                nonce = java.util.UUID.randomUUID().toString(),
                machineId = java.util.UUID.randomUUID().toString(),
            )
        }
    }
}

/** 短信登录协议见 [SmsProtocol]，设备码协议见 [DeviceCodeProtocol]。 */
