package com.ribbon.gateway.data

import com.ribbon.gateway.core.TimeSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 并发闸门的占槽/释放/回滚/间隔行为（网关限流正确性的地基层）。 */
class ConcurrencyGateTest {

    @After
    fun restoreTime() {
        TimeSource.now = { System.currentTimeMillis() }
    }

    @Test
    fun `不限模式始终放行且释放不改变计数`() {
        val g = ConcurrencyGate(maxGlobal = 0, maxPerAccount = 0, minIntervalMs = 0)
        repeat(50) { assertTrue(g.tryAcquire("p/u1")) }
        g.release("p/u1")
        assertEquals(0, g.inFlightGlobal())
    }

    @Test
    fun `单账号上限：同号占满后拒绝，别的号不受影响，释放后可再占`() {
        val g = ConcurrencyGate(maxGlobal = 0, maxPerAccount = 1, minIntervalMs = 0)
        assertTrue(g.tryAcquire("p/u1"))
        assertFalse(g.tryAcquire("p/u1"))
        assertTrue(g.tryAcquire("p/u2"))
        g.release("p/u1")
        assertTrue(g.tryAcquire("p/u1"))
        assertEquals(1, g.inFlightOf("p/u1"))
        assertEquals(1, g.inFlightOf("p/u2"))
        // maxGlobal=0 时全局计数不参与（不计也不限）
        assertEquals(0, g.inFlightGlobal())
    }

    @Test
    fun `全局上限：占满后任何号都被拒，且被拒不占计数`() {
        val g = ConcurrencyGate(maxGlobal = 2, maxPerAccount = 0, minIntervalMs = 0)
        assertTrue(g.tryAcquire("p/u1"))
        assertTrue(g.tryAcquire("p/u2"))
        assertFalse(g.tryAcquire("p/u3"))
        assertEquals(2, g.inFlightGlobal())
        g.release("p/u1")
        assertTrue(g.tryAcquire("p/u3"))
    }

    @Test
    fun `单账号拒绝时回滚全局计数：不能因为同号被拒而吃掉别的号的名额`() {
        // 先占全局名额，再在单账号检查被拒：原实现若漏回滚，global 会凭空虚增
        val g = ConcurrencyGate(maxGlobal = 2, maxPerAccount = 1, minIntervalMs = 0)
        assertTrue(g.tryAcquire("p/u1"))
        assertFalse(g.tryAcquire("p/u1")) // 同号超限，被拒
        assertEquals(1, g.inFlightGlobal()) // 回滚生效
        assertTrue(g.tryAcquire("p/u2"))
        assertFalse(g.tryAcquire("p/u3")) // 全局 2 已满
        assertEquals(2, g.inFlightGlobal())
    }

    @Test
    fun `最小请求间隔：间隔内拒绝，过时放行，且被拒不刷新上次时间`() {
        var now = 1_000_000L
        TimeSource.now = { now }
        val g = ConcurrencyGate(maxGlobal = 0, maxPerAccount = 0, minIntervalMs = 5_000L)
        assertTrue(g.tryAcquire("p/u1"))
        now += 4_000L
        assertFalse(g.tryAcquire("p/u1")) // 间隔不足
        // 被拒的那次不能把 lastRequestAt 推到 now：否则连续点会无限续命
        now += 1_000L
        assertTrue(g.tryAcquire("p/u1"))
        // 不同账号的间隔互不影响
        assertTrue(g.tryAcquire("p/u2"))
    }

    @Test
    fun `并发槽与间隔同时启用时互不干扰`() {
        var now = 1_000_000L
        TimeSource.now = { now }
        val g = ConcurrencyGate(maxGlobal = 4, maxPerAccount = 1, minIntervalMs = 1_000L)
        assertTrue(g.tryAcquire("p/u1"))
        // 槽还占着 + 间隔也没到：无论如何拒绝
        assertFalse(g.tryAcquire("p/u1"))
        g.release("p/u1")
        // 槽释放了但间隔未到：仍拒绝
        now += 500L
        assertFalse(g.tryAcquire("p/u1"))
        now += 500L
        assertTrue(g.tryAcquire("p/u1"))
    }
}
