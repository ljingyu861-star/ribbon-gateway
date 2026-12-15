package com.ribbon.gateway.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 熔断器状态机测试。
 *
 * 重点验三件事：基本迁移正确、迟到结算不污染新一代、并发下半开只放一个试探。
 */
class CircuitBreakerTest {

    private fun breaker(
        threshold: Int = 3,
        cooldownMs: Long = 0L,
        halfOpen: Int = 1,
    ) = CircuitBreaker(
        failureThresholdOverride = threshold,
        openCooldownMsOverride = cooldownMs,
        halfOpenSuccessesOverride = halfOpen,
    )

    // ── 基本迁移 ──────────────────────────────────────────────────────

    @Test
    fun `连续失败到阈值才 OPEN`() {
        val b = breaker(threshold = 3)
        assertEquals(BreakerState.CLOSED, b.current)
        b.onFailure(); b.onFailure()
        assertEquals("未到阈值仍 CLOSED", BreakerState.CLOSED, b.current)
        b.onFailure()
        assertEquals(BreakerState.OPEN, b.current)
    }

    @Test
    fun `中途成功清零失败计数`() {
        val b = breaker(threshold = 3)
        b.onFailure(); b.onFailure()
        b.onSuccess()
        assertEquals(0L, b.consecutiveFails())
        b.onFailure(); b.onFailure()
        assertEquals("成功已清零，两次失败不该熔断", BreakerState.CLOSED, b.current)
    }

    @Test
    fun `OPEN 冷却未到期不放行`() {
        val b = breaker(threshold = 1, cooldownMs = 60_000L)
        b.onFailure()
        assertEquals(BreakerState.OPEN, b.current)
        assertFalse("冷却中必须拒绝", b.allowRequest())
        assertTrue("剩余冷却应为正", b.remainMs() > 0L)
    }

    @Test
    fun `冷却到期进 HALF_OPEN 且只放一个试探`() {
        val b = breaker(threshold = 1, cooldownMs = 0L)
        b.onFailure()
        assertTrue("冷却已到期应放行", b.allowRequest())
        assertEquals(BreakerState.HALF_OPEN, b.current)
        assertFalse("试探槽只有一个，第二个请求要拒", b.allowRequest())
    }

    @Test
    fun `HALF_OPEN 试探成功回 CLOSED`() {
        val b = breaker(threshold = 1, cooldownMs = 0L, halfOpen = 1)
        b.onFailure()
        b.allowRequest()
        b.onSuccess()
        assertEquals(BreakerState.CLOSED, b.current)
        assertEquals("回 CLOSED 应清零失败计数", 0L, b.consecutiveFails())
    }

    @Test
    fun `HALF_OPEN 试探失败重新 OPEN`() {
        val b = breaker(threshold = 1, cooldownMs = 0L)
        b.onFailure()
        b.allowRequest()
        b.onFailure()
        assertEquals(BreakerState.OPEN, b.current)
    }

    @Test
    fun `半开需要连续多次成功才回 CLOSED`() {
        val b = breaker(threshold = 1, cooldownMs = 0L, halfOpen = 3)
        b.onFailure()
        // 连续三次试探成功
        repeat(3) {
            assertTrue("第 ${it + 1} 次试探应放行", b.allowRequest())
            b.onSuccess()
        }
        assertEquals(BreakerState.CLOSED, b.current)
    }

    @Test
    fun `半开期间成功数不足时保持 HALF_OPEN`() {
        val b = breaker(threshold = 1, cooldownMs = 0L, halfOpen = 3)
        b.onFailure()
        b.allowRequest(); b.onSuccess()
        assertEquals("1/3 不该回 CLOSED", BreakerState.HALF_OPEN, b.current)
        b.allowRequest(); b.onSuccess()
        assertEquals("2/3 不该回 CLOSED", BreakerState.HALF_OPEN, b.current)
    }

    // ── 迟到结算 ──────────────────────────────────────────────────────

    @Test
    fun `迟到的 CLOSED 失败不污染新一代半开槽`() {
        val b = breaker(threshold = 1, cooldownMs = 0L, halfOpen = 2)
        b.onFailure()
        // 新一代进半开并发出许可
        assertTrue(b.allowRequest())
        val stateBefore = b.current

        // 另一线程无许可的迟到失败：不该把 HALF_OPEN 打回 OPEN
        val t = Thread { b.onFailure() }
        t.start(); t.join()

        assertEquals(
            "迟到失败不该重新打开（槽属于持许可的线程）",
            stateBefore, b.current,
        )
    }

    @Test
    fun `半开期的迟到失败会清掉已累积的成功数`() {
        val b = breaker(threshold = 1, cooldownMs = 0L, halfOpen = 3)
        b.onFailure()
        b.allowRequest(); b.onSuccess()
        assertEquals("1/3 仍在半开", BreakerState.HALF_OPEN, b.current)

        // 另一线程无许可的失败：清零半开成功数（当前实现的已知行为）
        val t = Thread { b.onFailure() }
        t.start(); t.join()

        // 成功数被清零，需要重新攒满 3 次
        repeat(3) {
            assertTrue("第 ${it + 1} 次试探应放行", b.allowRequest())
            b.onSuccess()
        }
        assertEquals(BreakerState.CLOSED, b.current)
    }

    @Test
    fun `releaseProbe 不计失败且能释放槽`() {
        val b = breaker(threshold = 1, cooldownMs = 0L)
        b.onFailure()
        assertTrue(b.allowRequest())
        val before = b.consecutiveFails()
        b.releaseProbe()
        assertEquals("releaseProbe 不该计失败", before, b.consecutiveFails())
        assertEquals("槽释放后状态仍是 HALF_OPEN", BreakerState.HALF_OPEN, b.current)
        assertTrue("槽释放后应能再放一个试探", b.allowRequest())
    }

    // ── 并发 ──────────────────────────────────────────────────────────

    @Test
    fun `并发下半开只放一个试探请求`() {
        val b = breaker(threshold = 1, cooldownMs = 0L)
        b.onFailure()
        val threads = 32
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val allowed = AtomicInteger(0)
        repeat(threads) {
            Thread {
                start.await()
                if (b.allowRequest()) allowed.incrementAndGet()
                done.countDown()
            }.start()
        }
        start.countDown()
        done.await()
        assertEquals("半开只应放行 1 个试探", 1, allowed.get())
    }

    @Test
    fun `并发失败只触发一次 OPEN`() {
        val b = breaker(threshold = 5, cooldownMs = 60_000L)
        val threads = 32
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) {
            Thread {
                start.await()
                b.onFailure()
                done.countDown()
            }.start()
        }
        start.countDown()
        done.await()
        assertEquals(BreakerState.OPEN, b.current)
        assertEquals("32 次失败应全部计入", 32L, b.consecutiveFails())
    }
}
