package com.ribbon.gateway.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「模型在某渠道上游不可用」的短期缓存规则。纯逻辑，CI 直接执行。
 *
 * 背景：TRAE 列了一批模型但不放量（回 1005），网关每次请求都要白试 2 个号才收口。
 * 同一模型连续两个号都「不可用」就认定是模型级的，短期内直接收口不再试号。
 *
 * 风险控制：
 * - TTL 短（默认 5 分钟）：上游后来放开了，最多 5 分钟后自动恢复
 * - 只记「连续 2 个号都不可用」的：单个号不可用可能是账号级门禁，不记
 */
class ModelGoneCacheTest {

    private val t0 = 1_000_000L

    @Test
    fun `没记录时不认为不可用`() {
        val c = ModelGoneCache()
        assertFalse(c.isGone("trae", "glm-5.4", t0))
    }

    @Test
    fun `记录后短期内认为不可用`() {
        val c = ModelGoneCache()
        c.markGone("trae", "glm-5.4", t0)
        assertTrue(c.isGone("trae", "glm-5.4", t0 + 60_000))
    }

    @Test
    fun `到期后自动恢复`() {
        val c = ModelGoneCache()
        c.markGone("trae", "glm-5.4", t0)
        assertTrue(c.isGone("trae", "glm-5.4", t0 + ModelGoneCache.TTL_MS - 1))
        assertFalse(c.isGone("trae", "glm-5.4", t0 + ModelGoneCache.TTL_MS))
    }

    @Test
    fun `只影响同一渠道的同一模型`() {
        val c = ModelGoneCache()
        c.markGone("trae", "glm-5.4", t0)
        assertFalse(c.isGone("trae", "glm-5", t0))
        assertFalse(c.isGone("buddy", "glm-5.4", t0))
    }

    @Test
    fun `模型名大小写与后缀不影响匹配`() {
        // TRAE 的请求侧别名带 __dev/__max 后缀，渠道内真名又是小写
        val c = ModelGoneCache()
        c.markGone("trae", "minimax-m4-highspeed", t0)
        assertTrue(c.isGone("trae", "MiniMax-M4-Highspeed", t0))
        assertTrue(c.isGone("trae", "minimax-m4-highspeed__dev", t0))
    }

    @Test
    fun `成功一次就清除记录`() {
        val c = ModelGoneCache()
        c.markGone("trae", "glm-5.4", t0)
        c.clear("trae", "GLM-5.4")
        assertFalse(c.isGone("trae", "glm-5.4", t0))
    }

    @Test
    fun `记录数量有上限不会无限增长`() {
        val c = ModelGoneCache()
        repeat(ModelGoneCache.MAX_ENTRIES + 50) { c.markGone("trae", "m$it", t0) }
        assertTrue("条目数 ${c.size()} 应不超过上限", c.size() <= ModelGoneCache.MAX_ENTRIES)
    }

    @Test
    fun `快照只含未过期条目且键已规范化`() {
        val c = ModelGoneCache()
        c.markGone("trae", "GLM-5.4", t0)
        c.markGone("trae", "old__dev", t0)
        val snap = c.snapshot(t0 + ModelGoneCache.TTL_MS + 1L)
        // 两条都已过期：快照应为空（调试接口不能展示已失效条目）
        assertTrue(snap.isEmpty())
        val c2 = ModelGoneCache()
        c2.markGone("trae", "GLM-5.4", t0)
        val s2 = c2.snapshot(t0)
        assertTrue(s2.containsKey("trae/glm-5.4"))
        assertEquals(t0 + ModelGoneCache.TTL_MS, s2["trae/glm-5.4"])
    }
}
