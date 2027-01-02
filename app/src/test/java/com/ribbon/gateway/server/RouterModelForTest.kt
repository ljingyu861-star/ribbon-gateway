package com.ribbon.gateway.server

import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** modelFor 非路由组分支的模型写法归一：按选中账号自己的缓存取值。 */
class RouterModelForTest {

    @Test
    fun `非路由组时优先用当前账号缓存的真实模型写法`() {
        val dir = Files.createTempDirectory("router-model-test").toFile()
        try {
            val pool = AccountPool(File(dir, "accounts.json"))
            val router = Router(pool)
            val a1 = Account(uid = "u1", provider = "p1", accessToken = "t", knownModels = listOf("RealModel-ID"))
            val a2 = Account(uid = "u2", provider = "p2", accessToken = "t", knownModels = listOf("REALMODEL-ALT"))
            val res = Router.Resolution(provider = "p1", model = "RealModel-ID", candidates = listOf(a1, a2))
            assertEquals("RealModel-ID", router.modelFor(a1, res))
            assertEquals("REALMODEL-ALT", router.modelFor(a2, res))
            // 缓存没记录过该模型时退回 resolution.model
            val a3 = Account(uid = "u3", provider = "p3", accessToken = "t")
            assertEquals("RealModel-ID", router.modelFor(a3, res))
        } finally {
            dir.deleteRecursively()
        }
    }
}
