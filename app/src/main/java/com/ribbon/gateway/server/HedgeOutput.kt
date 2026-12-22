package com.ribbon.gateway.server

import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 落败那一路再写客户端时抛出：让转发循环立刻收口，别把字节混进别人的响应。 */
class HedgeLostException : IOException("对冲落败：另一路已先拿到首帧")

/**
 * 受仲裁的输出流：两路各拿一个包装同一个真实客户端流，
 * 谁先 flush（= 先把首帧交给客户端）谁占住，其余一路后续写入一律抛 [HedgeLostException]。
 *
 * 关键点：**在 flush 之前一个字节都不会写进真实流**。上游转发器（Forwarder）把
 * 响应头推迟到首帧写出，所以「首帧」正好对应这里的第一次 flush，
 * 仲裁发生在真实字节落地之前，不会出现两路响应头混写。
 */
class HedgeOutput(
    real: OutputStream,
    arbiter: HedgeArbiter,
    who: String,
    onWin: () -> Unit = {},
) : BufferedOutputStream(DeferredSink(real, arbiter, who, onWin))

private class DeferredSink(
    private val real: OutputStream,
    private val arbiter: HedgeArbiter,
    private val who: String,
    private val onWin: () -> Unit,
) : OutputStream() {

    @Volatile private var passthrough = false

    private fun claim() {
        if (passthrough) return
        if (!arbiter.tryClaim(who)) throw HedgeLostException()
        passthrough = true
        // 胜出的同一瞬间取消另一路：不靠请求线程收尾，避免落败路继续占着
        // 上游连接、闸门槽与在途记录。
        runCatching { onWin() }
    }

    override fun write(b: Int) {
        claim()
        real.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        claim()
        real.write(b, off, len)
    }

    override fun flush() {
        // 落败方 flush 不碰真实流：BufferedOutputStream.flush() 已经把缓冲推给 write()，
        // 那里会抛 HedgeLostException；能走到这里说明本路已胜出。
        if (passthrough) real.flush()
    }

    override fun close() {
        // 真实客户端流归请求线程所有，这里绝不关闭它。
    }
}

/**
 * 一次尝试内的对冲协调器：定时触发、仲裁、取消落败路。
 *
 * 只做编排，不碰账号 / 闸门 / 熔断 / 在途记录——那些由调用方在
 * 「发对冲路」和「取消落败路」时各自释放，避免两处各放一遍。
 */
