package com.ribbon.gateway.store

/**
 * 请求成功时清哪些账号错误（按 lastErrorKind 名）。
 *
 * 只清「一次性」的错误；有独立到期字段的（限流/额度/模型冷却）保留——
 * 它们到期后自然不再显示，提前清会让号处于冷却却看不到原因。
 */
object ErrorClearPolicy {
    /**
     * 成功时清除：凭据/未知/指纹，以及没有独立到期字段的请求级错误
     * （Queued 排队、ModelGone 模型不存在、ParamError 参数错误）。
     *
     * 这三类原本放在保留集里，但它们不写冷却/风控到期时间：一个号某次对 A 模型
     * 报了 ModelGone 后，之后用 B 模型连续成功几百次也不会清，账号卡长期挂旧错误。
     * 参数错误还有「换号才消」的口径，但账号本身成功了说明号没问题，清掉合理。
     */
    val CLEAR_ON_SUCCESS = setOf(
        "AuthInvalid", "Unknown", "ClientFingerprint",
        "Queued", "ModelGone", "ParamError",
    )
    /** 保留：都写进了冷却/风控字段（rateLimitedUntilMs / modelCooldown / riskFlagged），到期自然消。 */
    val KEEP_ON_SUCCESS = setOf(
        "RateLimited", "ModelRateLimited", "Quota", "PolicyBlocked",
    )
    fun shouldClearOnSuccess(kind: String): Boolean = kind in CLEAR_ON_SUCCESS
}
