package com.ribbon.gateway.store

import com.ribbon.gateway.data.DayKey

/**
 * 自动签到要不要跳过某个账号。纯规则，可单独检查。
 *
 * 背景：自动签到每 15 分钟一轮，跳过条件只认「今天已签到」。「未开通」和「失败」
 * 的账号每轮都重新发状态查询，一天 96 轮，1200 账号规模下对上游是持续压力。
 *
 * 规则：今天已经确认过「未开通」或「失败」的，自动签到跳过；明天自动重新尝试。
 * 手动签到不走这条（用户主动点的，想试就试）。
 */
object AutoCheckinSkip {

    /** 今天已签到（且不是「待确认」的旧结果）：跳过。 */
    fun alreadyDone(ci: CheckinStatus?, today: String): Boolean =
        ci != null && ci.todayCheckedIn && !ci.stale && DayKey.of(ci.atMs) == today

    /** 今天已确认「未开通」或「失败」：自动签到跳过，明天再试。 */
    fun alreadyTriedToday(ci: CheckinStatus?, today: String): Boolean =
        ci != null && !ci.todayCheckedIn && DayKey.of(ci.atMs) == today

    fun shouldSkipAuto(ci: CheckinStatus?, today: String): Boolean =
        alreadyDone(ci, today) || alreadyTriedToday(ci, today)
}
