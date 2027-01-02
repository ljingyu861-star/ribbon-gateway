package com.ribbon.gateway.server

import java.util.concurrent.ConcurrentHashMap

/**
 * 「模型在某渠道上游不可用」的短期缓存。
 *
 * 背景：TRAE 列了一批模型但不放量（回 1005）。网关每次请求都要白试 2 个号才收口。
 * 同一模型**连续两个号**都不可用，就认定是模型级的，记在这里；后续请求直接收口，
 * 不再消耗重试预算。
 *
 * 风险控制：
 * - TTL 短（默认 5 分钟）：上游后来放开了，最多 5 分钟后自动恢复
 * - 只记「连续 2 个号都不可用」的——这是调用方的责任，单号不可用可能是账号级门禁
 * - 成功一次就清掉（上游恢复了立刻生效）
 * - 条目有上限，防止异常上游把表撑爆
 *
 * 键的规范化：渠道 id + 模型名小写、去掉 `__xxx` 后缀——TRAE 的请求侧别名与
 * 渠道内真名大小写和后缀都不同，不规范化会匹配不上。
 */
class ModelGoneCache(
    private val ttlMs: Long = TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private val entries = ConcurrentHashMap<String, Long>()

    fun markGone(provider: String, model: String, nowMs: Long) {
        if (entries.size >= maxEntries) {
            // 满了先清过期的；还满就删最早到期的一条
            entries.entries.filter { it.value <= nowMs }.forEach { entries.remove(it.key) }
            if (entries.size >= maxEntries) {
                entries.minByOrNull { it.value }?.let { entries.remove(it.key) }
            }
        }
        entries[key(provider, model)] = nowMs + ttlMs
    }

    fun isGone(provider: String, model: String, nowMs: Long): Boolean {
        val k = key(provider, model)
        val until = entries[k] ?: return false
        if (nowMs >= until) {
            entries.remove(k)
            return false
        }
        return true
    }

    fun clear(provider: String, model: String) {
        entries.remove(key(provider, model))
    }

    fun size(): Int = entries.size

    /** 当前仍有效的条目快照：规范化键 → 到期时刻 ms（调试接口展示用）。 */
    fun snapshot(nowMs: Long): Map<String, Long> =
        entries.entries.filter { it.value > nowMs }.associate { it.key to it.value }

    private fun key(provider: String, model: String): String =
        provider + "/" + model.substringBefore("__").lowercase()

    companion object {
        const val TTL_MS = 5 * 60_000L
        const val MAX_ENTRIES = 500
    }
}
