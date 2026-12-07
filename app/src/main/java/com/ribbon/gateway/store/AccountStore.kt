package com.ribbon.gateway.store

import android.content.Context
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.Credits

/** 账号存储的 UI 门面：查询、额度、签到、续期入口；真正存储在 [AccountPool]。 */
class AccountStore(
    /** 账号池，只读用途；改账号走 AccountStore 的方法以更新索引/通知。 */
    val pool: AccountPool,
) {

    /** 应用上下文：读保活开关、写续期日志用；由 [get] 注入。 */
    @Volatile
    var appContext: Context? = null
        private set

    /** 回调统一投递到主线程，工作线程不直接碰 UI state。 */
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 签到汇总。claimedKeys 是本次新领取账号的 "provider/uid"，供定点刷额度。 */
    data class CheckinSummary(
        val total: Int,
        val claimed: Int,
        val already: Int,
        val inactive: Int,
        val failed: Int,
        val gainedCredits: Double,
        val claimedKeys: List<String> = emptyList(),
    )

    fun snapshot(): List<Account> = pool.all()

    fun byProvider(provider: String): List<Account> = pool.byProvider(provider)

    /** 额度总和：只累加启用且 6 小时内查过的额度，过期或未知按 0 计。 */
    fun totalCredits(): Double {
        var total = 0.0
        for (acc in pool.all()) {
            if (!acc.enabled || acc.authInvalid) continue
            // 只累加新鲜额度（6 小时内查过的），过期的按 0 计
            if (acc.creditsCheckedAtMs > 0 &&
                TimeSource.millis() - acc.creditsCheckedAtMs < 6 * 3600_000L) {
                total += acc.credits.coerceAtLeast(0.0)
            }
        }
        return total
    }

    /** 额度排名权重（越大越优先）：免费 0 > 实际额度 > 过期 -0.5 > 用尽 -1。 */
    fun creditsRank(a: Account): Double = com.ribbon.gateway.server.Router.creditsRankOf(a)

    /** 账号总数。 */
    fun size(): Int = pool.size()

    /** 删除账号。按渠道+uid 定位，跨渠道同 uid 不串号。 */
    fun remove(provider: String, uid: String) {
        pool.remove(provider, uid)
        com.ribbon.gateway.data.ModelCatalog.removeAccount(provider, uid)
    }

    /** 设置账号优先级。数字越小越优先选号。 */
    fun setPriority(provider: String, uid: String, value: Int) {
        pool.update(provider, uid) { it.copy(priority = value.coerceIn(0, 999)) }
    }

    /** 持久化：转发到账号池落盘。 */
    fun save() {
        pool.save()
    }

    /** 凭据本身是否可用（有 token 且未过期）；与 [AccountPool.isCredentialUsable] 同一口径。 */
    fun isCredentialUsable(acc: Account): Boolean = pool.isCredentialUsable(acc)

    /** 存储是否降级：读账号池最近一次写盘结果。 */
    fun isStorageDegraded(): Boolean = pool.isDegraded

    /** 最近一次额度查询的时间（取所有账号里最新的）。 */
    fun lastCreditsCheckedAtMs(): Long =
        pool.all().maxOfOrNull { it.creditsCheckedAtMs } ?: 0L

    /** 刷新单个账号额度：内部起线程，结果经 [onDone] 回调（null = 失败）。silent = 失败不进渠道错误列表。 */
    fun refreshCredits(acc: Account, silent: Boolean = false, onDone: (Credits?) -> Unit) {
        Thread {
            val info = refreshCreditsBlocking(acc, silent)
            mainHandler.post { onDone(info) }
        }.start()
    }

    /** 每账号额度查询锁：同号查询串行，后完成的旧响应不会盖住更新快照。 */
    private val creditsLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun creditsLock(provider: String, uid: String): Any =
        creditsLocks.computeIfAbsent("$provider/$uid") { Any() }

    /** 同步刷新单个账号额度，调用方须不在主线程。null = 失败。 */
    fun refreshCreditsBlocking(acc: Account, silent: Boolean = false): Credits? {
        return synchronized(creditsLock(acc.provider, acc.uid)) {
            val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                as? com.ribbon.gateway.channel.CredentialChannel
            if (ch == null) {
                // 渠道没有额度接口：落一条失败快照，界面不停在「查询中…」。
                pool.update(acc.provider, acc.uid) {
                    it.copy(
                        creditsCheckedAtMs = TimeSource.millis(),
                        creditDetail = CreditSummary(failed = true, atMs = TimeSource.millis()),
                    )
                }
                return@synchronized null
            }
            val info = runCatching {
                kotlinx.coroutines.runBlocking { ch.credits(acc) }
            }.getOrNull()
            writeCreditResult(acc, info, reportError = !silent)
            refreshCheckinStatusIfSupported(acc)
            info
        }
    }

    /** 额度刷新顺带查一次只读签到状态；同日 6 小时内查过且非 stale 就跳过。 */
    private fun refreshCheckinStatusIfSupported(acc: Account) {
        val ci = acc.checkinInfo
        val now = TimeSource.millis()
        if (ci != null && !ci.stale &&
            com.ribbon.gateway.data.DayKey.of(ci.atMs) == com.ribbon.gateway.data.DayKey.of(now) &&
            now - ci.atMs < CHECKIN_STATUS_FRESH_MS
        ) return
        val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider) ?: return
        if (!ch.supportsCheckin) return
        val cred = ch as? com.ribbon.gateway.channel.CredentialChannel ?: return
        val startedAt = TimeSource.millis()
        val status: com.ribbon.gateway.store.CheckinStatus = runCatching {
            kotlinx.coroutines.runBlocking { cred.checkinStatus(acc) }
        }.getOrNull() ?: return
        pool.update(acc.provider, acc.uid) { cur ->
            // 请求期间出现更新的签到状态时保留新快照
            if ((cur.checkinInfo?.atMs ?: 0L) <= startedAt) cur.copy(checkinInfo = status) else cur
        }
    }

    /** 额度查询结果写回账号：成功写标量 + 快照并清错误，失败落 failed 快照。原子读改写。 */
    private fun writeCreditResult(acc: Account, info: Credits?, reportError: Boolean = true) {
        val now = TimeSource.millis()
        if (info == null) {
            if (reportError) {
                com.ribbon.gateway.channel.ChannelErrors.reportFor(
                    acc.provider, acc.uid,
                    com.ribbon.gateway.channel.ChannelErrors.CREDITS,
                    "额度查询未返回数据",
                )
            }
            // 失败也记尝试时间：节流据此跳过，避免每次进页都重打上游
            pool.update(acc.provider, acc.uid) {
                it.copy(
                    creditsCheckedAtMs = now,
                    creditDetail = CreditSummary(failed = true, atMs = now),
                )
            }
            return
        }
        com.ribbon.gateway.channel.ChannelErrors.clearFor(
            acc.provider, acc.uid,
            com.ribbon.gateway.channel.ChannelErrors.CREDITS,
        )
        pool.update(acc.provider, acc.uid) {
            it.copy(
                credits = info.total,
                creditsCheckedAtMs = now,
                creditDetail = CreditSummary(
                    total = info.total,
                    unit = info.unit,
                    packages = info.packages.map { pk ->
                        CreditSummary.Package(
                            name = pk.name,
                            remaining = pk.remaining,
                            total = pk.total,
                            used = pk.used,
                            unit = pk.unit,
                        )
                    },
                    failed = false,
                    atMs = now,
                ),
            )
        }
    }

    /** 刷新额度：内部起线程，onProgress(已完成, 总数)，onDone(完成数)。
     *  自动路径跳过 10 分钟内查过的号与 30 分钟内失败过的号（失败退避）。
     *  onlyKeys 非空时只刷这些 "provider/uid" 且不受节流限制（定点刷新）。
     *  同渠道连发间隔 1s、跨渠道 300ms，防上游限流。 */
    fun fetchAllCredits(
        provider: String? = null,
        onlyKeys: Set<String> = emptySet(),
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        onDone: (Int) -> Unit = {},
    ) {
        Thread {
            val now = TimeSource.millis()
            val accounts = pool.all().filter { acc ->
                if (!acc.enabled || acc.authInvalid) return@filter false
                if (provider != null && acc.provider != provider) return@filter false
                if (onlyKeys.isNotEmpty()) {
                    return@filter (acc.provider + "/" + acc.uid) in onlyKeys
                }
                if (now - acc.creditsCheckedAtMs < 10 * 60_000L) return@filter false
                // 失败退避：失败与成功同记尝试时间，失败号 30 分钟内不自动重查
                if (acc.creditDetail?.failed == true &&
                    now - acc.creditsCheckedAtMs < 30 * 60_000L
                ) return@filter false
                true
            }
            var done = 0
            var lastProvider = ""
            for (acc in accounts) {
                if (lastProvider.isNotEmpty()) {
                    val gap = if (acc.provider == lastProvider) 1000L else 300L
                    runCatching { Thread.sleep(gap) }
                }
                lastProvider = acc.provider
                // 与单号刷新共用同号锁；响应按发起顺序串行写回
                synchronized(creditsLock(acc.provider, acc.uid)) {
                    val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                        as? com.ribbon.gateway.channel.CredentialChannel
                    val info = ch?.let {
                        runCatching { kotlinx.coroutines.runBlocking { it.credits(acc) } }.getOrNull()
                    }
                    // 与 refreshCredits 同一写回口径
                    writeCreditResult(acc, info)
                }
                done++
                val d = done
                mainHandler.post { onProgress(d, accounts.size) }
            }
            mainHandler.post { onDone(done) }
        }.start()
    }

    /**
     * 批量读取池内已有签到缓存：不发请求、不领取、不写池。
     * 渠道层提供真只读查询接口后再接网络；无缓存的账号界面显示未知。
     * provider null = 所有渠道；minAgeMs 内刚查过的跳过（0 = 全部）。
     */
    fun fetchCheckinStatus(
        provider: String? = null,
        minAgeMs: Long = 0L,
        onEach: () -> Unit = {},
        onDone: () -> Unit = {},
    ) {
        val now = TimeSource.millis()
        val targets = pool.all().filter { acc ->
            if (provider != null && acc.provider != provider) return@filter false
            if (!acc.enabled || acc.authInvalid) return@filter false
            if (minAgeMs > 0) {
                val last = acc.checkinInfo?.atMs ?: 0L
                if (last > 0 && now - last < minAgeMs) return@filter false
            }
            true
        }
        targets.forEach { _ -> mainHandler.post { onEach() } }
        mainHandler.post { onDone() }
    }

    /** 读单个账号的签到缓存并映射为结果；无缓存回调 null（界面显示未知）。 */
    fun fetchCheckinStatus(
        acc: Account,
        onDone: (CheckinResult?) -> Unit = {},
    ) {
        val ci = pool.get(acc.provider, acc.uid)?.checkinInfo
        val r = when {
            ci == null -> null
            ci.todayCheckedIn -> CheckinResult.AlreadyClaimed
            !ci.active -> CheckinResult.NotEligible("未开通签到")
            else -> null
        }
        mainHandler.post { onDone(r) }
    }

    /** 拉取单个账号的额度；background = true 静默：失败不进渠道错误列表。 */
    fun fetchCredits(
        acc: Account,
        background: Boolean = false,
        onDone: (Credits?) -> Unit = {},
    ) {
        refreshCredits(acc, silent = background, onDone = onDone)
    }

    /** 启用/停用某渠道的所有账号。启用时补挂自动续期。 */
    fun setProviderEnabled(provider: String, enabled: Boolean) {
        val changed = pool.byProvider(provider)
            .filter { it.enabled != enabled }
            .map { it.copy(enabled = enabled) }
        if (changed.isNotEmpty()) {
            pool.putAll(changed) { current, incoming ->
                if (current.enabled == enabled) current else current.copy(enabled = enabled)
            }
        }
        if (enabled) {
            pool.byProvider(provider).forEach { acc ->
                armAutoRenew(acc, queryCredits = false)
            }
        }
    }

    /** 解除单个账号的封禁/风控标记。 */
    fun unblockOne(acc: Account) {
        pool.update(acc.provider, acc.uid) {
            it.copy(
                authInvalid = false,
                riskFlagged = false,
                riskClearAt = 0L,
                rateLimitedUntilMs = 0L,
                lastErrorMsg = "",
                lastErrorKind = "",
            )
        }
    }

    /**
     * 手动续期一个渠道的所有账号，与自动续期共用 [renewOne]。
     * 立即返回尝试数，成功数经 [onDone] 回调；同步取结果用 [renewChannelNowBlocking]。
     */
    fun renewChannelNow(provider: String, onDone: (Int) -> Unit = {}): Int {
        val accounts = renewTargets(provider)
        if (accounts.isEmpty()) {
            onDone(0)
            return 0
        }
        Thread {
            var ok = 0
            for (acc in accounts) {
                // 逐号捕获：单号抛 RefreshFailure 不中断整批、不崩线程
                val r = runCatching {
                    kotlinx.coroutines.runBlocking { renewOne(acc) }
                }.getOrNull()
                if (r != null) {
                    ok++
                    armAutoRenew(r, queryCredits = false)
                }
            }
            mainHandler.post { onDone(ok) }
        }.start()
        return accounts.size
    }

    /** 同步续期整渠道，阻塞到全部续完返回成功数；调用方须不在主线程。逐号间隔 300ms。 */
    fun renewChannelNowBlocking(provider: String): Int {
        val accounts = renewTargets(provider)
        if (accounts.isEmpty()) return 0
        var ok = 0
        var attempted = 0
        for (acc in accounts) {
            val r = runCatching {
                kotlinx.coroutines.runBlocking { renewOne(acc) }
            }.getOrNull()
            if (r != null) {
                ok++
                armAutoRenew(r, queryCredits = false)
            }
            attempted++
            // 逐号间隔防上游限流；末位不等
            if (attempted < accounts.size) runCatching { Thread.sleep(RENEW_INTERVAL_MS) }
        }
        return ok
    }

    /** 该渠道下可续期的账号（手动路径）：只看凭据资格，不受自动续期开关限制。 */
    private fun renewTargets(provider: String): List<Account> =
        pool.byProvider(provider).filter { renewEligible(it) }

    /** 每账号续期互斥锁：手动批量与自动调度同号不并发换票。 */
    private val renewLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    /**
     * 单账号续期（手动与自动的唯一实现）：成功写回池子并返回；
     * 失败抛 [com.ribbon.gateway.channel.RefreshFailure] 供调用方定重试策略。
     * 成功与失败都落续期日志（AutoTaskPrefs.recordRenew）。
     */
    suspend fun renewOne(acc: Account): Account? {
        val lock = renewLocks.computeIfAbsent(acc.provider + "/" + acc.uid) {
            kotlinx.coroutines.sync.Mutex()
        }
        lock.lock()
        try {
            // 等锁期间可能已有另一轮换票；以池内最新账号为准
            val latest = pool.get(acc.provider, acc.uid) ?: return null
            return renewOneLocked(latest)
        } finally {
            lock.unlock()
        }
    }

    /** 续期本体；调用方已持有该账号互斥锁。 */
    private suspend fun renewOneLocked(acc: Account): Account? {
        if (!renewEligible(acc)) return null
        val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
            as? com.ribbon.gateway.channel.CredentialChannel ?: return null
        val renewed = try {
            ch.refresh(acc)
        } catch (e: Exception) {
            // 一次性票渠道仅 TokenExpired 才标死；Other（含 5xx）票未必已消费，交调度器重试
            if (ch.refreshPolicy().oneShot &&
                e is com.ribbon.gateway.channel.RefreshFailure.TokenExpired
            ) {
                pool.update(acc.provider, acc.uid) {
                    it.copy(
                        authInvalid = true,
                        lastErrorKind = "AuthInvalid",
                        lastErrorMsg = "续期票已作废（一次性 refresh_token），请重新登录",
                    )
                }
            }
            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                acc.provider, acc.uid,
                com.ribbon.gateway.channel.ChannelErrors.REFRESH,
                e.message ?: e.javaClass.simpleName,
            )
            logRenew(acc, ok = false, reason = e.message ?: e.javaClass.simpleName)
            throw e
        }
        if (renewed == null) {
            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                acc.provider, acc.uid,
                com.ribbon.gateway.channel.ChannelErrors.REFRESH,
                "续期未成功",
            )
            logRenew(acc, ok = false, reason = "上游未返回新凭据")
            return null
        }
        com.ribbon.gateway.channel.ChannelErrors.clearFor(
            acc.provider, acc.uid,
            com.ribbon.gateway.channel.ChannelErrors.REFRESH,
        )
        // 只合并续期得到的凭据字段，保留并发请求写入的健康、额度与模型状态
        val merged = pool.update(acc.provider, acc.uid) { cur ->
            cur.copy(
                accessToken = renewed.accessToken,
                refreshToken = renewed.refreshToken,
                expiresAtMs = renewed.expiresAtMs,
                issuedAtMs = renewed.issuedAtMs,
                refreshExpiresAtMs = renewed.refreshExpiresAtMs,
                extra = renewed.extra,
                authInvalid = false,
                lastErrorKind = "",
                lastErrorMsg = "",
            )
        } ?: return null
        // 一次性 refresh_token 用一次就作废：写回后立刻落盘，进程被杀也不丢
        if (policyOf(acc.provider)?.oneShot == true) pool.save()
        logRenew(acc, ok = true)
        return merged
    }

    /** 落一条续期日志：措辞与 renewBatchOf 的失败标记「续期未成功」对齐。 */
    private fun logRenew(acc: Account, ok: Boolean, reason: String = "") {
        val ctx = appContext ?: return
        val who = acc.nickname.ifEmpty { acc.uid }
        val line = if (ok) "$who 续期成功，凭据已换新"
        else "$who 续期未成功（" + reason.ifBlank { "原因未知" } + "）"
        runCatching {
            com.ribbon.gateway.data.AutoTaskPrefs.recordRenew(ctx, listOf(line), acc.provider)
        }.onFailure { RLog.w("AutoRenew", "续期日志写入失败: ${it.message}") }
    }

    /** 拉取账号可用模型并写回 knownModels，供 Router 解析裸模型名。 */
    suspend fun fetchAndCacheModels(
        acc: Account,
        // 兼容既有调用方；ticket 由渠道内部管理，外层不再 beginFetch 顶掉渠道写入。
        ticket: com.ribbon.gateway.data.ModelCatalog.FetchTicket? = null,
    ): List<String> {
        val ch = com.ribbon.gateway.channel.ChannelRegistry.of(acc) ?: return emptyList()
        val models = runCatching {
            kotlinx.coroutines.withContext(
                com.ribbon.gateway.data.ModelCatalog.accountContext(acc.provider, acc.uid)
            ) { ch.fetchModels(acc) }
        }.getOrDefault(emptyList())
        if (models.isEmpty()) return emptyList()
        // knownModels 只代表该账号自己的真实上游结果；目录由渠道按账号贡献另行维护。
        pool.update(acc.provider, acc.uid) {
            if (it.knownModels == models) it else it.copy(knownModels = models)
        }
        return models
    }

    /** 凭据续期资格：启用未失效 + 有 token/refresh_token + 渠道支持续期。 */
    private fun renewEligible(acc: Account): Boolean {
        if (!acc.enabled || acc.authInvalid) return false
        if (acc.refreshToken.isEmpty() && acc.accessToken.isEmpty()) return false
        return supportsRefresh(acc)
    }

    /** 账号是否可自动续期：凭据资格 + 该渠道的「自动续期」开关开着。 */
    fun canRenew(acc: Account): Boolean {
        if (!renewEligible(acc)) return false
        val ctx = appContext ?: return true
        return com.ribbon.gateway.data.KeepAlivePrefs.isChannelReviveOn(ctx, acc.provider)
    }

    // ── 自动续期 ──────────────────────────────────────────────────────

    /** 续期调度器，进程级懒加载；未调 [startAutoRenew] 时为 null。 */
    @Volatile
    private var scheduler: com.ribbon.gateway.core.RefreshScheduler? = null

    /** 启动自动续期：挂载所有可续期账号，到期前提前续；幂等，重挂先 [stopAutoRenew]。 */
    fun startAutoRenew(scope: kotlinx.coroutines.CoroutineScope) {
        if (scheduler != null) return
        // lateinit：onRefresh 回调里要用 s.arm 重新武装
        lateinit var s: com.ribbon.gateway.core.RefreshScheduler
        s = com.ribbon.gateway.core.RefreshScheduler(
            scope = scope,
            onRefresh = { key ->
                // 调度 key = "provider/uid"，跨渠道同 uid 不串号
                val provider = key.substringBefore('/')
                val uid = key.substringAfter('/')
                val acc = pool.get(provider, uid)
                // 账号已删或开关被关：结束这条调度链
                if (acc == null || !canRenew(acc)) return@RefreshScheduler true
                val renewed = renewOne(acc)
                if (renewed != null) {
                    // 用新凭据的到期时间武装下一次
                    s.arm(
                        key, renewed.expiresAtMs,
                        issuedAtMs = renewed.issuedAtMs,
                        refreshExpiresAtMs = renewed.refreshExpiresAtMs,
                        policy = policyOf(renewed.provider),
                    )
                }
                renewed != null
            },
            onError = { key, err ->
                RLog.w("AutoRenew", "账号 " + key + " 续期失败：" + (err.message ?: ""))
            },
        )
        scheduler = s
        val armed = armAll()
        RLog.i("AutoRenew", "自动续期已启动，挂载 " + armed + " 个账号")
    }

    /** 把池内所有可自动续期账号挂上调度器；返回挂载数。导入账号后也调它。 */
    fun armAll(): Int {
        val s = scheduler ?: return 0
        var armed = 0
        for (acc in pool.all()) {
            if (!canRenew(acc)) continue
            if (acc.expiresAtMs <= 0) continue
            s.arm(
                acc.provider + "/" + acc.uid, acc.expiresAtMs,
                issuedAtMs = acc.issuedAtMs,
                refreshExpiresAtMs = acc.refreshExpiresAtMs,
                policy = policyOf(acc.provider),
            )
            armed++
        }
        return armed
    }

    /** 摘掉一个渠道所有账号的续期定时器（关闭该渠道自动续期时调用）。 */
    fun disarmChannel(provider: String) {
        val s = scheduler ?: return
        for (acc in pool.byProvider(provider)) {
            s.stop(acc.provider + "/" + acc.uid)
        }
    }

    /** 停掉自动续期。 */
    fun stopAutoRenew() {
        scheduler?.stopAll()
        scheduler = null
        RLog.i("AutoRenew", "自动续期已停止")
    }

    /** 自动续期是否在跑。 */
    val autoRenewRunning: Boolean get() = scheduler != null

    /** 账号新增/凭据变化后挂到调度器；[queryCredits] 为 true 时顺带发起一次额度查询。 */
    fun armAutoRenew(acc: Account, queryCredits: Boolean = true) {
        // 新账号入池即查一次额度，结果落快照
        if (queryCredits && acc.enabled && !acc.authInvalid &&
            com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)?.supportsCredits == true
        ) {
            refreshCredits(acc) {}
        }
        val s = scheduler ?: return
        if (!canRenew(acc)) return
        if (acc.expiresAtMs <= 0) return
        s.arm(
            acc.provider + "/" + acc.uid, acc.expiresAtMs,
            issuedAtMs = acc.issuedAtMs,
            refreshExpiresAtMs = acc.refreshExpiresAtMs,
            policy = policyOf(acc.provider),
        )
    }

    /** 渠道续期策略；未注册渠道返回 null（调度器退回默认提前量）。 */
    private fun policyOf(provider: String): com.ribbon.gateway.channel.RefreshCapability? =
        com.ribbon.gateway.channel.ChannelRegistry.byId(provider)?.refreshPolicy()

    /** 闹钟唤醒补续期：开了「后台唤醒续期」的渠道里，进入到期窗口的账号逐个续。返回成功数。逐号间隔 300ms。 */
    fun renewWakeDueBlocking(): Int {
        val ctx = appContext ?: return 0
        val now = TimeSource.millis()
        var ok = 0
        var attempted = 0
        val dueCount = pool.all().count { acc ->
            canRenew(acc) &&
                com.ribbon.gateway.data.KeepAlivePrefs.channelWakeRenewOn(ctx, acc.provider) &&
                com.ribbon.gateway.core.shouldRefreshNow(
                    acc.expiresAtMs, now,
                    issuedAtMs = acc.issuedAtMs,
                    refreshExpiresAtMs = acc.refreshExpiresAtMs,
                    policy = policyOf(acc.provider),
                )
        }
        for (acc in pool.all()) {
            if (!canRenew(acc)) continue
            if (!com.ribbon.gateway.data.KeepAlivePrefs.channelWakeRenewOn(ctx, acc.provider)) continue
            if (!com.ribbon.gateway.core.shouldRefreshNow(
                    acc.expiresAtMs, now,
                    issuedAtMs = acc.issuedAtMs,
                    refreshExpiresAtMs = acc.refreshExpiresAtMs,
                    policy = policyOf(acc.provider),
                )) continue
            val key = acc.provider + "/" + acc.uid
            val last = wakeRenewAttemptAt[key] ?: 0L
            if (now - last < WAKE_RENEW_COOLDOWN_MS) continue
            wakeRenewAttemptAt[key] = now
            val r = runCatching {
                kotlinx.coroutines.runBlocking { renewOne(acc) }
            }.getOrNull()
            if (r != null) {
                ok++
                armAutoRenew(r, queryCredits = false)
            }
            attempted++
            // 逐号间隔防上游限流；末位不等
            if (attempted < dueCount) runCatching { Thread.sleep(RENEW_INTERVAL_MS) }
        }
        return ok
    }

    /** 唤醒续期的同号最小重试间隔。 */
    private val wakeRenewAttemptAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 渠道是否支持续期。 */
    private fun supportsRefresh(acc: Account): Boolean {
        val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider) ?: return false
        return com.ribbon.gateway.channel.capabilitiesOf(ch).supportsRefresh
    }

    /** 上次签到各账号的失败说明（读 ChannelErrors 签到分类）。provider → (uid → 说明)。 */
    val lastCheckinReasons: Map<String, Map<String, String>>
        get() {
            val out = mutableMapOf<String, MutableMap<String, String>>()
            for (acc in pool.all()) {
                val msg = com.ribbon.gateway.channel.ChannelErrors.lastFor(
                    acc.provider, acc.uid,
                    com.ribbon.gateway.channel.ChannelErrors.CHECKIN,
                ) ?: continue
                out.getOrPut(acc.provider) { mutableMapOf() }[acc.uid] = msg
            }
            return out
        }

    /**
     * 批量签到：逐账号调渠道 checkin，分类计数并写回 [Account.checkinInfo]。
     * 内部起线程；[shouldContinue] 返回 false 时提前中止。
     */
    fun checkinAll(
        provider: String? = null,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        onDone: (CheckinSummary) -> Unit,
        shouldContinue: () -> Boolean = { true },
    ) {
        Thread {
            val summary = checkinAllBlocking(
                provider = provider,
                shouldContinue = shouldContinue,
                onProgress = { d, t -> mainHandler.post { onProgress(d, t) } },
            )
            mainHandler.post { onDone(summary) }
        }.start()
    }

    /** 手动与闹钟签到共用的每账号互斥锁。 */
    private val checkinLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /**
     * 批量签到的同步实现，调用方须不在主线程。只跑声明了每日签到能力的渠道。
     * skipCheckedInToday = true 时跳过今天已签过的账号（自动任务用，避免每轮重复领取）。
     * 单轮时间预算 8 分钟：到点截断，剩余账号留到下一轮（它们的缓存状态未变，下轮会再进来）。
     */
    fun checkinAllBlocking(
        provider: String? = null,
        skipCheckedInToday: Boolean = false,
        shouldContinue: () -> Boolean = { true },
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): CheckinSummary {
        val budgetDeadline = TimeSource.millis() + CHECKIN_ROUND_BUDGET_MS
        val today = com.ribbon.gateway.data.DayKey.today()
        val accounts = (if (provider != null) pool.byProvider(provider) else pool.all())
            .filter { acc ->
                if (!acc.enabled || acc.authInvalid) return@filter false
                val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                if (ch == null ||
                    !com.ribbon.gateway.channel.capabilitiesOf(ch).supportsCheckin
                ) return@filter false
                if (skipCheckedInToday) {
                    val ci = acc.checkinInfo
                    // stale = 上次结果未确认，不能当已签跳过，否则漏号
                    if (ci != null && ci.todayCheckedIn && !ci.stale &&
                        com.ribbon.gateway.data.DayKey.of(ci.atMs) == today
                    ) return@filter false
                }
                true
            }
        val claimed = java.util.concurrent.atomic.AtomicInteger(0)
        val already = java.util.concurrent.atomic.AtomicInteger(0)
        val inactive = java.util.concurrent.atomic.AtomicInteger(0)
        val failed = java.util.concurrent.atomic.AtomicInteger(0)
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val claimedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val gained = java.util.concurrent.atomic.AtomicReference(0.0)

        // 单个账号的签到：按账号加锁，锁内按当日缓存复查，避免重复领取
        fun checkinOne(acc: Account) {
            val lock = checkinLocks.computeIfAbsent(acc.provider + "/" + acc.uid) { Any() }
            synchronized(lock) {
                val latestCi = pool.get(acc.provider, acc.uid)?.checkinInfo
                if (latestCi != null && latestCi.todayCheckedIn && !latestCi.stale &&
                    com.ribbon.gateway.data.DayKey.of(latestCi.atMs) == today
                ) {
                    already.incrementAndGet()
                    onProgress(done.incrementAndGet(), accounts.size)
                    return
                }
                val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                    as? com.ribbon.gateway.channel.CredentialChannel
                if (ch == null) {
                    inactive.incrementAndGet()
                    onProgress(done.incrementAndGet(), accounts.size)
                    return
                }
                val now = TimeSource.millis()
                // 异常转 Failed 保留原因，避免静默吞掉后界面只显示失败数看不到缘由
                val result = try {
                    kotlinx.coroutines.runBlocking { ch.checkin(acc) }
                } catch (e: Exception) {
                    com.ribbon.gateway.channel.CheckinResult.Failed(
                        e.message ?: e.javaClass.simpleName)
                }
                when (result) {
                    is com.ribbon.gateway.channel.CheckinResult.Claimed -> {
                        claimed.incrementAndGet()
                        gained.updateAndGet { it + result.credit }
                        claimedKeys.add(acc.provider + "/" + acc.uid)
                    }
                    com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed -> already.incrementAndGet()
                    is com.ribbon.gateway.channel.CheckinResult.NotEligible -> inactive.incrementAndGet()
                    is com.ribbon.gateway.channel.CheckinResult.Failed -> {
                        failed.incrementAndGet()
                        com.ribbon.gateway.channel.ChannelErrors.reportFor(
                            acc.provider, acc.uid,
                            com.ribbon.gateway.channel.ChannelErrors.CHECKIN,
                            result.message,
                        )
                    }
                    null -> failed.incrementAndGet()
                }
                if (result !is com.ribbon.gateway.channel.CheckinResult.Failed) {
                    com.ribbon.gateway.channel.ChannelErrors.clearFor(
                        acc.provider, acc.uid,
                        com.ribbon.gateway.channel.ChannelErrors.CHECKIN,
                    )
                }
                // 原子写回：失败保留池内最新状态只标 stale（界面显示「已签 · 待确认」）
                pool.update(acc.provider, acc.uid) { cur ->
                    val prev = cur.checkinInfo
                    val status = when (result) {
                        is com.ribbon.gateway.channel.CheckinResult.Claimed ->
                            CheckinStatus(active = true, todayCheckedIn = true, atMs = now)
                        com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed ->
                            CheckinStatus(active = true, todayCheckedIn = true, atMs = now)
                        is com.ribbon.gateway.channel.CheckinResult.NotEligible ->
                            CheckinStatus(active = false, todayCheckedIn = false, atMs = now)
                        is com.ribbon.gateway.channel.CheckinResult.Failed -> CheckinStatus(
                            active = prev?.active ?: true,
                            todayCheckedIn = prev?.todayCheckedIn ?: false,
                            streakDays = prev?.streakDays ?: 0,
                            weekCheckinDays = prev?.weekCheckinDays ?: -1,
                            weekProgressTitle = prev?.weekProgressTitle ?: "",
                            atMs = now,
                            stale = true,
                        )
                        null -> CheckinStatus(
                            active = prev?.active ?: true,
                            todayCheckedIn = prev?.todayCheckedIn ?: false,
                            atMs = now,
                            stale = true,
                        )
                    }
                    cur.copy(checkinInfo = status)
                }
                onProgress(done.incrementAndGet(), accounts.size)
            }
        }

        // 最多 4 个号并发，同渠道相邻两个号错开 300ms 发出；被中断即停止提交
        val workers = java.util.concurrent.Executors.newFixedThreadPool(CHECKIN_WORKERS)
        val gate = java.util.concurrent.Semaphore(CHECKIN_WORKERS)
        var submitted = 0
        var lastProvider = ""
        try {
            for (acc in accounts) {
                if (!shouldContinue()) break
                // 单轮时间预算到点截断，剩余账号下一轮再跑
                if (TimeSource.millis() >= budgetDeadline) {
                    RLog.w("Checkin", "本轮签到到达时间预算，剩余 ${accounts.size - submitted} 个号留到下一轮")
                    break
                }
                if (acc.provider == lastProvider) {
                    if (runCatching { Thread.sleep(CHECKIN_STAGGER_MS) }.isFailure) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                lastProvider = acc.provider
                if (runCatching { gate.acquire() }.isFailure) {
                    Thread.currentThread().interrupt()
                    break
                }
                submitted++
                workers.execute {
                    try {
                        checkinOne(acc)
                    } finally {
                        gate.release()
                    }
                }
            }
        } finally {
            workers.shutdown()
            runCatching { workers.awaitTermination(15, java.util.concurrent.TimeUnit.MINUTES) }
        }

        return CheckinSummary(
            total = accounts.size,
            claimed = claimed.get(),
            already = already.get(),
            inactive = inactive.get(),
            failed = failed.get(),
            gainedCredits = gained.get(),
            claimedKeys = claimedKeys.toList(),
        )
    }

    companion object {
        private const val KEY = "account_store"

        /** 唤醒续期同号最小重试间隔：10 分钟。 */
        private const val WAKE_RENEW_COOLDOWN_MS = 10 * 60 * 1000L

        /** 续期逐号间隔，避免同渠道瞬时连发。 */
        private const val RENEW_INTERVAL_MS = 300L

        /** 签到状态新鲜度：6 小时内不重复只读查询。 */
        private const val CHECKIN_STATUS_FRESH_MS = 6 * 3600_000L

        /** 批量签到并发数。 */
        private const val CHECKIN_WORKERS = 4

        /** 同渠道相邻两个号的发出间隔，避免连打触发上游限流。 */
        private const val CHECKIN_STAGGER_MS = 300L

        /** 批量签到单轮时间预算：8 分钟，到点截断剩余账号下轮继续。 */
        private const val CHECKIN_ROUND_BUDGET_MS = 8 * 60 * 1000L

        // ── 选号策略 ────────────────────────────────────────────────
        const val STRATEGY_STICKY_UNTIL_UNAVAILABLE = "sticky_until_unavailable"
        const val STRATEGY_USAGE = "usage"
        const val STRATEGY_ROTATE = "rotate"

        /** 遗留策略名，行为等同 [STRATEGY_USAGE]，界面选不到。 */
        const val STRATEGY_SMART = "smart"
        const val STRATEGY_ORDER = "order"
        const val STRATEGY_PACE = "pace"

        val STRATEGIES = listOf(
            STRATEGY_STICKY_UNTIL_UNAVAILABLE,
            STRATEGY_USAGE,
            STRATEGY_ROTATE,
        )

        /** 归一化策略名；遗留值 smart/order/pace 映射到额度优先。 */
        fun normalizeStrategyId(id: String): String = when (id) {
            STRATEGY_STICKY_UNTIL_UNAVAILABLE -> STRATEGY_STICKY_UNTIL_UNAVAILABLE
            STRATEGY_ROTATE -> STRATEGY_ROTATE
            STRATEGY_USAGE -> STRATEGY_USAGE
            STRATEGY_SMART, STRATEGY_ORDER, STRATEGY_PACE -> STRATEGY_USAGE
            else -> STRATEGY_STICKY_UNTIL_UNAVAILABLE
        }

        fun strategyLabel(id: String): String = when (normalizeStrategyId(id)) {
            STRATEGY_STICKY_UNTIL_UNAVAILABLE -> "稳定优先"
            STRATEGY_USAGE -> "额度优先"
            STRATEGY_ROTATE -> "轮询"
            else -> id
        }

        fun strategyHint(id: String): String = when (normalizeStrategyId(id)) {
            STRATEGY_STICKY_UNTIL_UNAVAILABLE -> "同一会话固定一个号，只有它失效才换"
            STRATEGY_USAGE -> "余额最多的先用"
            STRATEGY_ROTATE -> "每个请求换一个号，把负载摊平"
            else -> ""
        }

        @Volatile private var instance: AccountStore? = null

        fun get(ctx: Context): AccountStore {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val app = ctx.applicationContext as? com.ribbon.gateway.RibbonApp
                    ?: run {
                        RLog.e("AccountStore", "无法获取 RibbonApp 实例")
                        throw IllegalStateException("RibbonApp 未初始化")
                    }
                val store = AccountStore(app.pool)
                store.appContext = app
                instance = store
                return store
            }
        }

        /** 测试或手动重置时清除实例。 */
        fun reset() {
            instance = null
        }
    }
}
