package com.ribbon.gateway.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「发请求时用的凭据是否还是池里的当前凭据」的判定。纯逻辑，CI 直接执行。
 *
 * 背景：请求 A 用旧 token T0 发出，期间自动续期写入新 token T1。A 收到 401 后
 * 无条件写 authInvalid=true，会盖在刚续期成功的账号上。写回前必须比对快照。
 */
class CredentialSnapshotTest {

    private val t0 = 1_000_000L

    @Test
    fun `快照与当前完全一致：未过期`() {
        assertTrue(CredentialSnapshot.isStillCurrent(snapshotTok = "T0", snapshotExp = t0, currentTok = "T0", currentExp = t0))
    }

    @Test
    fun `token 已被换新：快照过期`() {
        assertFalse(CredentialSnapshot.isStillCurrent("T0", t0, "T1", t0))
    }

    @Test
    fun `token 没变但到期时间变了（续期写回了新有效期）：快照过期`() {
        assertFalse(CredentialSnapshot.isStillCurrent("T0", t0, "T0", t0 + 60_000))
    }

    @Test
    fun `账号已从池里移除：快照过期（没什么可写的）`() {
        assertFalse(CredentialSnapshot.isStillCurrent("T0", t0, null, null))
    }

    @Test
    fun `Cookie 型渠道换票后 token 不变只变有效期也能识别`() {
        // Dumate 换 Bearer 后 cookie 不变；expiresAtMs 变化即视为已续期
        assertFalse(CredentialSnapshot.isStillCurrent("same", t0, "same", t0 + 1))
    }
}
