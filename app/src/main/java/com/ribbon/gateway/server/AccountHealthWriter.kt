package com.ribbon.gateway.server

import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.ErrorClearPolicy
import com.ribbon.gateway.store.PolicyDecision

/**
 * 账号健康写回：从 [GatewayServer] 抽出的健康状态机职责（401 当场续期、
 * 成功清错误、按失败分类写冷却/风控/凭据状态、判断失败是否算账号故障）。
 *
 * 单独成类的原因：原 GatewayServer 同时承担 HTTP 协议、重试游标与健康写回，
 * 文件 1500+ 行；健康口径独立后可单测、也便于核对快照与续期边界。
 */
class AccountHealthWriter(
    private val pool: com.ribbon.gateway.store.AccountPool,
    private val renewAction: (suspend (Account) -> Account?)?,
) {
    /** 401 后当场续期一次；续期成功返回 true，账号已恢复、不再标凭据失效。 */
    fun renewAfterAuthInvalid(account: Account): Boolean {
        val renew = renewAction ?: return false
        val latest = pool.get(account.provider, account.uid) ?: return false
        // 走 AccountStore.renewOne：同号续期锁、锁内重读池、NonCancellable 写回都在那里
        val renewed = runCatching {
            kotlinx.coroutines.runBlocking { renew(latest) }
        }.getOrNull() ?: return false
        pool.update(account.provider, account.uid) { cur ->
            cur.copy(
                accessToken = renewed.accessToken,
                refreshToken = renewed.refreshToken,
                expiresAtMs = renewed.expiresAtMs,
                issuedAtMs = renewed.issuedAtMs,
                refreshExpiresAtMs = renewed.refreshExpiresAtMs,
                // extra 按键合并，不整字段覆盖：各渠道的 refresh() 返回的 extra 可能只带部分键，
                // 整覆盖会丢 device_id / machine_id 等（与 AccountStore.renewOneLocked 同口径）
                extra = if (renewed.extra.length() > 0)
                    org.json.JSONObject(cur.extra.toString()).also { merged ->
                        renewed.extra.keys().forEach { k -> merged.put(k, renewed.extra[k]) }
                    }
                else cur.extra,
                authInvalid = false,
                lastErrorKind = "",
                lastErrorMsg = "",
            )
        } ?: return false
        // 一次性票渠道：新票落盘前进程被杀就丢了
        val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(account.provider)
        if (ch != null && ch.refreshPolicy().oneShot) pool.save()
        return true
    }

    /** 成功请求后清掉账号的上次错误标记。原子读改写。 */
    fun clearAccountError(account: Account) {
        pool.update(account.provider, account.uid) { latest ->
            // 只清一次性错误；限流/额度/模型类有独立到期字段，保留原因供界面显示
            if (latest.lastErrorKind.isEmpty() || !ErrorClearPolicy.shouldClearOnSuccess(latest.lastErrorKind)) latest
            else latest.copy(lastErrorMsg = "", lastErrorKind = "")
        }
    }

    /**
     * 这类失败不在这里推熔断（AuthInvalid 另走续期判断，也不在该处推）。
     *
     * - ParamError / ModelGone / Unknown / Queued：请求侧问题、网络抖动或上游排队
     * - RateLimited / ModelRateLimited / Quota：writeBackHealth 已写冷却，推熔断是重复惩罚
     * - ClientFingerprint：客户端指纹被拒（按账号派生指纹的渠道换号可能有效，但不属熔断惩罚）
     * - PolicyBlocked：由 writeBackHealth/PolicyDecision 决定短冷却或风控，不重复推熔断
     */
    fun notAnAccountFailure(kind: ErrorKind): Boolean = when (kind) {
        ErrorKind.ParamError, ErrorKind.ModelGone, ErrorKind.Unknown, ErrorKind.Queued,
        ErrorKind.RateLimited, ErrorKind.ModelRateLimited, ErrorKind.Quota,
        ErrorKind.ClientFingerprint, ErrorKind.PolicyBlocked -> true
        else -> false
    }

    /**
     * 失败分类写回账号健康字段。原子读改写，防覆盖并发续期。
     * 模型级错误（403/404）只记 lastError，不标凭据失效。
     */
    fun writeBackHealth(
        account: Account, kind: ErrorKind, reason: String, model: String,
        retryAfterSec: Long = 0L,
        alreadyTriedRenew: Boolean = false,
        /** 上游原始错误体（如有）：reason 若只是通用展示文案，靠原文里的业务码/风控关键词判风险。 */
        rawText: String = "",
    ) {
        // 401 先当场续期一次：续期成功说明只是票据过期，不标凭据失效。
        // alreadyTriedRenew：调用方已经试过并失败了，这里不再重复打上游。
        if (kind == ErrorKind.AuthInvalid && !alreadyTriedRenew &&
            renewAfterAuthInvalid(account)) return
        // 401 写回前校验快照：这个请求用旧 token 发出，期间若已被别的路径续期换新，
        // 这个 401 反映的是旧 token 的失效、已经处理过了，不能再把账号标死
        if (kind == ErrorKind.AuthInvalid) {
            val cur = pool.get(account.provider, account.uid)
            if (!com.ribbon.gateway.store.CredentialSnapshot.isStillCurrent(
                    snapshotTok = account.accessToken, snapshotExp = account.expiresAtMs,
                    currentTok = cur?.accessToken, currentExp = cur?.expiresAtMs,
            )) {
                RLog.w("GatewayServer", "401 写回跳过：${account.uid.take(8)} 的凭据已被续期换新")
                return
            }
        }
        val now = com.ribbon.gateway.core.TimeSource.millis()
        val prefs = com.ribbon.gateway.data.StrategyPrefs
        // 上游给了重置时间就按它冷却（不超过本地上限），没给用本地默认
        val raMs = retryAfterSec * 1000L
        // Trae 模型后缀是请求侧别名，冷却键统一用上游基础模型名
        val healthModel = if (account.provider == "trae") model.substringBefore("__") else model
        pool.update(account.provider, account.uid) { latest ->
            when (kind) {
                ErrorKind.AuthInvalid -> {
                    // 续期刚失败时 renewOneLocked 已写「登录已失效，请重新登录」这类真因；
                    // 这里用对话 401 的 reason（HTTP 401: …）覆盖会让用户看不出是票作废还是网络抖动。
                    // 池内已是 AuthInvalid 且带更具体文案时保留。
                    val keepReason = latest.authInvalid &&
                        latest.lastErrorKind == ErrorKind.AuthInvalid.name &&
                        latest.lastErrorMsg.isNotEmpty()
                    latest.copy(
                        authInvalid = true,
                        lastErrorKind = kind.name,
                        lastErrorMsg = if (keepReason) latest.lastErrorMsg else reason,
                    )
                }
                ErrorKind.RateLimited -> latest.copy(
                    rateLimitedUntilMs = (now + (if (raMs > 0) raMs else prefs.rateLimitCooldownMs))
                        .coerceAtMost(now + prefs.accountCooldownCapMs),
                    lastErrorKind = kind.name, lastErrorMsg = reason,
                )
                // 单模型限流只冷却该模型
                ErrorKind.ModelRateLimited -> latest.copy(
                    modelCooldown = latest.modelCooldown +
                        (healthModel to (now + (if (raMs > 0) raMs else prefs.modelCooldownMs))
                            .coerceAtMost(now + prefs.modelCooldownCapMs)),
                    lastErrorKind = kind.name, lastErrorMsg = reason,
                )
                // 额度用尽：整号冷却到本地默认时长，避免每个请求都先撞它一次
                ErrorKind.Quota -> latest.copy(
                    rateLimitedUntilMs = (now + prefs.rateLimitCooldownMs)
                        .coerceAtMost(now + prefs.accountCooldownCapMs),
                    lastErrorKind = kind.name, lastErrorMsg = reason,
                )
                // 策略拦截标风控，沿用限流冷却时长，到期自动解除。
                // 判定文本同时看 reason 和上游原文：渠道常把 reason 填成通用展示文案。
                ErrorKind.PolicyBlocked -> {
                    val riskText = if (rawText.isBlank()) reason else "$reason\n$rawText"
                    if (PolicyDecision.isAccountRisk(riskText)) {
                        // 明确指向账号的风控（封禁/非官方客户端等）
                        latest.copy(
                            riskFlagged = true,
                            riskClearAt = (now + prefs.rateLimitCooldownMs)
                                .coerceAtMost(now + prefs.accountCooldownCapMs),
                            lastErrorKind = kind.name, lastErrorMsg = reason,
                        )
                    } else {
                        // 不在 isAccountRisk 关键词里的 PolicyBlocked（如小浣熊的部分拦截）：
                        // 只短冷却，不标风控，免得污染问题账号页。buddy 11140 已改为标风控。
                        latest.copy(
                            rateLimitedUntilMs = (now + minOf(prefs.rateLimitCooldownMs, PolicyDecision.CONTENT_COOLDOWN_CAP_MS))
                                .coerceAtMost(now + prefs.accountCooldownCapMs),
                            lastErrorKind = kind.name, lastErrorMsg = reason,
                        )
                    }
                }
                // Unknown 是网络抖动 / 上游断流 / 排队这类「不是账号的错」：
                // 写 lastErrorKind 会让账号卡挂 24h 红标（渠道的断流错误帧就归这类）。
                // 不记，让账号状态保持干净。
                ErrorKind.Unknown -> latest
                // 其余（含 ModelGone/ParamError）只记错误，不动账号状态
                else -> latest.copy(lastErrorKind = kind.name, lastErrorMsg = reason)
            }
        }
    }
}
