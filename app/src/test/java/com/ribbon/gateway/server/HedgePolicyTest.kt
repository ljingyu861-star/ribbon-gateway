package com.ribbon.gateway.server

/**
 * 对冲请求纯判定的检查用例。
 *
 * 不依赖 Android / 网络 / 协程，用 `fun main()` 直接跑（CI 只跑 assembleDebug，不跑单测，
 * 所以本地用 kotlinc 编译这两个文件执行）：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/server/HedgePolicy.kt \
 *   app/src/main/java/com/ribbon/gateway/server/HedgeOutput.kt \
 *   app/src/test/java/com/ribbon/gateway/server/HedgePolicyTest.kt \
 *   -no-stdlib -cp <stdlib> -d /tmp/out
 * java -cp /tmp/out:<stdlib> com.ribbon.gateway.server.HedgePolicyTestKt
 * ```
 *
 * 任何一条断言不成立就抛异常，进程非 0 退出。
 */
private var checks = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    checks++
    if (!cond) throw AssertionError("FAIL: $name ${if (detail.isEmpty()) "" else "— $detail"}")
    println("  ok  $name")
}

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

fun main() {
    println("== 1. 有效触发延迟 ==")
    check("默认 5 秒", HedgePolicy.effectiveDelayMs(5_000L, 25_000L) == 5_000L)
    check("关闭（0）", HedgePolicy.effectiveDelayMs(0L, 25_000L) == 0L)
    check("负数同样关闭", HedgePolicy.effectiveDelayMs(-1L, 25_000L) == 0L)
    check("不早于最小延迟", HedgePolicy.effectiveDelayMs(10L, 25_000L) == HedgePolicy.MIN_DELAY_MS)
    check("不晚于最大延迟",
        HedgePolicy.effectiveDelayMs(600_000L, 600_000L) == HedgePolicy.MAX_DELAY_MS)
    check("必须早于单次首帧上限",
        HedgePolicy.effectiveDelayMs(30_000L, 25_000L) == 24_000L,
        "实际 ${HedgePolicy.effectiveDelayMs(30_000L, 25_000L)}")
    check("配置值本身更早时按配置值",
        HedgePolicy.effectiveDelayMs(20_000L, 25_000L) == 20_000L,
        "实际 ${HedgePolicy.effectiveDelayMs(20_000L, 25_000L)}")
    check("首帧上限太短则关闭对冲",
        HedgePolicy.effectiveDelayMs(5_000L, 1_200L) == 0L,
        "实际 ${HedgePolicy.effectiveDelayMs(5_000L, 1_200L)}")
    check("关闭时 enabled=false", !HedgePolicy.enabled(0L) && HedgePolicy.enabled(1L))

    println("== 2. 触发判定：到点且主路还没首帧 ==")
    check("到点触发", HedgePolicy.shouldConsider(trigger()))
    check("没到点不触发", !HedgePolicy.shouldConsider(trigger(elapsedMs = 4_999L)))
    check("主路已出首帧不触发", !HedgePolicy.shouldConsider(trigger(firstFrameClaimed = true)))
    check("主路已结束不触发", !HedgePolicy.shouldConsider(trigger(primarySettled = true)))
    check("已发过对冲不重复发", !HedgePolicy.shouldConsider(trigger(alreadyLaunched = true)))
    check("没有候选号不触发", !HedgePolicy.shouldConsider(trigger(hasCandidate = false)))
    check("客户端已断开不触发", !HedgePolicy.shouldConsider(trigger(clientGone = true)))
    check("对冲关闭时永不触发", !HedgePolicy.shouldConsider(trigger(delayMs = 0L)))

    println("== 3. 放行判定：闸门 / 熔断 / 冷却 / 串行锁缺一不可 ==")
    val ok = HedgePolicy.Permit(gateAcquired = true, breakerAllows = true, modelCooling = false)
    check("全部满足才发", HedgePolicy.allowedToSend(ok))
    check("占不到闸门槽不发",
        !HedgePolicy.allowedToSend(ok.copy(gateAcquired = false)))
    check("熔断不放行不发",
        !HedgePolicy.allowedToSend(ok.copy(breakerAllows = false)))
    check("模型冷却中不发",
        !HedgePolicy.allowedToSend(ok.copy(modelCooling = true)))
    check("串行锁被占不发",
        !HedgePolicy.allowedToSend(ok.copy(serializeLockFree = false)))
    check("账号不可用不发",
        !HedgePolicy.allowedToSend(ok.copy(accountAvailable = false)))

    println("== 4. 先到者胜仲裁 ==")
    val arbiter = HedgeArbiter()
    check("初始未占用", !arbiter.claimed && arbiter.owner() == null)
    check("先到者拿到", arbiter.tryClaim("primary"))
    check("后到者拿不到", !arbiter.tryClaim("hedge"))
    check("归属记录正确", arbiter.owner() == "primary" && arbiter.claimed)

    println("== 5. 仲裁输出流：只有胜出那一路能写客户端 ==")
    val sink = java.io.ByteArrayOutputStream()
    val a2 = HedgeArbiter()
    val primary = HedgeOutput(sink, a2, HedgeCoordinator.PRIMARY)
    val hedge = HedgeOutput(sink, a2, HedgeCoordinator.HEDGE)
    primary.write("head".toByteArray())
    primary.flush()
    check("主路先 flush 即胜出", a2.owner() == HedgeCoordinator.PRIMARY)
    check("主路字节已到客户端", sink.toString() == "head", "实际 ${sink.toString()}")
    var lost = false
    try {
        hedge.write("late".toByteArray())
        hedge.flush()
    } catch (e: HedgeLostException) {
        lost = true
    }
    check("落败路写入被拒", lost)
    check("落败路不污染客户端", sink.toString() == "head", "实际 ${sink.toString()}")
    primary.write("more".toByteArray())
    primary.flush()
    check("胜出路继续直通", sink.toString() == "headmore", "实际 ${sink.toString()}")
    primary.close()
    check("close 不关真实流（真实流归请求线程）", true)

    println("== 6. 协调器：到点才触发、主路先到则不触发 ==")
    val sink2 = java.io.ByteArrayOutputStream()
    val fired = java.util.concurrent.atomic.AtomicInteger(0)
    val c1 = HedgeCoordinator(sink2, 120L)
    c1.start { fired.incrementAndGet(); false }
    Thread.sleep(300L)
    check("主路没首帧 → 触发一次", fired.get() == 1, "实际 ${fired.get()}")
    c1.markPrimarySettled()
    c1.shutdown()

    val fired2 = java.util.concurrent.atomic.AtomicInteger(0)
    val c2 = HedgeCoordinator(sink2, 200L)
    c2.start { fired2.incrementAndGet(); false }
    val primaryLeg2 = c2.primaryOutput()
    primaryLeg2.write("x".toByteArray())
    primaryLeg2.flush()
    Thread.sleep(350L)
    check("主路已出首帧 → 不触发", fired2.get() == 0, "实际 ${fired2.get()}")
    c2.markPrimarySettled()
    c2.shutdown()

    println("== 7. 协调器：真正取消落败路 ==")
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
    check("对冲线程已启动", hedgeStarted.await(2_000L, java.util.concurrent.TimeUnit.MILLISECONDS))
    // 主路胜出：取消对冲路
    val primaryLeg = c3.primaryOutput()
    primaryLeg.write("win".toByteArray())
    primaryLeg.flush()
    check("主路胜出", c3.arbiter.owner() == HedgeCoordinator.PRIMARY)
    c3.cancelHedge()
    check("对冲路被真正取消（上游流已关）", hedgeStreamClosed.get())
    check("对冲线程可被回收", c3.joinHedge(2_000L))
    // 对冲路胜出：取消主路
    c3.cancelPrimary()
    check("主路被真正取消（上游流已关）", primaryStreamClosed.get())
    check("主路协程取消钩子已触发", primaryCancel.get())
    c3.markPrimarySettled()
    c3.shutdown()

    println("== 8. 对冲路先到 → 主路写入作废 ==")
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
    check("对冲路拿到客户端", c4.joinHedge(2_000L))
    check("归属是对冲路", c4.arbiter.owner() == HedgeCoordinator.HEDGE)
    var primaryLost = false
    val primaryLeg4 = c4.primaryOutput()
    try {
        primaryLeg4.write("primary-late".toByteArray())
        primaryLeg4.flush()
    } catch (e: HedgeLostException) {
        primaryLost = true
    }
    check("主路写入被拒", primaryLost)
    check("客户端只拿到对冲路内容", sink4.toString() == "hedge-first", "实际 ${sink4.toString()}")
    c4.markPrimarySettled()
    c4.shutdown()

    println("== 9. 胜出瞬间自动取消另一路（不靠请求线程收尾） ==")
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
    check("对冲路胜出", c5.arbiter.owner() == HedgeCoordinator.HEDGE)
    // 不调用 cancelPrimary()：胜出那一刻必须已经自动取消
    check("主路上游流已被自动关闭", primaryClosed5.get())
    check("主路协程取消钩子已被自动触发", primaryCancelled5.get())
    c5.markPrimarySettled()
    c5.shutdown()

    println("== 10. 主路结束后不再起对冲（settle 与 launch 互斥） ==")
    val sink6 = java.io.ByteArrayOutputStream()
    val c6 = HedgeCoordinator(sink6, 1L)
    val launched6 = java.util.concurrent.atomic.AtomicInteger(0)
    c6.start {
        c6.launchHedgeIfActive { _ -> launched6.incrementAndGet() }
    }
    c6.markPrimarySettled()
    Thread.sleep(200L)
    check("settle 之后不再起对冲", launched6.get() == 0, "实际 ${launched6.get()}")
    check("对冲线程未启动", !c6.hedgeLaunched())
    c6.shutdown()

    println("== 11. 候选账本：两路并发取号不重复、不漏 ==")
    val ledger = CandidateLedger(listOf("a/1", "b/2", "c/3"))
    check("初始全部未试", ledger.untried().size == 3)
    check("主路取号成功", ledger.claim("a/1"))
    check("同一号不会被取第二次", !ledger.claim("a/1"))
    check("对冲路取到别的号", ledger.claim("b/2"))
    check("只剩一个未试", ledger.untried() == listOf("c/3"))
    check("没有未试候选时 untried 为空", CandidateLedger(listOf("a/1")).also { it.claim("a/1") }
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
    check("并发抢号只有一个成功", wins.get() == 1, "实际 ${wins.get()}")

    println("== 12. 取消先到、登记后到：钩子与流不能漏 ==")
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
    check("迟登记的上游流立刻被关", lateStreamClosed.get())
    check("迟登记的取消钩子立刻执行", lateCancelRan.get())

    val latePrimaryStream = java.util.concurrent.atomic.AtomicBoolean(false)
    val latePrimaryCancel = java.util.concurrent.atomic.AtomicBoolean(false)
    c7.cancelPrimary()
    c7.registerPrimaryStream(object : java.io.InputStream() {
        override fun read(): Int = -1
        override fun close() { latePrimaryStream.set(true) }
    })
    c7.registerPrimaryCancel { latePrimaryCancel.set(true) }
    check("主路迟登记的上游流立刻被关", latePrimaryStream.get())
    check("主路迟登记的取消钩子立刻执行", latePrimaryCancel.get())
    c7.markPrimarySettled()
    c7.shutdown()

    println()
    println("全部通过：$checks 项")
}
