package com.ribbon.gateway.store

import android.content.Context
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.core.TaskOutcome
import com.ribbon.gateway.core.TaskRunner
import com.ribbon.gateway.core.checkinTaskOutcome
import com.ribbon.gateway.data.DayKey
import com.ribbon.gateway.ui.screen.channels.creditsSortKey
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 批量任务入口：批量签到、渠道页刷新额度、控制台刷新额度三条路径都从这里起任务。
 *
 * - 任务跑在**应用级作用域**上（[TaskRunner] → appScope），页面只订阅进度，切页不中断。
 * - 请求节奏统一交给 [com.ribbon.gateway.core.BatchThrottle]：同渠道串行 + 最小间隔。
 * - 单账号状态逐个落盘（TaskStore）：进程被杀后未完成的账号在下次启动落成「执行中断」，
 *   下一轮会重新进来，不静默丢号。
 * - 单账号动作带硬超时（[TaskRunner.ACCOUNT_TIMEOUT_MS]），一个号卡住不拖住整批。
 */
object BatchJobs {

    const val KIND_CHECKIN = "checkin"
    const val KIND_CREDITS = "credits"

    /** 单个批次的签到结果累加器（页面拿它出汇总文案）。 */
    private class Tally(val total: Int) {
        val claimed = AtomicInteger(0)
        val already = AtomicInteger(0)
        val inactive = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val gained = AtomicReference(0.0)
        val claimedKeys = ConcurrentHashMap.newKeySet<String>()
    }

    private const val MAX_TALLIES = 16

    /** runId → 累加器；只留最近若干批，防内存涨。 */
    private val tallies = Collections.synchronizedMap(LinkedHashMap<String, Tally>())

    /**
     * 启动批量签到：每渠道一个批次。已在跑的渠道直接复用其批次。
     * [provider] 为 null 时跑全部渠道；[skipCheckedInToday] 跳过今天已确认签过的号。
     * 返回各渠道的 runId（页面据此订阅进度）。
     */
    fun startCheckin(
        context: Context,
        store: AccountStore,
        provider: String? = null,
        skipCheckedInToday: Boolean = false,
    ): List<String> {
        val today = DayKey.today()
        val targets = store.snapshot().filter { acc ->
            if (provider != null && acc.provider != provider) return@filter false
            if (!acc.enabled || acc.authInvalid) return@filter false
            // 问题账号（凭据失效 / 风控中 / 凭据已过期且无法续期）不参与批量任务，
            // 它们在新页面里等人工处理
            if (com.ribbon.gateway.ui.screen.channels.isProblemAccount(acc)) return@filter false
            val ch = ChannelRegistry.byId(acc.provider) ?: return@filter false
            if (!com.ribbon.gateway.channel.capabilitiesOf(ch).supportsCheckin) return@filter false
            if (skipCheckedInToday) {
                val ci = acc.checkinInfo
                // stale = 上次结果未确认，不能当已签跳过，否则漏号
                if (ci != null && ci.todayCheckedIn && !ci.stale && DayKey.of(ci.atMs) == today) {
                    return@filter false
                }
            }
            true
        }
        return targets.groupBy { it.provider }.mapNotNull { (prov, list) ->
            val existing = TaskRunner.activeRun(context, prov, KIND_CHECKIN)
            if (existing != null) return@mapNotNull existing.runId
            val tally = Tally(list.size)
            val runId = runCatching {
                TaskRunner.start(context, prov, KIND_CHECKIN, list) { acc ->
                    val result = store.checkinOneSuspend(acc, today)
                    record(tally, acc, result)
                    checkinTaskOutcome(result)
                }
            }.getOrNull() ?: return@mapNotNull null
            remember(runId, tally)
            runId
        }
    }

    /**
     * 启动批量额度刷新：每渠道一个批次，渠道内按积分从高到低。
     * 已在跑的渠道直接复用其批次。返回各渠道的 runId。
     */
    fun startCredits(
        context: Context,
        store: AccountStore,
        provider: String? = null,
    ): List<String> {
        val targets = store.snapshot()
            .filter { a ->
                (provider == null || a.provider == provider) && a.enabled &&
                    ChannelRegistry.of(a)?.supportsCredits != false &&
                    // 问题账号不参与批量刷新（统一走 isProblemAccount）
                    !com.ribbon.gateway.ui.screen.channels.isProblemAccount(a)
            }
            .sortedByDescending { creditsSortKey(it) }
        return targets.groupBy { it.provider }.mapNotNull { (prov, list) ->
            val existing = TaskRunner.activeRun(context, prov, KIND_CREDITS)
            if (existing != null) return@mapNotNull existing.runId
            runCatching {
                TaskRunner.start(context, prov, KIND_CREDITS, list) { acc ->
                    val info = store.refreshCreditsSuspend(acc)
                    if (info != null) TaskOutcome.Success("已刷新")
                    else TaskOutcome.Failed("额度查询未返回数据")
                }
            }.getOrNull()
        }
    }

    /** 某批次的签到汇总；进程重启后累加器已丢，返回 null（界面回退到逐账号状态）。 */
    fun checkinSummary(runId: String): AccountStore.CheckinSummary? {
        val t = tallies[runId] ?: return null
        return AccountStore.CheckinSummary(
            total = t.total,
            claimed = t.claimed.get(),
            already = t.already.get(),
            inactive = t.inactive.get(),
            failed = t.failed.get(),
            gainedCredits = t.gained.get(),
            claimedKeys = t.claimedKeys.toList(),
        )
    }

    private fun record(tally: Tally, acc: Account, result: CheckinResult?) {
        when (result) {
            is CheckinResult.Claimed -> {
                tally.claimed.incrementAndGet()
                tally.gained.updateAndGet { it + result.credit }
                tally.claimedKeys.add(acc.provider + "/" + acc.uid)
            }
            CheckinResult.AlreadyClaimed -> tally.already.incrementAndGet()
            is CheckinResult.NotEligible -> tally.inactive.incrementAndGet()
            is CheckinResult.Failed -> tally.failed.incrementAndGet()
            null -> tally.failed.incrementAndGet()
        }
    }

    private fun remember(runId: String, tally: Tally) {
        tallies[runId] = tally
        synchronized(tallies) {
            while (tallies.size > MAX_TALLIES) {
                val oldest = tallies.keys.firstOrNull() ?: break
                tallies.remove(oldest)
            }
        }
    }
}
