package com.ribbon.gateway.core

import com.ribbon.gateway.channel.RefreshFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlin.random.Random

/**
 * 凭据续期调度器：按渠道续期策略算触发时点（滚动=寿命百分比，固定到期点=寿命一成提前量），
 * 未来窗口加 0–59 秒抖动；网络失败 60 秒快速重试、其他失败与未换出新凭据 600 秒慢速重试、
 * token 失效不重试。arm()/stop() 推进世代号，在途任务发现世代号变化即放弃重试。
 * 所有账号共用一个优先队列调度协程，到期后各自独立并发续期。
 */
class RefreshScheduler(
    private val scope: CoroutineScope,
    /** 续期一次；返回是否换出新凭据。false（未换出）按慢速档重试，抛异常按失败类型定重试。 */
    private val onRefresh: suspend (accountUid: String) -> Boolean,
    private val onError: (accountUid: String, error: Throwable) -> Unit = { _, _ -> },
) {

    companion object {
        /** 签发时间未知时的兜底提前量：1 小时。 */
        const val LEAD_MS = 3_600_000L

        /** 网络类失败的快速重试间隔。 */
        const val RETRY_NETWORK_MS = 60_000L

        /** 其他失败的慢速重试间隔。 */
        const val RETRY_OTHER_MS = 600_000L

        /** 抖动上限：0–59 秒随机，错开多账号同时续期。 */
        const val JITTER_MAX_MS = 60_000L

        /** 单世代内最大连续重试次数；到顶停手，等下一轮 arm。 */
        const val MAX_RETRY = 8

        /** 重试退避封顶：30 分钟。 */
        private const val RETRY_CAP_MS = 30 * 60_000L

        /** 每次重试额外加 0–30 秒抖动，避免同相位重试。 */
        private const val RETRY_JITTER_MS = 30_000L

        /** 长等待分段复核墙钟，系统时间前跳后及时重新计算窗口。 */
        private const val CLOCK_CHECK_MS = 60_000L

        /** 计算账号的续期触发时刻。与续期设置页展示同一套规则。 */
        fun triggerAt(
            policy: com.ribbon.gateway.channel.RefreshCapability,
            expiresAtMs: Long,
            issuedAtMs: Long,
            refreshExpiresAtMs: Long = 0L,
            nowMs: Long = TimeSource.millis(),
        ): Long {
            if (expiresAtMs <= 0L) return 0L
            val issued = issuedAtMs.takeIf { it > 0 && it < expiresAtMs }
            if (policy.mode == com.ribbon.gateway.channel.RefreshCapability.RefreshMode.FIXED) {
                val life = when {
                    issued != null -> expiresAtMs - issued
                    policy.lifespanMs > 0 -> policy.lifespanMs
                    else -> 0L
                }
                return expiresAtMs - com.ribbon.gateway.channel.Channel.fixedGraceMs(life)
            }
            val life = when {
                issued != null -> expiresAtMs - issued
                policy.lifespanMs > 0 -> policy.lifespanMs
                else -> return expiresAtMs - LEAD_MS
            }
            if (life <= 0) return expiresAtMs - LEAD_MS
            val base = issued ?: (expiresAtMs - life)
            val percent = policy.renewAtPercent.coerceIn(1, 99)
            val accessAt = base + life * percent / 100
            return if (refreshExpiresAtMs > 0 && refreshExpiresAtMs <= nowMs + 24 * 3600_000L) {
                minOf(accessAt, refreshExpiresAtMs)
            } else accessAt
        }
    }

    /** 每个账号一个调度状态。 */
    private class Slot {
        var job: Job? = null
        var generation: Long = 0L
        var retryCount: Int = 0
    }

    private data class Due(
        val accountUid: String,
        val slot: Slot,
        val generation: Long,
        val runAtMs: Long,
    )

    private val slots = java.util.concurrent.ConcurrentHashMap<String, Slot>()
    private val queue = java.util.PriorityQueue<Due>(compareBy<Due> { it.runAtMs })
    private val queueLock = Any()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch { dispatchLoop() }
    }

    /** 为账号安排续期；只入优先队列，不为远期账号创建空等协程。 */
    fun arm(
        accountUid: String,
        expiresAtMs: Long,
        nowMs: Long = TimeSource.millis(),
        issuedAtMs: Long = 0L,
        refreshExpiresAtMs: Long = 0L,
        policy: com.ribbon.gateway.channel.RefreshCapability? = null,
    ) {
        val slot = slots.getOrPut(accountUid) { Slot() }
        synchronized(slot) {
            slot.generation++
            slot.retryCount = 0
            slot.job?.cancel()
            slot.job = null

            if (expiresAtMs <= 0L) return
            val triggerAt = if (policy != null && policy.supported) {
                triggerAt(policy, expiresAtMs, issuedAtMs, refreshExpiresAtMs, nowMs)
            } else expiresAtMs - LEAD_MS
            val runAtMs = nowMs + firstDelayMs(triggerAt, nowMs)
            enqueue(Due(accountUid, slot, slot.generation, runAtMs))
        }
    }

    /** 取消账号的续期安排；在途任务因世代号变化放弃重试。 */
    fun stop(accountUid: String) {
        val slot = slots[accountUid] ?: return
        synchronized(slot) {
            slot.generation++
            slot.job?.cancel()
            slot.job = null
        }
        slots.remove(accountUid, slot)
    }

    fun stopAll() {
        slots.keys.toList().forEach(::stop)
        slots.clear()
        synchronized(queueLock) { queue.clear() }
    }

    /** 立即续期一次；成功后调用方用新到期时间再 [arm]。 */
    suspend fun refreshNow(accountUid: String) {
        val slot = slots.getOrPut(accountUid) { Slot() }
        val gen = synchronized(slot) {
            slot.generation++
            slot.retryCount = 0
            slot.job?.cancel()
            slot.job = null
            slot.generation
        }
        runOnce(accountUid, slot, gen)
    }

    /** 已到窗口的账号立即续期；未来窗口保留原有随机抖动。 */
    private fun firstDelayMs(triggerAt: Long, nowMs: Long): Long {
        if (triggerAt <= nowMs) return 0L
        val jitterMs = Random.nextLong(0L, JITTER_MAX_MS)
        return (triggerAt - nowMs + jitterMs).coerceAtLeast(0L)
    }

    /** 重试退避：基础间隔按次数指数翻倍，30 分钟封顶，再加 0–30 秒抖动。 */
    private fun retryDelayMs(baseMs: Long, retryCount: Int): Long {
        val scaled = baseMs * (1L shl (retryCount - 1).coerceIn(0, 10))
        return minOf(scaled, RETRY_CAP_MS) + Random.nextLong(0L, RETRY_JITTER_MS)
    }

    private fun enqueue(due: Due) {
        synchronized(queueLock) { queue.offer(due) }
        wakeups.trySend(Unit)
    }

    /** 单个分发协程按到期时间取任务；实际续期分别启动，不在分发器内串行等待。 */
    private suspend fun dispatchLoop() {
        while (scope.isActive) {
            val due = synchronized(queueLock) { queue.poll() }
                ?: run {
                    wakeups.receive()
                    continue
                }
            val remaining = due.runAtMs - TimeSource.millis()
            if (remaining > 0L) {
                synchronized(queueLock) { queue.offer(due) }
                select {
                    wakeups.onReceive { }
                    onTimeout(minOf(remaining, CLOCK_CHECK_MS)) { }
                }
                continue
            }
            synchronized(due.slot) {
                if (due.generation != due.slot.generation) return@synchronized
                due.slot.job = scope.launch {
                    runOnce(due.accountUid, due.slot, due.generation)
                }
            }
        }
    }

    private suspend fun runOnce(accountUid: String, slot: Slot, gen: Long) {
        if (synchronized(slot) { gen != slot.generation }) return
        val renewed = try {
            onRefresh(accountUid)
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            onError(accountUid, e)
            val retryMs = synchronized(slot) {
                if (gen != slot.generation) return
                if (e is RefreshFailure.TokenExpired) return
                // 到顶不丢链：清零计数后按最长退避再试
                if (slot.retryCount >= MAX_RETRY) slot.retryCount = 0
                slot.retryCount++
                val base = if (e is RefreshFailure.Network) RETRY_NETWORK_MS else RETRY_OTHER_MS
                retryDelayMs(base, slot.retryCount)
            }
            scheduleRetry(accountUid, slot, gen, retryMs)
            return
        }
        if (!renewed) {
            val retryMs = synchronized(slot) {
                if (gen != slot.generation) return
                if (slot.retryCount >= MAX_RETRY) slot.retryCount = 0
                slot.retryCount++
                retryDelayMs(RETRY_OTHER_MS, slot.retryCount)
            }
            scheduleRetry(accountUid, slot, gen, retryMs)
        }
    }

    /** 排一次重试；世代变化或 scope 已取消时放弃。 */
    private fun scheduleRetry(accountUid: String, slot: Slot, gen: Long, retryMs: Long) {
        if (!scope.isActive) return
        synchronized(slot) {
            if (gen != slot.generation) return
            enqueue(Due(accountUid, slot, gen, TimeSource.millis() + retryMs))
        }
    }
}

/** 账号是否该现在续期（启动批量扫描 / 闹钟唤醒用），与 arm 共用 [RefreshScheduler.triggerAt] 判据。 */
fun shouldRefreshNow(
    expiresAtMs: Long,
    nowMs: Long = TimeSource.millis(),
    issuedAtMs: Long = 0L,
    refreshExpiresAtMs: Long = 0L,
    policy: com.ribbon.gateway.channel.RefreshCapability? = null,
): Boolean {
    if (expiresAtMs <= 0L) return false
    val at = if (policy != null && policy.supported) {
        RefreshScheduler.triggerAt(policy, expiresAtMs, issuedAtMs, refreshExpiresAtMs, nowMs)
    } else expiresAtMs - RefreshScheduler.LEAD_MS
    return at <= nowMs
}
