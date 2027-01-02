package com.ribbon.gateway.data

/** 单渠道单日统计。无 avgMs 字段；渠道级均耗时用 totalMs 除以所需分母自算。 */
data class ChannelDay(
    val calls: Int = 0,
    val ok: Int = 0,
    val fail: Int = 0,
    val totalMs: Long = 0L,
) {
    /** 警告档次数（中止/限流/本地未完成）：计入 calls，但不计入 fail。 */
    val warn: Int get() = (calls - ok - fail).coerceAtLeast(0)

    fun plus(success: Boolean, elapsedMs: Long, counted: Boolean = true): ChannelDay = copy(
        calls = calls + 1,
        ok = if (success) ok + 1 else ok,
        fail = if (!success && counted) fail + 1 else fail,
        totalMs = totalMs + elapsedMs,
    )
}
