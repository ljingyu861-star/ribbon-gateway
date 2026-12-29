package com.ribbon.gateway.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test

/** 流结束判定。纯逻辑，CI 直接执行。 */
class StreamEndingTest {

    @Test
    fun `上游给了 finish_reason 就算正常结束（千问办公不发 DONE）`() {
        val e = StreamEnding.of(doneSeen = false, finishReason = "stop",
            interrupted = false, clientGone = false)
        assertEquals(StreamEnding.End.NORMAL, e)
    }

    @Test
    fun `既没 DONE 也没 finish_reason 才是真截断`() {
        val e = StreamEnding.of(doneSeen = false, finishReason = "",
            interrupted = false, clientGone = false)
        assertEquals(StreamEnding.End.TRUNCATED, e)
    }

    @Test
    fun `给了终止性 finish_reason 后连接非干净关闭：仍算正常结束`() {
        // 千问办公发完 finish_reason 就关流，连接不一定干净关闭（读会抛 IOException）
        assertEquals(StreamEnding.End.NORMAL,
            StreamEnding.of(doneSeen = false, finishReason = "stop",
                interrupted = true, clientGone = false))
        assertEquals(StreamEnding.End.NORMAL,
            StreamEnding.of(doneSeen = false, finishReason = "length",
                interrupted = true, clientGone = false))
    }

    @Test
    fun `没给 finish_reason 时读流出错仍然是中断`() {
        assertEquals(StreamEnding.End.INTERRUPTED,
            StreamEnding.of(doneSeen = false, finishReason = "",
                interrupted = true, clientGone = false))
    }

    @Test
    fun `客户端断开优先于 finish_reason`() {
        assertEquals(StreamEnding.End.CLIENT_GONE,
            StreamEnding.of(doneSeen = false, finishReason = "stop",
                interrupted = true, clientGone = true))
    }

    @Test
    fun `读到 DONE 正常结束；客户端断开优先；读流出错算中断`() {
        assertEquals(StreamEnding.End.NORMAL,
            StreamEnding.of(true, "", false, false))
        assertEquals(StreamEnding.End.CLIENT_GONE,
            StreamEnding.of(false, "stop", false, true))
        assertEquals(StreamEnding.End.INTERRUPTED,
            StreamEnding.of(false, "", true, false))
    }

    @Test
    fun `finish_reason 为 null 或空串都不算给了结束原因`() {
        assertEquals("", StreamEnding.finishReasonOf(JSONObject("""{"choices":[{"delta":{}}]}""")))
        assertEquals("", StreamEnding.finishReasonOf(JSONObject("""{"choices":[{"finish_reason":null}]}""")))
        assertEquals("", StreamEnding.finishReasonOf(JSONObject("""{"choices":[{"finish_reason":"null"}]}""")))
        assertEquals("", StreamEnding.finishReasonOf(JSONObject("{}")))
    }

    @Test
    fun `能从 chunk 里取出 finish_reason`() {
        assertEquals("stop", StreamEnding.finishReasonOf(
            JSONObject("""{"choices":[{"delta":{},"finish_reason":"stop"}]}""")))
        assertEquals("length", StreamEnding.finishReasonOf(
            JSONObject("""{"choices":[{"index":0,"finish_reason":"length"}]}""")))
    }

    @Test
    fun `截断时仍然要写错误帧（正常结束不写）`() {
        assertTrue(StreamTruncation.shouldWriteErrorFrame(
            headWritten = true, doneSeen = false, clientGone = false))
        // 补发 DONE 之后 doneSeen 视为 true，不再写错误帧
        assertFalse(StreamTruncation.shouldWriteErrorFrame(
            headWritten = true, doneSeen = true, clientGone = false))
    }
}
