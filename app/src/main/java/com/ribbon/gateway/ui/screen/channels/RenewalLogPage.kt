package com.ribbon.gateway.ui.screen.channels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.data.AutoTaskPrefs
import com.ribbon.gateway.data.KeepAlivePrefs
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.RefreshCapability

@Stable
class RenewalLogPage(
    val channelId: String,
    private val onBack: () -> Unit,
) : WbPage {

    override val title: String
        get() = "续期设置 · " + ChannelRegistry.labelOf(channelId)

    @Composable
    override fun Content() = RenewalLogScreen(channelId, onBack)
}

private fun jwtIatMs(token: String): Long {
    if (token.isEmpty()) return 0L
    return try {
        val parts = token.split(".")
        if (parts.size < 2) return 0L
        val p = parts[1]
        val padded = p + "=".repeat((4 - p.length % 4) % 4)
        val json = String(android.util.Base64.decode(padded,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP))
        val sec = org.json.JSONObject(json).optLong("iat", 0L)
        if (sec > 0) sec * 1000 else 0L
    } catch (e: Exception) { 0L }
}

private fun lifespanSummary(
    list: List<com.ribbon.gateway.store.Account>,
    now: Long,
): String {
    val spans = list.mapNotNull { a ->
        val exp = a.expiresAtMs
        if (exp <= 0) return@mapNotNull null
        val issued = a.issuedAtMs.takeIf { it > 0 && it < exp }
            ?: jwtIatMs(a.accessToken).takeIf { it > 0 && it < exp }
        if (issued == null) null else (exp - issued).takeIf { it > 0L }
    }
    if (spans.isEmpty()) return "凭据寿命：" + list.size + " 个号 · 上游不告知"
    fun f(ms: Long): String {
        val min = ms / 60_000L
        return when {
            min < 60 -> "$min 分钟"
            min % 60L == 0L && min < 1440 -> "${min / 60} 小时"
            min < 1440 -> "${min / 60} 小时 ${min % 60} 分"
            min % 1440L == 0L -> "${min / 1440} 天"
            else -> "${min / 1440} 天 ${(min % 1440) / 60} 小时"
        }
    }
    val lo = spans.min()
    val hi = spans.max()
    val head = "凭据寿命：" + list.size + " 个号 · "
    return if (lo == hi) head + f(lo) else head + f(lo) + " 到 " + f(hi)
}

private fun earliestSummary(
    list: List<com.ribbon.gateway.store.Account>,
    now: Long,
    fmtLeft: (Long?) -> String,
    fmtAbs: (Long?) -> String,
): String {
    val soon = list.mapNotNull { a -> a.expiresAtMs.takeIf { it > 0 } }.minOrNull()
        ?: return "最早到期：未记录"
    return "最早到期：" + fmtLeft(soon) + " · " + fmtAbs(soon)
}

/** 续期票（refresh token）到期摘要：取该渠道 refreshExpiresAtMs>0 的最早一个；全 0 显示上游不告知。 */
private fun refreshTicketSummary(
    list: List<com.ribbon.gateway.store.Account>,
    now: Long,
    fmtLeft: (Long?) -> String,
    fmtAbs: (Long?) -> String,
): String {
    val soon = list.mapNotNull { a -> a.refreshExpiresAtMs.takeIf { it > 0 } }.minOrNull()
        ?: return "续期票到期：上游不告知"
    if (soon <= now) return "续期票到期：已过期，需重新登录 · " + fmtAbs(soon)
    return "续期票到期：" + fmtLeft(soon) + " · " + fmtAbs(soon)
}

