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
        BatchThrottle.setLanes(1)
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
        BatchThrottle.setLanes(4)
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
        BatchThrottle.setLanes(1)
        assertTrue("4 路应能同时在跑，实测 ${maxInFlight.get()}", maxInFlight.get() in 2..4)
        assertEquals("排队的请求应等到路而不是被拒", 0, busy)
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
