package com.ribbon.gateway.store

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex

/**
 * 账号级续期互斥锁：同一账号同一时刻只允许一路换票。
 *
 * 独立成对象是为了让对话路径（GatewayServer）与存储层（AccountStore）用**同一把锁**。
 * 原来只有 AccountStore 有这把锁，对话路径的 401 续期拿不到，两路并发换票时
 * 一次性票（oneShot）账号后到者必然失败，还会把刚换好的新票标成凭据失效。
 */
object RenewLocks {
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun of(provider: String, uid: String): Mutex =
        locks.computeIfAbsent("$provider/$uid") { Mutex() }
}
