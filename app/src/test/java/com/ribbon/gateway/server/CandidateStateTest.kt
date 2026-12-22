package com.ribbon.gateway.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 候选账号状态判定的检查用例（纯逻辑，CI 会直接执行）。
 *
 * 优先级：在用 > 已从池里消失 > 已试过 > 风控 > 熔断 > 冷却 > 不可用 > 待命。
 */
class CandidateStateTest {

    private fun status(
        exists: Boolean = true,
        cooling: Boolean = false,
        broken: Boolean = false,
        risk: Boolean = false,
        available: Boolean = true,
    ) = CandidateStatus(exists, cooling, broken, risk, available)

    private fun states(
        chain: List<String>,
        active: String?,
        lookup: (String) -> CandidateStatus,
    ) = CandidateStates.compute(chain, active, lookup).map { it.state }

    @Test
    fun `六种基本状态`() {
        val chain = listOf("p/a", "p/b", "p/c", "p/d", "p/e", "p/f")
        val s = states(chain, "p/c") { key ->
            when (key) {
                "p/b" -> status(cooling = true)
                "p/d" -> status(risk = true)
                "p/e" -> status(broken = true)
                else -> status()
            }
        }
        assertEquals(6, s.size)
        assertEquals(CandidateState.TRIED, s[0])
        // 在用之前即使冷却也算已试过：这次请求已经试过它了
        assertEquals(CandidateState.TRIED, s[1])
        assertEquals(CandidateState.ACTIVE, s[2])
        assertEquals(CandidateState.RISK, s[3])
        assertEquals(CandidateState.BROKEN, s[4])
        assertEquals(CandidateState.STANDBY, s[5])
    }

    @Test
    fun `候选链为空返回空`() {
        assertTrue(CandidateStates.compute(emptyList(), null) { status() }.isEmpty())
    }

    @Test
    fun `还没选到号时全是待命`() {
        val s = states(listOf("p/a", "p/b"), null) { status() }
        assertTrue(s.all { it == CandidateState.STANDBY })
        assertTrue(s.none { it == CandidateState.TRIED })
    }

    @Test
    fun `当前账号不在候选链里时不崩且全部待命`() {
        val nodes = CandidateStates.compute(listOf("p/a", "p/b"), "p/zzz") { status() }
        assertEquals(2, nodes.size)
        assertTrue(nodes.all { it.state == CandidateState.STANDBY })
    }

    @Test
    fun `账号已从池里消失标 GONE`() {
        val nodes = CandidateStates.compute(listOf("p/a", "p/b"), "p/b") { key ->
            if (key == "p/a") status(exists = false) else status()
        }
        assertEquals(CandidateState.GONE, nodes[0].state)
        assertEquals(CandidateState.ACTIVE, nodes[1].state)
    }

    @Test
    fun `在用的号即使同时风控熔断冷却也显示在用`() {
        val s = states(listOf("p/a"), "p/a") { status(risk = true, broken = true, cooling = true) }
        assertEquals(CandidateState.ACTIVE, s[0])
    }

    @Test
    fun `故障状态之间风控大于熔断大于冷却`() {
        val s = states(listOf("p/a", "p/b", "p/c"), null) { key ->
            when (key) {
                "p/a" -> status(risk = true, broken = true, cooling = true)
                "p/b" -> status(broken = true, cooling = true)
                else -> status(cooling = true)
            }
        }
        assertEquals(CandidateState.RISK, s[0])
        assertEquals(CandidateState.BROKEN, s[1])
        assertEquals(CandidateState.COOLING, s[2])
    }

    @Test
    fun `账号不可用单列 UNAVAILABLE`() {
        val s = states(listOf("p/a"), null) { status(available = false) }
        assertEquals(CandidateState.UNAVAILABLE, s[0])
    }

    @Test
    fun `候选链顺序原样保留`() {
        val nodes = CandidateStates.compute(listOf("p/z", "p/a", "p/m"), "p/a") { status() }
        assertEquals(listOf("p/z", "p/a", "p/m"), nodes.map { it.key })
        assertEquals(CandidateState.TRIED, nodes[0].state)
    }
}
