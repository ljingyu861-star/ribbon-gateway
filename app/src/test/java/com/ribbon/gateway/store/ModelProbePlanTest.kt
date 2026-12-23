package com.ribbon.gateway.store

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 拉取渠道模型表时的账号轮换规则。纯逻辑，CI 直接执行。
 *
 * 背景：模型页原来只问一个账号（取 1 个），它失败整个渠道模型标签就空着。
 */
class ModelProbePlanTest {

    private fun acc(uid: String, provider: String = "trae", enabled: Boolean = true,
                    authInvalid: Boolean = false, riskUntil: Long = 0L) = Account(
        uid = uid, provider = provider, accessToken = "t", enabled = enabled,
        authInvalid = authInvalid, riskFlagged = riskUntil > 0L, riskClearAt = riskUntil,
    )

    @Test
    fun `第一个账号失败就换下一个`() = runBlocking {
        val tries = mutableListOf<String>()
        val r = ModelProbePlan.probeInOrder(listOf("a", "b", "c"), label = { it }) { u ->
            tries += u
            if (u == "a") emptyList() else listOf("m1", "m2")
        }
        assertEquals(listOf("a", "b"), tries)
        assertEquals("btry 成功", "b", r.last().candidate)
        assertEquals(listOf("m1", "m2"), r.last().models)
        assertTrue("第一个是失败记录", r.first().error != null && r.first().models.isEmpty())
    }

    @Test
    fun `第一个就成功不再问其它账号`() = runBlocking {
        val tries = mutableListOf<String>()
        ModelProbePlan.probeInOrder(listOf("a", "b", "c"), label = { it }) { u ->
            tries += u
            listOf("m1")
        }
        assertEquals(listOf("a"), tries)
    }

    @Test
    fun `最多试三个账号`() = runBlocking {
        val tries = mutableListOf<String>()
        val r = ModelProbePlan.probeInOrder((1..10).map { "u$it" }, label = { it }) { u ->
            tries += u
            emptyList()
        }
        assertEquals(3, tries.size)
        assertEquals(3, r.size)
        assertTrue("全失败时每条都有原因", r.all { it.error != null })
        assertEquals("原因是账号自己的，不是泛化文案", "u1 上游返回空列表", r.first().error)
    }

    @Test
    fun `异常也算失败并继续下一个`() = runBlocking {
        val r = ModelProbePlan.probeInOrder(listOf("a", "b"), label = { it }) { u ->
            if (u == "a") throw IllegalStateException("读超时") else listOf("m")
        }
        assertEquals("读超时", r.first().error)
        assertEquals("b", r.last().candidate)
        assertEquals(1, r.last().models.size)
    }

    @Test
    fun `全失败时带出每个账号的原因`() = runBlocking {
        val r = ModelProbePlan.probeInOrder(listOf("a", "b", "c"), label = { it }) { u ->
            throw RuntimeException("超时 $u")
        }
        assertEquals(listOf("超时 a", "超时 b", "超时 c"), r.map { it.error })
    }

    @Test
    fun `候选为空时一次都不试`() = runBlocking {
        var n = 0
        val r = ModelProbePlan.probeInOrder(emptyList<String>(), label = { it }) { n++; emptyList() }
        assertEquals(0, n)
        assertTrue(r.isEmpty())
    }

    @Test
    fun `上限为零也至少试一个`() = runBlocking {
        var n = 0
        ModelProbePlan.probeInOrder(listOf("a", "b"), maxAttempts = 0, label = { it }) { n++; emptyList() }
        assertEquals(1, n)
    }

    @Test
    fun `停用、凭据失效、风控中的账号不参与`() {
        val now = 1_000_000L
        val list = listOf(
            acc("ok"),
            acc("off", enabled = false),
            acc("dead", authInvalid = true),
            acc("risk", riskUntil = now + 60_000),
            acc("other", provider = "raccoon"),
        )
        assertEquals(listOf("ok"), ModelProbePlan.eligible("trae", list, now).map { it.uid })
        // 风控已到期：算可用
        assertEquals(
            setOf("ok", "risk"),
            ModelProbePlan.eligible("trae", list, now + 120_000).map { it.uid }.toSet(),
        )
    }
}
