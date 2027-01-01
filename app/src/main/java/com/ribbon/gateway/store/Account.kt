package com.ribbon.gateway.store

import com.ribbon.gateway.core.TimeSource
import org.json.JSONObject

/**
 * 一个上游账号：身份、凭据、有效期、状态。渠道特有状态放 [extra]，公共层原样存取。
 * 凭据统一放 [accessToken]（Cookie 型也放这里），两段式再加 [refreshToken]；
 * accessToken 为空 = 无凭据。
 */
data class Account(
    /** 稳定标识。同一渠道内唯一，用于查重与写回。 */
    val uid: String,

    /** 渠道 id，对应 [com.ribbon.gateway.channel.Channel.id]。 */
    val provider: String,

    /** 显示名。空串时由界面用 uid 末几位兜底。 */
    val nickname: String = "",

    /** 主凭据。空 = 无凭据，不可用。 */
    val accessToken: String = "",

    /** 刷新令牌。空表示这个渠道不需要。 */
    val refreshToken: String = "",

    /** 凭据到期时间（毫秒）。0 表示永久或未知。 */
    val expiresAtMs: Long = 0L,

    /** 凭据签发时间（毫秒），用于算寿命比例。 */
    val issuedAtMs: Long = 0L,

    /** 上游声明的模型列表。空表示还没拉过。 */
    val knownModels: List<String> = emptyList(),

    /** 用户是否启用。停用的号不参与路由。 */
    val enabled: Boolean = true,

    /** 凭据是否已确认失效（上游拒绝）；与用户主动停用的 [enabled] 分开。 */
    val authInvalid: Boolean = false,

    /**
     * 额度总额标量：-1.0 = 未知或过期，0.0 = 用尽，> 0 = 实际余额。
     * 含分项的完整快照在 [creditDetail]，两者同一次写入更新。
     */
    val credits: Double = -1.0,

    /** 额度快照的查询时间。0 = 从未查过。 */
    val creditsCheckedAtMs: Long = 0L,

    /** 排序优先级。数字越小越靠前。 */
    val priority: Int = 100,

    /** 显示标签（渠道自定义的展示文字）。 */
    val label: String = "",

    /** 上次错误信息（上游原文，给人看）；结构化分类在 [lastErrorKind]。 */
    val lastErrorMsg: String = "",

    /** 上次错误类型（[com.ribbon.gateway.channel.ErrorKind] 的名字）。空 = 未判定。 */
    val lastErrorKind: String = "",

    /** 额度汇总快照。null 表示从未查询过。 */
    val creditDetail: CreditSummary? = null,

    /** 刷新令牌到期时间（毫秒）。0 = 无刷新令牌。 */
    val refreshExpiresAtMs: Long = 0L,

    /**
     * 风控标记。与 [riskClearAtMs] 配合，过清除时间自动解除；
     * 实际状态用 `riskActive(now)` 读。
     */
    val riskFlagged: Boolean = false,

    /** 风控解除时间（毫秒）。0 = 无风控；实际值用 `riskClearAtMs()` 读。 */
    val riskClearAt: Long = 0L,

    /** 限流解除时间（毫秒）。0 = 未限流。 */
    val rateLimitedUntilMs: Long = 0L,

    /** 签到状态快照。null 表示从未查询过。 */
    val checkinInfo: CheckinStatus? = null,

    /** 模型冷却表：model → 冷却解除时间 ms，只冷却被限流的单个模型。 */
    val modelCooldown: Map<String, Long> = emptyMap(),

    /** 上次登录所在的页面 URL（浏览器登录时记录，用于续期）。 */
    val lastKnownPageUrl: String = "",

    /** 企业/组织 ID（部分渠道的账号属于某个企业，计费按企业走）。 */
    val enterpriseId: String = "",

    /** 渠道特有状态，各渠道结构不同；读取方用 `extra.optString("xxx")`，缺失走默认值。 */
    val extra: JSONObject = JSONObject(),
) {
    /**
     * 最近一次**尝试**查额度的时间（成功或失败都算）。
     * 只用于节流（避免每次进页都重打上游），**不能**用来判额度新鲜度——
     * 那要看 [creditsCheckedAtMs]（最近一次成功查到的）。
     */
    val lastCreditsAttemptAtMs: Long
        get() = maxOf(creditsCheckedAtMs, creditDetail?.atMs ?: 0L)

    /** 上次额度查询是否失败，派生自 [creditDetail]。 */
    val creditFailed: Boolean get() = creditDetail?.failed == true

    /** 是否可用（界面用）：凭据可用且不在风控/限流中。 */
    val isAvailable: Boolean
        get() = isAvailableAt(TimeSource.millis())

    /** 与 [isAvailable] 同一判定，可传入时间（选号、测试共用）。 */
    fun isAvailableAt(nowMs: Long): Boolean =
        isUsable(nowMs) && !riskActive(nowMs) &&
            (rateLimitedUntilMs <= 0 || nowMs >= rateLimitedUntilMs) &&
            !noCreditsNow(nowMs)

    /**
     * 上游近期明确返回 0 额度：这类号发请求只会得到「额度不足」，
     * 白白消耗一次尝试。新鲜期内（[NO_CREDITS_FRESH_MS]）不参与选号。
     *
     * 过了新鲜期就放回来再试：额度可能已恢复而定时刷新还没跑到，
     * 试成了会被记成功、额度也会在下一次刷新时更新，不会被永久挡住。
     * 额度未知（-1，从未查过）不算无额度。
     */
    fun noCreditsNow(nowMs: Long = TimeSource.millis()): Boolean =
        credits == 0.0 && creditsCheckedAtMs > 0 &&
            nowMs - creditsCheckedAtMs < NO_CREDITS_FRESH_MS

    /** 指定模型是否处于冷却中；键忽略大小写，选号/换 alt/发送兜底共用此判据。 */
    fun modelCooling(model: String, nowMs: Long = TimeSource.millis()): Boolean =
        modelCooldown.entries.any {
            it.key.equals(model, ignoreCase = true) && it.value > nowMs
        }

    /** 清掉已过期的冷却条目，防止 map 无限膨胀。 */
    fun pruneExpiredCooldown(nowMs: Long = TimeSource.millis()): Account {
        val live = modelCooldown.filterValues { it > nowMs }
        return if (live.size == modelCooldown.size) this else copy(modelCooldown = live)
    }

    /** 现在是否处于风控中：标记为真且清除时间未到。无时间的旧数据在 [fromJson] 加载时已补一小时，这里不再兜底。 */
    fun riskActive(nowMs: Long = TimeSource.millis()): Boolean =
        riskFlagged && riskClearAt > 0 && nowMs < riskClearAt

    /** 风控解除时间；有标记但未设时间时按「现在 + 1 小时」兜底（仅用于显示，判定见 [riskActive]）。 */
    fun riskClearAtMs(nowMs: Long = TimeSource.millis()): Long =
        if (riskClearAt > 0) riskClearAt else if (riskFlagged) nowMs + 3_600_000L else 0L

    fun isUsable(nowMs: Long = TimeSource.millis()): Boolean =
        enabled && !authInvalid && accessToken.isNotEmpty() &&
            (expiresAtMs == 0L || expiresAtMs > nowMs)

    /** 凭据剩余寿命比例（0..1）；签发/到期时间缺失时返回 1（未知不报「快过期」）。 */
    fun lifeFraction(nowMs: Long = TimeSource.millis()): Double {
        if (expiresAtMs <= 0L || issuedAtMs <= 0L || expiresAtMs <= issuedAtMs) return 1.0
        val lifespan = (expiresAtMs - issuedAtMs).toDouble()
        val left = (expiresAtMs - nowMs).toDouble()
        return (left / lifespan).coerceIn(0.0, 1.0)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("uid", uid)
        put("provider", provider)
        put("nickname", nickname)
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("expires_at", expiresAtMs)
        put("issued_at", issuedAtMs)
        put("enabled", enabled)
        put("auth_invalid", authInvalid)
        put("credits", credits)
        put("credits_checked_at", creditsCheckedAtMs)
        put("priority", priority)
        put("label", label)
        put("last_error_msg", lastErrorMsg)
        put("last_error_kind", lastErrorKind)
        put("refresh_expires_at", refreshExpiresAtMs)
        put("risk_active", riskFlagged)
        put("risk_clear_at", riskClearAt)
        put("rate_limited_until", rateLimitedUntilMs)
        put("last_known_page_url", lastKnownPageUrl)
        put("enterprise_id", enterpriseId)
        creditDetail?.let { put("credit_detail", it.toJson()) }
        checkinInfo?.let { put("checkin_info", it.toJson()) }
        if (modelCooldown.isNotEmpty()) {
            put("model_cooldown", JSONObject().apply {
                modelCooldown.forEach { (k, v) -> put(k, v) }
            })
        }
        if (knownModels.isNotEmpty()) put("known_models", org.json.JSONArray(knownModels))
        if (extra.length() > 0) put("extra", extra)
    }

    companion object {
        /** 无额度判定的新鲜期，与额度汇总、路由排序用的 6 小时一致。 */
        const val NO_CREDITS_FRESH_MS = 6 * 3600_000L

        /** 读毫秒时间戳：兼容数字与字符串数字；空串/不可解析回退默认值。 */
        private fun JSONObject.optLongCompat(key: String, def: Long): Long {
            val v = opt(key) ?: return def
            if (v is Number) return v.toLong()
            val s = v.toString().trim()
            if (s.isEmpty()) return def
            return s.toLongOrNull() ?: s.toDoubleOrNull()?.toLong() ?: def
        }

        fun fromJson(o: JSONObject): Account {
            val uid = o.optString("uid")
            // 渠道 id 别名归一；已删除渠道保持原 provider，按 orphan 账号展示。
            val provider = when (val p = o.optString("provider")) {
                "autoclaw" -> "autoclaw-cn"
                "qoder" -> "qodercn"
                else -> p
            }
            // 空 access 时是否用 refresh 回填：只有 cookie 型渠道可以——它们两份同值，
            // 旧包可能只存了 refresh_token。OAuth 渠道两份是不同的票，把 RT 当 AT 会
            // 拿去请求上游直接 401。已注册渠道看它是否支持续期（不支持 = cookie 型）；
            // 未注册渠道（已删渠道的孤儿账号）一律不回填：它们本来就不会被路由，
            // 回填只会让界面误显示为「可用」。
            val cookieStyle = com.ribbon.gateway.channel.ChannelRegistry.byId(provider)
                ?.refreshPolicy()?.supported == false
            // 旧版把 policy_blocked=true 直接落成风控，没带清除时间；这里只认带时间的
            // policy_blocked，否则旧数据会永久风控。
            val riskClearAtRaw = o.optLongCompat("risk_clear_at", o.optLongCompat("risk_until", 0L))
            val policyBlocked = o.optBoolean("policy_blocked", false) && riskClearAtRaw > 0L
            val riskActiveFlag = o.optBoolean("risk_active", policyBlocked)
            // 旧数据风控条目可能没有清除时间：界面文案按「60 分钟后解除」显示，
            // 这里在加载时补上 now+1h 作为锚点，否则 riskActive 永不过期、文案也对不上。
            val riskClearAtResolved = if (riskActiveFlag && riskClearAtRaw <= 0L)
                TimeSource.millis() + 3_600_000L else riskClearAtRaw
            val rawCredits = o.optDouble("credits", -1.0)
            return Account(
                uid = uid,
                provider = provider,
                // 空昵称兜底：provider + uid 末 6 位
                nickname = o.optString("nickname").trim().ifEmpty { "$provider " + uid.takeLast(6) },
                accessToken = o.optString("access_token").ifEmpty {
                    if (cookieStyle) o.optString("refresh_token") else ""
                },
                refreshToken = o.optString("refresh_token"),
                expiresAtMs = o.optLongCompat("expires_at", 0L),
                issuedAtMs = o.optLongCompat("issued_at", 0L),
                knownModels = o.optJSONArray("known_models")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotEmpty) }
                } ?: emptyList(),
                enabled = o.optBoolean("enabled", true),
                authInvalid = o.optBoolean("auth_invalid", false),
                // 旧版额度查询失败会写成 credits=0 且从未记查询时间、也无明细：
                // 按「未知」(-1) 处理，否则会被判成无额度而永不路由。
                credits = if (o.optJSONObject("credit_detail") == null && rawCredits == 0.0 &&
                    o.optLongCompat("credits_checked_at", 0L) == 0L) -1.0 else rawCredits,
                creditsCheckedAtMs = o.optLongCompat("credits_checked_at", 0L),
                priority = o.optInt("priority", 100),
                label = o.optString("label"),
                lastErrorMsg = o.optString("last_error_msg"),
                lastErrorKind = o.optString("last_error_kind"),
                creditDetail = o.optJSONObject("credit_detail")?.let { CreditSummary.fromJson(it) },
                refreshExpiresAtMs = o.optLongCompat("refresh_expires_at", 0L),
                riskFlagged = riskActiveFlag,
                riskClearAt = riskClearAtResolved,
                rateLimitedUntilMs = o.optLongCompat("rate_limited_until", 0L),
                checkinInfo = o.optJSONObject("checkin_info")?.let { CheckinStatus.fromJson(it) },
                modelCooldown = parseModelCooldown(o),
                lastKnownPageUrl = o.optString("last_known_page_url"),
                enterpriseId = o.optString("enterprise_id"),
                extra = (o.optJSONObject("extra") ?: JSONObject()).apply {
                    // 顶层 machine_id/device_id/login_reward_at 收进 extra 供渠道续期与一次性任务用
                    val mid = o.optString("machine_id")
                    val did = o.optString("device_id")
                    if (mid.isNotEmpty() && !has("machine_id")) put("machine_id", mid)
                    if (did.isNotEmpty() && !has("device_id")) put("device_id", did)
                    val reward = o.optLongCompat("login_reward_at", 0L)
                    if (reward > 0 && !has("login_reward_at")) put("login_reward_at", reward)
                },
            )
        }

        /** 模型冷却表：新格式 JSON 对象；旧格式 "model=ts,model=ts" 逗号串。 */
        private fun parseModelCooldown(o: JSONObject): Map<String, Long> {
            o.optJSONObject("model_cooldown")?.let { obj ->
                return obj.keys().asSequence().associateWith { obj.optLong(it, 0L) }
            }
            val raw = o.optString("model_cooldown")
            if (raw.isEmpty()) return emptyMap()
            val out = LinkedHashMap<String, Long>()
            raw.split(",").forEach { kv ->
                val idx = kv.lastIndexOf('=')
                if (idx <= 0) return@forEach
                val k = kv.substring(0, idx).trim()
                val v = kv.substring(idx + 1).trim().toLongOrNull() ?: return@forEach
                if (k.isNotEmpty()) out[k] = v
            }
            return out
        }
    }
}
