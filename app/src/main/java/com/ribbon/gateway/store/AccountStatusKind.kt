package com.ribbon.gateway.store

import com.ribbon.gateway.data.BreakerState
import com.ribbon.gateway.data.DayKey

/**
 * 账号状态页的「一个账号现在怎么了」的判定（纯逻辑，可单独检查）。
 *
 * 状态来源有 5 处：Account 字段、熔断器、各类操作的最近错误、签到、额度。
 * 原来的问题账号页只看 Account 的 3 个字段，熔断中的账号在设置页另一处看。
 * 这里把它们合成一个判定：每个账号给出一个**主状态**（最严重的那个）+ 是否需要人工处理。
 */
object AccountStatusKind {

    /** 主状态，按严重度从高到低排。 */
    enum class Kind {
        /** 凭据失效，需重新登录。 */
        DEAD,

        /** 风控中，到时间自动解除。 */
        RISK,

        /** 凭据已过期且无法续期，需重新登录。 */
        EXPIRED,

        /** 凭据已过期但还能续期：等自动续期即可，渠道关了自动续期时要手动续。 */
        STALE,

        /** 熔断中（连续失败太多），到时间自动试探恢复。 */
        BREAKING,

        /** 账号被用户停用。 */
        DISABLED,

        /** 限流/额度用尽的冷却中，到时间自动恢复。 */
        COOLING,

        /** 账号当前没有额度（上游返回 0），需要充值或等上游发放；不会自动恢复。 */
        NO_CREDITS,

        /** 没有任何异常。 */
        FINE,
    }

    /** 一个账号的状态结论。 */
    data class Status(val kind: Kind, val detail: String, val needsManual: Boolean)

    /**
     * @param breaker 该账号熔断器的状态；null = 没有熔断器（从未用过）
     * @param breakerRemainMs 熔断剩余毫秒
     */
    fun of(
        acc: Account,
        now: Long,
        breaker: BreakerState?,
        breakerRemainMs: Long = 0L,
        supportsRefresh: Boolean = true,
    ): Status = when {
        isCredentialDead(acc, now) -> Status(Kind.DEAD, acc.lastErrorMsg.ifEmpty { "凭据失效" }, true)
        acc.riskActive(now) -> Status(Kind.RISK, "风控中，" + remain(now, acc.riskClearAtMs()), false)
        isCredentialExpired(acc, now, supportsRefresh) ->
            Status(Kind.EXPIRED, "凭据已过期且无法续期", true)
        // 过期但还能续期：原先落到 FINE，既不显示也不参与选号——账号凭空消失，
        // 用户看不到它为什么不见了（渠道关了自动续期时尤其明显）。
        isCredentialStale(acc, now, supportsRefresh) -> Status(
            Kind.STALE,
            "凭据过期，等待自动续期（或点续期）",
            false,
        )
        breaker == BreakerState.OPEN -> Status(
            Kind.BREAKING,
            if (breakerRemainMs > 0) "熔断中，" + remain(now, now + breakerRemainMs)
            else "熔断已到期，下个请求验证后恢复",
            false,
        )
        breaker == BreakerState.HALF_OPEN -> Status(Kind.BREAKING, "恢复中，下一个请求验证", false)
        !acc.enabled -> Status(Kind.DISABLED, "已停用", false)
        now < acc.rateLimitedUntilMs -> Status(Kind.COOLING, "冷却中，" + remain(now, acc.rateLimitedUntilMs), false)
        // 无额度单独一类：它不是「等一会就好」的冷却，需要充值或等上游发额度。
        // 判定必须与选号同口径（noCreditsNow：credits==0 且在 6 小时新鲜期内）：
        // 只看 credits == 0 的话，6 小时前查到的 0 会一直显示「已暂停选号」，
        // 而路由早已放它回去正常接请求——文案与实际行为相反，且永久留在问题列表里。
        acc.noCreditsNow(now) -> Status(
            Kind.NO_CREDITS,
            "无额度（上游返回 0）。已暂停选号；充值或上游发放后点「重查额度」，或等定时刷新",
            false,
        )
        else -> Status(Kind.FINE, "", false)
    }

    /** 页面上要不要列出这个账号：有异常的才列，正常的和停用的不列。 */
    fun shouldList(status: Status): Boolean =
        status.kind != Kind.FINE && status.kind != Kind.DISABLED

    /** 排序：需要人工处理的排前面，其次按严重度。 */
    fun order(status: Status): Int =
        (if (status.needsManual) 0 else 100) + status.kind.ordinal

    private fun remain(now: Long, until: Long): String {
        val ms = until - now
        if (ms <= 0) return "即将解除"
        val s = ms / 1000
        // 分钟向上取整：剩 61 秒显示「2 分钟」而不是「1 分钟」，避免显示 0 分钟
        return if (s < 60) s.toString() + " 秒后解除"
        else ((s + 59) / 60).toString() + " 分钟后解除"
    }
}
