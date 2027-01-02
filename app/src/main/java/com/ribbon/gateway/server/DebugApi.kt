package com.ribbon.gateway.server

import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.data.BreakerState
import com.ribbon.gateway.data.Breakers
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountStatusKind
import org.json.JSONArray
import org.json.JSONObject

/**
 * 调试接口（`/v1/debug/` 下）：把网关内部状态摊开，并允许做运维操作。
 *
 * **只在调试模式开着、请求通过 API Key 鉴权、且来自本机回环地址时可用**，否则一律 404/401
 * （见 [GatewayServer] 的入口校验）。账号输出走 [safeJson]——去掉凭据字段后输出。
 *
 * 查：账号全字段与主状态、熔断器、路由解析、渠道能力、各类最近错误、汇总。
 * 操作：重置熔断、解除账号标记、强制续期、强制查额度、改优先级、启停、删除。
 */
class DebugApi(
    private val pool: com.ribbon.gateway.store.AccountPool,
    private val router: Router,
    /** 绑定到 AccountStore 的操作；null = 该操作不可用。 */
    private val ops: Ops,
    /** 模型不可用缓存快照（键 → 到期时刻 ms）；由 GatewayServer 绑定，未绑定时为空。 */
    private val modelGone: () -> Map<String, Long> = { emptyMap() },
) {

    /** 由 RibbonApp 绑定到 AccountStore。 */
    class Ops(
        val unblock: (Account) -> Unit,
        val renew: suspend (Account, Boolean) -> Account?,
        val refreshCredits: suspend (Account) -> Any?,
        val setPriority: (Account, Int) -> Unit,
        val setEnabled: (Account, Boolean) -> Unit,
        val remove: (Account) -> Unit,
        /** 读原始日志（每次尝试一行，含失败原文）。 */
        val logs: () -> List<String>,
        val requestSummary: () -> Map<String, Any>,
        /** 最近的请求记录（含请求/返回原文），排障用。 */
        /** 最近的请求记录（成功 + 失败各取，最新在前），含请求/返回原文。 */
        val recentRecords: (Int) -> List<RequestRecord>,
    )

    /** 返回 null = 路径不是调试接口（交给主路由）。 */
    fun handle(method: String, path: String, query: Map<String, String>, body: JSONObject?): JSONObject? {
        if (!path.startsWith("/v1/debug")) return null
        val sub = path.removePrefix("/v1/debug").ifEmpty { "/" }
        val now = TimeSource.millis()
        return try {
            when {
                sub == "/state" && method == "GET" -> state(now)
                sub == "/accounts" && method == "GET" -> accounts(query, now)
                sub == "/account" && method == "GET" -> account(query, now)
                sub == "/breakers" && method == "GET" -> breakers()
                sub == "/route" && method == "GET" -> route(query)
                sub == "/channels" && method == "GET" -> channels()
                sub == "/errors" && method == "GET" -> errors()
                sub == "/health" && method == "GET" -> health(now)
                sub == "/stats" && method == "GET" -> stats()
                sub == "/summary" && method == "GET" -> {
                    val s = ops.requestSummary()
                    val rj = JSONObject()
                    @Suppress("UNCHECKED_CAST")
                    for ((k, v) in (s["failReasons"] as? List<Pair<String, Long>>).orEmpty()) rj.put(k, v)
                    ok(JSONObject().put("note", "按「请求」统计(重启清零)：一次请求换多个号最终成功算一次成功")
                        .put("totalRequests", s["totalRequests"])
                        .put("okRequests", s["okRequests"])
                        .put("successPct", s["successPct"])
                        .put("failReasons", rj))
                }
                sub == "/logs" && method == "GET" -> {
                    val n = (query["limit"]?.toIntOrNull() ?: 200).coerceIn(1, 500)
                    ok(JSONObject().put("items", JSONArray().apply {
                        ops.logs().take(n).forEach { put(it) }
                    }))
                }
                sub == "/records" && method == "GET" -> {
                    // 最近请求记录（含请求/返回原文）：排障时看客户端发了什么、上游回了什么
                    val n = (query["limit"]?.toIntOrNull() ?: 20).coerceIn(1, 200)
                    val provider = query["provider"]
                    val failedOnly = query["failed"] == "1"
                    val list = ops.recentRecords(n * 3)
                        .filter { provider == null || it.provider == provider }
                        .filter { !failedOnly || !it.ok }
                        .take(n)
                    ok(JSONObject().put("items", JSONArray().apply {
                        list.forEach { r -> put(JSONObject()
                            .put("atMs", r.atMs)
                            .put("provider", r.provider)
                            .put("model", r.model)
                            .put("ok", r.ok)
                            .put("accountKey", r.accountKey)
                            .put("error", r.error)
                            .put("attempts", r.attempts)
                            .put("requestBody", r.requestBody)
                            .put("responseBody", r.responseBody)) }
                    }))
                }
                sub == "/op" && method == "POST" -> op(body, now)
                else -> err(404, "no_such_debug_endpoint", "未知调试接口 $method $sub")
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            err(500, "debug_error", e.message ?: e.javaClass.simpleName)
        }
    }

    // ── 查 ──────────────────────────────────────────────────────────

    /** 汇总：账号数、按渠道、按主状态。 */
    private fun state(now: Long): JSONObject {
        val all = pool.all()
        val byProvider = JSONObject()
        val byStatus = JSONObject()
        all.groupBy { it.provider }.forEach { (p, list) ->
            val j = JSONObject()
                .put("total", list.size)
                .put("enabled", list.count { it.enabled })
                .put("authInvalid", list.count { it.authInvalid })
                .put("risk", list.count { it.riskActive(now) })
                .put("cooling", list.count { now < it.rateLimitedUntilMs })
                .put("noCredits", list.count { it.noCreditsNow(now) })
            byProvider.put(p, j)
        }
        all.groupBy {
            AccountStatusKind.of(it, now, breakerOf(it),
                supportsRefresh = com.ribbon.gateway.channel.ChannelRegistry.byId(it.provider)?.refreshPolicy()?.supported ?: false).kind.name
        }.forEach { (k, v) ->
            byStatus.put(k, v.size)
        }
        return ok(JSONObject()
            .put("accounts", all.size)
            .put("byProvider", byProvider)
            .put("byStatus", byStatus)
            .put("breakers", Breakers.default.snapshot().count { it.second != BreakerState.CLOSED })
            // 原先这里硬编码 JSONObject()，字段永远是空的；接入真实快照后输出
            // 「provider/model(规范化键) → 剩余毫秒」，排障时能看出谁被标了不可用。
            .put("modelGoneCache", JSONObject().apply {
                modelGone().forEach { (k, until) ->
                    put(k, (until - now).coerceAtLeast(0L))
                }
            }))
    }

    /** 账号列表。?provider= 过滤；?limit= 限制条数（默认 200）。 */
    private fun accounts(query: Map<String, String>, now: Long): JSONObject {
        val provider = query["provider"]
        val limit = (query["limit"]?.toIntOrNull() ?: 200).coerceIn(1, 2000)
        val all = pool.all().filter { provider == null || it.provider == provider }
        val arr = JSONArray()
        all.take(limit).forEach { acc ->
            val st = breakerStateOf(acc)
            val status = AccountStatusKind.of(
                acc, now, st.first, st.second,
                supportsRefresh = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)?.refreshPolicy()?.supported ?: false)
            arr.put(safeJson(acc)
                .put("status", status.kind.name)
                .put("statusDetail", status.detail)
                .put("needsManual", status.needsManual)
                .put("breaker", st.first.name)
                .put("breakerRemainMs", st.second))
        }
        return ok(JSONObject()
            .put("total", all.size)
            .put("returned", arr.length())
            .put("items", arr))
    }

    /** 单个账号全字段。?provider=&uid= */
    private fun account(query: Map<String, String>, now: Long): JSONObject {
        val provider = query["provider"] ?: return err(400, "missing_param", "需要 provider")
        val uid = query["uid"] ?: return err(400, "missing_param", "需要 uid")
        val acc = pool.get(provider, uid) ?: return err(404, "not_found", "账号不存在")
        val st = breakerStateOf(acc)
        val status = AccountStatusKind.of(
                acc, now, st.first, st.second,
                supportsRefresh = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)?.refreshPolicy()?.supported ?: false)
        return ok(safeJson(acc)
            .put("status", status.kind.name)
            .put("statusDetail", status.detail)
            .put("needsManual", status.needsManual)
            .put("breaker", st.first.name)
            .put("breakerRemainMs", st.second)
            .put("modelCooldown", JSONObject(acc.modelCooldown))
            .put("lastErrors", errorsOf(provider, uid)))
    }

    private fun breakers(): JSONObject {
        val arr = JSONArray()
        Breakers.default.snapshot().forEach { (key, st, remain) ->
            arr.put(JSONObject()
                .put("key", key)
                .put("provider", key.substringBefore('/'))
                .put("uid", key.substringAfter('/', ""))
                .put("state", st.name)
                .put("remainMs", remain))
        }
        return ok(JSONObject().put("items", arr))
    }

    /**
     * 路由解析（只读、无副作用）。
     *
     * 注意这里展示的是 [Router.resolve] 的原始候选集合（不调用会推进轮询计数器或消费
     * 半开熔断许可的 orderCandidates/pick）。真正发送前网关还会按策略排序、过滤冷却/熔断。
     */
    private fun route(query: Map<String, String>): JSONObject {
        val model = query["model"] ?: return err(400, "missing_param", "需要 model")
        val session = query["session"].orEmpty()
        val r = router.resolve(model, session)
        val now = TimeSource.millis()
        return ok(JSONObject()
            .put("model", model)
            .put("provider", r.provider ?: JSONObject.NULL)
            .put("upstreamModel", r.model)
            .put("group", r.group?.id ?: JSONObject.NULL)
            .put("sticky", router.stickyOf(session) ?: JSONObject.NULL)
            .put("note", "candidates 为解析出的候选集合(index 非发送顺序)；实际选号会再按策略排序并过滤冷却/熔断")
            .put("candidates", JSONArray().apply {
                r.candidates.forEachIndexed { i, acc ->
                    put(JSONObject()
                        .put("index", i)
                        .put("provider", acc.provider)
                        .put("uid", acc.uid)
                        .put("available", acc.isAvailableAt(now))
                        .put("priority", acc.priority)
                        .put("credits", acc.credits))
                }
            }))
    }

    /** 各渠道的能力与续期策略。 */
    private fun channels(): JSONObject {
        val arr = JSONArray()
        com.ribbon.gateway.channel.ChannelRegistry.all().forEach { ch ->
            val caps = com.ribbon.gateway.channel.capabilitiesOf(ch)
            val refresh = ch.refreshPolicy()
            arr.put(JSONObject()
                .put("id", ch.id)
                .put("displayName", ch.displayName)
                .put("vendor", ch.vendor)
                .put("supportsRefresh", caps.supportsRefresh)
                .put("supportsCredits", caps.supportsCredits)
                .put("supportsCheckin", caps.supportsCheckin)
                .put("creditUnit", caps.creditUnit)
                .put("refreshOneShot", refresh.oneShot)
                .put("accounts", pool.byProvider(ch.id).size))
        }
        return ok(JSONObject().put("items", arr))
    }

    /** 各类操作的最近错误。 */
    private fun errors(): JSONObject {
        val arr = JSONArray()
        pool.all().forEach { acc ->
            errorsOf(acc.provider, acc.uid).let { if (it.length() > 0) arr.put(it.put("provider", acc.provider).put("uid", acc.uid)) }
        }
        return ok(JSONObject().put("items", arr))
    }

    /** 按渠道汇总当前账号可用情况。usable = 可参与选号（与 isAvailable 同口径），noCredits 同样判 6h 新鲜期。 */
    private fun health(now: Long): JSONObject {
        val arr = JSONArray()
        pool.all().groupBy { it.provider }.forEach { (p, list) ->
            arr.put(JSONObject()
                .put("provider", p)
                .put("accounts", list.size)
                .put("usable", list.count { it.isAvailableAt(now) })
                .put("authInvalid", list.count { it.authInvalid })
                .put("noCredits", list.count { it.noCreditsNow(now) })
                .put("cooling", list.count { now < it.rateLimitedUntilMs }))
        }
        return ok(JSONObject().put("items", arr))
    }

    // ── 操作 ────────────────────────────────────────────────────────

    /**
     * 运维操作。body: {"op": "unblock|renew|credits|priority|enable|disable|remove|resetBreaker|resetAllBreakers",
     * "provider": "...", "uid": "...", "value": ...}
     */
    private fun op(body: JSONObject?, now: Long): JSONObject {
        val b = body ?: return err(400, "missing_body", "需要 JSON body")
        val op = b.optString("op")
        if (op == "resetAllBreakers") {
            Breakers.default.resetAll()
            return ok(JSONObject().put("op", op).put("done", true))
        }
        val provider = b.optString("provider")
        val uid = b.optString("uid")
        if (op == "clearModuleErrors") {
            // 清指定模块的历史错误记录（不影响账号健康字段）。参数：provider 必填，uid 可选
            val targetUid = b.optString("uid").ifEmpty { null }
            val modules = b.optJSONArray("modules")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }
            } ?: listOf(
                com.ribbon.gateway.channel.ChannelErrors.REFRESH,
                com.ribbon.gateway.channel.ChannelErrors.CREDITS,
            )
            val targets = if (targetUid != null) listOfNotNull(pool.get(provider, targetUid)) else pool.byProvider(provider)
            for (acc in targets) for (m in modules) {
                com.ribbon.gateway.channel.ChannelErrors.clearFor(provider, acc.uid, m)
            }
            return ok(JSONObject().put("op", op).put("clearedAccounts", targets.size))
        }
        if (provider.isEmpty() || uid.isEmpty()) return err(400, "missing_param", "需要 provider 与 uid")
        val acc = pool.get(provider, uid) ?: return err(404, "not_found", "账号不存在")
        return when (op) {
            "unblock" -> { ops.unblock(acc); done(op, provider, uid) }
            "resetBreaker" -> { Breakers.default.clear(provider, uid); done(op, provider, uid) }
            "priority" -> {
                val v = b.optInt("value", -1)
                if (v < 0) return err(400, "bad_value", "value 需为 0..999 的整数")
                ops.setPriority(acc, v.coerceIn(0, 999)); done(op, provider, uid)
            }
            "enable" -> { ops.setEnabled(acc, true); done(op, provider, uid) }
            "disable" -> { ops.setEnabled(acc, false); done(op, provider, uid) }
            "remove" -> { ops.remove(acc); done(op, provider, uid) }
            "renew" -> {
                val r = kotlinx.coroutines.runBlocking { ops.renew(acc, true) }
                ok(JSONObject().put("op", op).put("provider", provider).put("uid", uid)
                    .put("renewed", r != null)
                    .put("expiresAtMs", r?.expiresAtMs ?: JSONObject.NULL))
            }
            "credits" -> {
                val r = kotlinx.coroutines.runBlocking { ops.refreshCredits(acc) }
                // 只输出标量；Credits 这类对象原先走 toString() 把整个 data class
                // （含子包明细）摊进响应，形状随实现变。对象只报类名。
                ok(JSONObject().put("op", op).put("provider", provider).put("uid", uid)
                    .put("result", scalarOrTypeName(r)))
            }
            else -> err(400, "unknown_op", "未知操作 $op")
        }
    }

    /**
     * 按日/按渠道的真实请求统计与失败原因——用来解释日志页的健康率。
     * 口径：成功 = requests 里 ok 的部分（百分比即日志页显示的百分比）。
     */
    private fun stats(): JSONObject {
        val days = com.ribbon.gateway.data.DailyLogStore.snapshotDays()
        val ch = LinkedHashMap<String, IntArray>() // 0=calls 1=ok 2=fail 3=warn
        val reasons = LinkedHashMap<String, Int>()
        for (d in days.take(30)) {
            for ((name, c) in d.channels) {
                val cur = ch.getOrPut(name) { IntArray(4) }
                cur[0] += c.calls; cur[1] += c.ok; cur[2] += c.fail
                cur[3] += c.warn
            }
            d.failReasons.forEach { (k, v) -> reasons[k] = (reasons[k] ?: 0) + v }
        }
        val chArr = JSONArray()
        ch.entries.sortedByDescending { it.value[0] }.forEach { (k, v) ->
            // 分母与日志页 DayStats.successRate / StatsView 渠道行一致：ok + fail（不含 warn）
            val valid = v[1] + v[2]
            chArr.put(JSONObject().put("provider", k).put("calls", v[0])
                .put("ok", v[1]).put("failed", v[2]).put("warn", v[3])
                .put("successPct", if (valid > 0) v[1] * 100 / valid else 0))
        }
        val rArr = JSONArray()
        reasons.entries.sortedByDescending { it.value }.take(25).forEach { (k, v) ->
            rArr.put(JSONObject().put("reason", k).put("count", v))
        }
        val dArr = JSONArray()
        for (d in days.take(14)) {
            val rj = JSONObject()
            d.failReasons.entries.sortedByDescending { it.value }.take(12).forEach { (k, v) -> rj.put(k, v) }
            dArr.put(JSONObject().put("day", d.day).put("requests", d.requests)
                .put("ok", d.ok).put("failed", d.failed).put("warn", d.warn)
                .put("failReasons", rj)
                .put("byChannel", JSONObject().apply {
                    d.channels.forEach { (k, c) ->
                        put(k, JSONObject().put("calls", c.calls).put("ok", c.ok).put("fail", c.fail))
                    }
                }))
        }
        return ok(JSONObject().put("channels30d", chArr)
            .put("failReasons30d", rArr).put("recentDays", dArr))
    }

    // ── 工具 ────────────────────────────────────────────────────────

    private fun breakerStateOf(acc: Account): Pair<BreakerState, Long> {
        val key = acc.provider + "/" + acc.uid
        val hit = Breakers.default.snapshot().firstOrNull { it.first == key }
        return (hit?.second ?: BreakerState.CLOSED) to (hit?.third ?: 0L)
    }

    private fun breakerOf(acc: Account): BreakerState = breakerStateOf(acc).first

    private fun errorsOf(provider: String, uid: String): JSONObject {
        val j = JSONObject()
        listOf(
            com.ribbon.gateway.channel.ChannelErrors.CHAT,
            com.ribbon.gateway.channel.ChannelErrors.CREDITS,
            com.ribbon.gateway.channel.ChannelErrors.CHECKIN,
            com.ribbon.gateway.channel.ChannelErrors.REFRESH,
            com.ribbon.gateway.channel.ChannelErrors.MODELS,
        ).forEach { kind ->
            com.ribbon.gateway.channel.ChannelErrors.snapshotFor(provider, uid, kind)?.let {
                j.put(kind, JSONObject().put("message", it.message).put("raw", it.raw).put("atMs", it.atMs))
            }
        }
        return j
    }

    /**
     * 脱敏的账号 JSON：[Account.toJson] 含 access_token / refresh_token，
     * 调试接口绝不能把凭据原文吐出来（即便是本机回环）。
     */
    /** token 的不可逆指纹：SHA-256 前 12 位十六进制。 */
    private fun tokenFingerprint(token: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }

    private fun safeJson(acc: Account): JSONObject {
        val j = acc.toJson()
        val hasAt = acc.accessToken.isNotEmpty()
        val hasRt = acc.refreshToken.isNotEmpty()
        j.remove("access_token")
        j.remove("refresh_token")
        // extra 是各渠道自由写入的杂物箱，里面混着 refresh_token、sid、email、
        // 手机号等凭据/个人信息（TraeLogin 的 putUserInfo、BuddyLogin 的 JWT claims）。
        // 调试接口只放行排查用的非凭据键，其余一律丢弃。
        (j.optJSONObject("extra") ?: JSONObject()).let { raw ->
            val safe = JSONObject()
            for (k in raw.keys()) {
                if (!EXTRA_SAFE_KEYS.contains(k) && !k.startsWith("organization_")) continue
                val v = raw.opt(k)
                if (v is Boolean || v is Number || v is String) safe.put(k, v)
            }
            j.put("extra", safe)
        }
        return j
            .put("hasAccessToken", hasAt)
            // token 指纹：SHA-256 前 12 位，不可逆。用于核对网关持有的 token
            // 是否与导入源一致（排查「同一账号脚本成功、网关 4011」时不泄露凭据）。
            .put("accessTokenFp", if (hasAt) tokenFingerprint(acc.accessToken) else "")
            .put("hasRefreshToken", hasRt)
            .put("expiresAtMs", acc.expiresAtMs)
            .put("refreshExpiresAtMs", acc.refreshExpiresAtMs)
            .put("authInvalid", acc.authInvalid)
            .put("lastErrorKind", acc.lastErrorKind)
            // 含上游原文，可能含敏感字段（请求 id / 账号标识 / 片段路径），仅供本地排查
            .put("lastErrorMsg", acc.lastErrorMsg)
            .put("rateLimitedUntilMs", acc.rateLimitedUntilMs)
            .put("riskFlagged", acc.riskFlagged)
            .put("riskClearAt", acc.riskClearAt)
    }

    /** extra 里允许经调试接口输出的非凭据键（organization_* 前缀另行放行）。 */
    private val EXTRA_SAFE_KEYS: Set<String> = setOf(
        "login_via", "user_id", "account_type", "device_id", "machine_id", "uid", "tenant_id",
        // 各渠道写进 extra 的非凭据排查键（凭据类 sid/email/preferred_username/third_party_identities 不在列）
        "scope", "login_method", "platform", "terminal_type", "app_type", "token_source",
        "email_verified", "auth_time_ms", "username", "login_source", "created_at",
        "is_highest_tier", "last_sign_in_ms", "display_name", "domain_account",
        "login_type", "cookie_expire_ms", "email_masked", "mobile_masked",
    )

    /** 只放行 JSON 标量；其它类型只报类名，不展开内部结构。 */
    private fun scalarOrTypeName(v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is Boolean -> v
        is Number -> v
        is String -> v
        else -> v.javaClass.simpleName.ifEmpty { v.javaClass.name }
    }

    private fun ok(data: JSONObject) = JSONObject().put("ok", true).put("data", data)
    private fun err(code: Int, type: String, message: String) =
        JSONObject().put("ok", false).put("code", code)
            .put("error", JSONObject().put("type", type).put("message", message))

    private fun done(op: String, provider: String, uid: String) =
        ok(JSONObject().put("op", op).put("provider", provider).put("uid", uid).put("done", true))
}
