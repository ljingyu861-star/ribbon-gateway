package com.ribbon.gateway.store

import com.ribbon.gateway.core.TimeSource
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * 账号池：accounts.json 原子写（tmp + rename），内存快照按 provider 分组读，
 * 维护可用性/限流/失效状态。路由决策在 Router，续期调度在 RefreshScheduler。
 */
class AccountPool(private val file: File) {

    /** 内存快照。key = "provider/uid"。 */
    private val accounts = ConcurrentHashMap<String, Account>()

    /** 快照重建锁；保证 accounts 变更与不可变快照一致。 */
    private val snapshotLock = Any()

    /** 不可变排序快照；读路径不排序、不清理、不分配列表。 */
    @Volatile
    private var allSnapshot: List<Account> = emptyList()

    @Volatile
    private var providerSnapshot: Map<String, List<Account>> = emptyMap()

    /** 数据版本，put/remove/update 后递增；路由索引按它失效。 */
    @Volatile
    var revision: Long = 0L
        private set

    /** 写盘串行锁：保护 tmp 写入 + rename 整段。 */
    private val saveLock = Any()

    /** 最近一次写盘是否失败。写成功即复位。 */
    @Volatile
    var isDegraded: Boolean = false
        private set

    /** 损坏文件备份失败时禁止后续写盘，避免覆盖唯一原件。 */
    @Volatile
    private var writeBlocked = false

    init {
        load()
        rebuildSnapshots()
    }

    /** 重建排序快照；顺带把过期冷却条目从内存清掉（不触发落盘）。 */
    private fun rebuildSnapshots() {
        synchronized(snapshotLock) {
            val now = TimeSource.millis()
            val sorted = accounts.keys.toList().mapNotNull { key ->
                var latest: Account? = null
                accounts.computeIfPresent(key) { _, cur ->
                    cur.pruneExpiredCooldown(now).also { latest = it }
                }
                latest
            }.sortedWith(compareBy({ it.provider }, { it.uid }))
            allSnapshot = sorted
            providerSnapshot = sorted.groupBy { it.provider }
            revision++
        }
    }

    /** 加载磁盘账号。文件损坏时备份为 .corrupt-<时间戳> 再从空池开始。 */
    private fun load() {
        if (!file.exists()) return
        runCatching {
            val text = file.readText(Charsets.UTF_8)
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val a = Account.fromJson(arr.getJSONObject(i))
                accounts[keyOf(a.provider, a.uid)] = a
            }
        }.onFailure {
            // 损坏原件先留档；备份失败则禁止后续写盘，保留唯一原件
            accounts.clear()
            val bak = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
            val backedUp = runCatching {
                if (!file.renameTo(bak)) file.copyTo(bak, overwrite = false)
                true
            }.getOrDefault(false)
            isDegraded = true
            if (!backedUp) {
                writeBlocked = true
                com.ribbon.gateway.core.RLog.e(
                    "Pool", "账号文件损坏且备份失败，已停止写盘覆盖: ${it.message}")
            } else {
                com.ribbon.gateway.core.RLog.w(
                    "Pool", "账号文件损坏，已备份为 ${bak.name}，从空池启动: ${it.message}")
            }
        }
    }

    /** 保存到磁盘：串行锁内原子写（tmp + rename）；rename 失败保留 tmp，不 copy 截断主文件。 */
    fun save() {
        synchronized(saveLock) {
            if (writeBlocked) {
                isDegraded = true
                com.ribbon.gateway.core.RLog.e("Pool", "损坏原件尚未成功备份，本次写盘已跳过")
                return
            }
            runCatching {
                val arr = JSONArray()
                accounts.values.forEach { arr.put(it.toJson()) }
                val text = arr.toString(2)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(text, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    throw java.io.IOException("账号文件重命名失败，临时文件已保留")
                }
                isDegraded = false
            }.onFailure {
                isDegraded = true
                com.ribbon.gateway.core.RLog.e("Pool", "账号文件保存失败: ${it.message}")
            }
        }
    }

    /** 添加或更新账号。 */
    fun put(account: Account) {
        accounts[keyOf(account.provider, account.uid)] = account
        rebuildSnapshots()
        save()
    }

    /**
     * 原子读-改-写：transform 在 map 的 compute 内执行，并发修改不互相覆盖。
     * 账号不存在返回 null（不复活已删账号）；transform 返回原对象时不落盘。
     */
    fun update(provider: String, uid: String, transform: (Account) -> Account): Account? {
        var changed = false
        val updated = accounts.compute(keyOf(provider, uid)) { _, cur ->
            if (cur == null) null
            else transform(cur).also { changed = it !== cur }
        }
        if (updated != null && changed) {
            rebuildSnapshots()
            save()
        }
        return updated
    }

    /** 批量导入：逐键原子合并，但只重建一次快照、落盘一次。 */
    fun putAll(
        batch: List<Account>,
        merge: (existing: Account, incoming: Account) -> Account = { _, incoming -> incoming },
    ) {
        if (batch.isEmpty()) return
        synchronized(saveLock) {
            for (incoming in batch) {
                accounts.compute(keyOf(incoming.provider, incoming.uid)) { _, existing ->
                    if (existing == null) incoming else merge(existing, incoming)
                }
            }
            rebuildSnapshots()
            save()
        }
    }

    /** 删除账号。 */
    fun remove(provider: String, uid: String) {
        accounts.remove(keyOf(provider, uid))
        rebuildSnapshots()
        save()
    }

    /** 查询单个账号。 */
    fun get(provider: String, uid: String): Account? = accounts[keyOf(provider, uid)]

    /** 按渠道列出账号，直接读不可变排序快照。 */
    fun byProvider(provider: String): List<Account> =
        providerSnapshot[provider] ?: emptyList()

    /** 列出所有账号，直接读不可变排序快照。 */
    fun all(): List<Account> = allSnapshot

    /** 列出可用账号（凭据有效 + 启用），不重复排序。 */
    fun usable(nowMs: Long = TimeSource.millis()): List<Account> =
        allSnapshot.filter { it.isUsable(nowMs) }

    /**
     * 凭据是否可用于发请求（只判凭据，不判 enabled/风控/限流）。
     *
     * 与 [Account.isUsable] 的分工：那个还看 enabled 和风控，
     * 这个只回答「凭据本身还能不能用」——UI 用它区分「号被停用」和「凭据过期」。
     */
    fun isCredentialUsable(a: Account, nowMs: Long = TimeSource.millis()): Boolean =
        a.accessToken.isNotEmpty() && (a.expiresAtMs == 0L || a.expiresAtMs > nowMs)

    /** 账号总数。 */
    fun size(): Int = accounts.size

    private fun keyOf(provider: String, uid: String): String = "$provider/$uid"

    companion object {
        /** 在 filesDir 下创建账号池。 */
        fun create(dir: File): AccountPool = AccountPool(File(dir, "accounts.json"))
    }
}
