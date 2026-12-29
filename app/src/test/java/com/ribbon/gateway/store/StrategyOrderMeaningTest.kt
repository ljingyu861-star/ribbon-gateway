package com.ribbon.gateway.store

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 策略顺序含义说明。纯逻辑，CI 直接执行。
 *
 * 背景：页面成员列表按 previewOrder 排，真实选号在 Router.orderBy，两者不是同一套。
 * 轮询是环形轮转、均衡是加权随机——语义上就没有固定顺序；成本优先按额度降序，
 * 页面拿不到额度。用户在页面上看到的「1、2、3」会被误读成转发优先级。
 */
class StrategyOrderMeaningTest {

    @Test
    fun `轮询与均衡：必须明说列表顺序不代表转发先后`() {
        for (id in listOf("round_robin", "balanced")) {
            val t = RoutingStrategyMeaning.of(id)
            assertTrue("$id 要点明列表不代表转发顺序：$t", t.contains("不代表"))
        }
    }

    @Test
    fun `成本优先：必须说明实际顺序随额度变化`() {
        val t = RoutingStrategyMeaning.of("cost_first")
        assertTrue("要说清按额度：$t", t.contains("额度"))
        assertTrue("要说清列表是按 P 值：$t", t.contains("P 值"))
    }

    @Test
    fun `故障转移：按 P 值依次试，顺序是确定的`() {
        val t = RoutingStrategyMeaning.of("failover")
        assertTrue(t.contains("P 值"))
        assertFalse("故障转移的列表顺序就是转发顺序，不该说「不代表」", t.contains("不代表"))
    }

    @Test
    fun `大小写与未知 id 都能给出一句话`() {
        assertTrue(RoutingStrategyMeaning.of("ROUND_ROBIN").isNotEmpty())
        assertTrue(RoutingStrategyMeaning.of("未知策略").isNotEmpty())
    }
}
