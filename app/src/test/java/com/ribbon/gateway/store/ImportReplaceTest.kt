package com.ribbon.gateway.store

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 导入凭据覆盖规则。纯逻辑，CI 直接执行。 */
class ImportReplaceTest {

    private fun acc(token: String, refresh: String, issued: Long, expires: Long = 0L) =
        Account(uid = "u", provider = "p", accessToken = token, refreshToken = refresh,
            issuedAtMs = issued, expiresAtMs = expires)

    @Test
    fun `可续期的现有凭据不被不可续期的导入顶掉`() {
        val cur = acc("cur", "cur-refresh", issued = 100)
        assertFalse(ImportReplace.shouldReplace(cur, acc("new", "", issued = 999)))
    }

    @Test
    fun `不可续期的现有凭据被可续期的导入顶掉`() {
        val cur = acc("cur", "", issued = 999)
        assertTrue(ImportReplace.shouldReplace(cur, acc("new", "new-refresh", issued = 100)))
    }

    @Test
    fun `都能续期时取签发时间新的`() {
        val cur = acc("cur", "r1", issued = 100)
        assertTrue(ImportReplace.shouldReplace(cur, acc("new", "r2", issued = 200)))
        assertFalse(ImportReplace.shouldReplace(cur, acc("old", "r0", issued = 50)))
    }

    @Test
    fun `签发时间相同则按到期时间取不早于现有的`() {
        val cur = acc("cur", "r1", issued = 100, expires = 500)
        assertTrue(ImportReplace.shouldReplace(cur, acc("new", "r2", issued = 100, expires = 500)))
        assertTrue(ImportReplace.shouldReplace(cur, acc("new", "r2", issued = 100, expires = 900)))
        assertFalse(ImportReplace.shouldReplace(cur, acc("old", "r0", issued = 100, expires = 300)))
    }
}
