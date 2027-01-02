package com.ribbon.gateway.core

import com.ribbon.gateway.data.StrategyPrefs
import kotlinx.coroutines.delay

/**
 * 批量任务的共用节流器。
 *
 * - **同渠道串行**：每个渠道一把闸门，同一时刻只放一个号进去（并发 1）。
 * - **渠道之间并发**：不同渠道各用各的闸门，互不阻塞。
 * - **最小请求间隔**：同渠道相邻两次请求之间至少隔 [StrategyPrefs.batchGapMs]；
 *   间隔从上一次请求**结束**算起，请求本身耗时再长也不会让下一个紧跟着发出。
 *
 * 只服务批量路径（批量签到、渠道页刷新额度、控制台刷新额度）；
 * 单账号手动操作不走这里，速度保持不变。
 */
object BatchThrottle {

    private val lock = Any()
    /** 每路是否被占：显式标记，不靠 Mutex.tryLock（公平锁有人排队时必失败）。 */
    private val busy = HashSet<String>()
    private val lastDoneAt = HashMap<String, Long>()

    /**
     * 每渠道的闸门路数（并发度）。1 = 串行。按 provider 各存各的。
     *
     * 批量任务改为并发后，一把闸门锁会让 8 路互相阻塞、等于没并发；
     * 按路数建多把闸门，每一路各自排队，间隔保护仍然生效。
     * 生产路径由 [beginBatch]/[endBatch] 维护（多个批次并发取最大值、最后一个退出才归 1）；
     * [setLanes] 只留给单测直接设路数用。
     *
     * 不能做成进程级全局：A 渠道 finally 把它归 1 时，正在跑的 B 渠道会被
     * 瞬间压回串行，B 自己的 finally 又把全局改成 1，互相踩。
     */
    private val lanes = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** 某渠道当前活跃的批次数：同渠道可同时跑签到与刷额度两个批次，先结束的不能把路数压回 1。 */
    private val activeBatches = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val laneLock = Any()

    /** 直接设定某渠道的并发路数（>=1）。生产路径用 [beginBatch]/[endBatch]，本方法给单测用。 */
    fun setLanes(provider: String, n: Int) {
        synchronized(laneLock) { lanes[provider] = n.coerceAtLeast(1) }
    }

    /** 批次开始：登记活跃批次，并把该渠道路数抬到至少 n（多个批次并发取最大值）。 */
    fun beginBatch(provider: String, n: Int) {
        synchronized(laneLock) {
            activeBatches.computeIfAbsent(provider) {
                java.util.concurrent.atomic.AtomicInteger(0)
            }.incrementAndGet()
            lanes[provider] = maxOf(lanes[provider] ?: 1, n.coerceAtLeast(1))
        }
    }

    /** 批次结束：最后一个活跃批次退出时才把路数归 1。 */
    fun endBatch(provider: String) {
        synchronized(laneLock) {
            val counter = activeBatches[provider] ?: return
            if (counter.decrementAndGet() > 0) return
            activeBatches.remove(provider)
            lanes[provider] = 1
        }
    }

    /** 等闸门的上限：超过说明有孤儿请求占着路，抛 GateBusy 让调用方记「稍后重排」。 */
    const val GATE_WAIT_MS = 30_000L

    /** 该渠道当前的最小请求间隔（毫秒）。 */
    fun gapMs(provider: String): Long = StrategyPrefs.batchGapMs(provider)

    /**
     * 领一路空闲闸门：锁内查「未占用」并**当场标记占用**，原子完成，不靠 tryLock。
     * 全被占返回 null，由调用方让出后再试。
     *
     * 不再「领到号就死等」：上一个号超时后，它的孤儿请求还卡在阻塞 IO 里占着
     * 闸门（协程取消对阻塞 execute 无效），死等会把整批拖住——刷新就卡停在一半。
     */
    private val laneCursor = HashMap<String, Int>()

    private fun tryAcquireLane(provider: String): Int? {
        val n = lanes[provider] ?: 1
        synchronized(lock) {
            val start = laneCursor.getOrPut(provider) { 0 }
            for (k in 0 until n) {
                val idx = (start + k) % n
                val key = "$provider#$idx"
                if (key !in busy) {
                    busy.add(key)
                    laneCursor[provider] = idx + 1
                    return idx
                }
            }
        }
        return null
    }

    private fun releaseLane(provider: String, lane: Int) {
        synchronized(lock) { busy.remove("$provider#$lane") }
    }

    // 间隔按「路」各算各的：8 路共用一个 lastDone 会互相挤，
    // 实际退化成串行等待，等于没有并发。
    private fun lastDone(provider: String, lane: Int): Long =
        synchronized(lock) { lastDoneAt["$provider#$lane"] ?: 0L }

    private fun markDone(provider: String, lane: Int) {
        synchronized(lock) { lastDoneAt["$provider#$lane"] = TimeSource.millis() }
    }

    /**
     * 在该渠道的闸门内跑 [block]，进入前补足与上一次请求的间隔。
     * 取消/超时由调用方的协程控制：闸门在 [block] 退出时（含异常、取消）一定释放。
     */
    /** 等闸门的上限：超过就抛 [GateBusy]，调用方按「闸门占用」处理而不是干等。 */
    class GateBusy(provider: String) : IllegalStateException("渠道 $provider 的批量闸门被占用")

    suspend fun <T> run(provider: String, block: suspend () -> T): T {
        // 先试领空闲路；全被占就让出后再试。等待上限 GATE_WAIT_MS：
        // 超过说明有孤儿请求占着路不放（阻塞 IO 不响应取消），报闸门占用。
        var slot = tryAcquireLane(provider)
        val deadline = TimeSource.millis() + GATE_WAIT_MS
        while (slot == null) {
            if (TimeSource.millis() >= deadline) throw GateBusy(provider)
            kotlinx.coroutines.delay(20)
            slot = tryAcquireLane(provider)
        }
        val lane = slot
        // 只有真正进了 block 才算「这条路跑过一次」：在 delay（等间隔/等闸门）
        // 期间被取消的协程没发过请求，不该给下一条留一个假的「上次完成时间」
        var entered = false
        try {
            val gap = gapMs(provider)
            if (gap > 0L) {
                val wait = lastDone(provider, lane) + gap - TimeSource.millis()
                if (wait > 0L) delay(wait)
            }
            entered = true
            return block()
        } finally {
            if (entered) markDone(provider, lane)
            releaseLane(provider, lane)
        }
    }
}
