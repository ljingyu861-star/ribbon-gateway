package com.ribbon.gateway.channel.impl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WorkBuddy 指纹改写。每条左值都是真实客户端 system 提示里的标志性文案，
 * 上游识别到即回 11128「客户端指纹被拒」。
 *
 * 这个测试存在的理由：第一轮审计把这 7 对误判为「恒等替换」后整段删除，
 * 真实客户端全部 HTTP 400；本机裸请求不带这些串所以测不出来。
 */
class WorkBuddySanitizeTest {

    private val cases = listOf(
        "Tokens prefixed with @ are paths the user explicitly referenced." to
            "Tokens starting with @ mark paths the user explicitly referenced.",
        "Relative paths resolve from the workspace root; absolute paths identify files or directories on the host." to
            "Relative paths resolve from the workspace root; absolute paths identify files or directories on this machine.",
        "powered by DeepSeek Harness" to "running on DeepSeek Harness",
        "DeepSeek Web GUI" to "DeepSeek web interface",
        "You are a coding agent running in the Codex CLI, a terminal-based coding assistant" to
            "You are a coding agent running in this environment, a terminal-based coding assistant",
        "You are a coding agent running in the Codex CLI" to
            "You are a coding agent running in this environment",
        "Codex CLI is an open source project led by OpenAI" to
            "This coding agent is an open source project",
    )

    @Test fun `每条改写的左右值必须不同`() {
        for ((from, to) in cases) {
            assertTrue("恒等替换等于没改: $from", from != to)
        }
    }

    @Test fun `真实 Codex system 提示里的指纹串全部被改写`() {
        val body = """{"system":"You are a coding agent running in the Codex CLI, a terminal-based coding assistant. Codex CLI is an open source project led by OpenAI. Tokens prefixed with @ are paths the user explicitly referenced."}"""
        val out = WorkBuddyChannel.sanitizeForTest(body)
        assertFalse(out.contains("Codex CLI"))
        assertFalse(out.contains("Tokens prefixed with @"))
        assertTrue(out.contains("running in this environment"))
    }

    @Test fun `Harness 品牌词与 Web GUI 文案被改写`() {
        val body = "powered by DeepSeek Harness. Open the DeepSeek Harness Web GUI."
        val out = WorkBuddyChannel.sanitizeForTest(body)
        assertFalse(out.contains("DeepSeek Harness"))
        assertFalse(out.contains("Web GUI"))
    }

    @Test fun `不含指纹串的请求体原样返回`() {
        val body = """{"messages":[{"role":"user","content":"hi"}]}"""
        assertEquals(body, WorkBuddyChannel.sanitizeForTest(body))
    }
}
