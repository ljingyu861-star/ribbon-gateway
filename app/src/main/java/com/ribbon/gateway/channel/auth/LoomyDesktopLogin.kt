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
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Loomy 桌面客户端登录（OAuth 授权码 + PKCE）。
 *
 * 协议从官方客户端 2.0.2 反编译得到，`loomy-release.json` 里 `authProtocol: "workspace"`、
 * `workspaceBaseUrl: https://loomy.xunfei.cn`。
 *
 * 流程：
 * 1. `POST /api/auth/desktop/requests` 提交 PKCE 与客户端身份，拿 requestId 与 authorizeUrl
 * 2. 用户在浏览器打开 authorizeUrl 完成登录，上游跳 `loomy-desktop://auth/callback?code=…`
 * 3. `POST /api/auth/desktop/token` 用 code + codeVerifier 换 completionToken
 * 4. `POST /api/auth/desktop/complete` 确认安装（可选，失败不影响登录）
 *
 * 凭据就是 completionToken 背后那串 session，后续带 `token` 头打
 * `/api/workspace/auth/me`，与旧短信登录拿到的 session 通用。
 */
object LoomyDesktopLogin {

    private const val BASE = "https://loomy.xunfei.cn"
    private const val CLIENT_ID = "loomy-desktop"
    private const val REDIRECT_URI = "loomy-desktop://auth/callback"

    /** 客户端身份头。值形如 `loomy-desktop/<版本>`，上游据此识别桌面端。 */
    private const val H_CLIENT = "X-Loomy-Client"
    private const val CLIENT_VERSION = "2.0.2"
    private const val UA = "Loomy/2.0.2 (Macintosh; Intel Mac OS X 10_15_7)"

    /** 上游要求 state / codeVerifier 正好 43 字符（base64url 的 32 字节）。 */
    private const val RANDOM_BYTES = 32

    /** 授权有效期由上游给，实测 600 秒；本地留 5 秒余量。 */
    private const val EXPIRY_MARGIN_MS = 5_000L

    /** 网关 5xx / 网络异常的重试次数与退避基数（毫秒）。 */
    private const val POST_ATTEMPTS = 3
    private const val RETRY_DELAY_MS = 800L

    private val JSON = "application/json".toMediaType()
    private val random = SecureRandom()

    /** 发起结果。 */
    sealed class StartResult {
        data class Ok(
            val requestId: String,
            val authUrl: String,
            val state: String,
            val codeVerifier: String,
            val expiresAtMs: Long,
        ) : StartResult()

        data class Fail(val message: String) : StartResult()
    }

    /** 换票结果。 */
    sealed class ExchangeResult {
        /**
         * [session] 是后续请求要带的 token 值。
         * [cookie] 是完整 Cookie 串，workspace 端点可能要它。
         * [source] 记录来源（`model-session` / `data.session` / `cookie.xxx` 等）。
         * [expiresAtMs] 是上游给的 session 到期时间（`model-session` 的 `expiresAt`），
         * 0 表示上游没给，调用方回退到本地推算。
         */
        data class Ok(
            val session: String,
            val completionToken: String,
            val cookie: String = "",
            val source: String = "",
            val expiresAtMs: Long = 0L,
        ) : ExchangeResult()
        /**
         * 换票成功但 session 还没取到 —— 要先 `confirmInstalled` 再调
         * `model-session`（客户端的顺序）。渠道层补一次 [sessionAfterConfirm]。
         */
        data class NeedConfirm(
            val completionToken: String,
            val cookie: String,
        ) : ExchangeResult()
        data class Pending(val message: String) : ExchangeResult()
        data class Fail(val message: String) : ExchangeResult()
    }

    /** `model-session` 的响应：上游给 session 的同时给到期时间与模型服务地址。 */
    data class ModelSession(
        val session: String,
        val userId: String,
        val baseUrl: String,
        val expiresAtMs: Long,
    )

    /** 会话 Cookie 名：官方客户端清理登录态时只认这个键。 */
    private const val SESSION_COOKIE = "loomy_web_session"