class HedgeCoordinator(
    private val real: OutputStream,
    private val delayMs: Long,
    private val scheduler: ScheduledExecutorService = sharedScheduler,
) {
    companion object {
        const val PRIMARY = "primary"
        const val HEDGE = "hedge"

        /**
         * 进程级共享的对冲定时器。
         *
         * 每次尝试都会新建一个协调器；默认参数如果每次都 new 一个单线程 executor，
         * 而 `shutdown()` 只 cancel 定时任务不关 executor，单线程 ScheduledExecutorService
         * 的核心线程又不会被回收，就会**每请求泄漏一个线程**（实测建 200 个协调器泄漏 200 个）。
         * 定时器只做「到点触发一次」，用进程级共享的一个线程足够。
         */
        private val sharedScheduler: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "hedge-timer").apply { isDaemon = true }
            }
        }
    }

    val arbiter = HedgeArbiter()

    private val primaryStream = AtomicReference<InputStream?>(null)
    private val hedgeStream = AtomicReference<InputStream?>(null)
    private val primaryCancel = AtomicReference<(() -> Unit)?>(null)
    private val hedgeCancel = AtomicReference<(() -> Unit)?>(null)
    private val hedgeThread = AtomicReference<Thread?>(null)
    private val timer = AtomicReference<ScheduledFuture<*>?>(null)

    private val settled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val launching = java.util.concurrent.atomic.AtomicBoolean(false)
    private val primaryCancelRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    private val hedgeCancelRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var trigger: (() -> Boolean)? = null

    /** 主路用的输出流（受仲裁）。 */
    fun primaryOutput(): BufferedOutputStream =
        HedgeOutput(real, arbiter, PRIMARY) { cancelHedge() }

    /**
     * 启动对冲定时器。[trigger] 在延迟到点、且主路仍未拿到首帧时调用一次，
     * 由调用方决定是否真的发对冲（选号 / 闸门 / 熔断 / 冷却），返回是否发出。
     */
    fun start(trigger: () -> Boolean) {
        this.trigger = trigger
        if (delayMs <= 0L) return
        runCatching {
            timer.set(scheduler.schedule({ fire() }, delayMs, TimeUnit.MILLISECONDS))
        }
    }

    private fun fire() {
        if (settled.get() || arbiter.claimed || hedgeThread.get() != null) return
        val t = trigger ?: return
        runCatching { t() }
    }

    /**
     * 原子地「检查主路仍活跃 + 起对冲线程」。主路已结束或已出首帧时返回 false。
     *
     * 定时器线程与主路收尾线程之间用这把 CAS 互斥，避免出现
     * 「主路刚结束、对冲线程刚起来」——那一路的资源没人收。
     */
    fun launchHedgeIfActive(body: (BufferedOutputStream) -> Unit): Boolean {
        if (settled.get() || arbiter.claimed) return false
        if (!launching.compareAndSet(false, true)) return false
        if (settled.get() || arbiter.claimed) {
            launching.set(false)
            return false
        }
        val started = startHedgeThread(body)
        launching.set(false)
        return started
    }

    /** 起对冲线程；已在跑返回 false。body 里跑真正的上游转发。 */
    fun startHedgeThread(body: (BufferedOutputStream) -> Unit): Boolean {
        if (hedgeThread.get() != null) return false
        val t = Thread({
            runCatching { body(HedgeOutput(real, arbiter, HEDGE) { cancelPrimary() }) }
        }, "hedge-leg")
        t.isDaemon = true
        if (!hedgeThread.compareAndSet(null, t)) return false
        t.start()
        return true
    }

    /** 登记主路的上游流：取消主路时关掉它，解除阻塞读。 */
    fun registerPrimaryStream(stream: InputStream) {
        primaryStream.set(stream)
        if (primaryLost() || primaryCancelRequested.get()) runCatching { stream.close() }
    }

    /** 登记对冲路的上游流：主路已胜出时立刻关掉，不留连接。 */
    fun registerHedgeStream(stream: InputStream) {
        hedgeStream.set(stream)
        if (primaryWon() || hedgeCancelRequested.get()) runCatching { stream.close() }
    }

    /** 登记主路协程的取消钩子（对冲路胜出时用来取消还在等响应头的请求）。 */
    fun registerPrimaryCancel(cancel: () -> Unit) {
        if (primaryCancelRequested.get() || primaryLost()) {
            // 取消请求先到、登记后到：立刻执行，不能漏掉
            runCatching { cancel() }
            return
        }
        primaryCancel.set(cancel)
    }

    /** 登记对冲路协程的取消钩子。 */
    fun registerHedgeCancel(cancel: () -> Unit) {
        if (hedgeCancelRequested.get() || primaryWon()) {
            runCatching { cancel() }
            return
        }
        hedgeCancel.set(cancel)
    }

    fun primaryLost(): Boolean = arbiter.owner() == HEDGE

    fun primaryWon(): Boolean = arbiter.owner() == PRIMARY

    fun hedgeLaunched(): Boolean = hedgeThread.get() != null

    /** 取消对冲路：取消协程 + 关上游流 + 打断线程（资源释放由对冲路自己的 finally 完成）。 */
    fun cancelHedge() {
        hedgeCancelRequested.set(true)
        runCatching { hedgeCancel.get()?.invoke() }
        runCatching { hedgeStream.get()?.close() }
        runCatching { hedgeThread.get()?.interrupt() }
    }

    /** 取消主路：取消协程 + 关上游流。资源释放由主路自己的 finally 完成。 */
    fun cancelPrimary() {
        primaryCancelRequested.set(true)
        runCatching { primaryCancel.get()?.invoke() }
        runCatching { primaryStream.get()?.close() }
    }

    /** 等对冲线程收口；返回是否已结束。 */
    fun joinHedge(timeoutMs: Long): Boolean {
        val t = hedgeThread.get() ?: return true
        t.join(timeoutMs)
        return !t.isAlive
    }

    /** 主路已结束（成功 / 失败 / 异常）：定时器作废。 */
    fun markPrimarySettled() {
        settled.set(true)
        runCatching { timer.get()?.cancel(false) }
    }

    /** 作废本协调器的定时任务。共享调度器是进程级的，**不在这里关**。 */
    fun shutdown() {
        runCatching { timer.get()?.cancel(false) }
    }
}
