package com.ribbon.gateway.data

import com.ribbon.gateway.core.TimeSource

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** 熔断器注册表的原地重置语义：实例不替换、在途许可按 epoch 作废、ThreadLocal 不泄漏。 */
class BreakersInstanceTest {

    @After
    fun restoreTime() {
        TimeSource.now = { System.currentTimeMillis() }
    }

    private fun open(b: CircuitBreaker) {
        repeat(3) {
            b.allowRequest()
            b.onFailure()
        }
        assertEquals(BreakerState.OPEN, b.current)
    }

    @Test
    fun `clear 原地重置且实例身份不变`() {
        val bs = Breakers()
        val b = bs.breakerFor("p", "u")
        open(b)
        bs.clear("p", "u")
        assertEquals(BreakerState.CLOSED, b.current)
        assertSame(b, bs.breakerFor("p", "u"))
    }

    @Test
    fun `半开许可在途时被 clear：旧请求迟到结算不碰新一代状态也不卡槽`() {
        var now = 1_000_000L
        TimeSource.now = { now }
        val bs = Breakers()
        val b = bs.breakerFor("p", "u")
        open(b)
        // 推进到熔断冷却到期，进入半开并拿一个试探许可（在本线程 ThreadLocal 里）
        now += 3_600_000L + 1L
        assertEquals(true, b.allowRequest())
        assertEquals(BreakerState.HALF_OPEN, b.current)
        // 在试探在途时 reset：不替换实例
        bs.clear("p", "u")
        assertEquals(BreakerState.CLOSED, b.current)
        // 旧试探迟到的失败（带着旧 epoch 许可）不能把新 CLOSED 打回 OPEN
        b.onFailure()
        assertEquals(BreakerState.CLOSED, b.current)
        assertEquals(0L, b.consecutiveFails())
        // 新请求能正常放行与结算
        assertEquals(true, b.allowRequest())
        b.onSuccess()
        assertEquals(BreakerState.CLOSED, b.current)
    }
}
