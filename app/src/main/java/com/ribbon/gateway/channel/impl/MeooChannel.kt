package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.CookieCredential
import com.ribbon.gateway.channel.auth.CookieLoginChannel
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Meoo 秒悟渠道。
 *
 * 对话走官方 OpenAI 兼容端点（api.meoo.host），项目 AK 鉴权，原生 tools。
 * 凭证链：Cookie → 个人 AK → 建项目 → 开云 → 项目 AK，落账号 extra。
 * 额度/签到走网页版权益接口（Cookie）。
 */
object MeooChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        // 每日登录积分：GET entitlement/init 触发发放，按发放记录判今日已领
        checkin = CheckinCapability(daily = true, repeatable = false),
        // AK 缺失或失效时用 Cookie 重新签发
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 0L, mode = RefreshCapability.RefreshMode.FIXED,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "积分",
    )

    override val id = "meoo"
    override val displayName = "Meoo 秒悟"
    override val vendor = "秒悟"
    override val brandColor = 0xFF6366F1
    override val loginKind = Channel.LoginKind.COOKIE
    override val defaultModel = "qwen3.8-flash"

    /** 项目 AK 无过期时间，随项目存续。 */
    override fun expiresAt(account: Account): Long = 0L

    /** 网页主域名。 */
    private const val BASE = "https://meoo.com"

    /** 官方 OpenAI 兼容基址。 */
    private const val API_BASE = "https://api.meoo.host/meoo-ai/compatible-mode/v1"

    /** 用户信息路径。 */
    private const val EP_USER = "/api/v1/user/me"

    /** 权益路径。 */
    private const val EP_ENTITLEMENT = "/api/mc/entitlement/get"

    /** 权益初始化路径：触发每日登录积分发放。 */
    private const val EP_ENTITLEMENT_INIT = "/api/mc/entitlement/init"

    /** 个人 AK 签发路径（Cookie 鉴权）。 */
    private const val EP_API_KEYS = "/api/v1/user/api-keys"

    /** CLI 兼容项目路径（个人 AK 鉴权）。 */
    private const val EP_CLI_PROJECTS = "/open/v1/cli-compat/projects"

    /** 对话路径。 */
    private const val EP_CHAT = "/chat/completions"

    /** 模型列表路径。 */
    private const val EP_MODELS = "/models"

    private const val CODE_NEED_LOGIN = "NEED_LOGIN"

    /** 云环境生效重试次数与间隔。 */
    private const val ENV_RETRY = 6
    private const val ENV_RETRY_MS = 4_500L

    private val UA_DEFAULT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.6099.291 Safari/537.36"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    /** 上游要求的浏览器指纹头。 */
    private fun headers(cookie: String, accept: String): Headers = Headers.Builder()
        .add("Accept", accept)
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .add("User-Agent", UA_DEFAULT)
        .add("Content-Type", "application/json")
        .add("Origin", BASE)
        .add("Referer", BASE + "/")
        .add("Sec-Fetch-Site", "same-origin")
        .add("Sec-Fetch-Mode", "cors")
        .add("Sec-Fetch-Dest", "empty")
        .add("sec-ch-ua", "\"Chromium\";v=\"120\", \"Not_A Brand\";v=\"8\", \"Google Chrome\";v=\"120\"")
        .add("sec-ch-ua-mobile", "?0")
        .add("sec-ch-ua-platform", "\"Windows\"")
        .add("Cookie", cookie)
        .build()

    /** 取账号 cookie。 */
    private fun cookieOf(account: Account): String =
        CookieCredential.split(account.refreshToken.ifEmpty { account.accessToken }).cookie

    /** 取第一个非空字段。 */
    private fun strOf(o: JSONObject?, vararg keys: String): String {
        if (o == null) return ""
        for (k in keys) {
            val v = o.optString(k)
            if (v.isNotEmpty()) return v
        }
        return ""
    }

    /** 判断响应是不是登录态失效。 */
    private fun isNeedLogin(root: JSONObject?): Boolean {
        if (root == null) return false
        val err = root.optJSONObject("error")
        if (err != null && err.optString("code") == CODE_NEED_LOGIN) return true
        val data = root.optJSONObject("data")
        return data != null && data.optString("redirectUrl").isNotEmpty()
    }

    /** 上游请求体按 1MiB 控制；超限从最早消息裁减，保留 system 与 tool 配对。 */
    private fun trimToFit(body: JSONObject) {
        val limit = 1024 * 1024
        if (body.toString().toByteArray(Charsets.UTF_8).size <= limit) return
        val arr = body.optJSONArray("messages") ?: return
        while (arr.length() > 2 && body.toString().toByteArray(Charsets.UTF_8).size > limit) {
            val removed = arr.optJSONObject(1)
            arr.remove(1)
            // 丢掉带 tool_calls 的 assistant 时，同步丢掉它对应的 tool 结果
            val ids = toolCallIds(removed)
            if (ids.isNotEmpty()) {
                var i = 1
                while (i < arr.length()) {
                    val m = arr.optJSONObject(i)
                    if (m != null && m.optString("role") == "tool" &&
                        ids.contains(m.optString("tool_call_id"))
                    ) {
                        arr.remove(i)
                    } else {
                        i++
                    }
                }
            }
        }
        // 清理孤儿 tool 消息（其 assistant 已被丢）
        val declared = HashSet<String>()
        for (i in 0 until arr.length()) {
            declared.addAll(toolCallIds(arr.optJSONObject(i)))
        }
        var i = 0
        while (i < arr.length()) {
            val m = arr.optJSONObject(i)
            if (m != null && m.optString("role") == "tool" &&
                !declared.contains(m.optString("tool_call_id"))
            ) {
                arr.remove(i)
            } else {
                i++
            }
        }
        // 清理失去应答的 tool_calls 引用，空 assistant 一并丢弃
        val answered = HashSet<String>()
        for (k in 0 until arr.length()) {
            val m = arr.optJSONObject(k) ?: continue
            if (m.optString("role") == "tool") answered.add(m.optString("tool_call_id"))
        }
        var k = 0
        while (k < arr.length()) {
            val m = arr.optJSONObject(k)
            if (m == null || m.optString("role") != "assistant") {
                k++; continue
            }
            val tc = m.optJSONArray("tool_calls")
            if (tc != null) {
                val live = JSONArray()
                for (j in 0 until tc.length()) {
                    val c = tc.optJSONObject(j) ?: continue
                    if (answered.contains(c.optString("id"))) live.put(c)
                }
                if (live.length() > 0) m.put("tool_calls", live) else m.remove("tool_calls")
            }
            val hasContent = m.optString("content").isNotEmpty()
            if (!hasContent && m.optJSONArray("tool_calls") == null) {
                arr.remove(k)
            } else {
                k++
            }
        }
    }

    /** 取一条消息里 assistant.tool_calls 的 id 集合。 */
    private fun toolCallIds(m: JSONObject?): Set<String> {
        if (m == null || m.optString("role") != "assistant") return emptySet()
        val tc = m.optJSONArray("tool_calls") ?: return emptySet()
        val out = HashSet<String>()
        for (i in 0 until tc.length()) {
            val id = tc.optJSONObject(i)?.optString("id").orEmpty()
            if (id.isNotEmpty()) out.add(id)
        }
        return out
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            // 项目 AK 缺失时先用 Cookie 签发
            val acc = if (account.extra.optString("meoo_project_ak").isEmpty()) {
                runCatching { issueApiKey(account) }.getOrElse {
                    return@withContext ChatResult.Failed(
                        code = 502, kind = ErrorKind.Unknown,
                        message = "Meoo 凭证签发失败：" + (it.message ?: "未知错误"),
                    )
                }
            } else account
            val pak = acc.extra.optString("meoo_project_ak")
            val up = JSONObject(body.toString())
            // 保留上游模型 id；仅缺省时使用默认模型
            if (up.optString("model").isBlank()) {
                up.put("model", defaultModel)
            }
            up.put("stream", true)
            trimToFit(up)
            val req = Request.Builder()
                .url(API_BASE + EP_CHAT)
                .headers(apiHeaders(pak))
                .post(up.toString().toRequestBody(JSON))
                .build()
            val resp = try {
                Http.chatClient.newCall(req).executeCancellable()
            } catch (e: Exception) {
                RLog.e("Meoo", "对话请求失败", e)
                return@withContext ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
            }
            if (resp.isSuccessful) {
                val stream = resp.body?.byteStream()
                if (stream == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(resp.code, ErrorKind.Unknown, "上游返回空响应体")
                }
                return@withContext ChatResult.Streaming(
                    stream = stream,
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            }
            val text = resp.readTextCancellable()
            val code = resp.code
            // AK 类错误：清掉失效 AK 并重新签发一次再试
            if (isAkError(code, text)) {
                val renewed = runCatching { reissue(acc) }.getOrNull()
                if (renewed != null) {
                    val retryReq = Request.Builder()
                        .url(API_BASE + EP_CHAT)
                        .headers(apiHeaders(renewed.extra.optString("meoo_project_ak")))
                        .post(up.toString().toRequestBody(JSON))
                        .build()
                    val retry = try {
                        Http.chatClient.newCall(retryReq).executeCancellable()
                    } catch (e: Exception) {
                        return@withContext ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
                    }
                    if (retry.isSuccessful) {
                        val rs = retry.body?.byteStream()
                        if (rs != null) {
                            return@withContext ChatResult.Streaming(
                                stream = rs,
                                contentType = retry.header("Content-Type"),
                                headers = retry.headers.toMap(),
                            )
                        }
                        retry.close()
                    }
                    val rt = retry.readTextCancellable()
                    val rc = retry.code
                    return@withContext ChatResult.Failed(rc, classifyApi(rc, rt),
                        "HTTP $rc: ${rt.take(200)}", rt)
                }
                // 重签也失败：Cookie 可能真失效
                return@withContext ChatResult.Failed(401, ErrorKind.AuthInvalid,
                    "Meoo AK 失效且重新签发失败，请重新登录", text)
            }
            ChatResult.Failed(code, classifyApi(code, text), "HTTP $code: ${text.take(200)}", text)
        }

    /** 官方 API 鉴权头。 */
    private fun apiHeaders(bearer: String): Headers = Headers.Builder()
        .add("Accept", "application/json")
        .add("Content-Type", "application/json")
        .add("Authorization", "Bearer $bearer")
        .build()

    /** CLI 兼容接口鉴权头（个人 AK）。 */
    private fun cliHeaders(bearer: String): Headers = Headers.Builder()
        .add("Accept", "application/json")
        .add("Content-Type", "application/json")
        .add("Authorization", "Bearer $bearer")
        .add("X-Meoo-Client", "cli")
        .build()

    /** AK 类型/格式错误：需要重新签发而不是判死账号。 */
    private fun isAkError(http: Int, text: String): Boolean {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return false
        val errCode = o.optJSONObject("error")?.optString("code").orEmpty()
        return errCode == "API_KEY_ROUTE_FORBIDDEN" || errCode == "SERVICE_AK_FORMAT_INVALID" ||
            (http == 401 && errCode == "invalid_token")
    }

    /** 官方端点错误分类。 */
    private fun classifyApi(http: Int, text: String): ErrorKind = when (http) {
        429 -> ErrorKind.ModelRateLimited
        else -> ErrorClassifier.classify(http, text)
    }

    /** 清掉失效项目 AK 后重新走签发链。 */
    private suspend fun reissue(account: Account): Account {
        val extra = JSONObject(account.extra.toString())
        extra.remove("meoo_project_ak")
        val stripped = account.copy(extra = extra)
        com.ribbon.gateway.ui.adapter.UiBridge.pool.update(
            stripped.provider, stripped.uid
        ) { cur -> cur.copy(extra = stripped.extra) }
        return issueApiKey(stripped)
    }

    /** 每账号 AK 签发互斥锁：同号并发只签发一次。 */
    private val akLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    /**
     * 签发项目 AK：Cookie → 个人 AK → 复用/新建项目 → 开云 → 取项目 AK。
     * 结果写回账号池；已有有效 AK 直接返回。失败抛异常。
     */
    suspend fun issueApiKey(account: Account): Account = withContext(Dispatchers.IO) {
        if (account.extra.optString("meoo_project_ak").isNotEmpty()) {
            return@withContext account
        }
        val lock = akLocks.computeIfAbsent(account.uid) { kotlinx.coroutines.sync.Mutex() }
        val result = lock.withLock {
            // 双重检查：等锁期间并发请求可能已签发
            val latest = com.ribbon.gateway.ui.adapter.UiBridge.pool.get(id, account.uid) ?: account
            if (latest.extra.optString("meoo_project_ak").isNotEmpty()) latest
            else issueApiKeyLocked(latest)
        }
        result
    }

    /** 签发本体；调用方已持有该账号互斥锁。 */
    private suspend fun issueApiKeyLocked(account: Account): Account {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) throw IllegalStateException("账号没有 Cookie，请先登录")

        // 步骤1：个人 AK（extra 有就复用）
        var personalAk = account.extra.optString("meoo_personal_ak")
        if (personalAk.isEmpty()) {
            val req = Request.Builder()
                .url(BASE + EP_API_KEYS)
                .headers(headers(cookie, "application/json"))
                .post(JSONObject().put("name", "gateway").toString().toRequestBody(JSON))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
            val code = resp.code
            resp.close()
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (isNeedLogin(root) || code == 401) {
                throw IllegalStateException("Cookie 已失效，请重新登录")
            }
            personalAk = root?.optJSONObject("data")?.optString("apiKey").orEmpty()
            if (personalAk.isEmpty()) {
                throw IllegalStateException("签发个人 AK 失败（HTTP $code）：${text.take(150)}")
            }
        }

        // 步骤2：项目 url_id（extra 有就复用；否则先查列表再新建）
        var urlId = account.extra.optString("meoo_project_id")
        if (urlId.isEmpty()) {
            val listReq = Request.Builder()
                .url(BASE + EP_CLI_PROJECTS)
                .headers(cliHeaders(personalAk))
                .get()
                .build()
            val listResp = Http.client.newCall(listReq).execute()
            val listText = runCatching { listResp.body?.string().orEmpty() }.getOrDefault("")
            listResp.close()
            val listRoot = runCatching { JSONObject(listText) }.getOrNull()
            val projects = listRoot?.optJSONObject("data")?.optJSONArray("list")
            if (projects != null) {
                for (i in 0 until projects.length()) {
                    val p = projects.optJSONObject(i) ?: continue
                    val id = p.optString("url_id")
                    if (id.isNotEmpty()) { urlId = id; break }
                }
            }
        }
        if (urlId.isEmpty()) {
            val req = Request.Builder()
                .url(BASE + EP_CLI_PROJECTS)
                .headers(cliHeaders(personalAk))
                .post(JSONObject().put("name", "gateway").put("type", "create-desktop")
                    .toString().toRequestBody(JSON))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
            val code = resp.code
            resp.close()
            urlId = runCatching { JSONObject(text) }.getOrNull()
                ?.optJSONObject("data")?.optString("url_id").orEmpty()
            if (urlId.isEmpty()) {
                throw IllegalStateException("创建项目失败（HTTP $code）：${text.take(150)}")
            }
        }

        // 步骤3：开通云（409 = 已开通）
        val cloudReq = Request.Builder()
            .url("$BASE$EP_CLI_PROJECTS/$urlId/cloud")
            .headers(cliHeaders(personalAk))
            .post(JSONObject().put("description", "gateway cloud").toString().toRequestBody(JSON))
            .build()
        val cloudResp = Http.client.newCall(cloudReq).execute()
        val cloudCode = cloudResp.code
        val cloudText = runCatching { cloudResp.body?.string().orEmpty() }.getOrDefault("")
        cloudResp.close()
        if (cloudCode != 200 && cloudCode != 409) {
            throw IllegalStateException("开通云失败（HTTP $cloudCode）：${cloudText.take(150)}")
        }

        // 步骤4：取项目 AK（异步生效，重试）
        var projectAk = ""
        for (attempt in 0 until ENV_RETRY) {
            if (attempt > 0) kotlinx.coroutines.delay(ENV_RETRY_MS)
            val envReq = Request.Builder()
                .url("$BASE$EP_CLI_PROJECTS/$urlId/cloud/environment")
                .headers(cliHeaders(personalAk))
                .get()
                .build()
            val envResp = Http.client.newCall(envReq).execute()
            val envText = runCatching { envResp.body?.string().orEmpty() }.getOrDefault("")
            envResp.close()
            val envData = runCatching { JSONObject(envText) }.getOrNull()?.optJSONObject("data")
            val ak = envData?.optString("meooProjectApiKey").orEmpty()
            if (ak.isNotEmpty() && envData?.optBoolean("enabled", false) == true) {
                projectAk = ak
                break
            }
        }
        if (projectAk.isEmpty()) {
            throw IllegalStateException("取项目 AK 失败：云环境未生效，请稍后重试")
        }

        val extra = JSONObject(account.extra.toString())
            .put("meoo_personal_ak", personalAk)
            .put("meoo_project_id", urlId)
            .put("meoo_project_ak", projectAk)
        val updated = account.copy(extra = extra, authInvalid = false)
        com.ribbon.gateway.ui.adapter.UiBridge.pool.update(
            updated.provider, updated.uid
        ) { cur -> cur.copy(extra = updated.extra, authInvalid = false) }
        return updated
    }

    /** AK 缺失时重新签发；已有有效 AK 返回 null。 */
    override suspend fun refresh(account: Account): Account? {
        if (account.extra.optString("meoo_project_ak").isNotEmpty()) return null
        return try {
            issueApiKey(account)
        } catch (e: IllegalStateException) {
            if (e.message?.contains("Cookie 已失效") == true) {
                throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired(e.message ?: "Cookie 失效")
            }
            throw com.ribbon.gateway.channel.RefreshFailure.Other(e.message ?: "签发失败")
        } catch (e: java.io.IOException) {
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
    }

    /** 官方模型列表：{"models":[字符串数组]}。 */
    override suspend fun fetchModels(account: Account): List<String> =
        withContext(Dispatchers.IO) {
            var pak = account.extra.optString("meoo_project_ak")
            // 没有项目 AK 就先用 Cookie 签发，否则列表恒空
            if (pak.isEmpty()) {
                pak = runCatching { issueApiKey(account).extra.optString("meoo_project_ak") }
                    .getOrDefault("")
            }
            if (pak.isEmpty()) return@withContext emptyList()
            val req = Request.Builder()
                .url(API_BASE + EP_MODELS)
                .headers(apiHeaders(pak))
                .get()
                .build()
            try {
                Http.client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        RLog.w("Meoo", "模型列表失败 HTTP " + resp.code)
                        return@withContext emptyList()
                    }
                    val root = runCatching { JSONObject(text) }.getOrNull()
                        ?: return@withContext emptyList()
                    val arr = root.optJSONArray("models") ?: return@withContext emptyList()
                    val out = mutableListOf<JSONObject>()
                    for (i in 0 until arr.length()) {
                        val key = arr.optString(i)
                        if (key.isEmpty()) continue
                        // 官方兼容端点原生支持 tools
                        out.add(JSONObject().put("id", key)
                            .put("name", com.ribbon.gateway.data.ModelCatalog.prettyName(key))
                            .put("supports_tools", true))
                    }
                    if (out.isNotEmpty()) {
                        // 官方列表是完整集：先清旧条目，避免网页版时代的过期 id 残留
                        com.ribbon.gateway.data.ModelCatalog.clear(id)
                        com.ribbon.gateway.data.ModelCatalog.put(
                            com.ribbon.gateway.data.ModelCatalog.beginFetch(id), out)
                    }
                    out.map { it.optString("id") }
                }
            } catch (e: Exception) {
                RLog.e("Meoo", "模型列表失败", e)
                emptyList()
            }
        }

    /** 额度查询：userPointInfo.account.availableBalance，get 取不到时补查 init。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) return@withContext null
        val ent = entitlementGet(cookie) ?: entitlementInit(cookie) ?: return@withContext null
        val account0 = ent.optJSONObject("userPointInfo")?.optJSONObject("account")
        val balance = numOf(account0, "availableBalance", "balance") ?: return@withContext null
        if (balance < 0) return@withContext null
        val planCode = strOf(ent, "planCode")
        val planName = if (planCode.isEmpty() || planCode == "free") displayName
            else "$displayName · $planCode"
        Credits(
            total = balance, unit = "积分",
            packages = listOf(
                CreditPackage(
                    name = planName, remaining = balance, total = balance,
                    used = 0.0, unit = "积分",
                )
            ),
        )
    }

    /** GET entitlement/get 的 data；失败或需登录返回 null。 */
    private suspend fun entitlementGet(cookie: String): JSONObject? =
        entitlementCall(cookie, EP_ENTITLEMENT)

    /** GET entitlement/init 的 data；触发每日登录积分发放。 */
    private suspend fun entitlementInit(cookie: String): JSONObject? =
        entitlementCall(cookie, EP_ENTITLEMENT_INIT)

    private suspend fun entitlementCall(cookie: String, path: String): JSONObject? {
        val req = Request.Builder()
            .url(BASE + path)
            .headers(headers(cookie, "application/json"))
            .get()
            .build()
        return try {
            val resp = Http.client.newCall(req).executeCancellable()
            val text = resp.readTextCancellable()
            if (!resp.isSuccessful) return null
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
            if (isNeedLogin(root)) return null
            root.optJSONObject("data")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            RLog.w("Meoo", "权益接口失败：" + (e.message ?: e.javaClass.simpleName))
            null
        }
    }

    /** 数字或数字字符串转 Double；缺失返回 null。 */
    private fun numOf(o: JSONObject?, vararg keys: String): Double? {
        if (o == null) return null
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            when (val v = o.opt(k)) {
                is Number -> return v.toDouble().takeIf { it.isFinite() }
                is String -> v.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it }
                else -> Unit
            }
        }
        return null
    }

    /** 今日登录积分发放记录。 */
    private data class DailyGrant(val amount: Double, val effectiveMs: Long)

    /** 从 activeGrants 里找 DAILY_LOGIN 发放，取最晚生效时间。 */
    private fun dailyGrantOf(ent: JSONObject): DailyGrant? {
        val grants = ent.optJSONObject("userPointInfo")?.optJSONArray("activeGrants") ?: return null
        for (i in 0 until grants.length()) {
            val g = grants.optJSONObject(i) ?: continue
            if (g.optString("sourceType") != "DAILY_LOGIN") continue
            val total = numOf(g, "totalInitialAmount") ?: 0.0
            var effMs = 0L
            g.optJSONArray("grantDetails")?.let { details ->
                for (j in 0 until details.length()) {
                    val d = details.optJSONObject(j) ?: continue
                    val e = isoMsOf(d.optString("effectiveDate"))
                    if (e > effMs) effMs = e
                }
            }
            return DailyGrant(total, effMs)
        }
        return null
    }

    /** 无时区 ISO 串按上海时区解析为毫秒。 */
    private fun isoMsOf(raw: String): Long = runCatching {
        java.time.LocalDateTime
            .parse(raw.trim().substringBefore('.').take(19))
            .atZone(java.time.ZoneId.of("Asia/Shanghai"))
            .toInstant().toEpochMilli()
    }.getOrDefault(0L)

    private fun todayBeijingStartMs(): Long =
        java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
            .atStartOfDay(java.time.ZoneId.of("Asia/Shanghai"))
            .toInstant().toEpochMilli()

    /** 当前余额；取不到返回 null。 */
    private suspend fun balanceOf(cookie: String): Double? {
        val ent = entitlementGet(cookie) ?: return null
        return numOf(ent.optJSONObject("userPointInfo")?.optJSONObject("account"),
            "availableBalance", "balance")
    }

    /**
     * 每日登录积分：先查发放状态，今日已领直接返回；
     * 未领则 GET init 触发发放，按余额差与发放记录判定结果。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) {
            return@withContext CheckinResult.Failed("账号没有 Cookie，请重新登录")
        }
        val before = entitlementGet(cookie)
            ?: return@withContext CheckinResult.Failed("读不到今日发放状态，本次未签到")
        val todayStart = todayBeijingStartMs()
        val grantBefore = dailyGrantOf(before)
        if (grantBefore != null && grantBefore.effectiveMs >= todayStart) {
            return@withContext CheckinResult.AlreadyClaimed
        }
        if (before.optJSONObject("userPointInfo") == null) {
            return@withContext CheckinResult.Failed("上游没有给出今日发放状态，未发起签到")
        }
        val balBefore = balanceOf(cookie)
        val after = entitlementInit(cookie)
            ?: return@withContext CheckinResult.Failed("触发发放失败，请稍后重试")
        if (!after.optBoolean("initialized", false)) {
            return@withContext CheckinResult.NotEligible("额度尚未初始化")
        }
        val afterFull = entitlementGet(cookie) ?: after
        val grantAfter = dailyGrantOf(afterFull)
        val granted = grantAfter != null && grantAfter.effectiveMs >= todayStart
        val amount = grantAfter?.amount ?: 0.0
        val balAfter = balanceOf(cookie)
        val delta = if (balBefore != null && balAfter != null) balAfter - balBefore else null
        when {
            delta != null && delta > 0.0 -> CheckinResult.Claimed(delta, "积分")
            granted && amount > 0.0 && delta == null -> CheckinResult.Claimed(amount, "积分")
            else -> CheckinResult.Failed("上游已初始化，但今日没有发放积分记录")
        }
    }

    /** 网页登录捕获体 → 账号，cookie 即凭据。 */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val cookie = CookieCredential.split(raw).cookie
            if (cookie.isEmpty()) return@withContext null
            val me = userMe(cookie) ?: return@withContext null
            val uid = strOf(me, "user_id", "userId", "open_id", "openId", "id")
            if (uid.isEmpty()) return@withContext null
            // 实测上游返回的是 username；nick_name/nickname 是旧字段名，一并兜底
            val nick = strOf(me, "username", "nick_name", "nickName", "nickname", "name", "user_name")
                .ifEmpty { nickname }
                .ifEmpty { uid }
            Account(
                uid = uid,
                provider = id,
                nickname = nick,
                // 本项目 isUsable 以 accessToken 非空为准，cookie 同时存两份
                accessToken = cookie,
                refreshToken = cookie,
                extra = JSONObject()
                    .put("login_via", "cookie")
                    .put("user_id", strOf(me, "user_id", "userId"))
                    .put("open_id", strOf(me, "open_id", "openId"))
                    .apply { putUserProfile(me) },
            )
        }

    /**
     * 把 userMe 的账号画像落进 extra。
     *
     * 实测返回 21 个字段，这里留有信息量的。
     * 手机号上游给的是明文，只存脱敏形式。
     */
    private fun JSONObject.putUserProfile(me: JSONObject) {
        strOf(me, "auth_provider").takeIf { it.isNotEmpty() }?.let { put("auth_provider", it) }
        strOf(me, "edition").takeIf { it.isNotEmpty() }?.let { put("edition", it) }
        strOf(me, "uk").takeIf { it.isNotEmpty() }?.let { put("uk", it) }
        // status=1 且 restriction_mask=0 表示账号正常；非此组合要能看出来
        me.opt("status")?.let { put("status", it) }
        me.opt("restriction_mask")?.let { put("restriction_mask", it) }
        // 语义未确认：实测 10/12 个号是 frozen，但 status=1 / mask=0 都正常，
        // 不当作风控依据，只落盘供排查。
        strOf(me, "freeze_status").takeIf { it.isNotEmpty() }?.let { put("freeze_status", it) }
        strOf(me, "phone").takeIf { it.length >= 11 }
            ?.let { put("phone_masked", it.take(3) + "****" + it.takeLast(4)) }
        strOf(me, "email").takeIf { it.isNotEmpty() }?.let { put("email", it) }
        // entitlementInit 里有套餐信息
        me.optJSONObject("entitlementInit")?.let { e ->
            strOf(e, "currentPlanCode").takeIf { it.isNotEmpty() }?.let { put("plan_code", it) }
            strOf(e, "loginType").takeIf { it.isNotEmpty() }?.let { put("entitlement_login_type", it) }
        }
    }

    /** 用 cookie 取用户信息。 */
    private fun userMe(cookie: String): JSONObject? {
        val req = Request.Builder()
            .url(BASE + EP_USER)
            .headers(headers(cookie, "application/json"))
            .get()
            .build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    RLog.w("Meoo", "用户信息 HTTP " + resp.code)
                    return null
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                if (isNeedLogin(root)) return null
                root?.optJSONObject("data")
            }
        } catch (e: Exception) {
            RLog.e("Meoo", "取用户信息失败", e)
            null
        }
    }
}
