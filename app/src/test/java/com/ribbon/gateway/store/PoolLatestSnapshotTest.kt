package com.ribbon.gateway.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 「手里的快照旧了，要拿池内最新的」：额度刷新/签到在批次启动时拿的快照，
 * 期间续期换过票或解除过标记，再用旧对象发请求会用作废 token 打上游。
 */
class PoolLatestSnapshotTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun pool() = AccountPool(tmp.newFile("accounts.json"))

    private fun acc(token: String, authInvalid: Boolean = false) =
        Account(uid = "u", provider = "p", accessToken = token, authInvalid = authInvalid)

    @Test
    fun `池内已换新票：返回最新对象而不是旧快照`() {
        val pool = pool()
        val stale = acc("old-token")
        pool.put(stale)
        pool.update("p", "u") { it.copy(accessToken = "new-token") }
        val latest = pool.latestOf(stale)
        assertEquals("new-token", latest.accessToken)
        assertNotSame(stale, latest)
    }

    @Test
    fun `池内已解除失效标记：返回 authInvalid=false 的最新对象`() {
        val pool = pool()
        val stale = acc("t", authInvalid = true)
        pool.put(stale)
        pool.update("p", "u") { it.copy(authInvalid = false) }
        assertTrue(stale.authInvalid)
        assertEquals(false, pool.latestOf(stale).authInvalid)
    }

    @Test
    fun `池里已没有这个号：原样返回，不凭空造对象`() {
        val pool = pool()
        val stale = acc("t")
        pool.put(stale)
        pool.remove("p", "u")
        assertSame(stale, pool.latestOf(stale))
    }

    @Test
    fun `跨渠道同 uid 不串号`() {
        val pool = pool()
        val a = Account(uid = "u", provider = "a", accessToken = "ta")
        pool.put(a)
        pool.put(Account(uid = "u", provider = "b", accessToken = "tb"))
        assertEquals("ta", pool.latestOf(a).accessToken)
    }
}
