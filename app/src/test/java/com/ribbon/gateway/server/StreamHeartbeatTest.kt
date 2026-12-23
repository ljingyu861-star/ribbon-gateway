package com.ribbon.gateway.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 流式心跳判定的检查用例。纯逻辑，CI 直接执行。
 *
 * 背景：用户反馈「出字思考中突然中断」。根因是上游思考期网关给客户端的是空白，
 * 客户端空闲超时先断。
 */
class StreamHeartbeatTest {

    private val t0 = 1_000_000L

    @Test
    fun `响应头没写之前不发心跳`() {
        assertFalse(StreamHeartbeat.shouldSend(false, t0, t0, t0 + 60_000))
    }

    @Test
    fun `上游还在活动就不发`() {
        // 上游 5 秒前刚有动静，客户端 40 秒没收到东西，也不发——等上游静默满 15 秒
        assertFalse(StreamHeartbeat.shouldSend(true, lastUpstreamActivityMs = t0 + 35_000, lastClientWriteMs = t0, nowMs = t0 + 40_000))
    }

    @Test
    fun `上游静默满 15 秒就发`() {
        assertTrue(StreamHeartbeat.shouldSend(true, lastUpstreamActivityMs = t0, lastClientWriteMs = t0, nowMs = t0 + 15_000))
        assertFalse(StreamHeartbeat.shouldSend(true, lastUpstreamActivityMs = t0, lastClientWriteMs = t0, nowMs = t0 + 14_999))
    }

    @Test
    fun `两次心跳至少间隔 15 秒`() {
        // 上游一直静默；上一次心跳 10 秒前发的
        assertFalse(StreamHeartbeat.shouldSend(true, t0, lastClientWriteMs = t0 + 30_000, nowMs = t0 + 40_000))
        assertTrue(StreamHeartbeat.shouldSend(true, t0, lastClientWriteMs = t0 + 30_000, nowMs = t0 + 45_000))
    }

    @Test
    fun `正常出字时不会发心跳`() {
        // 上游持续出字（每秒都有活动），客户端也持续在收
        assertFalse(StreamHeartbeat.shouldSend(true, lastUpstreamActivityMs = t0 + 59_000, lastClientWriteMs = t0 + 59_000, nowMs = t0 + 60_000))
    }

    @Test
    fun `长思考期间会持续发心跳而不是只发一次`() {
        // 模拟 60 秒静默：应在 15/30/45/60 秒各发一次
        var lastClient = t0
        var sent = 0
        var now = t0
        while (now < t0 + 60_001) {
            if (StreamHeartbeat.shouldSend(true, lastUpstreamActivityMs = t0, lastClientWriteMs = lastClient, nowMs = now)) {
                sent++; lastClient = now
            }
            now += 1_000
        }
        assertTrue("60 秒静默应发 4 次心跳，实际 $sent", sent == 4)
    }
}
