package com.ribbon.gateway.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「请求成功时清哪些账号错误」的规则。纯逻辑，CI 直接执行。
 *
 * 背景：同号两请求并发，A 收到 429 写 lastErrorKind=RateLimited + 冷却时间；
 * B 紧接着成功，无条件清空 lastError*。结果号处于冷却但界面没原因。
 * 改法：只清「一次性」的错误（凭据、未知），保留有独立到期字段的(限流、额度、模型限流、风控)。
 */
class ClearOnErrorTest {

    @Test
    fun `凭据失效和未知错误：成功即清`() {
        for (k in listOf("AuthInvalid", "Unknown", "ClientFingerprint")) {
            assertTrue("$k 应清", ErrorClearPolicy.shouldClearOnSuccess(k))
        }
    }

    @Test
    fun `限流、额度、模型类错误：有独立到期字段，成功也不清`() {
        for (k in listOf("RateLimited", "ModelRateLimited", "Quota", "PolicyBlocked")) {
            assertEquals("$k 不应清", false, ErrorClearPolicy.shouldClearOnSuccess(k))
        }
    }

    @Test
    fun `空值视为无需清理`() {
        assertEquals(false, ErrorClearPolicy.shouldClearOnSuccess(""))
    }

    @Test
    fun `策略覆盖全部 ErrorKind，不会漏`() {
        val all = com.ribbon.gateway.channel.ErrorKind.entries.map { it.name }
        val decided = ErrorClearPolicy.CLEAR_ON_SUCCESS + ErrorClearPolicy.KEEP_ON_SUCCESS
        assertEquals("每个 ErrorKind 都应明确归类", all.sorted(), decided.sorted())
    }
    @Test
    fun `无独立到期字段的请求级错误：成功也清，不留长期旧红标`() {
        for (k in listOf("ModelGone", "ParamError", "Queued")) {
            assertTrue("$k 应清", ErrorClearPolicy.shouldClearOnSuccess(k))
        }
    }
}
