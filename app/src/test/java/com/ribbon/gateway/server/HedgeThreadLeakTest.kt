package com.ribbon.gateway.server

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对冲协调器的调度器线程泄漏检查。
 *
 * 缺陷：每次尝试都 new 一个 [HedgeCoordinator]，默认参数 [HedgeCoordinator] 每次都
 * `Executors.newSingleThreadScheduledExecutor{}` 新建一个单线程 executor，而
 * `shutdown()` 只 cancel 定时任务、**不关 executor**，网关里也没调 shutdown。
 * 单线程 ScheduledExecutorService 的核心线程不会被回收，所以每请求泄漏一个线程。
 *
 * 标准 JUnit 用例：CI 的 `./gradlew testDebugUnitTest` 会直接执行。
 * 本机没有 JDK / Android SDK、跑不了 gradle 时，也可以脱离 gradle 单独编译运行：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/server/HedgePolicy.kt \
 *   app/src/main/java/com/ribbon/gateway/server/HedgeOutput.kt \
 *   app/src/test/java/com/ribbon/gateway/server/HedgeThreadLeakTest.kt \
 *   -no-stdlib -cp <stdlib>:<junit>:<hamcrest> -d /tmp/out
 * java -cp /tmp/out:<stdlib>:<junit>:<hamcrest> \
 *   org.junit.runner.JUnitCore com.ribbon.gateway.server.HedgeThreadLeakTest
 * ```
 *
 * 注意：三段检查共用同一个「基线线程数」，第二段是相对第一段之后的累积判断，
 * 所以刻意保持成**一个** @Test 顺序执行，不拆成多个方法（拆开会各自重新取基线，
 * 第二段的泄漏就会被自己的基线吃掉，等于把断言改弱）。
 */
class HedgeThreadLeakTest {

    private fun hedgeTimerThreads(): Int =
        Thread.getAllStackTraces().keys.count { it.name.startsWith("hedge-timer") && it.isAlive }

    private class NullOut : OutputStream() {
        override fun write(b: Int) {}
        override fun write(b: ByteArray, off: Int, len: Int) {}
    }

    @Test
    fun `建 200 个协调器并 shutdown 后 hedge-timer 线程不应累积`() {
        val out = NullOut()

        // == 1. 建 200 个协调器并 shutdown，hedge-timer 线程不应累积 ==
        val baseline = hedgeTimerThreads()
        repeat(200) {
            val c = HedgeCoordinator(out, 5_000L)
            c.start { false }
            c.shutdown()
        }
        // 给线程一点时间起来
        Thread.sleep(400)
        val after = hedgeTimerThreads()
        assertTrue(
            "线程数不随协调器数量增长 — 基线 $baseline 个，建 200 个协调器后 $after 个（泄漏 ${after - baseline} 个）",
            after - baseline <= 1,
        )

        // == 2. 再来一轮，稳定后仍不增长 ==
        repeat(200) {
            val c = HedgeCoordinator(out, 5_000L)
            c.start { false }
            c.shutdown()
        }
        Thread.sleep(400)
        val after2 = hedgeTimerThreads()
        assertTrue(
            "第二轮后仍不累积 — 基线 $baseline 个，第二轮后 $after2 个",
            after2 - baseline <= 1,
        )

        // == 3. 协调器照常能用（没被改成不可用）==
        val c = HedgeCoordinator(ByteArrayOutputStream(), 500L)
        var fired = false
        c.start { fired = true; true }
        Thread.sleep(900)
        assertTrue("定时器到点触发 — 未触发", fired)
        c.shutdown()
    }
}