private fun nextRenewSummary(
    list: List<com.ribbon.gateway.store.Account>,
    now: Long,
    policy: com.ribbon.gateway.channel.RefreshCapability,
    lastBatch: com.ribbon.gateway.data.RenewBatch,
    wakeOn: Boolean,
): String {
    if (list.isEmpty()) return "下次续期：无账号"
    // 失败文案与续期调度口径对齐：只有 TokenExpired 才标 authInvalid 需重登，
    // 网络/5xx 失败调度器会按退避自动重试——不能因为「全部失败」就让用户去重登几十个号。
    if (lastBatch.anyFailed) {
        // 单号渠道用单号句式
        if (lastBatch.total <= 1) return "下次续期：上次续期未成功，到点会再试(已标失效需重新登录)"
        return if (lastBatch.allFailed) {
            "下次续期：上次 " + lastBatch.total + " 个号全部未成功，到点会再试(已标失效需重新登录)"
        } else {
            "下次续期：上次 " + lastBatch.total + " 个号里 " + lastBatch.failed +
                " 个未成功，到点会再试"
        }
    }
    // 与调度器共用 triggerAt：签发时间缺失时回退 JWT iat，保证展示与实际触发一致
    val at = list.mapNotNull { a ->
        val exp = a.expiresAtMs
        if (exp <= 0) return@mapNotNull null
        val issued = a.issuedAtMs.takeIf { it > 0 && it < exp }
            ?: jwtIatMs(a.accessToken).takeIf { it > 0 && it < exp } ?: 0L
        com.ribbon.gateway.core.RefreshScheduler.triggerAt(
            policy, exp, issued, a.refreshExpiresAtMs, now
        ).takeIf { it > now }
    }.sorted()
    if (at.isEmpty()) return "下次续期：全部已到续期点，等下一轮定时续期"
    val inMin = (at.first() - now) / 60_000L
    val rest = at.size - 1
    // wake 开关只决定闹钟这条入口是否存在，不改变定时器的触发时点
    val tail = if (policy.mode == com.ribbon.gateway.channel.RefreshCapability.RefreshMode.FIXED) {
        if (wakeOn) " · 定时器到点续，闹钟唤醒也会补续" else " · 定时器到点续"
    } else ""
    val head = if (rest <= 0) "下次续期：最近一个号约 " + fmtSpan(inMin) + " 后"
    else "下次续期：最近一个号约 " + fmtSpan(inMin) + " 后，另有 " + rest + " 个随后"
    return head + tail
}

private fun fmtSpan(minutes: Long): String = when {
    minutes < 60L -> minutes.toString() + " 分钟"
    minutes % 60L == 0L -> (minutes / 60).toString() + " 小时"
    else -> (minutes / 60).toString() + " 小时 " + (minutes % 60) + " 分"
}

/**
 * 最近一批续期的结果统计（数据源 AutoTaskPrefs.renewLog，新条目在最前）。
 * 按整批判定而非首行；批边界见 [com.ribbon.gateway.data.renewBatchOf]。
 * 日志为空返回未失败（还没跑过）。
 */
private fun lastRenewBatch(lines: List<String>): com.ribbon.gateway.data.RenewBatch =
    com.ribbon.gateway.data.renewBatchOf(lines)

private fun renewStrategyText(
    policy: com.ribbon.gateway.channel.RefreshCapability,
): String {
    if (!policy.supported) return "上游不支持续期，到期只能重新登录"
    if (policy.mode == com.ribbon.gateway.channel.RefreshCapability.RefreshMode.FIXED) {
        // FIXED：续期只换票不延长有效期；提前量按寿命一成（下限30min/上限6h）
        return "固定到期点 · 续期只换票、不延长有效期，到点仍需重新登录。" +
            "到期前按寿命一成提前续，最少 30 分钟、最多 6 小时；闹钟唤醒按此提前量，App 内定时器到点也续"
    }
    // ROLLING：换发新票并带新到期时间
    return "滚动续期 · 续期后到期时间顺延。凭据用掉 " + policy.renewAtPercent + "% 寿命时自动续期"
}

