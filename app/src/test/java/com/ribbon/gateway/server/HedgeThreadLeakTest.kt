package com.ribbon.gateway.server

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * 对冲协调器的调度器线程泄漏检查。
 *
 * 缺陷：每次尝试都 new 一个 [HedgeCoordinator]，默认参数 [HedgeCoordinator] 每次都
 * `Executors.newSingleThreadScheduledExecutor{}` 新建一个单线程 executor，而
 * `shutdown()` 只 cancel 定时任务、**不关 executor**，网关里也没调 shutdown。
 * 单线程 ScheduledExecutorService 的核心线程不会被回收，所以每请求泄漏一个线程。
 *
 * 用法（不依赖 Android / 网络）：
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/server/HedgePolicy.kt \
 *   app/src/main/java/com/ribbon/gateway/server/HedgeOutput.kt \
 *   app/src/test/java/com/ribbon/gateway/server/HedgeThreadLeakTest.kt \
 *   -no-stdlib -cp <stdlib> -d /tmp/out
 * java -cp /tmp/out:<stdlib> com.ribbon.gateway.server.HedgeThreadLeakTestKt
 * ```
 */
private var checks = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    checks++
    if (!cond) throw AssertionError("FAIL: $name ${if (detail.isEmpty()) "" else "— $detail"}")
    println("  ok  $name")
}

private fun hedgeTimerThreads(): Int =
    Thread.getAllStackTraces().keys.count { it.name.startsWith("hedge-timer") && it.isAlive }

private class NullOut : OutputStream() {
    override fun write(b: Int) {}
    override fun write(b: ByteArray, off: Int, len: Int) {}
}

fun main() {
    val out = NullOut()

    println("== 1. 建 200 个协调器并 shutdown，hedge-timer 线程不应累积 ==")
    val baseline = hedgeTimerThreads()
    repeat(200) {
        val c = HedgeCoordinator(out, 5_000L)
        c.start { false }
        c.shutdown()
    }
    // 给线程一点时间起来
    Thread.sleep(400)
    val after = hedgeTimerThreads()
    check(
        "线程数不随协调器数量增长",
        after - baseline <= 1,
        "基线 $baseline 个，建 200 个协调器后 $after 个（泄漏 ${after - baseline} 个）",
    )

    println("== 2. 再来一轮，稳定后仍不增长 ==")
    repeat(200) {
        val c = HedgeCoordinator(out, 5_000L)
        c.start { false }
        c.shutdown()
    }
    Thread.sleep(400)
    val after2 = hedgeTimerThreads()
    check(
        "第二轮后仍不累积",
        after2 - baseline <= 1,
        "基线 $baseline 个，第二轮后 $after2 个",
    )

    println("== 3. 协调器照常能用（没被改成不可用）===")
    val c = HedgeCoordinator(ByteArrayOutputStream(), 500L)
    var fired = false
    c.start { fired = true; true }
    Thread.sleep(900)
    check("定时器到点触发", fired, "未触发")
    c.shutdown()

    println()
    println("全部通过：$checks 项断言")
}
