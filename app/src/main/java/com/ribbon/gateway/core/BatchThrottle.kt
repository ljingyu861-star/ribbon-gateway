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

    /** 该渠道当前的最小请求间隔（毫秒）。 */
    fun gapMs(provider: String): Long = StrategyPrefs.batchGapMs(provider)

    private fun gate(provider: String): Mutex =
        synchronized(lock) { gates.getOrPut(provider) { Mutex() } }

    private fun lastDone(provider: String): Long =
        synchronized(lock) { lastDoneAt[provider] ?: 0L }

    private fun markDone(provider: String) {
        synchronized(lock) { lastDoneAt[provider] = TimeSource.millis() }
    }

    /**
     * 在该渠道的闸门内跑 [block]，进入前补足与上一次请求的间隔。
     * 取消/超时由调用方的协程控制：闸门在 [block] 退出时（含异常、取消）一定释放。
     */
    /** 等闸门的上限：超过就抛 [GateBusy]，调用方按「闸门占用」处理而不是干等。 */
    class GateBusy(provider: String) : IllegalStateException("渠道 $provider 的批量闸门被占用")

    suspend fun <T> run(provider: String, block: suspend () -> T): T {
        val gate = gate(provider)
        // 上一个账号超时后，它的孤儿请求可能还卡在阻塞 IO 里占着闸门（协程取消对
        // 阻塞 execute 无效）。这里不无限等：超过上限就抛 GateBusy，让调用方把
        // 这个号标成「稍后重排」而不是再白等一个单号超时。
        val acquired = kotlinx.coroutines.withTimeoutOrNull(GATE_WAIT_MS) { gate.lock(); true }
            ?: throw GateBusy(provider)
        if (!acquired) throw GateBusy(provider)
        try {
            val gap = gapMs(provider)
            if (gap > 0L) {
                val wait = lastDone(provider) + gap - TimeSource.millis()
                if (wait > 0L) delay(wait)
            }
            return block()
        } finally {
            markDone(provider)
            gate.unlock()
        }
    }
}
