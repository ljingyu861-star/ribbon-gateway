package com.ribbon.gateway.store

/**
 * 签到失败后要不要做一次健康检查。纯规则，可单独检查。
 *
 * 背景：8 个渠道的 checkin() 对 401 一律返回 Failed(message)，没有 errorKind。
 * 失效账号每轮批量都被重试、永远不进问题账号页。
 * 改法：签到失败后，如果这个号额度已不新鲜，顺带查一次——额度路径已有完整的
 * 「401 → 先续期 → 续期失败再标失效」链路（[CreditsHealth]），不用动任何渠道。
 */
object CheckinHealthRule {

    /** 额度新鲜期，与 Router / AccountStore 用的 6 小时一致。 */
    const val FRESH_MS = 6 * 3600_000L

    /** 签到结果里健康检查关心的三分类。 */
    enum class Outcome { FAILED, NOT_ELIGIBLE, ALREADY }

    /**
     * @param result 签到结果分类；null = 成功或渠道未返回
     * @param creditsCheckedAtMs 最近一次查额度的时间，0 = 从未查过
     */
    fun shouldProbe(result: Outcome?, creditsCheckedAtMs: Long, nowMs: Long): Boolean =
        result == Outcome.FAILED && nowMs - creditsCheckedAtMs >= FRESH_MS
}
