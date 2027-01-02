package com.ribbon.gateway.store

import com.ribbon.gateway.core.TimeSource
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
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

    /** 不可变排序快照；版本未变时读取不重复排序、清理或分配列表。 */
    @Volatile
    private var allSnapshot: List<Account> = emptyList()

    @Volatile
    private var providerSnapshot: Map<String, List<Account>> = emptyMap()

    /** 已生成快照对应的数据版本；与 revision 不同则在下一次读取时重建。 */
    @Volatile
    private var snapshotRevision: Long = -1L

    /** 数据版本，put/remove/update 后递增；UI 依赖它感知账号状态变化。 */
    @Volatile
    var revision: Long = 0L
        private set

    /**
     * 模型索引版本：只在「路由候选集合」可能变化时递增——账号增删、启用/停用、
     * 凭据有效性（authInvalid/accessToken/expiresAtMs）或 knownModels 变化。
     *
     * 额度、冷却、错误文案等高频健康写回会推进 [revision]，但不会影响
     * `Router.candidatesForModel` 的结果；如果索引也跟着失效，1000+ 账号时
     * 几乎每个请求都要重建一次全量索引。
     */
    @Volatile
    var modelRevision: Long = 0L
        private set

    /** 写盘串行锁：保护 tmp 写入 + rename 整段。 */
    private val saveLock = Any()

    /** 健康状态等高频修改共用的延迟写任务。 */
    private val saveExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ribbon-account-save").apply { isDaemon = true }
    }
    private val saveScheduleLock = Any()
    private var scheduledSave: ScheduledFuture<*>? = null

    /** 最近一次写盘是否失败。写成功即复位。 */
    @Volatile
    var isDegraded: Boolean = false
        private set

    /** 损坏文件备份失败时禁止后续写盘，避免覆盖唯一原件。 */
    @Volatile
    private var writeBlocked = false

    init {
        load()
        ensureSnapshots()
    }

    /** 数据变更只推进版本，排序快照延迟到下一次读取时构建。 */
    private fun markChanged() {
        synchronized(snapshotLock) { revision++ }
    }

    /** 影响模型索引的字段是否变化：只有这些字段变了才需要重建 Router 索引。 */
    private fun affectsModelIndex(old: Account?, new: Account): Boolean {
        if (old == null) return true
        return old.provider != new.provider ||
            old.uid != new.uid ||
            old.enabled != new.enabled ||
            old.authInvalid != new.authInvalid ||
            old.accessToken != new.accessToken ||
            old.expiresAtMs != new.expiresAtMs ||
            old.knownModels != new.knownModels
    }

    private fun markModelChanged() {
        synchronized(snapshotLock) { modelRevision++ }
    }

    /** 按需重建排序快照；顺带把过期冷却条目从内存清掉（不触发落盘）。 */
    private fun ensureSnapshots() {
        if (snapshotRevision == revision) return
        synchronized(snapshotLock) {
            val buildingRevision = revision
            if (snapshotRevision == buildingRevision) return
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
            snapshotRevision = buildingRevision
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

    /** 合并 500ms 内的高频修改；任务执行时总是序列化最新内存状态。 */
    private fun scheduleSave() {
        synchronized(saveScheduleLock) {
            if (scheduledSave?.isDone == false) return
            scheduledSave = saveExecutor.schedule({ save() }, SAVE_DELAY_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** 立即保存到磁盘，并取消尚未执行的延迟写；原子写失败时保留 tmp。 */
    fun save() {
        synchronized(saveScheduleLock) {
            scheduledSave?.cancel(false)
            scheduledSave = null
        }
        var revBefore = 0L
        synchronized(saveLock) {
            if (writeBlocked) {
                isDegraded = true
                com.ribbon.gateway.core.RLog.e("Pool", "损坏原件尚未成功备份，本次写盘已跳过")
                return
            }
            runCatching {
                // 记下写盘起点版本；遍历期间若有新修改，结束后补排一次写盘
                revBefore = revision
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
        // 遍历 accounts 到写完之间落进来的修改不在本次文本里，补排一次延迟写
        if (revision != revBefore) scheduleSave()
    }

    /** 添加或更新账号；compute 与并发 update 形成统一的逐键修改顺序。 */
    fun put(account: Account) {
        var changed = false
        var modelChanged = false
        accounts.compute(keyOf(account.provider, account.uid)) { _, current ->
            if (current == account) current
            else {
                changed = true
                if (affectsModelIndex(current, account)) modelChanged = true
                account
            }
        }
        if (changed) {
            if (modelChanged) markModelChanged()
            markChanged()
            scheduleSave()
        }
    }

    /**
     * 原子读-改-写：transform 在 map 的 compute 内执行，并发修改不互相覆盖。
     * 账号不存在返回 null（不复活已删账号）；transform 返回原对象时不落盘。
     */
    fun update(provider: String, uid: String, transform: (Account) -> Account): Account? {
        var changed = false
        var modelChanged = false
        val updated = accounts.compute(keyOf(provider, uid)) { _, cur ->
            if (cur == null) null
            else {
                val next = transform(cur)
                if (next !== cur) {
                    changed = true
                    if (affectsModelIndex(cur, next)) modelChanged = true
                }
                next
            }
        }
        if (updated != null && changed) {
            if (modelChanged) markModelChanged()
            markChanged()
            scheduleSave()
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
            var modelChanged = false
            for (incoming in batch) {
                accounts.compute(keyOf(incoming.provider, incoming.uid)) { _, existing ->
                    val merged = if (existing == null) incoming else merge(existing, incoming)
                    if (affectsModelIndex(existing, merged)) modelChanged = true
                    merged
                }
            }
            if (modelChanged) markModelChanged()
            markChanged()
            ensureSnapshots()
            save()
        }
    }

    /** 删除账号。 */
    fun remove(provider: String, uid: String) {
        accounts.remove(keyOf(provider, uid)) ?: return
        markModelChanged()
        markChanged()
        scheduleSave()
    }

    /** 查询单个账号。 */
    fun get(provider: String, uid: String): Account? = accounts[keyOf(provider, uid)]

    /**
     * 以池内最新快照替换调用方手里的旧对象；池里已没有这个号时原样返回。
     *
     * 调用方（额度刷新、签到等）拿的可能是批次启动时的旧快照：期间续期换过票、
     * 或解除标记改过 authInvalid，再用旧对象发请求会拿作废的 token 去打上游。
     * 这里统一「读一次最新的」，与 [update] 一样按 provider+uid 定位不串号。
     */
    fun latestOf(acc: Account): Account = accounts[keyOf(acc.provider, acc.uid)] ?: acc

    /** 按渠道列出账号，直接读不可变排序快照。 */
    fun byProvider(provider: String): List<Account> {
        ensureSnapshots()
        return providerSnapshot[provider] ?: emptyList()
    }

    /** 列出所有账号，直接读不可变排序快照。 */
    fun all(): List<Account> {
        ensureSnapshots()
        return allSnapshot
    }

    /** 列出可用账号（凭据有效 + 启用），不重复排序。 */
    fun usable(nowMs: Long = TimeSource.millis()): List<Account> =
        all().filter { it.isUsable(nowMs) }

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
        private const val SAVE_DELAY_MS = 500L

        /** 在 filesDir 下创建账号池。 */
        fun create(dir: File): AccountPool = AccountPool(File(dir, "accounts.json"))
    }
}
