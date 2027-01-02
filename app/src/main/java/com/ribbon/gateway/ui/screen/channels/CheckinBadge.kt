package com.ribbon.gateway.ui.screen.channels

/**
 * 签到徽标的三种状态。
 *
 * 判定规则：成功优先；只有**今天**的失败才显示「签到失败」。
 * 原来只要「最近一次签到失败记录」存在就显示失败，而该记录只在下次签到成功时才清，
 * 没再签到就一直挂着，看起来像当前状态。
 */
enum class CheckinBadge {
    /** 今天已签到。 */
    SIGNED,

    /** 今天签到失败。 */
    FAILED,

    /** 未签（含昨天的失败：隔天自动变回未签）。 */
    WAITING;

    companion object {
        /**
         * @param checkedInToday 账号今天是否已签到
         * @param failedAtDay 最近一次签到失败发生在哪一天（yyyy-MM-dd），没有记录为 null
         * @param today 今天的日期键
         */
        /** [checkedInToday] 为 true 时无论 [failedAtDay]（stale 查询失败）都算已签。 */
        fun decide(checkedInToday: Boolean, failedAtDay: String?, today: String): CheckinBadge = when {
            checkedInToday -> SIGNED
            failedAtDay != null && failedAtDay == today -> FAILED
            else -> WAITING
        }

        /**
         * 卡片徽标用：上次查到已签就算已签，不因这次查询失败（stale）降成「签到失败」。
         * 原来 stale 时不认已签，今天再有失败记录就显「签到失败」，与 infoLine「已签 · 待确认」矛盾。
         */
        fun decideForBadge(lastKnownCheckedIn: Boolean, failedAtDay: String?, today: String): CheckinBadge =
            if (lastKnownCheckedIn) SIGNED else decide(false, failedAtDay, today)
    }
}
