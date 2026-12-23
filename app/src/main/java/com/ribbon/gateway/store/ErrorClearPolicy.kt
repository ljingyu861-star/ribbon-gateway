package com.ribbon.gateway.store

/**
 * 请求成功时清哪些账号错误（按 lastErrorKind 名）。
 *
 * 只清「一次性」的错误；有独立到期字段的（限流/额度/模型冷却）保留——
 * 它们到期后自然不再显示，提前清会让号处于冷却却看不到原因。
 */
object ErrorClearPolicy {
    val CLEAR_ON_SUCCESS = setOf("AuthInvalid", "Unknown", "ClientFingerprint")
    val KEEP_ON_SUCCESS = setOf(
        "RateLimited", "ModelRateLimited", "Quota", "PolicyBlocked",
        "Queued", "ModelGone", "ParamError",
    )
    fun shouldClearOnSuccess(kind: String): Boolean = kind in CLEAR_ON_SUCCESS
}
