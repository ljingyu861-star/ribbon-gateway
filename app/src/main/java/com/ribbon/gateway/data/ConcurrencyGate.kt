package com.ribbon.gateway.data

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import com.ribbon.gateway.core.TimeSource

/**
 * 并发限流器：全局/单账号并发上限、最小间隔与在途计数。
 * 只做「能不能放行」的判断；等待由调用方按自身执行模型处理
 * （网关工作线程用轮询 + Thread.sleep，调用方协程可用 delay）。
 */
class ConcurrencyGate(
    /** 全局并发上限。0 = 不限制。 */
    private val maxGlobal: Int = 0,
    /** 单账号并发上限。0 = 不限制。 */
    private val maxPerAccount: Int = 0,
    /** 单账号最小请求间隔（毫秒）。0 = 不限制。 */
    private val minIntervalMs: Long = 0L,
) {
    private val globalInFlight = AtomicInteger(0)
    private val accountInFlight = ConcurrentHashMap<String, AtomicInteger>()
    private val lastRequestAt = ConcurrentHashMap<String, Long>()
    private val accountLocks = ConcurrentHashMap<String, Any>()

    fun isUnlimited(): Boolean = maxGlobal <= 0 && maxPerAccount <= 0

    fun inFlightGlobal(): Int = globalInFlight.get()

    fun inFlightOf(accountKey: String): Int =
        accountInFlight[accountKey]?.get() ?: 0

    /** 非阻塞占一个并发槽位；占不到返回 false，由调用方决定等或换账号。 */
    fun tryAcquire(accountKey: String): Boolean {
        // 间隔检查、占位与 lastRequestAt 写入在同一账号锁内，避免同号并发穿透
        val accountLock = accountLocks.computeIfAbsent(accountKey) { Any() }
        synchronized(accountLock) {
            // 单账号间隔
            if (minIntervalMs > 0) {
                val last = lastRequestAt[accountKey]
                if (last != null && com.ribbon.gateway.core.TimeSource.millis() - last < minIntervalMs) {
                    return false
                }
            }
            // 全局
            if (maxGlobal > 0) {
                while (true) {
                    val cur = globalInFlight.get()
                    if (cur >= maxGlobal) return false
                    if (globalInFlight.compareAndSet(cur, cur + 1)) break
                }
            }
            // 单账号：CAS 占槽，占不到回退全局计数
            if (maxPerAccount > 0) {
                val counter = accountInFlight.computeIfAbsent(accountKey) { AtomicInteger(0) }
                while (true) {
                    val cur = counter.get()
                    if (cur >= maxPerAccount) {
                        if (maxGlobal > 0) globalInFlight.decrementAndGet()
                        return false
                    }
                    if (counter.compareAndSet(cur, cur + 1)) break
                }
            }
            if (minIntervalMs > 0) {
                lastRequestAt[accountKey] = com.ribbon.gateway.core.TimeSource.millis()
            }
            return true
        }
    }

    /** 释放一个并发槽位。 */
    fun release(accountKey: String) {
        if (maxPerAccount > 0) {
            accountInFlight[accountKey]?.decrementAndGet()
        }
        if (maxGlobal > 0) {
            globalInFlight.decrementAndGet()
        }
    }

    fun clear() {
        globalInFlight.set(0)
        accountInFlight.clear()
        lastRequestAt.clear()
    }
}

/** 网关限流器单例：按当前偏好创建，偏好变更时自动重建。 */
object Gate {
    /** 创建实例时用的配置快照，用于检测偏好变更。 */
    private data class Config(val maxGlobal: Int, val maxPerAccount: Int, val minIntervalMs: Long)

    @Volatile private var inst: ConcurrencyGate? = null
    @Volatile private var config: Config? = null

    private fun currentConfig() = Config(
        StrategyPrefs.maxGlobal,
        StrategyPrefs.maxPerAccount,
        StrategyPrefs.minRequestIntervalMs,
    )

    /** 单例。配置与偏好不一致时重建；在途请求仍持有旧实例并照常释放。 */
    val gate: ConcurrencyGate
        get() {
            val cfg = currentConfig()
            inst?.let { if (config == cfg) return it }
            return synchronized(this) {
                val fresh = currentConfig()
                val cur = inst
                if (cur != null && config == fresh) return@synchronized cur
                ConcurrencyGate(
                    maxGlobal = fresh.maxGlobal,
                    maxPerAccount = fresh.maxPerAccount,
                    minIntervalMs = fresh.minIntervalMs,
                ).also {
                    inst = it
                    config = fresh
                }
            }
        }

    /** 按当前偏好立即重建（设置页保存后调用）。 */
    fun rebuild() {
        synchronized(this) {
            val cfg = currentConfig()
            inst = ConcurrencyGate(cfg.maxGlobal, cfg.maxPerAccount, cfg.minIntervalMs)
            config = cfg
        }
    }

    fun key(provider: String, uid: String) = "$provider/$uid"
}