    /** 第一步：发起授权。 */
    fun start(deviceId: String = ""): StartResult {
        val verifier = randomToken()
        val state = randomToken()
        val challenge = base64Url(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        )
        val body = JSONObject()
            .put("clientId", CLIENT_ID)
            .put("redirectUri", REDIRECT_URI)
            .put("state", state)
            .put("codeChallenge", challenge)
            .put("codeChallengeMethod", "S256")
            .put("deviceEvidence", JSONObject().put("version", 1))
        if (deviceId.isNotEmpty()) body.put("deviceId", deviceId)

        val root = when (val r = post("/api/auth/desktop/requests", body)) {
            is Post.Fail -> return StartResult.Fail(r.message)
            is Post.Ok -> r.json
        }
        if (!root.optBoolean("success", false)) {
            return StartResult.Fail(errorTextOf(root))
        }
        val data = root.optJSONObject("data")
            ?: return StartResult.Fail("响应缺少 data")
        val requestId = data.optString("requestId")
        val authUrl = data.optString("authorizeUrl")
        if (requestId.isEmpty() || authUrl.isEmpty()) {
            return StartResult.Fail("响应缺少 requestId 或 authorizeUrl")
        }
        val expiresIn = data.optLong("expiresIn", 600L).coerceAtLeast(1L)
        return StartResult.Ok(
            requestId = requestId,
            authUrl = authUrl,
            state = state,
            codeVerifier = verifier,
            expiresAtMs = TimeSource.millis() + expiresIn * 1000L - EXPIRY_MARGIN_MS,
        )
    }

    /**
     * 第二步：用户授权后换票。
     *
     * @param code 回调里的 code；传空串表示「用户还没完成登录」，上游会回等待类错误。
     */
    fun exchange(requestId: String, code: String, codeVerifier: String): ExchangeResult {
        if (requestId.isEmpty() || codeVerifier.isEmpty()) {
            return ExchangeResult.Fail("缺少 requestId 或 codeVerifier")
        }
        val body = JSONObject()
            .put("requestId", requestId)
            .put("code", code)
            .put("codeVerifier", codeVerifier)
            .put("clientId", CLIENT_ID)
            .put("redirectUri", REDIRECT_URI)
        val root = when (val r = post("/api/auth/desktop/token", body)) {
            is Post.Fail -> {
                // 授权还没完成时上游回 400 INVALID_REQUEST，轮询期间当作「等待」
                if (code.isEmpty()) return ExchangeResult.Pending(r.message)
                return ExchangeResult.Fail(r.message)
            }
            is Post.Ok -> r
        }
        if (!root.json.optBoolean("success", false)) {
            val code2 = root.json.optString("code")
            val text = errorTextOf(root.json)
            return if (code.isEmpty() || code2 == "INVALID_REQUEST") {
                ExchangeResult.Pending(text)
            } else {
                ExchangeResult.Fail(text)
            }
        }
        val data = root.json.optJSONObject("data")
            ?: return ExchangeResult.Fail("响应缺少 data")
        val completionToken = data.optString("completionToken")
        val cookie = root.setCookies.joinToString("; ") { it.substringBefore(";") }

        // session 不在换票响应里。官方客户端换票后要再调一次
        // `POST /api/workspace/auth/model-session` 才取到，那个响应里的 `session`
        // 才是后续 token 头的值。
        //
        // 前四次都在换票响应里找凭据，方向就是错的 —— 截图里那 6 个候选
        // （含 524 字符的 cookie.loomy_web_session）全都不是 session。
        //
        // 客户端的顺序是 token → confirmInstalled → 之后才取 session，
        // 而 confirmInstalled 在渠道层调。这里两种顺序都试：先直接取，
        // 取不到就等渠道层确认安装后再取一次（见 LoomyChannel.complete）。
        val ms = fetchModelSession(cookie)
        if (ms != null) {
            RLog.i("LoomyDesktop", "model-session 取到 session，长度=${ms.session.length}")
            return ExchangeResult.Ok(
                session = ms.session,
                completionToken = completionToken,
                cookie = cookie,
                source = "model-session",
                expiresAtMs = ms.expiresAtMs,
            )
        }

        // 兜底：上游若改了形态，仍把响应里所有字符串都拿 auth/me 试一遍。
        // 之前靠这条路走通了换票，这次它只该是兜底，不是主路径。
        val candidates = LinkedHashMap<String, String>()
        collectStrings(root.json, "root", candidates)
        cookie.split(";").map { it.trim() }.forEach { kv ->
            val eq = kv.indexOf('=')
            if (eq > 0) {
                val name = kv.substring(0, eq).trim()
                val value = kv.substring(eq + 1).trim()
                if (value.isNotEmpty()) candidates["cookie.$name"] = value
            }
        }
        if (candidates.isEmpty()) {
            val dataKeys = data.keys().asSequence().toList()
            return ExchangeResult.Fail(
                "换票成功但 model-session 没返回 session，" +
                    "响应里也没有可用凭据（data 字段=$dataKeys，Set-Cookie 数=${root.setCookies.size}）"
            )
        }
        val hit = probeSession(candidates.toList())
        if (hit != null) return ExchangeResult.Ok(hit.second, completionToken, cookie, hit.first)

        // 都不通就交回渠道层：先 confirmInstalled 再补取一次 model-session。
        // 这才是官方客户端的真实顺序，不该在这里直接判死。
        if (cookie.isNotEmpty()) {
            RLog.i("LoomyDesktop", "model-session 暂未取到 session，转由确认安装后补取")
            return ExchangeResult.NeedConfirm(completionToken, cookie)
        }
        return ExchangeResult.Fail(
            "换票成功，但 model-session 取不到 session，响应里的 ${candidates.size} 个值也都不认：" +
                candidates.entries.joinToString("，") { "${it.key}(长度${it.value.length})" }
        )
    }

