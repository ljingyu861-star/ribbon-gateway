package com.ribbon.gateway.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 客户端写看门狗判定。纯逻辑，CI 直接执行。 */
class ClientWriteWatchdogTest {

    private val now = 1_000_000_000L

    @Test
    fun `客户端长时间停读：要中止`() {
        assertTrue(ClientWriteWatchdog.shouldAbort(
            headWritten = true, lastClientWriteMs = now - 200_000,
            clientGone = false, nowMs = now))
    }

    @Test
    fun `正常长连接（有持续写入）：不中止`() {
        assertFalse(ClientWriteWatchdog.shouldAbort(
            headWritten = true, lastClientWriteMs = now - 5_000,
            clientGone = false, nowMs = now))
    }

    @Test
    fun `刚写完响应头、还没写正文：不中止`() {
        assertFalse(ClientWriteWatchdog.shouldAbort(
            headWritten = false, lastClientWriteMs = now - 999_999,
            clientGone = false, nowMs = now))
    }

    @Test
    fun `已确认断开：不需要再看门狗`() {
        assertFalse(ClientWriteWatchdog.shouldAbort(
            headWritten = true, lastClientWriteMs = now - 999_999,
            clientGone = true, nowMs = now))
    }

    @Test
    fun `从未写过客户端：不中止`() {
        assertFalse(ClientWriteWatchdog.shouldAbort(
            headWritten = true, lastClientWriteMs = 0L,
            clientGone = false, nowMs = now))
    }
}
