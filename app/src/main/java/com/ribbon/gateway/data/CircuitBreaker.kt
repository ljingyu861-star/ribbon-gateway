package com.ribbon.gateway.data

import com.ribbon.gateway.core.TimeSource
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 熔断器状态。每个账号独立持有一个实例。
 */
enum class BreakerState { CLOSED, OPEN, HALF_OPEN }

/**
 * 单个账号的熔断器。
 *
 * 状态机：
 * - CLOSED → 连续失败 N 次 → OPEN
 * - OPEN → 冷却时间到期 → HALF_OPEN（放一个请求试探）
 * - HALF_OPEN → 试探成功 → CLOSED
 * - HALF_OPEN → 试探失败 → OPEN（重新冷却）
 *
 * 半开许可带代次（epoch）：每次状态迁移都推进代次，只有持有当前代次许可的
 * 请求才能结算试探槽；旧 CLOSED 请求的迟到 onSuccess/onFailure 不会误释放
 * 新一代的试探槽。许可随请求线程传递（每请求一线程，runBlocking 同线程），
 * 因此调用方签名保持不变。
 *
 * 线程安全：状态读用 [AtomicReference]，所有写路径在 [lock] 内原子完成。
 */
class CircuitBreaker(
    /** 覆盖触发 OPEN 的连续失败次数；<0 表示实时读 [StrategyPrefs]。 */
    private val failureThresholdOverride: Int = -1,
    /** 覆盖 OPEN 冷却毫秒；<0 表示实时读 [StrategyPrefs]。 */
    private val openCooldownMsOverride: Long = -1L,
    /** 覆盖半开成功阈值；<0 表示实时读 [StrategyPrefs]。 */
    private val halfOpenSuccessesOverride: Int = -1,
    /** 状态转换回调（[Breakers] 用它推进全局 revision）；默认空操作。 */
    private val onTransition: () -> Unit = {},
) {
    // 阈值实时读取：设置页修改后对已存在的 breaker 立即生效，无需重启
    private fun failureThreshold(): Int = if (failureThresholdOverride >= 0)
        failureThresholdOverride
    else runCatching { StrategyPrefs.breakerFailureThreshold }.getOrNull()?.coerceAtLeast(1) ?: 3

    private fun openCooldownMs(): Long = if (openCooldownMsOverride >= 0)
        openCooldownMsOverride
    else runCatching { StrategyPrefs.breakerOpenMs }.getOrNull()?.coerceAtLeast(0L) ?: 360_000L

    private fun halfOpenTarget(): Int = if (halfOpenSuccessesOverride >= 0)
        halfOpenSuccessesOverride
    // 兜底值与 StrategyPrefs.breakerHalfOpenSuccess 的默认（2）保持一致：
    // 偏好未 attach 时才走到这里，数值不一致会让「设置页显示的值」和实际行为对不上
    else runCatching { StrategyPrefs.breakerHalfOpenSuccess }.getOrNull()?.coerceAtLeast(1) ?: 2

    private val lock = Any()
    private val state = AtomicReference(BreakerState.CLOSED)
    private val consecutiveFailures = AtomicLong(0)
    private val openedAt = AtomicLong(0)

    /** 半开状态下已放行的试探请求数（0/1）。 */
    private val halfOpenInflight = AtomicInteger(0)

    /** 半开期已连续成功次数。 */
    private val halfOpenSuccessCount = AtomicInteger(0)

    /** 状态代次：每次进入/离开 HALF_OPEN 都递增，用于识别迟到结算。 */
    private val epoch = AtomicLong(0)

    /** 状态版本：每次 CLOSED/OPEN/HALF_OPEN 之间的真实转换 +1，供界面做刷新依据。 */
    @Volatile
    var revision: Long = 0L
        private set

    /** 记一次真实转换：自身版本与注册表版本一起推进。 */
    private fun transitioned() {
        revision++
        onTransition()
    }

    /** 当前请求线程持有的半开许可代次；null = 未持有试探槽。 */
    private val threadPermit = ThreadLocal<Long?>()

    /** 当前状态。 */
    val current: BreakerState get() = state.get()

    /** OPEN 状态剩余冷却毫秒；非 OPEN 或已到期返回 0。 */
    fun remainMs(nowMs: Long = TimeSource.millis()): Long {
        if (state.get() != BreakerState.OPEN) return 0L
        return (openedAt.get() + openCooldownMs() - nowMs).coerceAtLeast(0L)
    }

    /** 是否允许放行。半开状态只放一个试探请求，槽位由结果回调释放。 */
    fun allowRequest(): Boolean {
        while (true) {
            when (state.get()) {
                BreakerState.CLOSED -> return true
                BreakerState.OPEN -> {
                    // 冷却未到期不放行
                    if (TimeSource.millis() - openedAt.get() < openCooldownMs()) return false
                    synchronized(lock) {
                        // 冷却到期：进半开并推进代次，作废旧许可
                        if (state.get() == BreakerState.OPEN &&
                            TimeSource.millis() - openedAt.get() >= openCooldownMs()
                        ) {
                            state.set(BreakerState.HALF_OPEN)
                            transitioned()
                            epoch.incrementAndGet()
                            halfOpenInflight.set(0)
                            halfOpenSuccessCount.set(0)
                        }
                    }
                }
                BreakerState.HALF_OPEN -> {
                    synchronized(lock) {
                        if (state.get() != BreakerState.HALF_OPEN) return@synchronized
                        if (halfOpenInflight.get() != 0) return false
                        // 发放当前代次许可，只有它能结算这个槽
                        halfOpenInflight.set(1)
                        threadPermit.set(epoch.get())
                        return true
                    }
                    // 状态在锁外已迁移，重新评估
                }
            }
        }
    }

    /** 记录一次成功。仅当前代次许可可结算半开槽；普通 CLOSED 请求不动槽。 */
    fun onSuccess() {
        synchronized(lock) {
            val permit = threadPermit.get()
            threadPermit.remove()
            consecutiveFailures.set(0)
            if (permit != null) {
                if (permit == epoch.get() && state.get() == BreakerState.HALF_OPEN &&
                    halfOpenInflight.get() > 0
                ) {
                    halfOpenInflight.set(0)
                    val n = halfOpenSuccessCount.incrementAndGet()
                    if (n >= halfOpenTarget()) {
                        state.set(BreakerState.CLOSED)
                        transitioned()
                        epoch.incrementAndGet()
                        halfOpenSuccessCount.set(0)
                    }
                }
                // 迟到许可（代次不符）：不碰槽、不改状态
            }
        }
    }

    /** 记录一次失败。仅当前代次许可可结算半开槽并重新打开。 */
    fun onFailure() {
        synchronized(lock) {
            val permit = threadPermit.get()
            threadPermit.remove()
            val ownsProbe = permit != null && permit == epoch.get() &&
                state.get() == BreakerState.HALF_OPEN && halfOpenInflight.get() > 0
            if (ownsProbe) {
                halfOpenInflight.set(0)
                halfOpenSuccessCount.set(0)
                consecutiveFailures.incrementAndGet()
                state.set(BreakerState.OPEN)
                transitioned()
                openedAt.set(TimeSource.millis())
                epoch.incrementAndGet()
                return
            }
            if (permit != null) return // 迟到许可：不污染新一代状态
            // 普通 CLOSED 请求：只累计失败，不碰别人的试探槽
            halfOpenSuccessCount.set(0)
            val failures = consecutiveFailures.incrementAndGet()
            if (state.get() == BreakerState.CLOSED && failures >= failureThreshold()) {
                state.set(BreakerState.OPEN)
                transitioned()
                openedAt.set(TimeSource.millis())
                epoch.incrementAndGet()
            }
        }
    }

    /** 释放未发起上游请求的半开试探槽；仅当前代次许可有效，不计失败。 */
    fun releaseProbe() {
        synchronized(lock) {
            val permit = threadPermit.get() ?: return
            threadPermit.remove()
            if (permit == epoch.get() && state.get() == BreakerState.HALF_OPEN) {
                halfOpenInflight.updateAndGet { if (it > 0) it - 1 else 0 }
            }
            // 迟到释放：槽属于新一代或许可已结算，不动
        }
    }

    /**
     * 原地重置为 CLOSED，保留实例身份（不替换注册表里的对象）。
     *
     * 为什么不能像旧实现那样从 map 里删掉重建：在途请求拿着旧实例的半开许可，
     * 结算时 [Router.reportResult] 却用 `breakerFor` 查实例——查到的若是新实例，
     * 旧实例的半开槽永远不解、worker 线程的 ThreadLocal 许可也永远不消。
     * 原地重置并递增 epoch，旧请求的迟到结算会被 epoch 不匹配挡掉，互不干扰。
     */
    fun reset() {
        synchronized(lock) {
            state.set(BreakerState.CLOSED)
            consecutiveFailures.set(0)
            openedAt.set(0)
            halfOpenInflight.set(0)
            halfOpenSuccessCount.set(0)
            epoch.incrementAndGet()
            transitioned()
        }
    }

    /** 当前连续失败次数。 */
    fun consecutiveFails(): Long = consecutiveFailures.get()
}