    /**
     * 换票成功后补取 session：先 confirmInstalled 再调 model-session。
     *
     * 官方客户端的顺序是 `post("token")` → `confirmInstalled` → 之后才
     * `Ne.request("model-session")`。[exchange] 里先取的那一次是抢在
     * confirmInstalled 之前，取不到时由渠道层在确认安装后调这个补一次。
     */
    fun sessionAfterConfirm(cookie: String): ModelSession? {
        if (cookie.isEmpty()) return null
        return fetchModelSession(cookie)
    }

    /**
     * 取真正的 session：`POST /api/workspace/auth/model-session`。
     *
     * 官方客户端换票成功后调这个端点（`Ne.request("model-session", {})`），
     * 请求带换票收下的 Cookie（workspace 端点走 `credentials:"include"`）。
     *
     * 响应按客户端的 `kn()` 校验逻辑解析 —— `session` 之外还有 `baseUrl` 与
     * `expiresAt`，后者才是 session 的真实到期时间（原先用本地推算值，会失真）：
     *
     * ```js
     * kn = (A, M) => {
     *   if (A?.userId !== M || typeof A.session != "string" || !A.session
     *       || A.session.length > 16384) throw new Error("官方模型登录凭据无效");
     *   ...
     *   return { userId: M, session: A.session, baseUrl, expiresAt: A.expiresAt };
     * }
     * ```
     *
     * 实测：端点存在（无凭据回 `401 UNAUTHENTICATED`）；旧短信登录的 session
     * 拿不到它，只有桌面 OAuth 换出的 Cookie 才行。
     */
    private fun fetchModelSession(cookie: String): ModelSession? {
        if (cookie.isEmpty()) return null
        val req = Request.Builder()
            .url("$BASE/api/workspace/auth/model-session")
            .headers(Headers.Builder()
                .add("Accept", "application/json")
                .add("Content-Type", "application/json")
                .add("User-Agent", UA)
                .add(H_CLIENT, "$CLIENT_ID/$CLIENT_VERSION")
                .add("Cookie", cookie)
                .build())
            .post("{}".toByteArray(Charsets.UTF_8).toRequestBody(JSON))
            .build()
        // 这个端点上游 nginx 502 率实测 50~70%（与协议无关），必须重试：
        // 一次 502 就放弃会让登录「换票成功却拿不到 session」。
        return withGatewayRetry("model-session") {
            http1Client.newCall(req).execute().use { resp ->
                // 5xx 是网关自己的错误，不是业务拒绝：交给外层重试
                if (resp.code in 500..599) return@withGatewayRetry null
                val text = resp.body?.string().orEmpty()
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return@withGatewayRetry null
                if (!root.optBoolean("success", false)) {
                    RLog.w("LoomyDesktop", "model-session 被拒：${root.optString("code")} ${root.optString("error")}")
                    return@withGatewayRetry null
                }
                val d = root.optJSONObject("data") ?: return@withGatewayRetry null
                val session = d.optString("session")
                // 与客户端一致：session 必须是非空字符串且不超长
                if (session.isEmpty() || session.length > 16384) {
                    RLog.w("LoomyDesktop", "model-session 的 session 无效（长度 ${session.length}）")
                    return@withGatewayRetry null
                }
                // 上游 expiresAt 是毫秒时间戳；缺失或非法时留 0，由调用方回退
                val expiresAt = d.optLong("expiresAt", 0L)
                ModelSession(
                    session = session,
                    userId = d.optString("userId"),
                    baseUrl = d.optString("baseUrl"),
                    expiresAtMs = if (expiresAt > 0) expiresAt else 0L,
                )
            }
        }
    }