@Composable
internal fun RenewalLogScreen(channelId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val channel = remember(channelId) { ChannelRegistry.byId(channelId) }
    val policy = remember(channelId) {
        channel?.refreshPolicy()
            ?: com.ribbon.gateway.channel.RefreshCapability(supported = false)
    }
    val supportsRefresh = policy.supported
    val store = remember(appContext) { AccountStore.get(appContext) }
    val scope = rememberCoroutineScope()

    var logState by remember(channelId) { mutableStateOf("" to 0L) }
    var refreshTick by remember(channelId) { mutableIntStateOf(0) }
    LaunchedEffect(channelId, refreshTick) {
        logState = withContext(Dispatchers.IO) {
            AutoTaskPrefs.renewLog(appContext, channelId) to
                AutoTaskPrefs.lastRenewAt(appContext, channelId)
        }
    }
    val logText = logState.first
    val logLines = remember(logText) { logText.split('\n').filter { it.isNotBlank() } }

    val channelAccounts = remember(channelId, refreshTick) {
        store.snapshot().filter { it.provider == channelId }
    }
    val accountCount = channelAccounts.size
    // 时间随 tick 走：停留在页面时「多久后过期」不能冻结在进页那一刻
    val nowMs = rememberNow(active = true)
    val renewPercent = if (policy.supported) policy.renewAtPercent else 0
    fun fmtLeft(ts: Long?): String {
        if (ts == null || ts <= 0) return "未记录"
        val d = ts - nowMs
        if (d <= 0) return "已过期"
        val m = d / 60_000
        return when {
            m < 60 -> "${m} 分钟后"
            m < 60 * 24 -> "${m / 60} 小时 ${m % 60} 分后"
            else -> "${m / (60 * 24)} 天 ${(m % (60 * 24)) / 60} 小时 ${m % 60} 分后"
        }
    }
    fun fmtAbs(ts: Long?): String {
        if (ts == null || ts <= 0) return "—"
        return java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
            .format(java.util.Date(ts))
    }
    // 整轮唤醒是否真的跑过：ReviveAlarm 每次触发写 lastTickAt，0 = 从未唤醒。
    // 跟 logText 一起刷新：手动/自动续期后重新读，不另起轮询。
    val lastTickAt = remember(logText, refreshTick) { AutoTaskPrefs.lastTickAt(appContext) }
    val lastTickText = if (lastTickAt <= 0L) "尚未唤醒过"
    else "上次唤醒：" + fmtAbs(lastTickAt)

    var alarmOn by remember(channelId) {
        mutableStateOf(KeepAlivePrefs.isChannelReviveOn(appContext, channelId))
    }
    var wakeRenewOn by remember(channelId) {
        mutableStateOf(KeepAlivePrefs.channelWakeRenewOn(appContext, channelId))
    }
    var clearLogConfirm by remember { mutableStateOf(false) }
    // 立刻续期进行中态：防连点，按钮文案与 enabled 都读它。
    var renewing by remember(channelId) { mutableStateOf(false) }

    LaunchedEffect(channelId, renewing) {
        if (!renewing) return@LaunchedEffect
        while (true) {
            logState = withContext(Dispatchers.IO) {
                AutoTaskPrefs.renewLog(appContext, channelId) to
                    AutoTaskPrefs.lastRenewAt(appContext, channelId)
            }
            refreshTick++
            delay(700)
        }
    }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    com.ribbon.gateway.ui.core.WbGlassScrollEffects(scrolling = listState.isScrollInProgress) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = WbTheme.dimens.pageMargin,
            end = WbTheme.dimens.pageMargin,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "header") {
            Column {
                Spacer(Modifier.height(ChSpace.topInset))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChIconButton(Icons.AutoMirrored.Filled.ArrowBack, "返回", onBack)
                    ChText(
                        text = "返回",
                        style = WbTheme.type.label,
                        color = WbTheme.colors.textSecondary,
                    )
                }
                ChText(
                    text = "续期设置",
                    style = WbTheme.type.heading,
                    weight = FontWeight.SemiBold,
                )
                ChText(
                    text = ChannelRegistry.labelOf(channelId) + " · " + accountCount + " 个账号",
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                )
                Spacer(Modifier.height(WbTheme.dimens.md))
            }
        }

        item(key = "renewal_settings") {
            ChCard {
                if (!supportsRefresh) {
                    val chName = ChannelRegistry.labelOf(channelId)
                    ChRow(
                        title = "此渠道不支持续期",
                        subtitle = chName + " 的凭据到期后只能重新登录",
                    )
                    ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                    ChText(
                        text = lifespanSummary(channelAccounts, nowMs),
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                    )
                    ChText(
                        text = earliestSummary(channelAccounts, nowMs, ::fmtLeft, ::fmtAbs),
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                    )
                    ChText(
                        text = refreshTicketSummary(channelAccounts, nowMs, ::fmtLeft, ::fmtAbs),
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                    )
                    ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                    ChText(
                        text = "该渠道上游已不再支持续期，凭据到期后重新登录即可。",
                        style = WbTheme.type.micro,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 3,
                    )
                } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChText(
                        text = ChannelRegistry.labelOf(channelId),
                        style = WbTheme.type.body,
                        weight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    ChSwitch(
                        checked = alarmOn,
                        label = "自动续期",
                        onCheckedChange = { on ->
                            val prev = alarmOn
                            alarmOn = on
                            KeepAlivePrefs.setChannelRevive(appContext, channelId, on)
                            // 开：把本渠道账号挂上调度器；关：摘掉本渠道的定时器
                            val applied = runCatching {
                                val s = AccountStore.get(appContext)
                                if (on) {
                                    s.snapshot().filter { it.provider == channelId }
                                        .forEach { s.armAutoRenew(it, queryCredits = false) }
                                } else {
                                    s.disarmChannel(channelId)
                                }
                            }.isSuccess
                            if (!applied) {
                                // 排程失败回滚偏好与 checked，不说成功
                                alarmOn = prev
                                KeepAlivePrefs.setChannelRevive(appContext, channelId, prev)
                                chToast(appContext, "自动续期排程失败，已恢复原状")
                            } else {
                                chToast(
                                    appContext,
                                    if (on) "已开启本渠道自动续期"
                                    else "已关闭本渠道自动续期",
                                )
                            }
                            refreshTick++
                        },
                    )
                }
                ChText(
                    text = renewStrategyText(policy),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                    maxLines = 3,
                )
                Spacer(Modifier.height(WbTheme.dimens.sm))
                // 三项摘要纵向分格，行间细线
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                ChText(
                    text = lifespanSummary(channelAccounts, nowMs),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                )
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                ChText(
                    text = earliestSummary(channelAccounts, nowMs, ::fmtLeft, ::fmtAbs),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                )
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                ChText(
                    text = refreshTicketSummary(channelAccounts, nowMs, ::fmtLeft, ::fmtAbs),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                )
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                ChText(
                    text = nextRenewSummary(
                        channelAccounts, nowMs, policy, lastRenewBatch(logLines), wakeRenewOn
                    ),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                )
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                Spacer(Modifier.height(WbTheme.dimens.sm))
                // 立刻续期：仅可续期渠道显示。进行中态防连点，完成后 toast 报真实结果。
                ChPrimaryButton(
                    text = if (renewing) "续期中" else "立刻续期",
                    busy = renewing && !WbTheme.reduceMotion,
                    enabled = !renewing && accountCount > 0,
                    onClick = {
                        renewing = true
                        scope.launch {
                            // Blocking 版取准确成功数报 toast；已在 IO 协程里
                            val ok = withContext(Dispatchers.IO) {
                                runCatching { store.renewChannelNowBlocking(channelId) }
                                    .getOrDefault(0)
                            }
                            val finalLog = withContext(Dispatchers.IO) {
                                AutoTaskPrefs.renewLog(appContext, channelId)
                            }
                            val batch = lastRenewBatch(
                                finalLog.split('\n').filter { it.isNotBlank() },
                            )
                            renewing = false
                            refreshTick++
                            chToast(
                                appContext,
                                when {
                                    ok > 0 && batch.failed > 0 ->
                                        "续期成功 " + ok + " 个，失败 " + batch.failed + " 个"
                                    ok > 0 -> "已续期 " + ok + " 个号"
                                    else -> "续期未成功，详见下方记录"
                                },
                            )
                        }
                    },
                )
                if (renewing) {
                    Spacer(Modifier.height(WbTheme.dimens.sm))
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
                    ) {
                        com.ribbon.gateway.ui.core.components.WbStatusDot(
                            color = WbTheme.colors.accent,
                            active = !WbTheme.reduceMotion,
                        )
                        ChText(
                            text = "正在逐账号续期",
                            style = WbTheme.type.caption,
                            color = WbTheme.colors.textSecondary,
                        )
                    }
                    Spacer(Modifier.height(WbTheme.dimens.xs))
                    if (WbTheme.reduceMotion) {
                        ChDivider()
                    } else {
                        androidx.compose.material3.LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(WbTheme.dimens.xxs),
                            color = WbTheme.colors.accent,
                            trackColor = WbTheme.colors.accentSoft,
                        )
                    }
                }
                // anyExpiringSoon：本渠道有账号 1 小时内到期
                val anyExpiringSoon = channelAccounts.any { acc ->
                    val exp = acc.expiresAtMs
                    exp > 0 && exp - nowMs <= 60L * 60 * 1000
                }
                if (com.ribbon.gateway.data.KeepAlivePrefs.needsWakeRenew(
                        appContext, channelId, anyExpiringSoon
                    )
                ) {
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        ChText(
                            text = "后台唤醒续期",
                            style = WbTheme.type.label,
                            weight = FontWeight.Medium,
                        )
                        ChText(
                            text = if (wakeRenewOn)
                                "App 被划掉后，系统闹钟到点唤醒续期"
                            else "已关闭，App 不运行时凭据到期不会自动续",
                            style = WbTheme.type.micro,
                            color = WbTheme.colors.textTertiary,
                            maxLines = 2,
                        )
                        // 整轮唤醒是否真的跑过：没痕迹就如实说，别让人以为闹钟在工作
                        if (wakeRenewOn) ChText(
                            text = lastTickText,
                            style = WbTheme.type.micro,
                            color = WbTheme.colors.textTertiary,
                            maxLines = 1,
                        )
                    }
                    ChSwitch(
                        checked = wakeRenewOn,
                        label = "后台唤醒续期",
                        onCheckedChange = { on ->
                            wakeRenewOn = on
                            KeepAlivePrefs.setChannelWakeRenew(appContext, channelId, on)
                            // 开：排闹钟；关：重估，全都不需要时闹钟停链；失败恢复原设置
                            val scheduled = runCatching {
                                com.ribbon.gateway.ReviveAlarm.ensureScheduled(appContext)
                            }.onFailure {
                                android.util.Log.e(
                                    "WBGATEWAY", "续期日志：排唤醒失败", it)
                            }.getOrDefault(false)
                            if (!scheduled) {
                                wakeRenewOn = !on
                                KeepAlivePrefs.setChannelWakeRenew(appContext, channelId, !on)
                                chToast(appContext, "后台唤醒续期排程失败，已恢复原设置")
                            } else {
                                chToast(
                                    appContext,
                                    when {
                                        // 总闸关着时 ensureScheduled 只会 cancel 并回 true，不能报「已排程」
                                        on && !KeepAlivePrefs.getBool(
                                            appContext, KeepAlivePrefs.KEY_ALARM_TASK, false,
                                        ) -> "总开关未开，请先在设置页打开定时唤醒"
                                        on -> "已开启后台唤醒续期"
                                        else -> "已关闭后台唤醒续期"
                                    },
                                )
                            }
                        },
                    )
                }
                }
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                ChText(
                    text = "本页是续期唯一的开关。关掉后这个渠道不再自动续期，到期只能重新登录。",
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 3,
                )
                }
            }
        }


        item(key = "account_log") {
            ChCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        ChText(
                            text = "账号日志",
                            style = WbTheme.type.label,
                            weight = FontWeight.SemiBold,
                        )
                        ChText(
                            text = when {
                                logState.second > 0L -> "上次续期：" + java.text.SimpleDateFormat(
                                    "MM-dd HH:mm", java.util.Locale.US)
                                    .format(java.util.Date(logState.second))
                                else -> "还没有执行记录"
                            },
                            style = WbTheme.type.caption,
                            color = WbTheme.colors.textSecondary,
                        )
                    }
                    if (logText.isNotBlank()) {
                        ChTextButton("清空", tone = ChTone.NEUTRAL,
                            onClick = { clearLogConfirm = true })
                    }
                    ChTextButton("刷新", tone = ChTone.NEUTRAL, onClick = { refreshTick++ })
                }
                if (logText.isBlank()) {
                    ChText(
                        text = if (accountCount == 0) {
                            "这个渠道还没有账号。先登录或导入一个号，续期与自动任务才有对象。"
                        } else {
                            "还没有自动化记录。开启上面的自动续期，或到活动任务页点一次执行后，" +
                                "每轮的结果会按时间倒序显示在这里。"
                        },
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 4,
                    )
                } else {
                    ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                    val displayLines = logLines.take(LOG_SHOWN)
                    val logScrollState = rememberScrollState()
                    com.ribbon.gateway.ui.core.WbGlassScrollEffects(
                        scrolling = logScrollState.isScrollInProgress,
                    ) {
                    Column(
                        Modifier
                            .heightIn(max = WbTheme.dimens.logWindowMaxHeight)
                            .verticalScroll(logScrollState)
                    ) {
                        for (line in displayLines) {
                            ChText(
                                text = line,
                                style = WbTheme.type.micro,
                                color = WbTheme.colors.textSecondary,
                                maxLines = 2,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = WbTheme.dimens.xxs),
                            )
                        }
                    }
                    }
                    if (logLines.size > LOG_SHOWN) {
                        ChText(
                            text = "只显示最近 " + LOG_SHOWN + " 条，共 " + logLines.size +
                                " 条 · 窗口内可上下滑动",
                            style = WbTheme.type.micro,
                            color = WbTheme.colors.textTertiary,
                        )
                    }
                }
            }
        }

        item(key = "footer") {
            ChText(
                text = "日志最多保留 " + AutoTaskPrefs.LOG_KEEP + " 条，超出时最旧的自动丢弃。",
                modifier = Modifier.padding(top = WbTheme.dimens.sm),
                style = WbTheme.type.micro,
                color = WbTheme.colors.textTertiary,
                maxLines = 2,
            )
        }
    }
    }

    if (clearLogConfirm) {
        ChDialog(
            title = "清空本渠道续期日志",
            onDismiss = { clearLogConfirm = false },
            message = "将删除本渠道的全部续期与自动执行记录，当前 " + logLines.size + " 条，" +
                "包括各账号混在一起的历史，清空后无法恢复。\n\n" +
                "账号本身和续期、间隔设置都不受影响，之后的记录会重新开始记。",
            confirmText = "清空",
            onConfirm = {
                clearLogConfirm = false
                scope.launch {
                    withContext(Dispatchers.IO) {
                        AutoTaskPrefs.clearRenewLog(appContext, channelId)
                    }
                    logState = "" to 0L
                    chToast(appContext, "已清空本渠道续期日志")
                    refreshTick++
                }
            },
            discardText = "取消",
            onDiscard = { clearLogConfirm = false },
        )
    }

}