/**
 * 熔断器注册表。
 *
 * 按 "provider/uid" 管理熔断器。**不是静态全局对象**，
 * 由调用方持有实例（App 层或网关层）。
 */
class Breakers {
    private val breakers = java.util.concurrent.ConcurrentHashMap<String, CircuitBreaker>()

    /**
     * 全局状态版本：任一熔断器发生状态转换、或有熔断器被加入/移除时 +1。
     * 界面把它放进 remember key，状态变了列表才会重算文案与排序。
     * 用原子计数：clear/resetAll/创建回调可能来自不同线程，volatile ++ 会丢更新。
     */
    private val revisionCounter = java.util.concurrent.atomic.AtomicLong(0L)
    val revision: Long get() = revisionCounter.get()

    fun breakerFor(provider: String, uid: String): CircuitBreaker =
        // computeIfAbsent 对同一 key 原子：并发首次访问不会各建一个实例再丢掉其中一个
        breakers.computeIfAbsent("$provider/$uid") {
            // 不再在创建时冻结偏好：CircuitBreaker 每次判定时实时读 StrategyPrefs
            CircuitBreaker(onTransition = { revisionCounter.incrementAndGet() })
                .also { revisionCounter.incrementAndGet() }
        }

    /** 快照：key（provider/uid）、状态、剩余冷却毫秒。只列非 CLOSED（其它调用方找不到即视为 CLOSED）。 */
    fun snapshot(): List<Triple<String, BreakerState, Long>> =
        breakers.mapNotNull { (k, b) ->
            val st = b.current
            if (st == BreakerState.CLOSED) null else Triple(k, st, b.remainMs())
        }.sortedByDescending { it.second.ordinal }

    /** 重置某账号的熔断器为 CLOSED（重新登录后调用）；保留实例，不打断在途结算归属。 */
    fun clear(provider: String, uid: String) {
        val b = breakers["$provider/$uid"] ?: return
        b.reset()
        revisionCounter.incrementAndGet()
    }

    /**
     * 清除全部熔断器。
     *
     * 给界面「全部重置熔断」用。注意：清空只是让它们重新从 CLOSED 开始，
     * 上游若仍未恢复，请求会很快再次把它们熔断 —— 这是预期行为。
     */
    fun resetAll() {
        if (breakers.isEmpty()) return
        breakers.values.forEach { it.reset() }
        revisionCounter.incrementAndGet()
    }

    companion object {
        /** 进程级默认实例：网关路由与 UI 熔断快照共用这一份状态。 */
        val default: Breakers by lazy { Breakers() }
    }
}
