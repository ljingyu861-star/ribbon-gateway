package com.ribbon.gateway.store

/**
 * 策略拦截（PolicyBlocked）写回时的判定。纯逻辑，可单独检查。
 *
 * 背景：buddy 11140「request illegal」是单次请求内容被拦截，和账号无关，但原来
 * 统一标 riskFlagged → 账号进「问题账号」页显示「风控中」，好账号被误标。
 *
 * 规则：只有文案明确指向账号本身（封禁/封号/非官方客户端/异常账号/风控封禁）
 * 才标 riskFlagged；内容拦截（request illegal / 内容违规 / 提示词不合规）
 * 只写短冷却，不动账号的风控标记。
 */
object PolicyDecision {

    fun isAccountRisk(reason: String): Boolean {
        val r = reason.lowercase()
        return listOf(
            "200109",            // 小浣熊风控封禁（实测）
            "封号", "封禁", "账号异常", "账号已被",
            "非官方", "异常调用", "risk control", "account banned", "banned", "account restricted",
        ).any { it in r }
    }

    /** 内容拦截冷却多久（分钟）：比账号风控短。 */
    const val CONTENT_COOLDOWN_CAP_MS = 5 * 60_000L
}
