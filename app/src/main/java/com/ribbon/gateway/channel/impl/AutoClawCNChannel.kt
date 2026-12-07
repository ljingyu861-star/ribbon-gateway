package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.SmsProtocol
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Crypto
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
import java.security.MessageDigest
import com.ribbon.gateway.channel.CreditPackage

/**
 * AutoClaw 国内（智谱 OpenClaw 国内站）。
 *
 * 端点与账号体系独立。
 * 端点：`https://autoglm-acceleration-api.zhipuai.cn`
 */
object AutoClawCNChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, SmsProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = false),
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

    override val id = "autoclaw-cn"

    /** 复用 ic_ch_autoclaw：本渠道与共用图标的那个是同一产品的不同区服。 */
    override val iconName = "ic_ch_autoclaw"
    override val displayName = "AutoClaw"
    override val vendor = "智谱 · 国内"
    override val brandColor = 0xFF60A5FA
    override val loginKind = Channel.LoginKind.SMS
    override val defaultModel = "zai_auto"

    /** 主域名。 */
    private const val BASE = "https://autoglm-acceleration-api.zhipuai.cn"

    private const val EP_CHAT = "/autoclaw-proxy/proxy/autoclaw/v1/chat/completions"

    /** 模型配置路径。 */
    private const val EP_MODELS = "/autoclaw-proxy/proxy/autoclaw-model-config"

    private const val EP_REFRESH = "/userapi/v1/refresh"

    private const val EP_TASKS = "/autoclaw-proxy/proxy/autoclaw-task-list"

    private const val EP_TASK_COMPLETE = "/autoclaw-proxy/proxy/autoclaw-task-complete"

    private const val EP_WALLETS = "/agent-assetmgr/api/v2/wallets"

    private const val EP_SMS_SEND = "/userapi/v1/agent-send-code"

    private const val EP_SMS_LOGIN = "/userapi/v1/agent-login"

    private const val UA = "autoglm_app/1.0"

    // 这两个参与签名，改错会 400002
    private const val SOURCE_ID = "autoclaw"

    private const val CLIENT_VERSION = "1.18.5"

    private const val APP_ID = "100001"

    /** 每日签到任务的固定 task_id（不能遍历取第一个 daily 任务）。 */
    private const val DAILY_SIGNIN_ID = "daily_signin"

    private const val SIGN_SECRET = "f327a8dd69decacbd47a7e388731f788"
    private const val IDENTITY_PREFIX =
        "You are a personal assistant running inside OpenClaw.\n\n" +
        "## Tooling\n" +
        "Available tools are policy-filtered. Names are case-sensitive; call exactly as listed.\n"

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 手机号打码成 155****2989 形态，不落明文。 */
    private fun maskPhone(p: String): String =
        if (p.length >= 7) p.take(3) + "****" + p.takeLast(4) else "****"

    /** 无账号接口的头：SHA-256 签名 + 秒时间戳。 */
    private fun baseHeaders(): Map<String, String> {
        val ts = (TimeSource.millis() / 1000L).toString()
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/plain, */*",
            "User-Agent" to UA,
            "X-Version" to CLIENT_VERSION,
            "X-Tm" to "mac",
            "X-Product" to SOURCE_ID,
            "X-Client-Type" to "pc",
            "X-Channel" to "official",
            "X-Lang" to "zh-CN",
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to sha256Hex("$APP_ID&$ts&$SIGN_SECRET"),
        )
    }

    /** 对话的头：baseHeaders 换 Accept 为流式。 */
    private fun chatHeaders(): Map<String, String> =
        baseHeaders() + mapOf("Accept" to "text/event-stream, application/json")

    /** 内部别名显式映射为 X-Request-Model；其他模型 id 原样透传。 */
    private fun resolveRouteId(model: String): String {
        val m = model.trim()
        if (m.isEmpty()) return defaultModel
        return when (m.lowercase()) {
            "auto", "main-auto" -> "zai_auto"
            "glm-5.3-flashx-legal" -> "zai_glm-5.3-flashx-legal"
            "glm-5.3-flash" -> "zai_glm-5.3-flash"
            "glm-5.3" -> "zaicoding_glm-5.3"
            "glm-x-preview" -> "zai_glm-x-preview"
            "auto-fast" -> "zai_auto-fast"
            else -> m
        }
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = BASE + EP_CHAT
        val payload = JSONObject(body.toString())
        // 首条 system 必须带身份前缀：已有 system 则前置，没有则重建数组插最前
        val msgs = payload.optJSONArray("messages") ?: org.json.JSONArray()
        val first = msgs.optJSONObject(0)
        val firstIsSystem = first != null &&
            first.optString("role").equals("system", ignoreCase = true)
        if (firstIsSystem && first != null) {
            val old = first.optString("content")
            if (!old.startsWith("You are a personal assistant running inside OpenClaw.")) {
                first.put("content", IDENTITY_PREFIX + old)
            }
            payload.put("messages", msgs)
        } else {
            val withSystem = org.json.JSONArray()
            withSystem.put(JSONObject().put("role", "system").put("content", IDENTITY_PREFIX))
            for (i in 0 until msgs.length()) withSystem.put(msgs.get(i))
            payload.put("messages", withSystem)
        }
        val mt = payload.opt("max_tokens")
        val mtVal = when (mt) {
            is Number -> mt.toLong()
            is String -> mt.toLongOrNull()
            else -> null
        }
        if (mtVal != null && mtVal < 10_000L) payload.put("max_tokens", 10_000)

        val raw = payload.toString().toByteArray(Charsets.UTF_8)
        val headers = chatHeaders() + mapOf(
            "Authorization" to account.accessToken,
            "X-Authorization" to account.accessToken,
            "X-Request-Model" to resolveRouteId(payload.optString("model")),
        )
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.chatClient.newCall(req).executeCancellable()
                if (!resp.isSuccessful) {
                    val text = resp.readTextCancellable()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = classifyAutoClaw(resp.code, text),
                        message = "HTTP ${resp.code}: ${text.take(200)}",
                        raw = text,
                    )
                }
                val respBody = resp.body
                if (respBody == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                }
                ChatResult.Streaming(
                    stream = respBody.byteStream(),
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("AutoClawCN", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** 错误分类：410000/400000/401001 凭据失效；810001 付费墙不定性；405 指纹被拒。 */
    private fun classifyAutoClaw(httpCode: Int, text: String): ErrorKind {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val biz = when (val c = o?.opt("code")) {
            is Number -> c.toInt()
            is String -> c.trim().toIntOrNull() ?: -1
            else -> -1
        }
        return when {
            biz == 410000 || biz == 400000 || biz == 401001 -> ErrorKind.AuthInvalid
            httpCode == 401 -> ErrorKind.AuthInvalid
            biz == 810001 -> ErrorKind.Unknown
            httpCode == 403 -> ErrorKind.PolicyBlocked
            httpCode == 405 -> ErrorKind.ClientFingerprint
            httpCode == 429 -> ErrorKind.ModelRateLimited
            httpCode == 402 -> ErrorKind.Quota
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }

    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val url = BASE + EP_REFRESH
        val ts = TimeSource.millis().toString()
        // 这套头缺一个上游回 400001；device_id 用登录时落盘的，没有才现生成 32 位 hex
        val deviceId = account.extra.optString("device_id")
            .ifEmpty { Crypto.randomHex(16) }
        val headers = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/plain, */*",
            "User-Agent" to UA,
            "X-Version" to CLIENT_VERSION,
            "X-Tm" to "mac",
            "X-Product" to SOURCE_ID,
            "X-Client-Type" to "pc",
            "X-Channel" to "official",
            "X-Lang" to "zh-CN",
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to md5Hex("$APP_ID&$ts&$SIGN_SECRET"),
            "Authorization" to account.accessToken,
        )
        // body 必须带 refresh_token / source_id / device_id，空 {} 回 400001
        val body = JSONObject()
            .put("refresh_token", account.refreshToken.replace("Bearer ", "").trim())
            .put("source_id", SOURCE_ID)
            .put("device_id", deviceId)
            .toString()
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try { Http.client.newCall(req).execute() }
            catch (e: java.io.IOException) { throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误") }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code == 401 || code == 403) throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP $code")
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        if (o.optInt("code") != 0) throw com.ribbon.gateway.channel.RefreshFailure.Other("业务码 ${o.optInt("code")}")
        val data = o.optJSONObject("data")
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 data")
        val newToken = data.optString("access_token").ifEmpty { data.optString("token") }
        if (newToken.isEmpty()) throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 access_token")
        // refresh 响应通常不带 expires_at，用新票 JWT 的 exp 定到期
        val expiresMs = expiresMsOf(data.opt("expires_at")).takeIf { it > 0L }
            ?: jwtExpMs(newToken).takeIf { it > 0L } ?: account.expiresAtMs
        account.copy(
            accessToken = newToken,
            refreshToken = data.optString("refresh_token")
                .takeIf { it.isNotEmpty() && it != "null" } ?: account.refreshToken,
            expiresAtMs = expiresMs,
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }

    /** 从 JWT payload 取 exp（毫秒）。解不出返回 0。 */
    private fun jwtExpMs(token: String): Long {
        val parts = token.trim().removePrefix("Bearer ").split(".")
        if (parts.size < 2) return 0L
        return runCatching {
            val p = parts[1]
            val padded = p + "=".repeat((4 - p.length % 4) % 4)
            val payload = String(
                android.util.Base64.decode(
                    padded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP),
                Charsets.UTF_8,
            )
            val sec = JSONObject(payload).optLong("exp", 0L)
            if (sec > 0) sec * 1000L else 0L
        }.getOrDefault(0L)
    }

    /** expires_at 单位判定：>1e12 当毫秒，>0 当秒乘 1000，否则 0。 */
    private fun expiresMsOf(v: Any?): Long {
        val n = when (v) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
        return when {
            n > 1_000_000_000_000L -> n
            n > 0L -> n * 1000L
            else -> 0L
        }
    }

    /**
     * 积分余额：GET /agent-assetmgr/api/v2/wallets?biz_app_id=autoclaw。
     * 总额取 total_balance；分项按 wallets 数组如实展示，上游没给就不造。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = BASE + EP_WALLETS + "?biz_app_id=" + SOURCE_ID
        try {
            val req = Request.Builder()
                .url(url)
                .headers(authHeaders(account).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            if (o.optInt("code") != 0) return@withContext null
            val data = o.optJSONObject("data") ?: return@withContext null
            val balance = data.optDouble("total_balance", -1.0)
            if (balance < 0) return@withContext null

            // wallets.v2 结构：wallets[] 按 public_wallet_type 分
            // reward / daily / subscription / fuel_pack / other
            val packages = mutableListOf<CreditPackage>()
            data.optJSONArray("wallets")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val w = arr.optJSONObject(i) ?: continue
                    // display=false 的零余额钱包不展示，避免列一堆 0
                    if (!w.optBoolean("display", true)) continue
                    val name = w.optString("display_name").ifEmpty {
                        w.optString("public_wallet_type")
                    }
                    val b = w.optDouble("balance", 0.0)
                    packages.add(CreditPackage(name, b, b, 0.0, "积分"))
                }
            }
            if (packages.isEmpty()) {
                packages.add(CreditPackage("AutoClaw 积分", balance, balance, 0.0, "积分"))
            }
            Credits(total = balance, unit = "积分", packages = packages)
        } catch (e: Exception) {
            RLog.e("AutoClawCN", "查询积分失败", e)
            null
        }
    }

    /**
     * 每日签到。
     *
     * 端点：
     * - GET /autoclaw-proxy/proxy/autoclaw-task-list 查任务
     * - POST /autoclaw-proxy/proxy/autoclaw-task-complete 完成任务
     *
     * 签到是「完成任务」形态：列表里找 type=="daily" 且未完成的。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            val listUrl = BASE + EP_TASKS
            val listReq = Request.Builder()
                .url(listUrl)
                .headers(authHeaders(account).toHeaders())
                .get()
                .build()
            val listResp = Http.client.newCall(listReq).executeCancellable()
            val listText = listResp.readTextCancellable()
            val listCode = listResp.code
            if (listCode !in 200..299) {
                return@withContext CheckinResult.Failed("任务列表查询失败 HTTP $listCode")
            }
            val listO = runCatching { JSONObject(listText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val tasks = listO.optJSONArray("data") ?: listO.optJSONArray("tasks")
                ?: return@withContext CheckinResult.NotEligible("无任务列表")

            // 任务结构：
            // 任务字段是 task_id / task_type；签到任务固定认准 daily_signin
            // （daily 类型有多个任务，不能取第一个 daily）
            var dailyTaskId: String? = null
            var alreadyDone = false
            var rewardPoints = 0.0
            for (i in 0 until tasks.length()) {
                val task = tasks.optJSONObject(i) ?: continue
                if (task.optString("task_id") != DAILY_SIGNIN_ID) continue
                rewardPoints = task.optDouble("reward_points", 0.0)
                val status = task.optString("status")
                if (status == "completed" || status == "claimed") {
                    alreadyDone = true
                } else {
                    dailyTaskId = DAILY_SIGNIN_ID
                }
                break
            }
            if (dailyTaskId == null) {
                return@withContext if (alreadyDone) CheckinResult.AlreadyClaimed
                else CheckinResult.NotEligible("上游没有下发每日签到任务")
            }

            val completeUrl = BASE + EP_TASK_COMPLETE
            val body = JSONObject().put("task_id", dailyTaskId).toString()
            val completeReq = Request.Builder()
                .url(completeUrl)
                .headers(authHeaders(account).toHeaders())
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            val completeResp = Http.client.newCall(completeReq).executeCancellable()
            val completeText = completeResp.readTextCancellable()
            val completeCode = completeResp.code
            if (completeCode !in 200..299) {
                return@withContext CheckinResult.Failed("完成任务失败 HTTP $completeCode")
            }
            val completeO = runCatching { JSONObject(completeText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            if (completeO.optInt("code") != 0) {
                return@withContext CheckinResult.Failed("业务码 ${completeO.optInt("code")}")
            }
            // 领取响应：data.already_completed / reward_points / success / task_id
            val cdata = completeO.optJSONObject("data") ?: completeO
            if (cdata.optBoolean("already_completed", false)) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            if (!cdata.optBoolean("success", false)) {
                val msg = cdata.optString("msg").ifEmpty { cdata.optString("message") }
                return@withContext CheckinResult.Failed(msg.ifEmpty { "领取未成功" })
            }
            // 字段是 reward_points 不是 credit
            val gained = cdata.optDouble("reward_points", rewardPoints)
            CheckinResult.Claimed(credit = gained, unit = "积分")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RLog.e("AutoClawCN", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /** 只读查询签到状态：读任务列表判断每日签到任务状态，不发完成请求。 */
    override suspend fun checkinStatus(account: Account): com.ribbon.gateway.store.CheckinStatus? =
        withContext(Dispatchers.IO) {
            try {
                val listUrl = BASE + EP_TASKS
                val listReq = Request.Builder()
                    .url(listUrl)
                    .headers(authHeaders(account).toHeaders())
                    .get()
                    .build()
                val listResp = Http.client.newCall(listReq).executeCancellable()
                val listText = listResp.readTextCancellable()
                if (listResp.code !in 200..299) return@withContext null
                val listO = runCatching { JSONObject(listText) }.getOrNull()
                    ?: return@withContext null
                val tasks = listO.optJSONArray("data") ?: listO.optJSONArray("tasks")
                    ?: return@withContext null
                var done = false
                var points = 0.0
                for (i in 0 until tasks.length()) {
                    val task = tasks.optJSONObject(i) ?: continue
                    if (task.optString("task_id") != DAILY_SIGNIN_ID) continue
                    points = task.optDouble("reward_points", 0.0)
                    if (task.optString("status") == "completed" ||
                        task.optString("status") == "claimed") {
                        done = true
                    }
                    break
                }
                com.ribbon.gateway.store.CheckinStatus(
                    active = true,
                    todayCheckedIn = done,
                    streakDays = 0,
                    atMs = TimeSource.millis(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RLog.e("AutoClawCN", "查询签到状态失败", e)
                null
            }
        }

    /** 带鉴权的请求头：baseHeaders + Authorization / X-Authorization（SHA-256 秒级签名）。 */
    private fun authHeaders(account: Account): Map<String, String> = baseHeaders() + mapOf(
        "Authorization" to account.accessToken,
        "X-Authorization" to account.accessToken,
    )

    // ── 短信登录 ──────────────────────────────────────────────────────

    private val JSON = "application/json".toMediaType()

    /** 发码时生成的 device_id，[submit] 必须原样回传。 */
    @Volatile
    private var pendingDeviceId: String = ""

    /** 发码时的手机号，[submit] 拿到空手机号时用它。 */
    @Volatile
    private var pendingPhone: String = ""

    /** 发送短信验证码：POST /userapi/v1/agent-send-code，体为 phone/source_id/device_id。 */
    override suspend fun sendCode(phone: String) {
        withContext(Dispatchers.IO) {
            val p = phone.trim()
            if (p.isEmpty()) throw IllegalStateException("请填写手机号")
            // device_id：32 位 hex
            val deviceId = Crypto.randomHex(16)
            val body = JSONObject()
                .put("phone", p)
                .put("source_id", SOURCE_ID)
                .put("device_id", deviceId)
            val (httpCode, text, loc) = postJson(EP_SMS_SEND, body, baseHeaders())
            if (httpCode !in 200..299) {
                val hint = if (loc.isEmpty()) "" else "（被重定向到 $loc）"
                throw IllegalStateException("HTTP $httpCode$hint ${text.take(120)}".trim())
            }
            val root = runCatching { JSONObject(text) }.getOrNull()
                ?: throw IllegalStateException("响应不是 JSON")
            val biz = codeOf(root)
            if (biz != 0) {
                throw IllegalStateException(root.optString("msg").ifEmpty { "code=$biz" })
            }
            pendingPhone = p
            pendingDeviceId = deviceId
        }
    }

    /**
     * 提交验证码换账号。
     *
     * 端点：POST /userapi/v1/agent-login
     * 请求体：`{phone, code:Int, platform:"web", source_id, device_id}`
     */
    override suspend fun submit(phone: String, code: String): Account =
        withContext(Dispatchers.IO) {
            val p = phone.trim().ifEmpty { pendingPhone }
            val codeNum = code.trim().toIntOrNull()
                ?: throw IllegalStateException("验证码要填 6 位数字")
            val deviceId = pendingDeviceId
            if (deviceId.isEmpty()) throw IllegalStateException("请先获取验证码")
            val body = JSONObject()
                .put("phone", p)
                .put("code", codeNum)
                .put("platform", "web")
                .put("source_id", SOURCE_ID)
                .put("device_id", deviceId)
            val (httpCode, text, loc) = postJson(EP_SMS_LOGIN, body, baseHeaders())
            if (httpCode !in 200..299) {
                val hint = if (loc.isEmpty()) "" else "（被重定向到 $loc）"
                throw IllegalStateException("HTTP $httpCode$hint ${text.take(120)}".trim())
            }
            val root = runCatching { JSONObject(text) }.getOrNull()
                ?: throw IllegalStateException("响应不是 JSON")
            val biz = codeOf(root)
            if (biz != 0) {
                throw IllegalStateException(root.optString("msg").ifEmpty { "code=$biz" })
            }
            val data = root.optJSONObject("data")
                ?: throw IllegalStateException("响应缺少 data")
            val token = data.optString("access_token").ifEmpty { data.optString("token") }
            if (token.isEmpty()) throw IllegalStateException("响应缺少 access_token")
            val uid = data.optString("user_id")
                .ifEmpty { data.optString("uid") }
                .ifEmpty { "phone-" + sha256Hex(p).take(8) }
            val nick = data.optString("user_name")
                .ifEmpty { data.optString("userName") }
                .ifEmpty { maskPhone(p) }
            // expires_at 有秒和毫秒两种形态
            val rawExp = numOf(data.opt("expires_at")) ?: 0.0
            val expiresMs = when {
                rawExp > 1_000_000_000_000.0 -> rawExp.toLong()
                rawExp > 0.0 -> (rawExp * 1000.0).toLong()
                else -> runCatching { jwtExpMs(token) }.getOrDefault(0L)
            }
            Account(
                uid = uid,
                provider = id,
                nickname = nick,
                accessToken = token,
                refreshToken = data.optString("refresh_token"),
                expiresAtMs = expiresMs,
                issuedAtMs = TimeSource.millis(),
                // 续期要用登录时的同一个 device_id
                extra = JSONObject().put("device_id", deviceId),
            )
        }

    /** POST 一个 JSON 体，返回 (HTTP 码, 响应文本, Location 头)。 */
    private fun postJson(
        path: String,
        body: JSONObject,
        headers: Map<String, String>,
    ): Triple<Int, String, String> {
        val req = Request.Builder()
            .url(BASE + path)
            .headers(headers.toHeaders())
            .post(body.toString().toRequestBody(JSON))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw IllegalStateException("网络错误：" + (e.message ?: e.javaClass.simpleName))
        }
        resp.use {
            return Triple(it.code, it.body?.string().orEmpty(), it.header("Location").orEmpty())
        }
    }

    /** 读上游业务码，缺失返回 -1（0 表示成功，不能混）。 */
    private fun codeOf(root: JSONObject): Int {
        if (!root.has("code")) return -1
        return when (val c = root.opt("code")) {
            is Number -> c.toInt()
            is String -> c.trim().toIntOrNull() ?: -1
            else -> -1
        }
    }

    /** 数字或数字字符串转 Double，非数字返回 null。 */
    private fun numOf(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> v.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    /** input 数组含 image 即支持图片输入。 */
    private fun supportsImageInput(e: JSONObject): Boolean {
        val arr = e.optJSONArray("input") ?: return false
        for (i in 0 until arr.length()) {
            val v = arr.opt(i)
            if (v is String && v.trim().equals("image", ignoreCase = true)) return true
        }
        return false
    }

    /** availability.from 未到的模型不展示。 */
    private fun availabilityOpen(e: JSONObject): Boolean {
        val a = e.optJSONObject("availability") ?: return true
        val raw = a.optString("from").trim()
        if (raw.isEmpty()) return true
        val fromMs = runCatching {
            java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        }.getOrElse {
            runCatching { java.time.Instant.parse(raw.replace("Z", "+00:00")).toEpochMilli() }
                .getOrNull()
        } ?: return true
        return TimeSource.millis() >= fromMs
    }

    /** 模型列表：GET model-config；元数据写 ModelCatalog。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(BASE.trimEnd('/') + EP_MODELS)
                .headers(authHeaders(account).toHeaders())
                .get()
                .build()
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    com.ribbon.gateway.channel.ChannelErrors.reportFor(
                        id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS,
                        "HTTP ${resp.code} ${text.take(120)}")
                    return@withContext emptyList()
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                    ?: return@withContext emptyList()
                // 成功响应顶层只有 models 数组；明确带 code 且非 0 才是错误
                if (root.has("code") && codeOf(root) != 0) {
                    com.ribbon.gateway.channel.ChannelErrors.reportFor(
                        id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS,
                        root.optString("msg").ifEmpty { "code=" + codeOf(root) })
                    return@withContext emptyList()
                }
                val arr = root.optJSONArray("models")
                    ?: root.optJSONArray("list")
                    ?: root.opt("data")?.let { data ->
                        when (data) {
                            is org.json.JSONArray -> data
                            is JSONObject -> data.optJSONArray("models")
                                ?: data.optJSONArray("list")
                                ?: data.optJSONArray("model_list")
                            else -> null
                        }
                    }
                    ?: return@withContext emptyList()
                val out = ArrayList<JSONObject>(arr.length())
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    val mid = e.optString("id")
                        .ifEmpty { e.optString("model") }
                        .ifEmpty { e.optString("model_id") }
                        .ifEmpty { e.optString("name") }
                    if (mid.isEmpty()) continue
                    if (!availabilityOpen(e)) continue
                    val o = JSONObject().put("id", mid)
                    val name = e.optString("name")
                    if (name.isNotEmpty()) o.put("name", name)
                    val factor = numOf(e.opt("creditCostFactor"))
                    if (factor != null && factor > 0) {
                        o.put("credits", if (factor == Math.floor(factor))
                            "x" + factor.toLong().toString() else "x" + factor)
                    }
                    val tip = e.optString("tooltip")
                    if (tip.isNotEmpty()) o.put("describe", tip)
                    val ctx = numOf(e.opt("contextWindow"))
                    if (ctx != null && ctx > 0) o.put("max_input_tokens", ctx.toInt())
                    val mt = numOf(e.opt("maxTokens"))
                    if (mt != null && mt > 0) o.put("max_output_tokens", mt.toInt())
                    if (e.optBoolean("reasoning", false)) o.put("supports_reasoning", true)
                    if (supportsImageInput(e)) o.put("supports_images", true)
                    out.add(o)
                }
                com.ribbon.gateway.data.ModelCatalog.put(
                    com.ribbon.gateway.data.ModelCatalog.beginFetch(id), out,
                )
                com.ribbon.gateway.channel.ChannelErrors.clearFor(
                    id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS)
                out.map { it.optString("id") }
            }
        } catch (e: Exception) {
            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS,
                e.message ?: "网络错误")
            emptyList()
        }
    }

    // ── 一次性任务 ──────────────────────────────────────────────────

    /** 一次性任务条目。 */
    data class TaskItem(
        val id: String,
        val title: String,
        val desc: String,
        val btnText: String,
        val points: Int,
        val type: String,
        val clientTriggered: Boolean,
        val status: String,
        val statusDesc: String,
        val currentCount: Int,
        val targetCount: Int,
        val url: String,
    )

    /** 最近一次任务列表调用的失败原因。成功时为空串。 */
    @Volatile
    var lastTaskError: String = ""
        private set

    /** 拉取任务列表（含每日与一次性）。 */
    suspend fun fetchTasks(account: Account): List<TaskItem>? =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(BASE.trimEnd('/') + EP_TASKS)
                    .headers(authHeaders(account).toHeaders())
                    .get()
                    .build()
                val resp = Http.client.newCall(req).executeCancellable()
                val text = resp.readTextCancellable()
                if (!resp.isSuccessful) {
                    lastTaskError = "HTTP ${resp.code} ${text.take(120)}"
                    return@withContext null
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                if (root == null) {
                    lastTaskError = "任务列表响应不是 JSON"
                    return@withContext null
                }
                if (root.has("code") && codeOf(root) != 0) {
                    lastTaskError = root.optString("msg").ifEmpty { "code=" + codeOf(root) }
                    return@withContext null
                }
                val arr = root.optJSONArray("data")
                    ?: root.optJSONArray("list")
                    ?: root.optJSONArray("tasks")
                    ?: root.optJSONObject("data")?.let { d ->
                        d.optJSONArray("list") ?: d.optJSONArray("tasks")
                    }
                if (arr == null) {
                    lastTaskError = "响应缺少任务数组"
                    return@withContext null
                }
                val out = ArrayList<TaskItem>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val tid = o.optString("task_id").ifEmpty { o.optString("id") }
                    if (tid.isEmpty()) continue
                    if (!o.optBoolean("display", true)) continue
                    val meta = o.optJSONObject("metadata")
                    out.add(TaskItem(
                        id = tid,
                        title = o.optString("title").ifEmpty { tid },
                        desc = meta?.optString("task_desc").orEmpty()
                            .ifEmpty { o.optString("point_description") },
                        btnText = o.optString("btn_text"),
                        points = numOf(o.opt("reward_points"))?.toInt() ?: 0,
                        type = o.optString("task_type"),
                        clientTriggered = o.optBoolean("client_triggered", false),
                        status = o.optString("status"),
                        statusDesc = o.optString("status_description"),
                        currentCount = numOf(o.opt("current_count"))?.toInt() ?: 0,
                        targetCount = numOf(o.opt("target_count"))?.toInt() ?: 0,
                        url = meta?.optString("url").orEmpty(),
                    ))
                }
                lastTaskError = ""
                out
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastTaskError = e.message ?: "网络错误"
                null
            }
        }

    /** 领取任务奖励。 */
    suspend fun claimTask(account: Account, taskId: String): CheckinResult =
        withContext(Dispatchers.IO) {
            if (taskId.isEmpty()) return@withContext CheckinResult.Failed("任务 id 为空")
            try {
                val body = JSONObject().put("task_id", taskId).toString()
                val req = Request.Builder()
                    .url(BASE.trimEnd('/') + EP_TASK_COMPLETE)
                    .headers(authHeaders(account).toHeaders())
                    .post(body.toRequestBody(JSON))
                    .build()
                val resp = Http.client.newCall(req).executeCancellable()
                val text = resp.readTextCancellable()
                if (!resp.isSuccessful) {
                    return@withContext CheckinResult.Failed("领取失败 HTTP ${resp.code}")
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                    ?: return@withContext CheckinResult.Failed("响应不是 JSON")
                if (root.has("code") && codeOf(root) != 0) {
                    return@withContext CheckinResult.Failed(
                        root.optString("msg").ifEmpty { "业务码 " + codeOf(root) })
                }
                val data = root.optJSONObject("data") ?: root
                val msg = data.optString("msg")
                    .ifEmpty { root.optString("msg") }
                    .ifEmpty { data.optString("message") }
                    .ifEmpty { root.optString("message") }
                if (msg.contains("不支持客户端触发")) {
                    return@withContext CheckinResult.Failed("这个任务要在客户端里操作，App 代不了")
                }
                val already = data.optBoolean("already_completed", false)
                val ok = data.optBoolean("success", false)
                val points = numOf(data.opt("reward_points")) ?: 0.0
                when {
                    already -> CheckinResult.AlreadyClaimed
                    ok && points > 0.0 -> CheckinResult.Claimed(points, "积分")
                    ok -> CheckinResult.Claimed(0.0, "积分")
                    else -> CheckinResult.Failed(msg.ifEmpty { "任务未完成" })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CheckinResult.Failed(e.message ?: "网络错误")
            }
        }
}
