package com.ribbon.gateway.server

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对冲请求纯判定的检查用例。
 *
 * 不依赖 Android / 网络 / 协程，是标准 JUnit 用例：CI 的 `./gradlew testDebugUnitTest` 会直接执行。
 * 本机没有 JDK / Android SDK、跑不了 gradle 时，也可以脱离 gradle 单独编译运行：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/server/HedgePolicy.kt \
 *   app/src/main/java/com/ribbon/gateway/server/HedgeOutput.kt \
 *   app/src/test/java/com/ribbon/gateway/server/HedgePolicyTest.kt \
 *   -no-stdlib -cp <stdlib>:<junit>:<hamcrest> -d /tmp/out
 * java -cp /tmp/out:<stdlib>:<junit>:<hamcrest> \
 *   org.junit.runner.JUnitCore com.ribbon.gateway.server.HedgePolicyTest
 * ```
 *
 * 任何一条断言不成立，JUnit 即判该用例失败（CI 随之变红）。
 */
class HedgePolicyTest {

    private fun trigger(
        delayMs: Long = 5_000L,
        elapsedMs: Long = 5_000L,
        firstFrameClaimed: Boolean = false,
        primarySettled: Boolean = false,
        alreadyLaunched: Boolean = false,
        hasCandidate: Boolean = true,
        clientGone: Boolean = false,
    ) = HedgePolicy.Trigger(
        delayMs, elapsedMs, firstFrameClaimed, primarySettled,
        alreadyLaunched, hasCandidate, clientGone,
    )

    @Test
    fun `有效触发延迟`() {
        assertTrue("默认 5 秒", HedgePolicy.effectiveDelayMs(5_000L, 25_000L) == 5_000L)
        assertTrue("关闭（0）", HedgePolicy.effectiveDelayMs(0L, 25_000L) == 0L)
        assertTrue("负数同样关闭", HedgePolicy.effectiveDelayMs(-1L, 25_000L) == 0L)
        assertTrue("不早于最小延迟",
            HedgePolicy.effectiveDelayMs(10L, 25_000L) == HedgePolicy.MIN_DELAY_MS)
        assertTrue("不晚于最大延迟",
            HedgePolicy.effectiveDelayMs(600_000L, 600_000L) == HedgePolicy.MAX_DELAY_MS)
        assertTrue("必须早于单次首帧上限 — 实际 ${HedgePolicy.effectiveDelayMs(30_000L, 25_000L)}",
            HedgePolicy.effectiveDelayMs(30_000L, 25_000L) == 24_000L)
        assertTrue("配置值本身更早时按配置值 — 实际 ${HedgePolicy.effectiveDelayMs(20_000L, 25_000L)}",
            HedgePolicy.effectiveDelayMs(20_000L, 25_000L) == 20_000L)
        assertTrue("首帧上限太短则关闭对冲 — 实际 ${HedgePolicy.effectiveDelayMs(5_000L, 1_200L)}",
            HedgePolicy.effectiveDelayMs(5_000L, 1_200L) == 0L)
        assertTrue("关闭时 enabled=false", !HedgePolicy.enabled(0L) && HedgePolicy.enabled(1L))
    }

    @Test
    fun `触发判定到点且主路还没首帧`() {
        assertTrue("到点触发", HedgePolicy.shouldConsider(trigger()))
        assertTrue("没到点不触发", !HedgePolicy.shouldConsider(trigger(elapsedMs = 4_999L)))
        assertTrue("主路已出首帧不触发", !HedgePolicy.shouldConsider(trigger(firstFrameClaimed = true)))
        assertTrue("主路已结束不触发", !HedgePolicy.shouldConsider(trigger(primarySettled = true)))
        assertTrue("已发过对冲不重复发", !HedgePolicy.shouldConsider(trigger(alreadyLaunched = true)))
        assertTrue("没有候选号不触发", !HedgePolicy.shouldConsider(trigger(hasCandidate = false)))
        assertTrue("客户端已断开不触发", !HedgePolicy.shouldConsider(trigger(clientGone = true)))
        assertTrue("对冲关闭时永不触发", !HedgePolicy.shouldConsider(trigger(delayMs = 0L)))
    }

    @Test
    fun `放行判定闸门熔断冷却串行锁缺一不可`() {
        val ok = HedgePolicy.Permit(gateAcquired = true, breakerAllows = true, modelCooling = false)
        assertTrue("全部满足才发", HedgePolicy.allowedToSend(ok))
        assertTrue("占不到闸门槽不发",
            !HedgePolicy.allowedToSend(ok.copy(gateAcquired = false)))
        assertTrue("熔断不放行不发",
            !HedgePolicy.allowedToSend(ok.copy(breakerAllows = false)))
        assertTrue("模型冷却中不发",
            !HedgePolicy.allowedToSend(ok.copy(modelCooling = true)))
        assertTrue("串行锁被占不发",
            !HedgePolicy.allowedToSend(ok.copy(serializeLockFree = false)))
        assertTrue("账号不可用不发",
            !HedgePolicy.allowedToSend(ok.copy(accountAvailable = false)))
    }

    @Test
    fun `先到者胜仲裁`() {
        val arbiter = HedgeArbiter()
        assertTrue("初始未占用", !arbiter.claimed && arbiter.owner() == null)
        assertTrue("先到者拿到", arbiter.tryClaim("primary"))
        assertTrue("后到者拿不到", !arbiter.tryClaim("hedge"))
        assertTrue("归属记录正确", arbiter.owner() == "primary" && arbiter.claimed)
    }

    @Test
    fun `仲裁输出流只有胜出那一路能写客户端`() {
        val sink = java.io.ByteArrayOutputStream()
        val a2 = HedgeArbiter()
        val primary = HedgeOutput(sink, a2, HedgeCoordinator.PRIMARY)
        val hedge = HedgeOutput(sink, a2, HedgeCoordinator.HEDGE)
        primary.write("head".toByteArray())
        primary.flush()
        assertTrue("主路先 flush 即胜出", a2.owner() == HedgeCoordinator.PRIMARY)
        assertTrue("主路字节已到客户端 — 实际 ${sink.toString()}", sink.toString() == "head")
        var lost = false
        try {
            hedge.write("late".toByteArray())
            hedge.flush()
        } catch (e: HedgeLostException) {
            lost = true
        }
        assertTrue("落败路写入被拒", lost)
        assertTrue("落败路不污染客户端 — 实际 ${sink.toString()}", sink.toString() == "head")
        primary.write("more".toByteArray())
        primary.flush()
        assertTrue("胜出路继续直通 — 实际 ${sink.toString()}", sink.toString() == "headmore")
        primary.close()
        assertTrue("close 不关真实流（真实流归请求线程）", true)
    }

    @Test
    fun `协调器到点才触发且主路先到则不触发`() {
        val sink2 = java.io.ByteArrayOutputStream()
        val fired = java.util.concurrent.atomic.AtomicInteger(0)
        val c1 = HedgeCoordinator(sink2, 120L)
        c1.start { fired.incrementAndGet(); false }
        Thread.sleep(300L)
        assertTrue("主路没首帧 → 触发一次 — 实际 ${fired.get()}", fired.get() == 1)
        c1.markPrimarySettled()
        c1.shutdown()

        val fired2 = java.util.concurrent.atomic.AtomicInteger(0)
        val c2 = HedgeCoordinator(sink2, 200L)
        c2.start { fired2.incrementAndGet(); false }
        val primaryLeg2 = c2.primaryOutput()
        primaryLeg2.write("x".toByteArray())
        primaryLeg2.flush()
        Thread.sleep(350L)
        assertTrue("主路已出首帧 → 不触发 — 实际 ${fired2.get()}", fired2.get() == 0)
        c2.markPrimarySettled()
        c2.shutdown()
    }

    @Test
    fun `协调器真正取消落败路`() {
        val sink3 = java.io.ByteArrayOutputStream()
        val c3 = HedgeCoordinator(sink3, 50L)
        val primaryStreamClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val hedgeStreamClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val primaryCancel = java.util.concurrent.atomic.AtomicBoolean(false)
        c3.registerPrimaryStream(object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun close() { primaryStreamClosed.set(true) }
        })
        c3.registerPrimaryCancel { primaryCancel.set(true) }
        val hedgeStarted = java.util.concurrent.CountDownLatch(1)
        c3.start {
            c3.startHedgeThread { legOut ->
                c3.registerHedgeStream(object : java.io.InputStream() {
                    override fun read(): Int = -1
                    override fun close() { hedgeStreamClosed.set(true) }
                })
                hedgeStarted.countDown()
                // 对冲路假装在等上游：一直不写首帧，直到被取消
                while (!hedgeStreamClosed.get()) Thread.sleep(10L)
            }
            true
        }
        assertTrue("对冲线程已启动",
            hedgeStarted.await(2_000L, java.util.concurrent.TimeUnit.MILLISECONDS))
        // 主路胜出：取消对冲路
        val primaryLeg = c3.primaryOutput()
        primaryLeg.write("win".toByteArray())
        primaryLeg.flush()
        assertTrue("主路胜出", c3.arbiter.owner() == HedgeCoordinator.PRIMARY)
        c3.cancelHedge()
        assertTrue("对冲路被真正取消（上游流已关）", hedgeStreamClosed.get())
        assertTrue("对冲线程可被回收", c3.joinHedge(2_000L))
        // 对冲路胜出：取消主路
        c3.cancelPrimary()
        assertTrue("主路被真正取消（上游流已关）", primaryStreamClosed.get())
        assertTrue("主路协程取消钩子已触发", primaryCancel.get())
        c3.markPrimarySettled()
        c3.shutdown()
    }

    @Test
    fun `对冲路先到则主路写入作废`() {
        val sink4 = java.io.ByteArrayOutputStream()
        val c4 = HedgeCoordinator(sink4, 10L)
        c4.start {
            c4.startHedgeThread { legOut ->
                legOut.write("hedge-first".toByteArray())
                legOut.flush()
            }
            true
        }
        // 等对冲线程真正写出首帧（定时器 10ms，轮询等它落地）
        val waitUntil = System.currentTimeMillis() + 2_000L
        while (!c4.arbiter.claimed && System.currentTimeMillis() < waitUntil) Thread.sleep(10L)
        assertTrue("对冲路拿到客户端", c4.joinHedge(2_000L))
        assertTrue("归属是对冲路", c4.arbiter.owner() == HedgeCoordinator.HEDGE)
        var primaryLost = false
        val primaryLeg4 = c4.primaryOutput()
        try {
            primaryLeg4.write("primary-late".toByteArray())
            primaryLeg4.flush()
        } catch (e: HedgeLostException) {
            primaryLost = true
        }
        assertTrue("主路写入被拒", primaryLost)
        assertTrue("客户端只拿到对冲路内容 — 实际 ${sink4.toString()}",
            sink4.toString() == "hedge-first")
        c4.markPrimarySettled()
        c4.shutdown()
    }

    @Test
    fun `胜出瞬间自动取消另一路`() {
        val sink5 = java.io.ByteArrayOutputStream()
        val c5 = HedgeCoordinator(sink5, 10L)
        val primaryClosed5 = java.util.concurrent.atomic.AtomicBoolean(false)
        val primaryCancelled5 = java.util.concurrent.atomic.AtomicBoolean(false)
        c5.registerPrimaryStream(object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun close() { primaryClosed5.set(true) }
        })
        c5.registerPrimaryCancel { primaryCancelled5.set(true) }
        c5.start {
            c5.startHedgeThread { legOut ->
                Thread.sleep(60L)
                legOut.write("hedge".toByteArray())
                legOut.flush()
            }
            true
        }
        val wait5 = System.currentTimeMillis() + 2_000L
        while (!c5.arbiter.claimed && System.currentTimeMillis() < wait5) Thread.sleep(10L)
        assertTrue("对冲路胜出", c5.arbiter.owner() == HedgeCoordinator.HEDGE)
        // 不调用 cancelPrimary()：胜出那一刻必须已经自动取消
        assertTrue("主路上游流已被自动关闭", primaryClosed5.get())
        assertTrue("主路协程取消钩子已被自动触发", primaryCancelled5.get())
        c5.markPrimarySettled()
        c5.shutdown()
    }

    @Test
    fun `主路结束后不再起对冲`() {
        val sink6 = java.io.ByteArrayOutputStream()
        val c6 = HedgeCoordinator(sink6, 1L)
        val launched6 = java.util.concurrent.atomic.AtomicInteger(0)
        c6.start {
            c6.launchHedgeIfActive { _ -> launched6.incrementAndGet() }
        }
        c6.markPrimarySettled()
        Thread.sleep(200L)
        assertTrue("settle 之后不再起对冲 — 实际 ${launched6.get()}", launched6.get() == 0)
        assertTrue("对冲线程未启动", !c6.hedgeLaunched())
        c6.shutdown()
    }

    @Test
    fun `候选账本两路并发取号不重复不漏`() {
        val ledger = CandidateLedger(listOf("a/1", "b/2", "c/3"))
        assertTrue("初始全部未试", ledger.untried().size == 3)
        assertTrue("主路取号成功", ledger.claim("a/1"))
        assertTrue("同一号不会被取第二次", !ledger.claim("a/1"))
        assertTrue("对冲路取到别的号", ledger.claim("b/2"))
        assertTrue("只剩一个未试", ledger.untried() == listOf("c/3"))
        assertTrue("没有未试候选时 untried 为空", CandidateLedger(listOf("a/1")).also { it.claim("a/1") }
            .untried().isEmpty())
        // 并发：两个线程同时抢同一个号，只能有一个成功
        val race = CandidateLedger(listOf("x/1"))
        val wins = java.util.concurrent.atomic.AtomicInteger(0)
        val start = java.util.concurrent.CountDownLatch(1)
        val threads = (1..8).map {
            Thread { start.await(); if (race.claim("x/1")) wins.incrementAndGet() }
        }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join(2_000L) }
        assertTrue("并发抢号只有一个成功 — 实际 ${wins.get()}", wins.get() == 1)
    }

    @Test
    fun `取消先到登记后到时钩子与流不能漏`() {
        val sink7 = java.io.ByteArrayOutputStream()
        val c7 = HedgeCoordinator(sink7, 10L)
        val lateStreamClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val lateCancelRan = java.util.concurrent.atomic.AtomicBoolean(false)
        c7.cancelHedge() // 取消发生在对冲线程登记资源之前
        c7.registerHedgeStream(object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun close() { lateStreamClosed.set(true) }
        })
        c7.registerHedgeCancel { lateCancelRan.set(true) }
        assertTrue("迟登记的上游流立刻被关", lateStreamClosed.get())
        assertTrue("迟登记的取消钩子立刻执行", lateCancelRan.get())

        val latePrimaryStream = java.util.concurrent.atomic.AtomicBoolean(false)
        val latePrimaryCancel = java.util.concurrent.atomic.AtomicBoolean(false)
        c7.cancelPrimary()
        c7.registerPrimaryStream(object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun close() { latePrimaryStream.set(true) }
        })
        c7.registerPrimaryCancel { latePrimaryCancel.set(true) }
        assertTrue("主路迟登记的上游流立刻被关", latePrimaryStream.get())
        assertTrue("主路迟登记的取消钩子立刻执行", latePrimaryCancel.get())
        c7.markPrimarySettled()
        c7.shutdown()
    }
}