    /**
     * 把 JSON 树里所有字符串叶节点收进 [out]，键名带路径便于定位来源。
     *
     * 只收字符串：凭据一定是字符串，数字/布尔值不可能是 session，验了也是白验。
     */
    private fun collectStrings(node: JSONObject, prefix: String, out: MutableMap<String, String>) {
        node.keys().asSequence().forEach { k ->
            when (val v = node.opt(k)) {
                is String -> if (v.isNotEmpty()) out["$prefix.$k"] = v
                is JSONObject -> collectStrings(v, "$prefix.$k", out)
                else -> Unit
            }
        }
    }

    /** 第三步（可选）：确认安装。失败不影响登录结果。 */
    fun confirmInstalled(requestId: String, codeVerifier: String, completionToken: String) {
        if (requestId.isEmpty() || codeVerifier.isEmpty() || completionToken.isEmpty()) return
        runCatching {
            post("/api/auth/desktop/complete", JSONObject()
                .put("requestId", requestId)
                .put("codeVerifier", codeVerifier)
                .put("completionToken", completionToken))
        }.onFailure { RLog.w("LoomyDesktop", "确认安装失败（不影响登录）: ${it.message}") }
    }

    /**
     * 逐个试候选凭据，返回第一个能通过 `auth/me` 的形态。
     *
     * 换票响应里到底哪个值是 session，上游没文档、官方客户端走的是 Electron 的
     * Cookie 罐（credentials:"include"），拿不到字面量。**靠猜已经错了五次**
     * （43 字符 completionToken、52 字符的某个值都试过；旧短信 session 是 32 字符，
     * 桌面端 OAuth 的真 session 实测 524 字符）。这里把响应里所有看着像凭据的
     * 值都列出来逐个验，能通就用，不预设形态、也不设长度上限。
     */
    private fun probeSession(candidates: List<Pair<String, String>>): Pair<String, String>? {
        for ((label, value) in candidates) {
            if (value.isEmpty()) continue
            val info = userInfo(value, "")
            if (info != null) {
                RLog.i("LoomyDesktop", "凭据验通：来源=$label 长度=${value.length}")
                return label to value
            }
        }
        return null
    }

    /**
     * 拉用户信息：`GET /api/workspace/auth/me`。
     *
     * [token] 是裸 session 值，[cookie] 是完整 Cookie 串（workspace 端点用
     * credentials:"include"，要的是 Cookie）。两个都带上，上游哪种都认。
     */
    fun userInfo(token: String, cookie: String = ""): JSONObject? {
        if (token.isEmpty() && cookie.isEmpty()) return null
        val h = Headers.Builder()
            .add("Accept", "application/json")
            .add("User-Agent", UA)
            .add(H_CLIENT, "$CLIENT_ID/$CLIENT_VERSION")
        if (token.isNotEmpty()) h.add("token", token)
        if (cookie.isNotEmpty()) {
            h.add("Cookie", cookie)
        } else if (token.isNotEmpty()) {
            h.add("Cookie", "$SESSION_COOKIE=$token")
        }
        val req = Request.Builder()
            .url("$BASE/api/workspace/auth/me")
            .headers(h.build())
            .get().build()
        // 同样要重试：auth/me 的 502 率实测也有 50~70%，一次失败就判「凭据不认」
        // 会把网关抖动误报成凭据问题。
        return withGatewayRetry("auth/me") {
            http1Client.newCall(req).execute().use { resp ->
                if (resp.code in 500..599) return@withGatewayRetry null
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withGatewayRetry null
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return@withGatewayRetry null
                if (!root.optBoolean("success", false)) return@withGatewayRetry null
                root.optJSONObject("data")
            }
        }
    }

