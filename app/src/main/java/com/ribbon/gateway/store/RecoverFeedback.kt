package com.ribbon.gateway.store

/**
 * 「重查额度 / 恢复」点击后的结果文案判定。纯逻辑，可单独检查。
 *
 * 背景：点「重查额度」后按钮不变灰、没有「查询中」，查完上游仍返回 0 时
 * 卡片内容一个字不变——用户看到的就是「点了没反应」。
 */
object RecoverFeedback {

    /** 结果的严重程度，界面据此选颜色。 */
    enum class Tone { OK, WARN, BAD }

    data class Result(val text: String, val tone: Tone)

    /**
     * @param total 重查得到的余额；null = 查询没拿到数据
     * @param unit 额度单位（积分、次…），空串则不显示单位
     * @param error 查询抛出的异常文案；非空表示失败
     */
    fun of(total: Double?, unit: String, error: String? = null): Result = when {
        error != null -> Result("重查失败：$error", Tone.BAD)
        total == null -> Result("已重查：额度查询没有返回数据，请稍后再试", Tone.WARN)
        // 负值（如 Qoder 企业号回 -1）表示「不适用/未给出数值」，不能报成 0 额度
        total < 0.0 -> Result(
            "已重查：上游未返回具体余额数值(不适用或企业账号)，以对话实测为准",
            Tone.WARN,
        )
        total > 0 -> Result(
            // 查到了余额不等于路由已恢复（号可能仍过期/模型冷却中）：说事实，不承诺「已恢复」
            "额度已查到：余额 " + fmt(total) + (if (unit.isBlank()) "" else " " + unit) +
                "。若仍不能选号，请再看过期或冷却状态",
            Tone.OK,
        )
        else -> Result("已重查：上游仍然返回 0 额度，需要充值或等上游发放", Tone.WARN)
    }

    /** 余额显示：整数不带小数点，否则保留一位。 */
    private fun fmt(v: Double): String =
        if (v == Math.floor(v) && !v.isInfinite()) v.toLong().toString() else "%.1f".format(v)
}
