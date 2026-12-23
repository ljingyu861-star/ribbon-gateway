package com.ribbon.gateway.server

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「上游流截断时要不要给客户端写错误帧」的判定。纯逻辑，CI 直接执行。
 *
 * 背景：上游流中断（超时空闲 / 没收到 [DONE]）时网关直接关连接，客户端无法
 * 区分「正常结束」和「被截断」——表现就是「出字出到一半停了」。
 * 现在在关连接前写一个 SSE 错误事件（不加 [DONE]），让客户端知道是被截断了。
 */
class StreamTruncationTest {

    @Test
    fun `正常收到 DONE 不写错误帧`() {
        assertEquals(false, StreamTruncation.shouldWriteErrorFrame(headWritten = true, doneSeen = true, clientGone = false))
    }

    @Test
    fun `没收到 DONE 但客户端还在：写错误帧`() {
        assertEquals(true, StreamTruncation.shouldWriteErrorFrame(headWritten = true, doneSeen = false, clientGone = false))
    }

    @Test
    fun `客户端已断开：不写（写了也送不到）`() {
        assertEquals(false, StreamTruncation.shouldWriteErrorFrame(headWritten = true, doneSeen = false, clientGone = true))
    }

    @Test
    fun `响应头都没写：不写（走换号重试，不污染协议）`() {
        assertEquals(false, StreamTruncation.shouldWriteErrorFrame(headWritten = false, doneSeen = false, clientGone = false))
    }

    @Test
    fun `错误帧是 SSE data 事件且不带 DONE`() {
        val frame = StreamTruncation.errorFrame("上游流截断")
        assertEquals(true, frame.startsWith("data: "))
        assertEquals(true, frame.contains("\"error\""))
        assertEquals(true, frame.contains("上游流截断"))
        // 加了 [DONE] 客户端会以为是正常结束
        assertEquals(false, frame.contains("[DONE]"))
        // 以空行结束，SSE 事件边界
        assertEquals(true, frame.endsWith("\n\n"))
    }
}