    /**
     * 折成账号。uid 取上游 userId，昵称用脱敏手机号。
     *
     * [cookie] 存进 refreshToken 槽：上游没有换票接口，续期靠校验 session 是否仍有效。
     * 空着会让 401 后的 `renewAfterAuthInvalid` 直接 return false（它先判 refreshToken
     * 是否为空），账号被吊销后无法自动恢复。
     *
     * [expiresAtMs] 优先用上游 `model-session` 给的真实到期时间；没给才回退到
     * 本地推算。之前一律用本地推算，会和上游真实有效期不一致。
     */
    fun build(
        session: String,
        info: JSONObject?,
        deviceId: String = "",
        cookie: String = "",
        expiresAtMs: Long = 0L,
    ): Account? {
        if (session.isEmpty()) return null
        val userId = info?.optString("userId").orEmpty()
        val uid = userId.ifEmpty { "loomy-" + session.take(12) }
        val masked = info?.optString("maskedPhone").orEmpty()
        val nick = masked.takeIf { it.isNotEmpty() && it != "****" }
            ?: LoomyLogin.nicknameFallback("Loomy", uid)
        val now = TimeSource.millis()
        // 上游给了就用上游的；给的值若已过期或明显离谱（>1 年）也回退，避免把账号判死
        val expires = expiresAtMs.takeIf { it > now && it < now + 365L * 24 * 3600 * 1000 }
            ?: (now + LoomyLogin.SESSION_TTL_SECONDS * 1000)
        return Account(
            uid = uid,
            provider = "loomy",
            nickname = nick,
            accessToken = session,
            // 续期靠校验 session 有效性，槽里得有个非空值才不会被判定「无法续期」
            refreshToken = cookie.ifEmpty { session },
            expiresAtMs = expires,
            issuedAtMs = now,
            extra = JSONObject()
                .put("login_via", "desktop_oauth")
                .put("user_id", userId)
                .put("client_version", CLIENT_VERSION)
                .apply {
                    if (deviceId.isNotEmpty()) put("device_id", deviceId)
                    if (cookie.isNotEmpty()) put("session_cookie", cookie)
                    if (expiresAtMs > 0) put("upstream_expires_at", expiresAtMs)
                    info?.optString("loggedInAt")?.takeIf { it.isNotEmpty() }
                        ?.let { put("logged_in_at", it) }
                },
        )
    }

    /**
     * 从回调 URL 里取 code。
     *
     * 上游跳 `loomy-desktop://auth/callback?code=…&state=…&request_id=…`，
     * WebView 拦到后原样传进来。
     */
    fun codeOf(callbackUrl: String): String {
        if (callbackUrl.isEmpty()) return ""
        // 自定义 scheme 的 host 部分是 "auth/callback"，query 照常解析
        return OAuthLoopback.queryParam(callbackUrl, "code")
    }

    /** 回调里的 state，用来校验归属。 */
    fun stateOf(callbackUrl: String): String =
        OAuthLoopback.queryParam(callbackUrl, "state")

    /** 是不是 Loomy 桌面端的回调地址。 */
    fun isCallback(url: String): Boolean =
        url.startsWith("$REDIRECT_URI?") || url == REDIRECT_URI

    // ── 请求层 ────────────────────────────────────────────────────────

    private sealed class Post {
        data class Ok(val json: JSONObject, val setCookies: List<String> = emptyList()) : Post()
        data class Fail(val message: String) : Post()
    }

    /**
     * 上游网关 502 的通用重试。
     *
     * 实测 `model-session` / `auth/me` / `desktop/requests` 这几个端点的 502 率
     * 在 50~70%（与 HTTP 协议无关，是上游 nginx 自己的问题）。**只有 `post()`
     * 有重试，另外两个端点一次 502 就放弃** —— 于是「换票成功却拿不到 session」，
     * 报错文案还指向凭据，把网关抖动误报成账号问题。
     *
     * [block] 返回 null 表示这次没成功（网关 5xx 或网络异常），值得重试；
     * 非 null 立刻返回。业务层拒绝（401 等）由调用方自己在 block 里判，
     * 那种重试也没用 —— 所以这里只按「null 就重试」处理，不去猜状态码。
     *
     * 故意不用 `inline`：lambda 里的 `return` 会变成非局部返回，
     * 调用方的 `return@withGatewayRetry` 容易和它混在一起出错。
     */
    private fun <T> withGatewayRetry(label: String, block: () -> T?): T? {
        var last: Throwable? = null
        for (attempt in 0 until POST_ATTEMPTS) {
            val r = try {
                block()
            } catch (e: Exception) {
                last = e
                RLog.w("LoomyDesktop", "$label 第 ${attempt + 1} 次异常：${e.javaClass.simpleName}")
                null
            }
            if (r != null) return r
            if (attempt < POST_ATTEMPTS - 1) Thread.sleep(RETRY_DELAY_MS * (attempt + 1))
        }
        RLog.w("LoomyDesktop", "$label 重试 $POST_ATTEMPTS 次仍未成功${last?.let { "：${it.message}" }.orEmpty()}")
        return null
    }

