package com.ribbon.gateway.core

import com.ribbon.gateway.data.StrategyPrefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex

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

    /** 等闸门的上限。单号超时 60 秒，等闸门占一半——剩下留给真正的请求。 */
    const val GATE_WAIT_MS = 30_000L

    private val lock = Any()
    private val gates = HashMap<String, Mutex>()
    private val lastDoneAt = HashMap<String, Long>()

    /**
     * 每渠道的闸门路数（并发度）。1 = 串行。
     *
     * 批量任务改为并发后，一把闸门锁会让 8 路互相阻塞、等于没并发；
     * 按路数建多把闸门，每一路各自排队，间隔保护仍然生效。
     * 调用方通过 [setLanes] 在批次开始前设定，跑完归 1。
     */
    @Volatile
    private var lanes: Int = 1

    /** 设定该批次的并发路数（>=1）。 */
    fun setLanes(n: Int) { lanes = n.coerceAtLeast(1) }

    /** 该渠道当前的最小请求间隔（毫秒）。 */
    fun gapMs(provider: String): Long = StrategyPrefs.batchGapMs(provider)

    /** 取一路空闲闸门及其编号；全被占就返回 null，由调用方让出后重试。 */
    private fun gateOf(provider: String): Pair<Mutex, Int>? {
        val n = lanes
        synchronized(lock) {
            for (i in 0 until n) {
                val g = gates.getOrPut("$provider#$i") { Mutex() }
                if (!g.isLocked) return g to i
            }
        }
        return null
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
        // 取一路闸门：并发时所有路都被占就先让出，等下一轮再取。
        var slot = gateOf(provider)
        if (slot == null) {
            kotlinx.coroutines.yield()
            slot = gateOf(provider)
        }
        if (slot == null) throw GateBusy(provider)
        val gate = slot.first
        val lane = slot.second
        // 上一个账号超时后，它的孤儿请求可能还卡在阻塞 IO 里占着闸门（协程取消对
        // 阻塞 execute 无效）。这里不无限等：超过上限就抛 GateBusy，让调用方把
        // 这个号标成「稍后重排」而不是再白等一个单号超时。
        val acquired = kotlinx.coroutines.withTimeoutOrNull(GATE_WAIT_MS) { gate.lock(); true }
            ?: throw GateBusy(provider)
        if (!acquired) throw GateBusy(provider)
        try {
            val gap = gapMs(provider)
            if (gap > 0L) {
                val wait = lastDone(provider, lane) + gap - TimeSource.millis()
                if (wait > 0L) delay(wait)
            }
            return block()
        } finally {
            markDone(provider, lane)
            gate.unlock()
        }
    }
}
