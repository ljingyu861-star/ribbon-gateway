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
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.auth.LoomyLogin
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
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Loomy（科大讯飞星火）：对话走 loomyad.xunfei.cn，账号走 account.xfinfr.com。
 * 业务码 "000000" 为成功；鉴权用 Authorization Bearer + token 双头；模型名带倍率需拆分。
 */
object LoomyChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, SmsProtocol {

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
    override val loginKind = Channel.LoginKind.SMS

    /** 主域名（含 /api/v1 前缀）。 */
    private const val BASE = "https://loomyad.xunfei.cn/api/v1"

    /** 会话校验端点：确认 session 在上游仍然有效。 */
    private const val SESSION_CHECK_URL = "https://loomy.xunfei.cn/api/workspace/auth/me"

    /** 会话校验通过后本地到期时间顺延的时长。 */
    private const val SESSION_EXTEND_MS = 30 * 24 * 3600_000L

    /** 业务成功码。注意是**字符串**，不是数字 0。 */
    private const val OK_CODE = "000000"

    /** 凭据失效的业务码（HTTP 仍是 200）。 */
    private const val CODE_AUTH_FAIL = "100002"

    private const val EP_CHAT = "/chat/completions"

    private const val EP_BALANCE = "/points/balance"

    private const val EP_MODELS = "/models"

    /** 新手任务列表路径。 */
    private const val EP_TASKS = "/onboarding/tasks"

    /** 每日额度初始化（签到语义），POST body {}。 */
    private const val EP_FIRST_LOGIN = "/points/first-login"

    /** 新手任务完成上报路径。 */
    private const val EP_TASK_COMPLETE = "/onboarding/tasks/complete"

    /** 邀请码绑定状态/绑定路径。 */
    private const val EP_ACTIVATION = "/points/activation"

    /** 积分流水查询（含余额字段）。 */
    private const val EP_POINTS_RECORDS = "/points/records?pageNo=1&pageSize=1&recordType=all"

