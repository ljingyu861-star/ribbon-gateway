package com.ribbon.gateway.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「重查额度」结果文案的检查用例。纯逻辑，CI 直接执行。 */
class RecoverFeedbackTest {

    @Test
    fun `上游仍返回 0：明确告知，不再毫无反应`() {
        val r = RecoverFeedback.of(total = 0.0, unit = "积分")
        assertEquals(RecoverFeedback.Tone.WARN, r.tone)
        assertTrue("要说明仍是 0：${r.text}", r.text.contains("0"))
    }

    @Test
    fun `额度恢复：显示余额与单位`() {
        val r = RecoverFeedback.of(total = 3650.0, unit = "积分")
        assertEquals(RecoverFeedback.Tone.OK, r.tone)
        assertTrue(r.text.contains("3650") && r.text.contains("积分"))
    }

    @Test
    fun `小数余额保留一位，单位为空时不带单位`() {
        assertTrue(RecoverFeedback.of(12.34, "").text.contains("12.3"))
        assertEquals(false, RecoverFeedback.of(12.34, "").text.contains("  "))
    }

    @Test
    fun `查询没返回数据或出错：给出原因`() {
        assertEquals(RecoverFeedback.Tone.WARN, RecoverFeedback.of(null, "积分").tone)
        val e = RecoverFeedback.of(null, "积分", error = "timeout")
        assertEquals(RecoverFeedback.Tone.BAD, e.tone)
        assertTrue(e.text.contains("timeout"))
    }

    @Test
    fun `负余额表示不适用时不能说成 0 额度`() {
        val r = RecoverFeedback.of(-1.0, "积分")
        assertEquals(RecoverFeedback.Tone.WARN, r.tone)
        assertEquals(false, r.text.contains("0 额度"))
    }

    @Test
    fun `正余额文案不承诺一定恢复选号`() {
        val r = RecoverFeedback.of(total = 3650.0, unit = "积分")
        assertEquals(RecoverFeedback.Tone.OK, r.tone)
        assertEquals(false, r.text.startsWith("已恢复"))
    }
}
