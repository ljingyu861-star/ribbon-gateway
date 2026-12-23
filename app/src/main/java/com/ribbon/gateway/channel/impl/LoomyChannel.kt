package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.CreditsResult
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.auth.LoomyDesktopLogin
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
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
import java.util.UUID

/**
 * Loomy（科大讯飞星火）：对话走 loomyad.xunfei.cn，账号走 account.xfinfr.com。
 * 业务码 "000000" 为成功；鉴权用 Authorization Bearer + token 双头；模型名带倍率需拆分。
 */
object LoomyChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        // 每日额度手动初始化（points/first-login），幂等：已领返回 alreadyProcessed
        checkin = CheckinCapability(daily = true, repeatable = false),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = SESSION_EXTEND_MS, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        creditUnit = "积分",
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "loomy"
    override val displayName = "Loomy"
    override val vendor = "讯飞 · 免费积分"
    override val brandColor = 0xFF2F6BFF
    override val loginKind = Channel.LoginKind.OAUTH

    /** 主域名（含 /api/v1 前缀）。业务端点实测 8~10 次全部 200，稳定。 */
    private const val BASE = "https://loomyad.xunfei.cn/api/v1"

    /** complete 阶段没拿到回调时的轮询窗口与间隔。 */
    private const val POLL_WINDOW_MS = 30_000L
    private const val POLL_INTERVAL_MS = 3_000L

    /** 会话校验通过后本地到期时间顺延的时长。 */
    private const val SESSION_EXTEND_MS = 30 * 24 * 3600_000L

    /** 业务成功码。注意是**字符串**，不是数字 0。 */
    private const val OK_CODE = "000000"

    /** 凭据失效的业务码（HTTP 仍是 200）。 */
    private const val CODE_AUTH_FAIL = "100002"

    private const val EP_CHAT = "/chat/completions"

    /**
     * 积分余额。走**业务域** loomyad，不是 workspace 域。
     *
     * 选择依据是实测稳定性（各 8~10 次）：
     * - workspace 域 `auth/points-summary` / `auth/me`：**全部 502**
     * - 业务域 `points/balance` / `models` / `chat/completions`：**全部 200**
     *
     * 实测响应：`{code:"000000", desc, trace_id, data:{balance, dailyBalance, availableBalance}}`。
     */
    private const val EP_BALANCE = "/points/balance"

    private const val EP_MODELS = "/models"

    /** 每日额度初始化（签到语义），POST body {}。 */
    private const val EP_FIRST_LOGIN = "/points/first-login"

    /** 客户端 UA。 */
    private const val UA = "Loomy|Desktop|Electron|macOS"

    /** loomy-version 头的值。 */
    private const val CLIENT_VERSION = "0.9.38"

    /** chatid / msgid 头：按 uid 做 MD5，同一账号稳定。 */
    private fun sessionIdOf(acc: Account, prefix: String): String {
        val h = java.security.MessageDigest.getInstance("MD5")
            .digest(("$prefix|${acc.uid}").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "$prefix-$h"
    }

    /** W3C traceparent 头。 */
    private fun traceParent(): String {
        val traceId = UUID.randomUUID().toString().replace("-", "")
        val spanId = UUID.randomUUID().toString().replace("-", "").take(16)
        return "00-$traceId-$spanId-01"
    }

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
        "token" to account.accessToken,
        "User-Agent" to UA,
        "loomy-version" to CLIENT_VERSION,
        "invokeorigin" to "user",
        "traceparent" to traceParent(),
        "chatid" to sessionIdOf(account, "chat"),
        "msgid" to sessionIdOf(account, "msg"),
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        // 上游只支持流式，非流式请求体强制打开 stream。
        val reqObj = if (body.optBoolean("stream", false)) body
        else JSONObject(body.toString()).apply { put("stream", true) }
        val raw = reqObj.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(headers(account).toHeaders())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.chatClient.newCall(req).executeCancellable()
                if (!resp.isSuccessful) {
                    val text = resp.readTextCancellable()
                    val code = resp.code
                    return@withContext ChatResult.Failed(
                        code = code,
                        kind = classifyLoomy(code, text),
                        message = "HTTP $code: ${text.take(200)}",
                        raw = text,
                    )
                }
                // 200 也可能是业务错误 JSON（如 code=100002 凭据失效），不是 SSE 流。
                val contentType = resp.header("Content-Type").orEmpty()
                if (!contentType.contains("event-stream", ignoreCase = true)) {
                    val text = resp.readTextCancellable()
                    val bizCode = runCatching { JSONObject(text).optString("code") }
                        .getOrDefault("")
                    return@withContext ChatResult.Failed(
                        code = 200,
                        kind = if (bizCode == CODE_AUTH_FAIL) ErrorKind.AuthInvalid
                        else ErrorClassifier.classify(200, text),
                        message = "上游返回非 SSE 响应 code=$bizCode",
                        raw = text,
                    )
                }
                val streamBody = resp.body
                if (streamBody == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                }
                ChatResult.Streaming(
                    stream = streamBody.byteStream(),
                    contentType = contentType,
                    headers = resp.headers.toMap(),
                )
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                RLog.e("Loomy", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** 错误分类：字符串业务码 100002 凭据失效、402 额度；裸 403/429 判限流。 */
    private fun classifyLoomy(httpCode: Int, text: String): ErrorKind {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val raw = o?.optString("code").orEmpty()
        val biz = if (raw == CODE_AUTH_FAIL) 100002 else raw.toIntOrNull() ?: -1
        return when {
            httpCode == 402 || biz == 402 -> ErrorKind.Quota
            biz == 100002 -> ErrorKind.AuthInvalid
            biz == 429 || httpCode == 429 -> ErrorKind.RateLimited
            httpCode == 401 -> ErrorKind.AuthInvalid
            httpCode == 403 -> ErrorKind.RateLimited
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }

    /**
     * 额度查询：`GET /points/balance`（业务域 loomyad）。
     *
     * **端点选择依据是实测稳定性，不是「官方客户端用哪个」**：
     * workspace 域（loomy.xunfei.cn）实测 `points-summary` / `auth/me` 各 10 次全部 502，
     * 业务域（loomyad.xunfei.cn）`points/balance` / `models` / `chat/completions` 各 8~10 次
     * 全部 200。上游 workspace 域当前处于故障状态，用它等于必然失败。
     *
     * 业务域实测响应结构：
     * ```
     * {"code":"000000","desc":"","trace_id":"...","data":{
     *   "balance":4910, "dailyBalance":5000, "availableBalance":9910}}
     * ```
     * 注意业务码是**字符串** `"000000"`，不是数字。
     */
    override suspend fun credits(account: Account): CreditsResult = withContext<CreditsResult>(Dispatchers.IO) {
        if (account.accessToken.isEmpty()) return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
        try {
            val req = Request.Builder()
                .url(BASE + EP_BALANCE)
                .headers(bizGetHeaders(account).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                // 401/403 = 凭据失效，账号需要重新登录；其它状态码（5xx/429）不算
                return@withContext if (code == 401 || code == 403) {
                    CreditsResult.Failed(ErrorKind.AuthInvalid, "HTTP $code")
                } else {
                    CreditsResult.Failed(ErrorKind.Unknown, "HTTP $code")
                }
            }

            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            // 业务码是字符串 "000000"，不是数字
            if (o.optString("code") != OK_CODE) return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            val data = o.optJSONObject("data") ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")

            // 三个余额字段全缺判失败，不落 0（0 的语义是已用光）
            if (!data.has("balance") && !data.has("dailyBalance") &&
                !data.has("availableBalance")
            ) {
                return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            }
            val permanent = data.optDouble("balance", 0.0)
            val daily = data.optDouble("dailyBalance", 0.0)
            val available = data.optDouble("availableBalance", permanent + daily)

            CreditsResult.Ok(Credits(
                total = available,
                unit = "积分",
                packages = buildList {
                    if (permanent > 0) add(CreditPackage("永久积分", permanent, permanent, 0.0, "积分"))
                    if (daily > 0) add(CreditPackage("每日积分", daily, daily, 0.0, "积分"))
                },
            ))
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            RLog.e("Loomy", "查询积分失败", e)
            CreditsResult.Failed(ErrorKind.Unknown, "额度查询异常")
        }
    }

    /**
     * 每日额度初始化：`POST /points/first-login`，body {}。
     * 幂等：当天已领返回 alreadyProcessed=true，不是错误。
     * 到账额度 = dailyQuota - dailyConsumed。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(BASE + EP_FIRST_LOGIN)
            .headers(bizPostHeaders(account).toHeaders())
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        try {
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext CheckinResult.Failed("HTTP ${resp.code}")

                }
                val root = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                    ?: return@withContext CheckinResult.Failed("响应不是 JSON")
                if (root.optString("code") != OK_CODE) {
                    return@withContext CheckinResult.Failed(
                        root.optString("desc").ifEmpty { "code=${root.optString("code")}" })
                }
                val d = root.optJSONObject("data")
                    ?: return@withContext CheckinResult.Failed("响应缺少 data")
                if (d.optBoolean("alreadyProcessed", false)) {
                    CheckinResult.AlreadyClaimed
                } else {
                    val quota = numOrNull(d.opt("dailyQuota"))
                    val consumed = numOrNull(d.opt("dailyConsumed"))
                    val granted = if (quota != null && consumed != null)
                        (quota - consumed).coerceAtLeast(0.0) else 0.0
                    CheckinResult.Claimed(credit = granted, unit = "积分")
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            CheckinResult.Failed("${e.javaClass.simpleName}: ${e.message.orEmpty()}")
        }
    }

    /** 模型名拆可读名与倍率。 */
    private fun splitNameAndRate(rawName: String, fallbackId: String): Pair<String, String> {
        val src = rawName.trim()
        val tail = Regex("[（(]\\s*[xX]\\s*(\\d+(?:\\.\\d+)?)\\s*[)）]\\s*$")
        tail.find(src)?.let { m ->
            val rate = "x" + m.groupValues[1]
            val name = src.substring(0, m.range.first).trim()
            val clean = name.trimEnd('·', ' ', '-', '：', ':').trim()
            if (clean.isNotEmpty()) return clean to rate
        }
        val sep = src.substringAfter(" · ", "")
        if (sep.isNotEmpty()) {
            sep.trim().let { c ->
                if (Regex("[xX]\\d+(?:\\.\\d+)?").matches(c)) {
                    val name = src.substringBefore(" · ").trim()
                    if (name.isNotEmpty()) return name to c.replace(" ", "")
                }
            }
        }
        return (src.ifEmpty { fallbackId }) to ""
    }

    /** 模型列表：GET /models，只取 type == chat；元数据写 ModelCatalog。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(BASE + EP_MODELS)
                .headers(bizHeaders(account).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                RLog.w("Loomy", "模型列表失败 HTTP $code")
                return@withContext emptyList()
            }
            val arr = runCatching { JSONArray(text) }.getOrNull()
                ?: runCatching { JSONObject(text).optJSONArray("data") }.getOrNull()
                ?: return@withContext emptyList()
            val out = ArrayList<JSONObject>(arr.length())
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val type = m.optString("type")
                if (type.isNotEmpty() && type != "chat") continue
                val modelId = m.optString("id")
                if (modelId.isEmpty()) continue
                // 元数据映射：名字拆倍率，capabilities 转 supports_* 字段
                val rawName = m.optString("name", modelId)
                val (name, credits) = splitNameAndRate(rawName, modelId)
                val caps = m.optJSONObject("capabilities")
                val o = JSONObject().put("id", modelId).put("name", name)
                if (credits.isNotEmpty()) o.put("credits", credits)
                m.opt("context_length")?.let {
                    if (it is Number && it.toInt() > 0) o.put("max_input_tokens", it.toInt())
                }
                m.opt("max_output_tokens")?.let {
                    if (it is Number && it.toInt() > 0) o.put("max_output_tokens", it.toInt())
                }
                caps?.let { c ->
                    c.opt("reasoning")?.let {
                        if (it is Boolean) o.put("supports_reasoning", it)
                    }
                    c.optJSONArray("input_modalities")?.let { a ->
                        o.put("supports_images",
                            (0 until a.length()).any { a.optString(it) == "image" })
                    }
                    c.opt("function_calling")?.let {
                        if (it is Boolean && it) o.put("supports_tools", true)
                    }
                }
                out.add(o)
            }
            com.ribbon.gateway.data.ModelCatalog.put(
                com.ribbon.gateway.data.ModelCatalog.beginFetch(id), out,
            )
            out.map { it.optString("id") }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            RLog.e("Loomy", "模型列表异常", e)
            emptyList()
        }
    }

    // ── 业务接口请求头 ────────────────────────────────────────────────

    /** 业务接口请求头：Accept + token + UA。 */
    private fun bizHeaders(account: Account): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "token" to account.accessToken,
        "User-Agent" to UA,
    )

    /** 业务接口读请求头。 */
    private fun bizGetHeaders(account: Account): Map<String, String> = bizHeaders(account)

    /** 业务接口写请求头：多一个 Content-Type。 */
    private fun bizPostHeaders(account: Account): Map<String, String> =
        bizHeaders(account) + mapOf("Content-Type" to "application/json")

    /** 数字或数字字符串转 Double，非数字返回 null。 */
    private fun numOrNull(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> v.toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    // ── 客户端 OAuth 登录（loomy.xunfei.cn /api/auth/desktop）────────────

    /** 本次登录的 PKCE 上下文；[OAuthProtocol] 整个渠道共用一个实例。 */
    private var pending: LoomyDesktopLogin.StartResult.Ok? = null

    /**
     * 打开授权页。
     *
     * 上游跳自定义协议 `loomy-desktop://auth/callback`，WebView 拦到后交给
     * [complete]；用户在授权页关掉时传空串，这里按「等待」处理再轮询几次。
     */
    override suspend fun start(): OAuthStart = withContext(Dispatchers.IO) {
        val r = LoomyDesktopLogin.start()
        if (r is LoomyDesktopLogin.StartResult.Fail) error(r.message)
        val ok = r as LoomyDesktopLogin.StartResult.Ok
        pending = ok
        OAuthStart(
            authUrl = ok.authUrl,
            // 自定义协议回调：WebView 按 scheme 拦，不走本机端口
            callbackPrefix = "",
            waitForCallback = true,
            expectState = ok.state,
            // 必须走内置 WebView：系统浏览器打不开 loomy-desktop://，只会跳失败
            customSchemeCallback = true,
        )
    }

    /**
     * 用回调 URL 换账号。
     *
     * [payload] 三种形态：
     * - 内置 WebView 拦下的完整回调地址（`loomy-desktop://auth/callback?code=…`）；
     * - 用户从网页「复制登录凭证」后粘贴的同一格式地址；
     * - null/空串 —— 用户关掉授权页，轮询 token 端点等上游完成授权。
     */
    override suspend fun complete(payload: String?): Account? = withContext(Dispatchers.IO) {
        val p = pending ?: return@withContext null
        val url = payload.orEmpty()
        val code = LoomyDesktopLogin.codeOf(url)
        // 回调里的 state 对不上就丢弃，防止串号
        val state = LoomyDesktopLogin.stateOf(url)
        if (code.isNotEmpty() && state.isNotEmpty() && state != p.state) {
            RLog.w("Loomy", "回调 state 不匹配，忽略本次授权")
            return@withContext null
        }
        // 粘贴的内容不是回调地址（上游只给了一个码）时，按 code 直接换票
        val raw = if (code.isEmpty()) url.trim() else code
        var result = LoomyDesktopLogin.exchange(p.requestId, raw, p.codeVerifier)
        // 没拿到 code（用户关掉授权页）时轮询几次：上游可能已完成授权
        if (result is LoomyDesktopLogin.ExchangeResult.Pending && raw.isEmpty()) {
            val deadline = TimeSource.millis() + POLL_WINDOW_MS
            while (result is LoomyDesktopLogin.ExchangeResult.Pending &&
                TimeSource.millis() < deadline
            ) {
                kotlinx.coroutines.delay(POLL_INTERVAL_MS)
                result = LoomyDesktopLogin.exchange(p.requestId, "", p.codeVerifier)
            }
        }
        pending = null
        when (result) {
            is LoomyDesktopLogin.ExchangeResult.Ok -> {
                LoomyDesktopLogin.confirmInstalled(
                    p.requestId, p.codeVerifier, result.completionToken)
                val info = LoomyDesktopLogin.userInfo(result.session, result.cookie)
                    ?: error(
                        "凭据刚才验通了，现在又取不到用户信息（来源 ${result.source}）。" +
                            "可能是上游会话被顶掉，请重试登录"
                    )
                LoomyDesktopLogin.build(
                    result.session, info,
                    cookie = result.cookie,
                    expiresAtMs = result.expiresAtMs,
                )
            }
            is LoomyDesktopLogin.ExchangeResult.NeedConfirm -> {
                // 客户端的真实顺序：token → confirmInstalled → model-session。
                // exchange 里抢在确认安装前取的那次没取到，这里按顺序补。
                LoomyDesktopLogin.confirmInstalled(
                    p.requestId, p.codeVerifier, result.completionToken)
                val ms = LoomyDesktopLogin.sessionAfterConfirm(result.cookie)
                    ?: error(
                        "换票成功、也确认了安装，但 model-session 仍取不到 session。" +
                            "Cookie 键=" + result.cookie.split(";")
                            .map { it.trim().substringBefore("=") }
                            .filter { it.isNotEmpty() }
                    )
                val info = LoomyDesktopLogin.userInfo(ms.session, result.cookie)
                    ?: error("model-session 取到了 session，但 auth/me 不认它，请把这个提示发出来")
                LoomyDesktopLogin.build(
                    ms.session, info,
                    cookie = result.cookie,
                    expiresAtMs = ms.expiresAtMs,
                )
            }
            is LoomyDesktopLogin.ExchangeResult.Pending ->
                if (raw.isEmpty()) null else error("登录凭证无效或已过期，请重新登录")
            is LoomyDesktopLogin.ExchangeResult.Fail -> error(result.message)
        }
    }

    /** 续期：客户端没有换票接口，校验 session 仍有效后顺延本地到期时间。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        if (account.accessToken.isEmpty()) return@withContext null
        // 用业务域的积分端点探活，不用 workspace 域的 auth/me：
        // 后者实测 10/10 全是 502，拿它续期等于每次都失败。
        // 业务域的 points/balance 实测 8/8 稳定 200，且 401/100002 能区分凭据失效。
        val req = Request.Builder()
            .url(BASE + EP_BALANCE)
            .headers(bizGetHeaders(account).toHeaders())
            .get().build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw RefreshFailure.Network(e.message ?: "续期网络错误")
        }
        resp.use {
            if (it.code == 401 || it.code == 403) {
                throw RefreshFailure.TokenExpired("登录已失效，请重新登录")
            }
            if (!it.isSuccessful) throw RefreshFailure.Other("会话校验 HTTP " + it.code)
            // 业务域 HTTP 仍是 200 时凭据失效，用业务码判
            val text = runCatching { it.body?.string().orEmpty() }.getOrDefault("")
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root != null && root.optString("code") == CODE_AUTH_FAIL) {
                throw RefreshFailure.TokenExpired("登录已失效，请重新登录")
            }
            val now = TimeSource.millis()
            account.copy(
                expiresAtMs = now + SESSION_EXTEND_MS,
                issuedAtMs = now,
                authInvalid = false,
            )
        }
    }
}