    /** 我的邀请码列表路径。 */
    private const val EP_INVITATION_CODES = "/invitation-codes"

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
            } catch (e: Exception) {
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
     * 额度查询：GET /points/balance。业务码是字符串 "000000"。
     * balance = 永久积分，dailyBalance = 每日积分（隔天重置），
     * availableBalance = 可用总额（balance + dailyBalance）。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = BASE + EP_BALANCE
        try {
            val req = Request.Builder()
                .url(url)
                .headers(headers(account).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null

            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            // 业务码是字符串 "000000"，不是数字
            if (o.optString("code") != OK_CODE) return@withContext null
            val data = o.optJSONObject("data") ?: return@withContext null

            // 三个余额字段全缺判失败，不落 0（0 的语义是已用光）
            if (!data.has("balance") && !data.has("dailyBalance") &&
                !data.has("availableBalance")
            ) {
                return@withContext null
            }
            val permanent = data.optDouble("balance", 0.0)
            val daily = data.optDouble("dailyBalance", 0.0)
            val available = data.optDouble("availableBalance", permanent + daily)

            Credits(
                total = available,
                unit = "积分",
                packages = buildList {
                    if (permanent > 0) add(CreditPackage("永久积分", permanent, permanent, 0.0, "积分"))
                    if (daily > 0) add(CreditPackage("每日积分", daily, daily, 0.0, "积分"))
                },
            )
        } catch (e: Exception) {
            RLog.e("Loomy", "查询积分失败", e)
            null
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
        } catch (e: Exception) {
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
        } catch (e: Exception) {
            RLog.e("Loomy", "模型列表异常", e)
            emptyList()
        }
    }

    // ── 积分与邀请 ────────────────────────────────────────────────────

    /** 业务接口请求头：Accept + token + UA。 */
    private fun bizHeaders(account: Account): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "token" to account.accessToken,
        "User-Agent" to UA,
    )

    /** 业务接口写请求头：多一个 Content-Type。 */
    private fun bizPostHeaders(account: Account): Map<String, String> =
        bizHeaders(account) + mapOf("Content-Type" to "application/json")

    /** GET 业务接口，返回 data 对象；HTTP/业务码失败返回 null。 */
    private fun bizGet(account: Account, path: String): JSONObject? {
        return try {
            val req = Request.Builder()
                .url(BASE + path)
                .headers(bizHeaders(account).toHeaders())
                .get()
                .build()
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                    ?: return null
                if (root.optString("code") != OK_CODE) return null
                root.optJSONObject("data")
            }
        } catch (e: Exception) {
            RLog.w("Loomy", "业务查询失败 $path: ${e.javaClass.simpleName}")
            null
        }
    }

    /** 数字或数字字符串转 Double，非数字返回 null。 */
    private fun numOrNull(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> v.toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    /** 新手任务 key → 中文名。 */
    private val TASK_DEFS = listOf(
        "first_message" to "首次对话",
        "pick_skill" to "选择技能",
        "generate_ppt" to "生成 PPT",
        "set_schedule" to "设置日程",
        "install_skill" to "安装技能",
        "configure_remote" to "配置远程",
        "create_soul" to "创建人格",
        "share_soul" to "分享人格",
    )

    /** 新手任务状态：key → (中文名, 是否完成)。 */
    data class TaskState(
        val done: LinkedHashMap<String, Pair<String, Boolean>>,
        val earned: Double,
        val total: Double,
    ) {
        val doneCount: Int get() = done.count { it.value.second }
        val allDone: Boolean get() = done.isNotEmpty() && done.all { it.value.second }
    }

    /** 拉取新手任务列表。 */
    suspend fun fetchTasks(account: Account): TaskState? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(BASE + EP_TASKS)
                .headers(bizHeaders(account).toHeaders())
                .get()
                .build()
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    lastTaskError = "任务列表 HTTP ${resp.code}"
                    return@withContext null
                }
                val root = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                if (root == null) {
                    lastTaskError = "响应不是 JSON"
                    return@withContext null
                }
                if (root.optString("code") != OK_CODE) {
                    lastTaskError = root.optString("desc").ifEmpty { "code=${root.optString("code")}" }
                    return@withContext null
                }
                val d = root.optJSONObject("data") ?: return@withContext null
                val bag = d.optJSONObject("tasks") ?: return@withContext null
                val done = LinkedHashMap<String, Pair<String, Boolean>>()
                for ((key, label) in TASK_DEFS) {
                    done[key] = label to bag.optBoolean(key, false)
                }
                val keys = bag.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (TASK_DEFS.any { it.first == k }) continue
                    done[k] = k to bag.optBoolean(k, false)
                }
                lastTaskError = ""
                TaskState(
                    done = done,
                    earned = numOrNull(d.opt("earned")) ?: 0.0,
                    total = numOrNull(d.opt("total")) ?: 0.0,
                )
            }
        } catch (e: Exception) {
            lastTaskError = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
            null
        }
    }

    /** 最近一次任务调用的失败原因。成功时为空串。 */
    @Volatile
    var lastTaskError: String = ""
        private set

    /** 完成单个新手任务。 */
    suspend fun completeTask(account: Account, key: String): CheckinResult? =
        withContext(Dispatchers.IO) {
            try {
                val body = JSONObject().put("key", key).toString()
                val req = Request.Builder()
                    .url(BASE + EP_TASK_COMPLETE)
                    .headers(bizPostHeaders(account).toHeaders())
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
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
                    val d = root.optJSONObject("data") ?: return@withContext null
                    if (d.optBoolean("alreadyCompleted", false)) {
                        return@withContext CheckinResult.AlreadyClaimed
                    }
                    val points = numOrNull(d.opt("points")) ?: numOrNull(d.opt("reward")) ?: 0.0
                    CheckinResult.Claimed(points, "积分")
                }
            } catch (e: Exception) {
                CheckinResult.Failed("${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            }
        }

    /** 一键补齐未完成的新手任务，返回结果摘要。 */
    suspend fun completeAllTasks(account: Account): String {
        val st = fetchTasks(account) ?: return "读不到任务列表：" + lastTaskError
        if (st.allDone) {
            return "新手任务已全部完成（${st.earned.toInt()}/${st.total.toInt()}）"
        }
        var claimed = 0
        var failed = 0
        for (key in TASK_DEFS.map { it.first }) {
            if (st.done[key]?.second == true) continue
            when (completeTask(account, key)) {
                is CheckinResult.Claimed -> claimed++
                is CheckinResult.AlreadyClaimed -> { }
                else -> failed++
            }
        }
        val after = fetchTasks(account)
        val doneCount = after?.doneCount ?: st.doneCount
        val totalCount = (after?.done ?: st.done).size.coerceAtLeast(TASK_DEFS.size)
        return "任务完成 $doneCount/$totalCount，本轮领取 $claimed，失败 $failed"
    }

    /** 每账号邀请码绑定互斥锁：同号并发不重复绑定。 */
    private val inviteLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    /** 邀请码绑定状态（activated / appliedInvitationCode）。 */
    suspend fun activationStatus(account: Account): JSONObject? = withContext(Dispatchers.IO) {
        bizGet(account, EP_ACTIVATION)
    }

    /** 绑定结果。 */
    data class ActivationOutcome(
        val ok: Boolean,
        val alreadyActivated: Boolean,
        val balance: Int,
        val appliedCode: String,
        val message: String,
    )

    /** 绑定邀请码。每账号只能绑一个；已激活时不再 POST。 */
    suspend fun activateWithCode(account: Account, code: String): ActivationOutcome =
        withContext(Dispatchers.IO) {
            val clean = code.trim().uppercase()
            if (clean.isEmpty()) return@withContext ActivationOutcome(false, false, 0, "", "邀请码为空")
            val lock = inviteLocks.computeIfAbsent(account.uid) { kotlinx.coroutines.sync.Mutex() }
            lock.lock()
            try {
                val latest = com.ribbon.gateway.ui.adapter.UiBridge.pool.get(id, account.uid) ?: account
                // 锁内先查激活状态：已绑定则直接返回，不重复 POST
                activationStatus(latest)?.let { st ->
                    val d = st.optJSONObject("data") ?: st
                    val already = d.optBoolean("alreadyActivated", false)
                    val applied = d.optString("appliedInvitationCode")
                    if (already || applied.isNotEmpty()) {
                        return@withContext ActivationOutcome(
                            ok = true,
                            alreadyActivated = true,
                            balance = numOrNull(d.opt("currentBalance"))?.toInt() ?: 0,
                            appliedCode = applied,
                            message = "该账号已绑定过邀请码",
                        )
                    }
                }
                val body = JSONObject().put("inviteCode", clean).toString()
                val req = Request.Builder()
                    .url(BASE + EP_ACTIVATION)
                    .headers(bizPostHeaders(latest).toHeaders())
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                Http.client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext ActivationOutcome(false, false, 0, "", "HTTP ${resp.code}")
                    }
                    val root = runCatching { JSONObject(text) }.getOrNull()
                        ?: return@withContext ActivationOutcome(false, false, 0, "", "响应不是 JSON")
                    if (root.optString("code") != OK_CODE) {
                        return@withContext ActivationOutcome(false, false, 0, "",
                            root.optString("desc").ifEmpty { "code=${root.optString("code")}" })
                    }
                    val d = root.optJSONObject("data")
                        ?: return@withContext ActivationOutcome(false, false, 0, "", "响应缺少 data 字段")
                    val hasRequiredFields =
                        d.has("alreadyActivated") || d.has("appliedInvitationCode")
                    if (!hasRequiredFields) {
                        return@withContext ActivationOutcome(false, false, 0, "", "响应 data 缺少必要字段")
                    }
                    val already = d.optBoolean("alreadyActivated", false)
                    ActivationOutcome(
                        ok = true,
                        alreadyActivated = already,
                        balance = numOrNull(d.opt("currentBalance"))?.toInt() ?: 0,
                        appliedCode = d.optString("appliedInvitationCode").orEmpty(),
                        message = if (already) "该账号已绑定过邀请码" else "邀请码已绑定",
                    )
                }
            } catch (e: Exception) {
                ActivationOutcome(false, false, 0, "", "${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            } finally {
                lock.unlock()
            }
        }

    /** 积分余额：可用 / 永久 / 今日，缺失为 -1。 */
    suspend fun pointsBalance(account: Account): Triple<Int, Int, Int>? =
        withContext(Dispatchers.IO) {
            val d = bizGet(account, EP_POINTS_RECORDS) ?: return@withContext null
            Triple(
                d.optInt("availableBalance", -1),
                d.optInt("balance", -1),
                d.optInt("dailyBalance", -1),
            )
        }

    /** 我的邀请码：code / 已用次数 / 上限。 */
    suspend fun invitationCodes(account: Account): List<Triple<String, Int, Int>> =
        withContext(Dispatchers.IO) {
            val d = bizGet(account, EP_INVITATION_CODES) ?: return@withContext emptyList()
            val arr = d.optJSONArray("list") ?: return@withContext emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val code = o.optString("inviteCode")
                if (code.isEmpty()) return@mapNotNull null
                Triple(code, o.optInt("usedCount", 0), o.optInt("maxUses", 0))
            }
        }

    // ── 短信登录（account.xfinfr.com）──────────────────────────────────

    /** 发码返回的 msgid，按手机号暂存，提交时回传。 */
    private val pendingMsgIds = ConcurrentHashMap<String, String>()

    /** POST /login/phone/sendMsgCode，param = {ccode:"86", phone, expire:300}。 */
    override suspend fun sendCode(phone: String): Unit = withContext(Dispatchers.IO) {
        when (val r = LoomyLogin.sendCode(phone)) {
            is LoomyLogin.SendResult.Ok -> {
                pendingMsgIds[phone] = r.msgId
                Unit
            }
            is LoomyLogin.SendResult.Fail -> error(r.message)
        }
    }

    /** POST /login/phone/checkCode，param = {ccode:"86", phone, mcode, msgid, expire:1209600}。 */
    override suspend fun submit(phone: String, code: String): Account = withContext(Dispatchers.IO) {
        val msgId = pendingMsgIds.remove(phone) ?: error("请先获取短信验证码")
        when (val r = LoomyLogin.loginByCode(phone, code, msgId)) {
            is LoomyLogin.LoginResult.Ok -> r.account
            is LoomyLogin.LoginResult.Fail -> error(r.message)
        }
    }
    /** 续期：上游没有换票接口，校验 session 仍有效后顺延本地到期时间。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        if (account.accessToken.isEmpty()) return@withContext null
        val req = Request.Builder()
            .url(SESSION_CHECK_URL)
            .header("token", account.accessToken)
            .header("Accept", "application/json")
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
            val now = TimeSource.millis()
            account.copy(expiresAtMs = now + SESSION_EXTEND_MS, issuedAtMs = now)
        }
    }
}