private const val LOG_SHOWN = 20

internal fun intervalLabel(minutes: Int): String = when {
    minutes < 60 -> minutes.toString() + " 分钟"
    minutes % 60 == 0 -> (minutes / 60).toString() + " 小时"
    else -> (minutes / 60).toString() + " 小时 " + (minutes % 60) + " 分"
}

@Composable
internal fun ChIntervalDialog(
    current: Int,
    autoOn: Boolean,
    onPick: (Int) -> Unit,
    onTurnOff: () -> Unit,
    onDismiss: () -> Unit,
    title: String = "定时执行间隔",
    message: String = "自动任务最多隔多久醒一次。间隔越短越及时，也越费电。\n\n" +
        "有明确时间的会按时间走，不会傻等：伙伴旅行按到达时间、签到和旅行上限按\n" +
        "次日零点。同一种无事可做的状态不会重复记日志。\n\n" +
        "再点一次当前选中的间隔 = 关闭自动任务。",
    offText: String = "关闭后台自动任务",
) {
    ChDialog(
        title = title,
        onDismiss = onDismiss,
        message = message,
        confirmText = if (autoOn) offText else null,
        onConfirm = if (autoOn) onTurnOff else null,
        discardText = "取消",
        onDiscard = onDismiss,
    ) {
        for (min in AutoTaskPrefs.INTERVAL_CHOICES) {
            val selected = min == current
            ChRow(
                title = intervalLabel(min),
                value = if (selected) "当前" else null,
                onClick = {
                    if (selected) onTurnOff() else onPick(min)
                },
            )
        }
    }
}
