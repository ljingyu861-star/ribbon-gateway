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
    private val creditsLocks =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()

    private fun creditsLock(
        provider: String,
        uid: String,
    ): java.util.concurrent.locks.ReentrantLock =
        creditsLocks.computeIfAbsent("$provider/$uid") { java.util.concurrent.locks.ReentrantLock() }

    /** 同步刷新单个账号额度，调用方须不在主线程。null = 失败。 */
    fun refreshCreditsBlocking(acc: Account, silent: Boolean = false): Credits? =
        kotlinx.coroutines.runBlocking { refreshCreditsSuspend(acc, silent) }

    /**
     * 额度刷新的挂起实现（单账号与批量任务共用的唯一实现）：同号串行、结果写回、
     * 顺带查一次只读签到状态。语义与原阻塞版一致，区别只是网络调用可被协程取消/超时打断。
     */
    suspend fun refreshCreditsSuspend(acc: Account, silent: Boolean = false): Credits? {
        val lock = creditsLock(acc.provider, acc.uid)
        lock.lock()
        try {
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
                return null
            }
            val result = try {
                ch.credits(acc)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 渠道实现抛异常：网络/解析问题，不能当凭据失效
                com.ribbon.gateway.channel.CreditsResult.Failed(
                    com.ribbon.gateway.channel.ErrorKind.Unknown,
                    e.message ?: e.javaClass.simpleName,
                )
            }
            // 凭据失效的判定与对话路径同一套规则（CreditsHealth）：
            // 401 能续期就先续期（走 renewOne，与手动/自动续期同一个实现），续期成功不标；
            // 不能续期或续期失败才标失效。403 等一律不标。
            // 用池内最新状态判 canRenew：传入的 acc 是快照，期间用户可能已解除失效
            val accNow = pool.get(acc.provider, acc.uid) ?: acc
            when (val d = CreditsHealth.decide(result, canRenew = renewEligible(accNow))) {
                CreditsHealth.Decision.None -> Unit
                CreditsHealth.Decision.TryRenew -> {
                    val renewed = runCatching { renewOne(acc) }.getOrNull()
                    if (renewed == null) {
                        pool.update(acc.provider, acc.uid) {
                            it.copy(
                                authInvalid = true,
                                lastErrorKind = "AuthInvalid",
                                lastErrorMsg = CreditsHealth.reasonOf(result) + "（续期未成功）",
                            )
                        }
                    }
                    // 续期成功：用新凭据再查一次，这次的结果才可信
                    val retry = renewed?.let { ch.credits(it) } ?: result
                    val info2 = retry.creditsOrNull()
                    writeCreditResult(acc, info2, reportError = !silent)
                    refreshCheckinStatusIfSupported(acc)
                    return info2
                }
                is CreditsHealth.Decision.MarkDead -> pool.update(acc.provider, acc.uid) {
                    it.copy(
                        authInvalid = true,
                        lastErrorKind = "AuthInvalid",
                        lastErrorMsg = d.reason,
                    )
                }
            }
            val info = result.creditsOrNull()
            writeCreditResult(acc, info, reportError = !silent)
            refreshCheckinStatusIfSupported(acc)
            return info
        } finally {
            lock.unlock()
        }
    }

    /** 额度刷新顺带查一次只读签到状态；同日 6 小时内查过且非 stale 就跳过。 */
    private suspend fun refreshCheckinStatusIfSupported(acc: Account) {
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
        val status: com.ribbon.gateway.store.CheckinStatus = try {
            cred.checkinStatus(acc)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return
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

    /** 启用/停用单个账号。 */
    fun setOneEnabled(provider: String, uid: String, enabled: Boolean) {
        pool.update(provider, uid) { if (it.enabled == enabled) it else it.copy(enabled = enabled) }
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

    /**
     * 单账号续期（手动与自动的唯一实现）：成功写回池子并返回；
     * 失败抛 [com.ribbon.gateway.channel.RefreshFailure] 供调用方定重试策略。
     * 成功与失败都落续期日志（AutoTaskPrefs.recordRenew）。
     */
    /**
     * 单账号续期（手动、自动调度、对话路径 401 的唯一实现）。
     *
     * @param force 跳过「凭据已失效就不续期」的检查。对话路径遇到 401 时传 true：
     *   账号可能刚被并发请求标成 authInvalid，但 refresh_token 其实还能换新票。
     *   返回 null 的情况：账号已移除、渠道不支持续期、没有可用凭据、**上游表示不需要续期**。
     */
    suspend fun renewOne(acc: Account, force: Boolean = false): Account? {
        val lock = RenewLocks.of(acc.provider, acc.uid)
        lock.lock()
        try {
            // 等锁期间可能已有另一轮换票；以池内最新账号为准
            val latest = pool.get(acc.provider, acc.uid) ?: return null
            return renewOneLocked(latest, force)
        } finally {
            lock.unlock()
        }
    }

    /** 续期本体；调用方已持有该账号互斥锁。 */
    private suspend fun renewOneLocked(acc: Account, force: Boolean = false): Account? {
        if (!renewEligible(acc)) {
            // force：跳过「已标失效」检查，但停用的账号仍然不续
            val forced = force && acc.enabled &&
                (acc.refreshToken.isNotEmpty() || acc.accessToken.isNotEmpty()) && supportsRefresh(acc)
            if (!forced) return null
        }
        val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
            as? com.ribbon.gateway.channel.CredentialChannel ?: return null
        val renewed = try {
            // 一次性票在上游已消费、本地还没写回时被取消会丢票；这段不可取消
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { ch.refresh(acc) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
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
            // 渠道返回 null = 不需要续期（不是失败）：不记错误、不写续期日志，
            // 否则「只有 access_token 没 refresh_token」的账号会被调度器无限重试并刷爆日志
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
    suspend fun fetchAndCacheModels(acc: Account): List<String> {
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

    /** 手动与闹钟签到共用的每账号互斥锁。 */
    private val checkinLocks =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()

    private fun checkinLock(
        provider: String,
        uid: String,
    ): java.util.concurrent.locks.ReentrantLock =
        checkinLocks.computeIfAbsent("$provider/$uid") { java.util.concurrent.locks.ReentrantLock() }

    /**
     * 单账号签到（批量任务与闹钟共用的唯一实现）：
     * 按账号加锁，锁内按当日缓存复查避免重复领取；结果写回池子并落渠道错误。
     *
     * 返回渠道结果：缓存判定今天已签 → AlreadyClaimed；渠道不支持 → NotEligible；
     * 渠道没返回结果 → null（调用方按失败计）。
     */
    suspend fun checkinOneSuspend(
        acc: Account,
        today: String = com.ribbon.gateway.data.DayKey.today(),
    ): CheckinResult? {
        val lock = checkinLock(acc.provider, acc.uid)
        lock.lock()
        try {
            val latestCi = pool.get(acc.provider, acc.uid)?.checkinInfo
            if (latestCi != null && latestCi.todayCheckedIn && !latestCi.stale &&
                com.ribbon.gateway.data.DayKey.of(latestCi.atMs) == today
            ) return CheckinResult.AlreadyClaimed

            val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                as? com.ribbon.gateway.channel.CredentialChannel
                ?: return CheckinResult.NotEligible("渠道不支持签到")

            // 用池里最新的账号发请求：批次启动时的快照可能已过期（续期刚换过票）
            val accNow = pool.get(acc.provider, acc.uid) ?: acc
            val now = TimeSource.millis()
            // 异常转 Failed 保留原因，避免静默吞掉后界面只显示失败数看不到缘由
            val result: CheckinResult? = try {
                ch.checkin(accNow)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                CheckinResult.Failed(e.message ?: e.javaClass.simpleName)
            }
            if (result is CheckinResult.Failed) {
                com.ribbon.gateway.channel.ChannelErrors.reportFor(
                    acc.provider, acc.uid,
                    com.ribbon.gateway.channel.ChannelErrors.CHECKIN,
                    result.message,
                )
                // 渠道的 checkin() 对 401 只回 Failed，分不出「凭据失效」和「上游抽风」。
                // 失败后顺带查一次额度：额度路径有完整的 401→续期→标失效链路，
                // 真失效的账号会被标 authInvalid 进问题账号页，不再每轮重试。
                val probe = CheckinHealthRule.Outcome.FAILED
                if (CheckinHealthRule.shouldProbe(
                        probe, creditsCheckedAtMs = accNow.creditsCheckedAtMs, nowMs = now,
                    )
                ) {
                    runCatching { refreshCreditsSuspend(accNow, silent = true) }
                }
            } else {
                com.ribbon.gateway.channel.ChannelErrors.clearFor(
                    acc.provider, acc.uid,
                    com.ribbon.gateway.channel.ChannelErrors.CHECKIN,
                )
            }
            // 原子写回：失败保留池内最新状态只标 stale（界面显示「已签 · 待确认」）
            pool.update(acc.provider, acc.uid) { cur ->
                val prev = cur.checkinInfo
                val status = when (result) {
                    is CheckinResult.Claimed ->
                        CheckinStatus(active = true, todayCheckedIn = true, atMs = now)
                    CheckinResult.AlreadyClaimed ->
                        CheckinStatus(active = true, todayCheckedIn = true, atMs = now)
                    is CheckinResult.NotEligible ->
                        CheckinStatus(active = false, todayCheckedIn = false, atMs = now)
                    is CheckinResult.Failed -> CheckinStatus(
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
            return result
        } finally {
            lock.unlock()
        }
    }

    /**
     * 批量签到的同步实现（闹钟自动签到用），调用方须不在主线程。
     * 只跑声明了每日签到能力的渠道；skipCheckedInToday = true 时跳过今天已签过的账号。
     * 每渠道串行、渠道之间并发；同渠道相邻两次请求的间隔统一由 BatchThrottle 控制。
     * 单轮时间预算 8 分钟：到点截断，剩余账号留到下一轮（它们的缓存状态未变，下轮会再进来）。
     */
    fun checkinAllBlocking(
        provider: String? = null,
        skipCheckedInToday: Boolean = false,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): CheckinSummary {
        val budgetDeadline = TimeSource.millis() + CHECKIN_ROUND_BUDGET_MS
        val today = com.ribbon.gateway.data.DayKey.today()
        val accounts = (if (provider != null) pool.byProvider(provider) else pool.all())
            .filter { acc ->
                // 问题账号不参与批量签到（统一走 isProblemAccount）
                if (com.ribbon.gateway.store.isProblemAccount(acc)) return@filter false
                if (!acc.enabled || acc.authInvalid) return@filter false
                val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                if (ch == null ||
                    !com.ribbon.gateway.channel.capabilitiesOf(ch).supportsCheckin
                ) return@filter false
                // 自动签到（skipCheckedInToday）：今天已签 / 已确认未开通 / 已失败过的都跳过，
                // 明天重新尝试。原来只跳过「已签」，未开通和失败的账号一天被重查 96 轮。
                if (skipCheckedInToday &&
                    AutoCheckinSkip.shouldSkipAuto(acc.checkinInfo, today)
                ) return@filter false
                true
            }
        val claimed = java.util.concurrent.atomic.AtomicInteger(0)
        val already = java.util.concurrent.atomic.AtomicInteger(0)
        val inactive = java.util.concurrent.atomic.AtomicInteger(0)
        val failed = java.util.concurrent.atomic.AtomicInteger(0)
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val claimedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val gained = java.util.concurrent.atomic.AtomicReference(0.0)

        // 单个账号的签到：请求节奏交给共用节流器，结果只做计数
        fun checkinOne(acc: Account) {
            // 闸门被上一个号的孤儿请求占用：这个号没发请求，记失败继续下一个，
            // 不能让异常穿出去中断整个渠道的循环
            val result = try {
                kotlinx.coroutines.runBlocking {
                    com.ribbon.gateway.core.BatchThrottle.run(acc.provider) {
                        checkinOneSuspend(acc, today)
                    }
                }
            } catch (e: com.ribbon.gateway.core.BatchThrottle.GateBusy) {
                RLog.w("AutoCheckin", "${acc.provider} 闸门占用，跳过 ${acc.uid.take(8)}")
                null
            }
            when (result) {
                is CheckinResult.Claimed -> {
                    claimed.incrementAndGet()
                    gained.updateAndGet { it + result.credit }
                    claimedKeys.add(acc.provider + "/" + acc.uid)
                }
                CheckinResult.AlreadyClaimed -> already.incrementAndGet()
                is CheckinResult.NotEligible -> inactive.incrementAndGet()
                is CheckinResult.Failed -> failed.incrementAndGet()
                null -> failed.incrementAndGet()
            }
            onProgress(done.incrementAndGet(), accounts.size)
        }

        // 每渠道一个线程串行跑，渠道之间并发；单轮时间预算到点截断，剩余账号下一轮再跑
        val groups = accounts.groupBy { it.provider }.values.toList()
        val workers = java.util.concurrent.Executors.newFixedThreadPool(
            minOf(CHECKIN_WORKERS, groups.size.coerceAtLeast(1))
        )
        val budgetHit = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            for (list in groups) {
                workers.execute {
                    for (acc in list) {
                        if (budgetHit.get()) break
                        if (TimeSource.millis() >= budgetDeadline) {
                            budgetHit.set(true)
                            RLog.w("Checkin", "本轮签到到达时间预算，剩余账号留到下一轮")
                            break
                        }
                        checkinOne(acc)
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

        /** 批量签到的跨渠道并发数（同渠道内由 BatchThrottle 串行）。 */
        private const val CHECKIN_WORKERS = 4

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
