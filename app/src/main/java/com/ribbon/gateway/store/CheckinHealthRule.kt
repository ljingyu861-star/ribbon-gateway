package com.ribbon.gateway.store

/**
 * 签到失败后要不要做一次健康检查。纯规则，可单独检查。
 *
 * 背景：8 个渠道的 checkin() 对 401 一律返回 Failed(message)，没有 errorKind。
 * 改法：签到失败后，如果这个号最近没查过额度（按「最近一次尝试时间」节流，避免
 * 反复重打），顺带查一次额度，把最新额度/失败快照刷新出来供界面与选号判断。
 *
 * 注意（与实现对齐）：额度查询本身**不会**标 authInvalid（见 [CreditsHealth]：
 * 额度接口 401 不代表对话不可用，刻意不碰健康字段），因此这里的探针也不会
 * 直接把失效号标进问题账号页——注释不能承诺实现做不到的事。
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