    private fun post(path: String, body: JSONObject): Post {
        val req = Request.Builder()
            .url(BASE + path)
            .headers(Headers.Builder()
                .add("Accept", "application/json")
                .add("Content-Type", "application/json")
                .add("User-Agent", UA)
                .add(H_CLIENT, "$CLIENT_ID/$CLIENT_VERSION")
                .build())
            .post(body.toString().toByteArray(Charsets.UTF_8).toRequestBody(JSON))
            .build()
        // 上游 nginx 在 HTTP/2 下回 502 的概率明显更高（实测 H2 失败 6/12，H1.1 只有 2/12），
        // 登录请求量小、不吃 H2 的多路复用，固定走 HTTP/1.1 更稳。
        // 5xx 是 nginx 自己的网关错误，与请求内容无关，原样重试即可。
        var last: Post = Post.Fail("未发起请求")
        repeat(POST_ATTEMPTS) { attempt ->
            val r = runCatching {
                http1Client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    val root = runCatching { JSONObject(text) }.getOrNull()
                    // 官方客户端 post 用 credentials:"include"：session 走 Cookie 下发，
                    // 响应体里只有一次性 completionToken。换票时必须把 Set-Cookie 收下来。
                    val setCookies = resp.headers.values("Set-Cookie")
                    when {
                        root != null && (resp.isSuccessful || root.has("success")) ->
                            Post.Ok(root, setCookies)
                        // 网关故障（5xx）时上游回 HTML 错误页，不是业务错误：可重试
                        resp.code in 500..599 ->
                            Post.Fail("上游服务暂时不可用（HTTP ${resp.code}），请稍后重试")
                        root == null ->
                            Post.Fail("HTTP ${resp.code} 响应不是 JSON")
                        else -> Post.Fail("HTTP ${resp.code}")
                    }
                }
            }.getOrElse { e ->
                RLog.e("LoomyDesktop", "请求失败 $path", e)
                Post.Fail("${e.javaClass.simpleName}: ${e.message ?: "请求异常"}")
            }
            last = r
            // 业务层失败不重试（重试结果一样），只重试网关 5xx 与网络异常
            val retryable = r is Post.Fail && r.message.let {
                it.contains("上游服务暂时不可用") || it.contains("Exception") || it.contains("Error")
            }
            if (!retryable || attempt == POST_ATTEMPTS - 1) return r
            Thread.sleep(RETRY_DELAY_MS * (attempt + 1))
        }
        return last
    }

    /** 登录请求专用：只走 HTTP/1.1，避免上游 nginx 在 H2 下回 502。 */
    private val http1Client: okhttp3.OkHttpClient by lazy {
        Http.client.newBuilder()
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .build()
    }

    /** 上游错误码 → 可读文案。 */
    private fun errorTextOf(root: JSONObject): String {
        val code = root.optString("code")
        val error = root.optString("error")
        val known = when (code) {
            "AUTH_NOT_CONFIGURED", "DEVICE_NOT_CONFIGURED" -> "官网登录服务配置不完整"
            "AUTH_STORAGE_NOT_READY" -> "官网登录存储尚未就绪"
            "AUTH_STORAGE_UNAVAILABLE" -> "官网登录服务暂不可用，请稍后重试"
            "POINTS_SCHEMA_REQUIRED" -> "官网登录数据初始化尚未就绪"
            "LOGIN_PROFILE_UNAVAILABLE" -> "登录资料同步暂不可用，请稍后重试"
            "LOGIN_UNAVAILABLE" -> "登录初始化尚未完成，请稍后重试"
            "ACCOUNT_UNAVAILABLE" -> "账号服务暂不可用，请稍后重试"
            "UNAUTHENTICATED" -> "登录已失效，请重新登录"
            "DESKTOP_LOGIN_EXPIRED" -> "网页登录已过期或已取消，请重新登录"
            "RATE_LIMITED" -> "登录操作过于频繁，请稍后重试"
            "INVALID_CLIENT" -> "客户端或回调地址未登记"
            else -> ""
        }
        return when {
            known.isNotEmpty() -> known
            error.isNotEmpty() -> error
            code.isNotEmpty() -> "登录失败 $code"
            else -> "登录失败"
        }
    }

    /** 32 字节随机 → 43 字符 base64url（无填充）。 */
    private fun randomToken(): String {
        val bytes = ByteArray(RANDOM_BYTES)
        random.nextBytes(bytes)
        return base64Url(bytes)
    }

    private fun base64Url(bytes: ByteArray): String =
        android.util.Base64.encodeToString(
            bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or
                android.util.Base64.NO_PADDING
        )
}
