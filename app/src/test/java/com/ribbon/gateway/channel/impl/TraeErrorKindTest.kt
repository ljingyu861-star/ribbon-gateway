package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.ErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TRAE 上游错误分类的检查用例（纯逻辑，CI 会直接执行）。
 *
 * 背景：用户反馈 `MiniMax-M4` 走 TRAE 报 4001、`MiniMax-M4-Highspeed` 报 1005。
 * 实测结论：
 * - 4001 是模型名/分组不对（大小写不匹配时会出现），由 [TraeModelBinding] 的大小写
 *   不敏感匹配解决；
 * - 1005 是**这个模型在 TRAE 上游不可用**（同一账号 `minimax-m4` 能正常出字、
 *   `minimax-m4-highspeed` 回 1005），不是额度——判成 Quota 会让网关白试几个号。
 */
class TraeErrorKindTest {

    private fun classify(biz: Int): ErrorKind =
        TraeErrorKind.classify(200, """{"code":$biz,"message":"x"}""")

    @Test
    fun `1005 是模型不可用不是额度`() {
        assertEquals(ErrorKind.ModelGone, classify(1005))
    }

    @Test
    fun `4008 仍是额度`() {
        assertEquals(ErrorKind.Quota, classify(4008))
    }

    @Test
    fun `4001 仍是参数错误`() {
        assertEquals(ErrorKind.ParamError, classify(4001))
    }

    @Test
    fun `4023 仍是模型下线`() {
        assertEquals(ErrorKind.ModelGone, classify(4023))
    }

    @Test
    fun `1001 仍是凭据失效`() {
        assertEquals(ErrorKind.AuthInvalid, classify(1001))
    }

    @Test
    fun `业务码在 error_code 里也要认`() {
        val text = """{"error":{"code":1005,"message":"x"},"type":"error"}"""
        assertEquals(ErrorKind.ModelGone, TraeErrorKind.classify(200, text))
    }

    @Test
    fun `业务码是字符串形态也要认`() {
        val text = """{"code":"1005","message":"x"}"""
        assertEquals(ErrorKind.ModelGone, TraeErrorKind.classify(200, text))
    }

    @Test
    fun `认不出的码回落到通用分类器`() {
        // 401 由通用分类器按 HTTP 状态码判凭据失效
        assertEquals(ErrorKind.AuthInvalid, TraeErrorKind.classify(401, "{}"))
    }

    @Test
    fun `1005 的文案要说清是模型不可用而不是只甩错误码`() {
        val t = TraeErrorKind.errorText(1005, "")
        assertTrue("要说明是模型不可用 — 实际 $t", t.contains("模型") && t.contains("不可用"))
        assertTrue("要保留原始码方便排查 — 实际 $t", t.contains("1005"))
    }

    @Test
    fun `其它错误码保留上游文案`() {
        val t = TraeErrorKind.errorText(4001, "We're sorry, the param is invalid.")
        assertTrue("实际 $t", t.contains("4001") && t.contains("param is invalid"))
    }
}
