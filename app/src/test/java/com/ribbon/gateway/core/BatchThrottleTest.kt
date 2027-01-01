package com.ribbon.gateway.core

import com.ribbon.gateway.data.StrategyPrefs
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批量节流器测试。
 *
 * 验四件事：同渠道并发为 1、渠道之间可并发、同渠道相邻两次请求间隔不小于配置值、
 * 动作抛异常后闸门仍会释放。每个用例用独立 provider，避免互相污染闸门与上次完成时间。
 */
class BatchThrottleTest {

    @Test
    fun `默认间隔 raccoon 1500ms 其它渠道 300ms`() {
        // 单元测试里 StrategyPrefs 未 attach：走内置默认
        assertEquals(1500L, StrategyPrefs.batchGapMs("raccoon"))
        assertEquals(300L, StrategyPrefs.batchGapMs("unit-test-other"))
        assertEquals(300L, StrategyPrefs.BATCH_GAP_DEFAULT_MS)
        assertEquals(1500L, StrategyPrefs.BATCH_GAP_RACCOON_MS)
    }

    @Test
    fun `默认路数为 1 时同渠道串行`() = runBlocking {
        val provider = "unit-test-serial"
        BatchThrottle.setLanes(provider, 1)
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        coroutineScope {
            (1..8).map {
                async(Dispatchers.Default) {
                    BatchThrottle.run(provider) {
                        val now = inFlight.incrementAndGet()
                        maxInFlight.updateAndGet { prev -> maxOf(prev, now) }
                        delay(20)
                        inFlight.decrementAndGet()
                    }
                }
            }.awaitAll()
        }
        assertEquals("默认必须串行", 1, maxInFlight.get())
    }

    @Test
    fun `setLanes 后同渠道按路数并发且多余请求不报闸门占用`() = runBlocking {
        val provider = "unit-test-lanes"
        BatchThrottle.setLanes(provider, 4)
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        var busy = 0
        // 8 个请求、4 路：多出的 4 个要排队等到路，不能抛 GateBusy
        coroutineScope {
            (1..8).map {
                async(Dispatchers.Default) {
                    try {
                        BatchThrottle.run(provider) {
                            val now = inFlight.incrementAndGet()
                            maxInFlight.updateAndGet { prev -> maxOf(prev, now) }
                            delay(60)
                            inFlight.decrementAndGet()
                        }
                    } catch (e: BatchThrottle.GateBusy) { busy++ }
                }
            }.awaitAll()
        }
        BatchThrottle.setLanes(provider, 1)
        assertTrue("4 路应能同时在跑，实测 ${maxInFlight.get()}", maxInFlight.get() in 2..4)
        assertEquals("排队的请求应等到路而不是被拒", 0, busy)
    }

    @Test
    fun `路数按渠道独立，A 渠道归 1 不影响 B 渠道并发`() = runBlocking {
        val a = "unit-test-lanes-a"
        val b = "unit-test-lanes-b"
        BatchThrottle.setLanes(a, 4)
        BatchThrottle.setLanes(b, 4)
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        coroutineScope {
            (1..4).map {
                async(Dispatchers.Default) {
                    BatchThrottle.run(b) {
                        val now = inFlight.incrementAndGet()
                        maxInFlight.updateAndGet { prev -> maxOf(prev, now) }
                        delay(80)
                        inFlight.decrementAndGet()
                    }
                }
            }.awaitAll()
        }
        // A 渠道批次收尾把自己的路数归 1 —— 不能把 B 的 4 路一起压回串行
        BatchThrottle.setLanes(a, 1)
        val maxAfter = AtomicInteger(0)
        coroutineScope {
            (1..4).map {
                async(Dispatchers.Default) {
                    BatchThrottle.run(b) {
                        val now = inFlight.incrementAndGet()
                        maxAfter.updateAndGet { prev -> maxOf(prev, now) }
                        delay(80)
                        inFlight.decrementAndGet()
                    }
                }
            }.awaitAll()
        }
        BatchThrottle.setLanes(b, 1)
        assertTrue(
            "A 归 1 后 B 仍应能多路并发，实测 ${maxAfter.get()}",
            maxAfter.get() >= 2,
        )
    }

    @Test
    fun `等间隔期间被取消的请求不留下完成时间戳`() = runBlocking {
        val provider = "unit-test-cancel-before-block"
        val gap = BatchThrottle.gapMs(provider)
        // 1) 先跑一次真实请求，让这条路有「上次完成时间」
        BatchThrottle.run(provider) { }
        // 2) 紧接着再进一次：会卡在等间隔的 delay 里，此时取消 —— block 没跑
        val cancelled = runCatching {
            kotlinx.coroutines.withTimeout(1) {
                BatchThrottle.run(provider) { error("不该跑到 block") }
            }
        }
        assertTrue("等待期间取消应抛超时", cancelled.isFailure)
        // 3) 等过 gap 后，步骤 1 的时间戳已过期。此时再跑真实请求：
        //    若步骤 2 的取消被打上了时间戳，这里就得再等一个完整 gap；
        //    没打时间戳的话应该立刻进去
        delay(gap + 20L)
        val start = TimeSource.millis()
        BatchThrottle.run(provider) { }
        val elapsed = TimeSource.millis() - start
        assertTrue(
            "被取消的等待不该留时间戳：真实请求应立刻放行，实际等了 $elapsed ms",
            elapsed < gap - 20L,
        )
    }

    @Test
    fun `不同渠道可以并发`() = runBlocking {
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        coroutineScope {
            listOf("unit-test-a", "unit-test-b", "unit-test-c").map { provider ->
                async(Dispatchers.Default) {
                    BatchThrottle.run(provider) {
                        val now = inFlight.incrementAndGet()
                        maxInFlight.updateAndGet { prev -> maxOf(prev, now) }
                        delay(120)
                        inFlight.decrementAndGet()
                    }
                }
            }.awaitAll()
        }
        assertTrue("渠道之间应能同时在跑", maxInFlight.get() >= 2)
    }

    @Test
    fun `同渠道相邻两次请求间隔不小于配置值`() = runBlocking {
        val provider = "unit-test-gap"
        val gap = BatchThrottle.gapMs(provider)
        BatchThrottle.run(provider) { }
        val start = TimeSource.millis()
        BatchThrottle.run(provider) { }
        val elapsed = TimeSource.millis() - start
        assertTrue(
            "相邻两次请求间隔应不小于 $gap ms，实际 $elapsed ms",
            elapsed >= gap - 20L,
        )
    }

    @Test
    fun `间隔从上一次请求结束算起`() = runBlocking {
        val provider = "unit-test-gap-from-end"
        val gap = BatchThrottle.gapMs(provider)
        BatchThrottle.run(provider) { delay(200) }
        val end = TimeSource.millis()
        BatchThrottle.run(provider) { }
        val elapsed = TimeSource.millis() - end
        assertTrue(
            "上一次请求耗时不该把间隔吃掉：应 ≥ $gap ms，实际 $elapsed ms",
            elapsed >= gap - 20L,
        )
    }

    @Test
    fun `动作抛异常后闸门仍释放`() = runBlocking {
        val provider = "unit-test-throw"
        val thrown = runCatching {
            BatchThrottle.run(provider) { error("boom") }
        }
        assertTrue("异常应原样抛出", thrown.isFailure)
        // 闸门没被占死：后续请求仍能进
        val ok = withContext(Dispatchers.Default) {
            BatchThrottle.run(provider) { "ok" }
        }
        assertEquals("ok", ok)
    }
}
