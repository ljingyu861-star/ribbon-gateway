package com.ribbon.gateway.store

import java.io.File
import org.json.JSONObject

/**
 * 会话粘性映射存储：同一对话绑定同一账号（上游缓存按账号隔离）。
 * 热路径只改内存，落盘单线程 + 5 秒节流；TTL 24 小时、上限 500 条按最旧淘汰。
 * 判定在 Router，这里只存映射。
 */
class StickySessionStore(private val file: File) {

    private class Entry(val accountKey: String, val updatedAt: Long)

    /** sessionKey → 绑定条目。 */
    private val map = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    private val saveLock = Any()

    private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "sticky-session-io").apply { isDaemon = true }
    }
    private val persistScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val persistRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    init { load() }

    private fun load() {
        if (!file.exists()) return
        val now = System.currentTimeMillis()
        runCatching {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            for (key in o.keys()) {
                when (val v = o.opt(key)) {
                    // 旧格式：值直接是 "provider/uid"，时间戳按加载时刻补
                    is String -> if (v.isNotEmpty()) map[key] = Entry(v, now)
                    is JSONObject -> {
                        val acc = v.optString("a")
                        val t = v.optLong("t", 0L)
                        if (acc.isNotEmpty() && t > 0 && now - t <= TTL_MS) {
                            map[key] = Entry(acc, t)
                        }
                    }
                }
            }
        }.onFailure {
            com.ribbon.gateway.core.RLog.w("Sticky", "会话映射加载失败: ${it.message}")
        }
    }

    /** 同步落盘：tmp + rename，rename 失败回退 copy。 */
    private fun saveNow() {
        synchronized(saveLock) {
            runCatching {
                val o = JSONObject()
                val now = System.currentTimeMillis()
                map.forEach { (k, v) ->
                    if (now - v.updatedAt <= TTL_MS) {
                        o.put(k, JSONObject().put("a", v.accountKey).put("t", v.updatedAt))
                    }
                }
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(o.toString(2), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }.onFailure {
                com.ribbon.gateway.core.RLog.e("Sticky", "会话映射保存失败: ${it.message}")
            }
        }
    }

    /** 节流落盘：5 秒合并一批写入；期间有新写入则再排一轮。 */
    private fun schedulePersist() {
        persistRequested.set(true)
        if (!persistScheduled.compareAndSet(false, true)) return
        try {
            ioExecutor.execute {
                try {
                    Thread.sleep(PERSIST_DEBOUNCE_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                try {
                    persistRequested.set(false)
                    saveNow()
                } finally {
                    persistScheduled.set(false)
                    if (persistRequested.get()) schedulePersist()
                }
            }
        } catch (t: Throwable) {
            persistScheduled.set(false)
            // 落盘是尽力而为：执行器不可用时不能让异常冒回 put/compareAndSet 的调用方
            // （那是网关请求热路径）。
            com.ribbon.gateway.core.RLog.w("Sticky", "会话映射落盘提交失败: ${t.message}")
        }
    }

    /** 读绑定；先纯读，确认过期才按原条目删除。 */
    fun get(sessionKey: String): String? {
        val entry = map[sessionKey] ?: return null
        if (System.currentTimeMillis() - entry.updatedAt > TTL_MS) {
            map.remove(sessionKey, entry)
            return null
        }
        return entry.accountKey
    }

    fun put(sessionKey: String, accountKey: String) {
        if (sessionKey.isEmpty() || accountKey.isEmpty()) return
        map[sessionKey] = Entry(accountKey, System.currentTimeMillis())
        if (map.size > MAX_ENTRIES) prune()
        schedulePersist()
    }

    /** 期望旧值匹配才覆盖；expectedOld/newValue 为 null 分别表示期望无映射/删除。 */
    fun compareAndSet(sessionKey: String, expectedOld: String?, newValue: String?): Boolean {
        if (sessionKey.isEmpty()) return false
        val now = System.currentTimeMillis()
        var changed = false
        map.compute(sessionKey) { _, cur ->
            val current = cur?.takeIf { now - it.updatedAt <= TTL_MS }?.accountKey
            if (current != expectedOld) return@compute cur
            changed = true
            if (newValue == null) null else Entry(newValue, now)
        }
        if (changed) {
            if (newValue != null && map.size > MAX_ENTRIES) prune()
            schedulePersist()
        }
        return changed
    }

    fun remove(sessionKey: String) {
        if (map.remove(sessionKey) != null) schedulePersist()
    }

    /** 清 TTL 过期条目；超容量按最旧淘汰。 */
    private fun prune() {
        val now = System.currentTimeMillis()
        map.entries.forEach { (k, e) ->
            if (now - e.updatedAt > TTL_MS) map.remove(k, e)
        }
        val over = map.size - MAX_ENTRIES
        if (over > 0) {
            map.entries.sortedBy { it.value.updatedAt }.take(over)
                .forEach { map.remove(it.key, it.value) }
        }
    }

    fun clearAll() {
        map.clear()
        saveNow()
    }

    /** 进程退出前把在途映射立即落盘。 */
    fun flush() {
        saveNow()
    }

    companion object {
        /** 绑定有效期：24 小时。 */
        const val TTL_MS = 24 * 60 * 60 * 1000L

        /** 容量上限：超出按最旧淘汰。 */
        const val MAX_ENTRIES = 500

        private const val PERSIST_DEBOUNCE_MS = 5_000L

        fun create(dir: File): StickySessionStore = StickySessionStore(File(dir, "sticky_sessions.json"))
    }
}