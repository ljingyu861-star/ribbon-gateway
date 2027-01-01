package com.ribbon.gateway.store

import org.junit.Assert.assertEquals
import org.junit.Test

/** 导入合并的三个分支各记一笔：换凭据 / 凭据相同 / 不覆盖旧凭据。 */
class ImportMergeCountTest {

    private fun acc(token: String, refresh: String, issued: Long) =
        Account(uid = "u", provider = "p", accessToken = token, refreshToken = refresh, issuedAtMs = issued)

    @Test
    fun `凭据完全相同只补昵称，计入 same 不计入 skipped 或 updated`() {
        val cur = acc("tok", "rt", issued = 100).copy(nickname = "")
        val incoming = acc("tok", "rt", issued = 100).copy(nickname = "新名字")
        val c = ImportMerge.Counts()
        val out = ImportMerge.merge(cur, incoming, c)
        assertEquals(1, c.same)
        assertEquals(0, c.skipped)
        assertEquals(0, c.updated)
        assertEquals("新名字", out.nickname)
        assertEquals("tok", out.accessToken)
    }

    @Test
    fun `更新的凭据计入 updated`() {
        val c = ImportMerge.Counts()
        ImportMerge.merge(acc("old", "r1", 100), acc("new", "r2", 200), c)
        assertEquals(1, c.updated)
        assertEquals(0, c.same)
        assertEquals(0, c.skipped)
    }

    @Test
    fun `不比现有的新则计入 skipped，不动池内对象`() {
        val c = ImportMerge.Counts()
        val cur = acc("cur", "r1", 200)
        val out = ImportMerge.merge(cur, acc("old", "r0", 100), c)
        assertEquals(1, c.skipped)
        assertEquals(0, c.same)
        assertEquals(0, c.updated)
        assertEquals(cur, out)
    }
}
