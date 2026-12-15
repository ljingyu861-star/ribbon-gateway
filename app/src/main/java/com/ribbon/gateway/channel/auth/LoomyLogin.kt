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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Loomy 短信登录。
 *
 * 端点（account.xfinfr.com）：
 * - `POST /login/phone/sendMsgCode` 发码，返回 msgid
 * - `POST /login/phone/checkCode`   验码，返回 session
 *
 * 签名：HMAC-SHA1(accessKeySecret, stringToSign)，stringToSign 是
 * POST\npath\n\nContent-MD5\nContent-Type\nDate\nNonce\n\n\n 九段。
 */
object LoomyLogin {

    private const val ACCOUNT_BASE = "https://account.xfinfr.com"
    private const val ACCESS_KEY_ID = "2thryby66wxi53sk"
    private const val ACCESS_KEY_SECRET = "zsak6eadrbawz683wf5r3m2snrwj868r"
    private const val APP_ID = "GM3LOOMY"
    private const val CODE_OK = "000000"

    /** 会话有效期（秒），同时作为 checkCode 的 expire 参数与本地到期依据。 */
    const val SESSION_TTL_SECONDS = 1_209_600L

    private val JSON = "application/json".toMediaType()

    /** 发送结果。 */
    sealed class SendResult {
        data class Ok(val msgId: String) : SendResult()
        data class Fail(val message: String) : SendResult()
    }

    /** 登录结果。 */
    sealed class LoginResult {
        data class Ok(val account: Account) : LoginResult()
        data class Fail(val message: String) : LoginResult()
    }

    /** 发送验证码。成功时带回 msgid，提交时必须原样回传。 */
    fun sendCode(phone: String): SendResult {
        val root = when (val r = post("/login/phone/sendMsgCode", JSONObject()
            .put("ccode", "86")
            .put("phone", phone)
            .put("expire", 300))) {
            is Post.Fail -> return SendResult.Fail(r.message)
            is Post.Ok -> r.json
        }
        val code = root.optString("code")
        if (code != CODE_OK) {
            return SendResult.Fail(root.optString("desc").ifEmpty { "发送失败 code=$code" })
        }
        val msgId = root.optJSONObject("data")?.optString("msgid").orEmpty()
        if (msgId.isEmpty()) return SendResult.Fail("响应缺少 msgid")
        return SendResult.Ok(msgId)
    }

    /** 用验证码换账号。[msgId] 必须是本次 [sendCode] 拿到的那个。 */
    fun loginByCode(phone: String, code: String, msgId: String): LoginResult {
        val root = when (val r = post("/login/phone/checkCode", JSONObject()
            .put("ccode", "86")
            .put("phone", phone)
            .put("mcode", code)
            .put("msgid", msgId)
            .put("expire", SESSION_TTL_SECONDS))) {
            is Post.Fail -> return LoginResult.Fail(r.message)
            is Post.Ok -> r.json
        }
        val respCode = root.optString("code")
        if (respCode != CODE_OK) {
            return LoginResult.Fail(root.optString("desc").ifEmpty { "登录失败 code=$respCode" })
        }
        val data = root.optJSONObject("data") ?: return LoginResult.Fail("响应缺少 data")
        val session = data.optString("session")
        val userId = data.optString("userid")
        if (session.isEmpty()) return LoginResult.Fail("响应缺少 session")

        val accUid = userId.ifEmpty { phone }
        val nick = maskPhone(phone).ifEmpty { nicknameFallback("Loomy", accUid) }
        return LoginResult.Ok(
            Account(
                uid = accUid,
                provider = "loomy",
                nickname = nick,
                accessToken = session,
                refreshToken = "",
                expiresAtMs = TimeSource.millis() + SESSION_TTL_SECONDS * 1000,
                issuedAtMs = TimeSource.millis(),
                extra = JSONObject()
                    .put("login_via", "sms")
                    .put("user_id", userId),
            )
        )
    }

    /** 手机号脱敏成昵称：138****1234。非 11 位原样返回。 */
    fun maskPhone(p: String): String =
        if (p.length == 11) "${p.take(3)}****${p.takeLast(4)}" else p

    /** 渠道名 + uid 末 6 位指纹，用于上游没给昵称时区分同渠道多个号。 */
    fun nicknameFallback(displayName: String, uid: String): String =
        displayName + " " + uid.takeLast(6)

    // ── 请求层 ────────────────────────────────────────────────────────

    private sealed class Post {
        data class Ok(val json: JSONObject) : Post()
        data class Fail(val message: String) : Post()
    }

    private fun post(path: String, param: JSONObject): Post {
        val body = accountBody(param).toString()
        val req = Request.Builder()
            .url("$ACCOUNT_BASE$path")
            .headers(authHeaders(path, body))
            .post(body.toByteArray(Charsets.UTF_8).toRequestBody(JSON))
            .build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Post.Fail("HTTP ${resp.code}${if (text.isNotEmpty()) "：" + text.take(120) else ""}")
                } else {
                    runCatching { JSONObject(text) }.getOrNull()?.let { Post.Ok(it) }
                        ?: Post.Fail("响应不是 JSON")
                }
            }
        } catch (e: Exception) {
            RLog.e("LoomyLogin", "请求失败 $path", e)
            Post.Fail("${e.javaClass.simpleName}: ${e.message ?: "请求异常"}")
        }
    }

    /** 请求体外壳：base 是客户端标识，param 是业务参数。 */
    private fun accountBody(param: JSONObject): JSONObject = JSONObject()
        .put("base", JSONObject()
            .put("appid", APP_ID)
            .put("modelid", "Web")
            .put("version", "1.0.0")
            .put("devid", "web")
            .put("ua", "Loomy|Desktop|Electron|macOS")
            .put("traceid", UUID.randomUUID().toString().replace("-", "")))
        .put("param", param)

    /** 签名头。 */
    private fun authHeaders(path: String, body: String): Headers {
        val date = httpDate()
        val nonce = UUID.randomUUID().toString()
        val contentType = "application/json"
        val md5 = md5Base64(body)
        val stringToSign = listOf(
            "POST", path, "", md5, contentType, date, nonce, "", "",
        ).joinToString("\n")
        val sig = hmacSha1Base64(ACCESS_KEY_SECRET, stringToSign)
        val b = Headers.Builder()
            .add("Authorization", "account $ACCESS_KEY_ID:$sig")
            .add("Date", date)
            .add("Nonce", nonce)
            .add("Content-Type", contentType)
        if (md5.isNotEmpty()) b.add("Content-MD5", md5)
        return b.build()
    }

    private fun md5Base64(body: String): String {
        if (body.isEmpty()) return ""
        val d = java.security.MessageDigest.getInstance("MD5")
            .digest(body.toByteArray(Charsets.UTF_8))
        return android.util.Base64.encodeToString(d, android.util.Base64.NO_WRAP)
    }

    private fun hmacSha1Base64(key: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA1"))
        return android.util.Base64.encodeToString(
            mac.doFinal(data.toByteArray()), android.util.Base64.NO_WRAP)
    }

    private fun httpDate(): String {
        val f = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("GMT")
        return f.format(Date())
    }
}
