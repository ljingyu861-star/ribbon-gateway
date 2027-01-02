package com.ribbon.gateway.store

/**
 * 策略拦截（PolicyBlocked）写回时的判定。纯逻辑，可单独检查。
 *
 * 背景：buddy 11140 曾被当成「单次内容拦截」只短冷却，结果被封的号 5 分钟后又被选号、
 * 再撞一次。用户确认：回 11140 的号就是被封了。现在按业务码判风控，标 riskFlagged。
 *
 * 规则：只有文案明确指向账号本身（封禁/封号/非官方客户端/异常账号/风控封禁）
 * 才标 riskFlagged；内容拦截（request illegal / 内容违规 / 提示词不合规）
 * 只写短冷却，不动账号的风控标记。
 */
object PolicyDecision {

    /**
     * @param reason 用于判定的文本（调用方应传入上游原文 + 展示原因的组合，而不只是界面文案）。
     */
    fun isAccountRisk(reason: String): Boolean {
        val r = reason.lowercase()
        // 注意：不能收录「账号被限制」——它正是 ErrorKind.PolicyBlocked.toDisplayText()
        // 的通用展示文案（Loomy/MiniMax/Raccoon 等失败消息直接用 toDisplayText() 拼的）。
        // 收进去会让**任何** PolicyBlocked 都判成账号风控，回到「好账号全进风控页」的老问题。
        return listOf(
            "200109",            // 小浣熊风控封禁（实测）
            "11140",             // WorkBuddy 封号（用户确认：回 11140 的号就是被封了，换号能过只是别的号还没被封）
            "封号", "封禁", "账号异常", "账号已被", "账号被冻结",
            "非官方", "异常调用", "risk control", "account banned", "banned", "account restricted",
            "account suspended", "account disabled",
        ).any { it in r }
    }

    /** 内容拦截冷却多久（分钟）：比账号风控短。 */
    const val CONTENT_COOLDOWN_CAP_MS = 5 * 60_000L
}
