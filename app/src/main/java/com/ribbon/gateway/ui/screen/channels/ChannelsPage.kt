package com.ribbon.gateway.ui.screen.channels

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import com.ribbon.gateway.ui.core.wbJellyClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.StLoginDialog
import com.ribbon.gateway.data.RoutingGroups
import androidx.compose.material3.Icon
import com.ribbon.gateway.ui.core.components.WbCard
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 进页补查额度时，失败快照超过这个时长才允许重试。 */
private const val CREDIT_FAIL_RETRY_MS = 15 * 60_000L

class ChannelsPage(
    // 瞬时注入信号的读取器：控制台「余额未获取」弹窗点某账号时，MainActivity 把 uid 写进
    // 一个可观察状态，这里用 lambda 每帧读最新值（页面实例被 remember 只建一次，
    // 传 String 快照会过期，故传 provider）。只在信号非空时生效一次，之后 openAccount 内部主导。
    // 不是持久状态、不落盘；消费后立即回调 onAccountConsumed 清空上游那份，避免下次切页又自动打开。
    private val pendingAccountProvider: () -> String? = { null },
    private val onAccountConsumed: () -> Unit = {},
) : WbPage {

    override val title: String get() = "渠道"

    private var revision by mutableIntStateOf(0)

    private var visible by mutableStateOf(false)

    override fun onShow() {
        visible = true
        revision++
    }

    override fun onHide() {
        visible = false
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val store = remember { AccountStore.get(context) }

        var openChannel by remember { mutableStateOf<String?>(null) }
        // 账号定位键是 provider/uid 复合键：不同渠道可能共享同一 uid
        var openAccount by remember { mutableStateOf<String?>(null) }
        var openRouting by remember { mutableStateOf(false) }
        var openRenewalLog by remember { mutableStateOf<String?>(null) }
        val routingPage = remember { RoutingGroupsPage() }
        val rev = revision

        // 消费外部一次性注入信号：信号是 provider/uid 复合键，直接写入内部权威 openAccount，
        // 消费后立刻清空上游 pending。同一键再次注入也会重新触发。
        val pendingUid = pendingAccountProvider()
        LaunchedEffect(pendingUid) {
            if (!pendingUid.isNullOrEmpty()) {
                openAccount = pendingUid
                onAccountConsumed()
            }
        }

        BackHandler(
            enabled = openAccount != null || openChannel != null || openRouting ||
                openRenewalLog != null,
        ) {
            when {
                openAccount != null -> openAccount = null
                openRenewalLog != null -> openRenewalLog = null
                openChannel != null -> openChannel = null
                else -> {
                    openRouting = false
                    revision++
                }
            }
        }

        val pageStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()

        val pageKey = when {
            openAccount != null -> "account:" + openAccount!!
            openRenewalLog != null -> "renewal:" + openRenewalLog
            openChannel != null -> "detail:" + openChannel
            openRouting -> "routing"
            else -> "list"
        }

        pageStates.SaveableStateProvider(pageKey) {
        when {
            openAccount != null -> AccountDetailScreen(
                store = store,
                provider = openAccount!!.substringBefore('/'),
                uid = openAccount!!.substringAfter('/'),
                revision = rev,
                onBack = { openAccount = null },
                onChanged = { revision++ },
            )

            openRenewalLog != null -> RenewalLogScreen(
                channelId = openRenewalLog!!,
                onBack = { openRenewalLog = null },
            )

            openChannel != null -> ChannelDetailScreen(
                store = store,
                channelId = openChannel!!,
                revision = rev,
                active = visible,
                onBack = { openChannel = null },
                // 详情页所在渠道即 provider，拼成复合键再打开账号
                onOpenAccount = { uid -> openAccount = openChannel!! + "/" + uid },
            )

            openRouting -> routingPage.Content()

            else -> ChannelListScreen(
                store = store,
                revision = rev,
                active = visible,
                onOpenChannel = { openChannel = it },
                onOpenRouting = { openRouting = true },
                onOpenRenewalLog = { openRenewalLog = it },
            )
        }
        }
    }
}


/**
 * 订阅若干批量批次并把进度聚合给页面；回调统一投递到主线程。
 *
 * 批次本身跑在应用级作用域上（[com.ribbon.gateway.core.TaskRunner]），
 * 页面只是订阅者：切页时 [dispose] 只停订阅，不影响任务。
 */
internal class BatchSubscription(
    context: android.content.Context,
    runIds: List<String>,
    private val onTick: (
        done: Int,
        total: Int,
        active: Boolean,
        perAccount: Map<String, com.ribbon.gateway.data.TaskAccountResult>,
    ) -> Unit,
) {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val latest =
        java.util.concurrent.ConcurrentHashMap<String, com.ribbon.gateway.core.TaskProgress>()
    private val unsubs = mutableListOf<() -> Unit>()

    @Volatile
    private var disposed = false

    init {
        for (runId in runIds) {
            unsubs += com.ribbon.gateway.core.TaskRunner.observe(context, runId) { p ->
                latest[runId] = p
                post()
            }
        }
        post()
    }

    private fun post() {
        main.post {
            if (disposed) return@post
            val all = latest.values.toList()
            val merged = HashMap<String, com.ribbon.gateway.data.TaskAccountResult>()
            for (p in all) merged.putAll(p.perAccount)
            onTick(all.sumOf { it.done }, all.sumOf { it.total }, all.any { it.active }, merged)
        }
    }

    /** 停订阅；不取消任务。 */
    fun dispose() {
        disposed = true
        unsubs.forEach { runCatching { it() } }
        unsubs.clear()
    }
}

/** 任务状态 → 账号卡上的刷新状态。 */
internal fun refreshStateOf(
    status: com.ribbon.gateway.data.TaskStatus,
): com.ribbon.gateway.ui.core.components.WbRefreshState = when (status) {
    com.ribbon.gateway.data.TaskStatus.waiting ->
        com.ribbon.gateway.ui.core.components.WbRefreshState.Waiting
    com.ribbon.gateway.data.TaskStatus.running ->
        com.ribbon.gateway.ui.core.components.WbRefreshState.Refreshing
    com.ribbon.gateway.data.TaskStatus.success ->
        com.ribbon.gateway.ui.core.components.WbRefreshState.Success
    com.ribbon.gateway.data.TaskStatus.alreadyDone ->
        com.ribbon.gateway.ui.core.components.WbRefreshState.Success
    com.ribbon.gateway.data.TaskStatus.rateLimited ->
        com.ribbon.gateway.ui.core.components.WbRefreshState.RateLimited
    com.ribbon.gateway.data.TaskStatus.invalid ->
        com.ribbon.gateway.ui.core.components.WbRefreshState.Invalid
    else -> com.ribbon.gateway.ui.core.components.WbRefreshState.Failed
}

/** 额度批次结束时的提示文案。 */
internal fun creditsDoneText(ok: Int, bad: Int): String = when {
    bad == 0 -> "积分已刷新 " + ok + " 个"
    ok == 0 -> "积分刷新失败：" + bad + " 个账号都没查到，原因见卡片"
    else -> "积分已刷新 " + ok + " 个，失败 " + bad + " 个"
}

@Composable
private fun RoutingGroupsEntry(onOpen: () -> Unit, revision: Int = 0) {
    WbCard(
        onClick = onOpen,
        contentPadding = WbTheme.dimens.md,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                ChText(
                    text = "路由组",
                    style = WbTheme.type.body,
                    weight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = WbTheme.colors.textTertiary,
                modifier = Modifier.size(WbTheme.dimens.iconList),
            )
        }
    }
}

@Composable
private fun ChannelListScreen(
    store: AccountStore,
    revision: Int,
    active: Boolean,
    onOpenChannel: (String) -> Unit,
    onOpenRouting: () -> Unit,
    onOpenRenewalLog: (String) -> Unit,
) {
    val context = LocalContext.current
    val now = rememberNow(active = active)
    var accounts by remember(revision) { mutableStateOf(store.snapshot()) }
    // 可见期间按现有时间 tick 重取后台账号状态（续期、限流、健康写回）
    LaunchedEffect(active, now) {
        if (active) accounts = store.snapshot()
    }
    var importResult by remember { mutableStateOf<String?>(null) }
    var importTitle by remember { mutableStateOf("导入完成") }
    var loginChannel by remember { mutableStateOf<Channel?>(null) }
    var orphanConfirm by remember { mutableStateOf(false) }

    val importLauncher = rememberImportLauncher(store) { r ->
        accounts = store.snapshot()
        // error 是非空 String（成功为空串），按 isNotEmpty 判失败。
        importTitle = if (r.error.isNotEmpty()) "导入失败" else "导入完成"
        importResult = if (r.error.isNotEmpty()) {
            r.error
        } else {
            val chText = r.channels.entries.joinToString("\n") { e ->
                "  " + ChannelRegistry.labelOf(e.key) + "：" + e.value + " 个"
            }
            "解析 " + r.total + " 个\n新增 " + r.added + " 个" +
                    (if (r.updated > 0) "\n更新凭据 " + r.updated + " 个" else "") +
                    (if (r.failed > 0) "\n解析失败 " + r.failed + " 条" else "") +
                    (if (r.same > 0) "\n凭据相同 " + r.same + " 个" else "") +
                    (if (r.skipped > 0) "\n跳过旧凭据 " + r.skipped + " 个" else "") +
                    "\n\n渠道分布：\n" + chText
        }
    }

    val allChannels = remember { ChannelRegistry.all() }
    val channels = allChannels
    // 问题账号（凭据失效 / 风控中 / 凭据已过期且无法续期）统一不显示，
    // 判定只走 isProblemAccount 这一个入口；它们只在「问题账号」页出现。
    val visibleAccounts = remember(accounts, now) {
        accounts.filter { !isProblemAccount(it, now) }
    }
    val totalAccounts = visibleAccounts.size
    // pool 传入是为了让「可用 N」与网关真实可达性同口径（isAvailable && isCredentialUsable），
    // 见 ChannelCards.channelStats 的注释。注意 remember 的 key 里要带 store：
    // 账号池状态变化（如续期隔离）时要重算，否则渠道卡数字不更新。
    // 失效渠道数与逐渠道统计同一次计算：一趟遍历收集失效 provider，避免 channels×accounts 笛卡尔扫描。
    val statsBundle = remember(visibleAccounts, now, store) {
        val stats = channelStats(channels, visibleAccounts, now, store.pool)
        // 失效（需重登）与风控（等解除/换号）是两种不同处置，分开数——
        // 原先合成一个 "broken" 数，文案统一写「失效账号，需重新登录」，
        // 把风控号也劝去重登了（重登治不了风控）。
        val deadProviders = HashSet<String>()
        val riskProviders = HashSet<String>()
        for (a in visibleAccounts) {
            if (isCredentialDead(a, now)) deadProviders += a.provider
            if (a.riskActive(now)) riskProviders += a.provider
        }
        Triple(stats, deadProviders.size, riskProviders.size)
    }
    val channelStats = statsBundle.first
    val deadChannels = statsBundle.second
    val riskChannels = statsBundle.third

    var exportPickOpen by remember { mutableStateOf(false) }
    var exportScope by remember { mutableIntStateOf(ExportScope.ALL) }
    val exportAllLauncher = rememberExportLauncher(
        store = store,
        provider = null,
        scope = { exportScope },
    ) { n ->
        importTitle = if (n < 0) "导出失败" else "导出完成"
        importResult = if (n > 0) {
            "已导出 " + n + " 个账号。\n文件含明文登录凭据，请妥善保管、不要外传。"
        } else if (n < 0) {
            // 原始异常进日志，界面只给人能处理的话
            com.ribbon.gateway.core.RLog.w(
                "Export", "导出失败: " + com.ribbon.gateway.data.AccountTransfer.lastExportError,
            )
            "导出失败，请检查存储空间后重试"
        } else {
            "没有符合条件可导出的账号。"
        }
    }

    val orphanAccounts = remember(visibleAccounts) {
        visibleAccounts.filter { ChannelRegistry.byId(it.provider) == null }
    }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()

    // 按渠道总积分降序排，积分最多的排最前；同分按注册序稳定
    val sortedChannels = remember(channels, channelStats) {
        channels.sortedByDescending { channelStats[it.id]?.creditSum ?: -1.0 }
    }
    com.ribbon.gateway.ui.core.WbGlassScrollEffects(scrolling = listState.isScrollInProgress) {
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = WbTheme.dimens.pageMargin),
        contentPadding = PaddingValues(bottom = WbTheme.dimens.navFloatSpace),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "header") {
            Column {
                Spacer(Modifier.height(ChSpace.topInset))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChText(
                        text = "渠道",
                        style = WbTheme.type.title,
                        weight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    ChTextButton(
                        text = "导入",
                        tone = ChTone.ACCENT,
                        onClick = {
                            // 只传 */*：多 MIME 数组在部分文件管理器上会把所有文件过滤掉。
                            // zip 与 JSON 都收，内容按魔数识别。
                            importLauncher.launch(arrayOf("*/*"))
                        },
                    )
                    if (totalAccounts > 0) {
                        ChTextButton(
                            text = "导出",
                            tone = ChTone.NEUTRAL,
                            onClick = { exportPickOpen = true },
                        )
                    }
                }
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                ChText(
                    text = "共 " + channels.size + " 个渠道 · " +
                            if (totalAccounts > 0) {
                                totalAccounts.toString() + " 个账号"
                            } else {
                                "还没有账号，点进去登录或导入"
                            },
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                if (deadChannels > 0 || riskChannels > 0) {
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    val parts = buildList {
                        if (deadChannels > 0) {
                            add(deadChannels.toString() + " 个渠道有失效账号，需重新登录")
                        }
                        if (riskChannels > 0) {
                            add(riskChannels.toString() + " 个渠道有风控账号，待解除后再用")
                        }
                    }
                    ChText(
                        text = parts.joinToString(" · "),
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.bad,
                        maxLines = 2,
                    )
                }
                Spacer(Modifier.height(WbTheme.dimens.md))
                RoutingGroupsEntry(onOpen = onOpenRouting, revision = revision)

                Spacer(Modifier.height(WbTheme.dimens.sm))
            }
        }

        items(count = sortedChannels.size, key = { sortedChannels[it].id }) { index ->
            val ch = sortedChannels[index]
            val stats = channelStats.getValue(ch.id)
            val renewalLog: (() -> Unit)? = if (ch.supportsRefresh) {
                { onOpenRenewalLog(ch.id) }
            } else {
                null
            }
            ChannelCard(
                channel = ch,
                stats = stats,
                onOpen = { onOpenChannel(ch.id) },
                onLogin = if (ch.loginKind != Channel.LoginKind.NONE) {
                    { loginChannel = ch }
                } else {
                    null
                },
                onRenewalLog = renewalLog,
            )
        }

        if (orphanAccounts.isNotEmpty()) {
            item(key = "orphans") {
                ChCard {
                    ChText(
                        text = "有 " + orphanAccounts.size + " 个账号所属渠道已下线",
                        style = WbTheme.type.label,
                        weight = FontWeight.SemiBold,
                        maxLines = 2,
                    )
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    ChText(
                        text = "这些渠道在本版本里已移除，账号保留但不会再续期、" +
                                "刷新额度或参与请求。删掉后列表更干净。",
                        style = WbTheme.type.micro,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 4,
                    )
                    Spacer(Modifier.height(WbTheme.dimens.xs))
                    ChTextButton(
                        text = "查看并清理",
                        tone = ChTone.WARN,
                        onClick = { orphanConfirm = true },
                    )
                }
            }
        }

    }
    }

    importResult?.let { msg ->
        ChDialog(
            title = importTitle,
            message = msg,
            confirmText = "知道了",
            discardText = null,
            onConfirm = { importResult = null },
            onDismiss = { importResult = null },
        )
    }

    if (exportPickOpen) {
        val countEnabled = visibleAccounts.count { it.enabled }
        ChDialog(
            title = "导出账号",
            message = null,
            confirmText = "选择位置并导出",
            discardText = "取消",
            onConfirm = {
                exportPickOpen = false
                // 文件名纯 ASCII：中文标题在个别文件管理器上会被拒收或改写。
                val label = when (exportScope) {
                    ExportScope.ENABLED_ONLY -> "enabled"
                    else -> "all"
                }
                // 文件名用实际导出数，不用全量数。
                val exportCount = if (exportScope == ExportScope.ENABLED_ONLY) countEnabled else totalAccounts
                exportAllLauncher.launch("ribbon-accounts-" + label + "-" + exportCount + ".zip")
            },
            onDismiss = { exportPickOpen = false },
            content = {
                ChSelectRow(
                    label = "全部账号",
                    count = totalAccounts,
                    selected = exportScope == ExportScope.ALL,
                    onSelect = { exportScope = ExportScope.ALL },
                )
                ChSelectRow(
                    label = "仅已启用",
                    count = countEnabled,
                    selected = exportScope == ExportScope.ENABLED_ONLY,
                    onSelect = { exportScope = ExportScope.ENABLED_ONLY },
                )
            },
        )
    }

    if (orphanConfirm) {
        val names = orphanAccounts.joinToString("、") { it.provider + "/" + it.nickname }
        ChDialog(
            title = "清理已下线渠道的账号",
            message = "将删除 " + orphanAccounts.size + " 个账号：" + names +
                "\n\n它们的渠道实现已移除，删掉不影响其它账号。",
            confirmText = "删除这些账号",
            danger = true,
            onConfirm = {
                orphanAccounts.forEach { store.remove(it.provider, it.uid) }
                orphanConfirm = false
                accounts = store.snapshot()
            },
            onDismiss = { orphanConfirm = false },
        )
    }

    loginChannel?.let { ch ->
        StLoginDialog(
            channel = ch,
            onDismiss = { loginChannel = null },
            onDone = {
                loginChannel = null
                accounts = store.snapshot()
            },
        )
    }

}

@Composable
private fun ChannelDetailScreen(
    store: AccountStore,
    channelId: String,
    revision: Int,
    active: Boolean,
    onBack: () -> Unit,
    onOpenAccount: (String) -> Unit,
) {
    val context = LocalContext.current
    val now = rememberNow(active = active)
    val channel = remember(channelId) { ChannelRegistry.byId(channelId) }

    var accounts by remember(revision) { mutableStateOf(store.snapshot()) }
    var checkinLabel by remember(channelId) { mutableStateOf("签到") }
    var checkinBusy by remember(channelId) { mutableStateOf(false) }
    var creditsBusy by remember(channelId) { mutableStateOf(false) }
    var creditsProgress by remember(channelId) { mutableStateOf(0 to 0) }
    var creditStates by remember(channelId) {
        mutableStateOf<Map<String, com.ribbon.gateway.ui.core.components.WbRefreshState>>(emptyMap())
    }
    var dialog by remember { mutableStateOf<DetailDialog?>(null) }

    // 问题账号在渠道详情页一律不显示（列表、统计、批量操作都不含它们）；
    // 判定统一走 isProblemAccount，它们只在「问题账号」页出现。
    val visibleAccounts = remember(accounts, now) {
        accounts.filter { !isProblemAccount(it, now) }
    }
    val mine = visibleAccounts.filter { it.provider == channelId }
    val shown = remember(visibleAccounts) { applySort(visibleAccounts, channelId) }
    val callbackGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val creditsQueryGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    // 批量任务的订阅：页面只订阅，任务跑在应用级作用域上，切页不中断
    val batchSubs = remember {
        java.util.Collections.synchronizedList(mutableListOf<BatchSubscription>())
    }
    // 已订阅过的批次：重进页面时不重复订阅同一个 runId
    val attachedRuns = remember { java.util.Collections.synchronizedSet(mutableSetOf<String>()) }
    // revision 变化后账号列表重建，旧订阅必须随之释放，否则同一批次的回调会重复弹 toast
    androidx.compose.runtime.DisposableEffect(channelId, revision) {
        onDispose {
            callbackGeneration.incrementAndGet()
            batchSubs.forEach { it.dispose() }
            batchSubs.clear()
            attachedRuns.clear()
        }
    }

    // 订阅批量额度批次：只在页面存活时更新 UI，任务本身不受页面影响
    fun attachCredits(runIds: List<String>, pageGeneration: Long) {
        runIds.forEach { attachedRuns.add(it) }
        var settled = false
        val sub = BatchSubscription(context, runIds) { done, total, running, per ->
            if (running) settled = false
            if (callbackGeneration.get() == pageGeneration) {
                creditsBusy = running
                creditsProgress = done to total
                creditStates = if (running) {
                    per.mapValues { (_, r) -> refreshStateOf(r.status) }
                } else {
                    emptyMap()
                }
                accounts = store.snapshot()
                if (!running && !settled) {
                    settled = true
                    val ok = per.values.count {
                        it.status == com.ribbon.gateway.data.TaskStatus.success ||
                            it.status == com.ribbon.gateway.data.TaskStatus.alreadyDone
                    }
                    chToast(context, creditsDoneText(ok, per.size - ok))
                }
            }
        }
        batchSubs.add(sub)
    }

    // 订阅批量签到批次；签到结束后顺带起一次应用级额度刷新（页面不在也照跑）
    fun attachCheckin(runIds: List<String>, pageGeneration: Long) {
        runIds.forEach { attachedRuns.add(it) }
        var settled = false
        val sub = BatchSubscription(context, runIds) { done, total, running, per ->
            if (running) settled = false
            if (running) {
                if (callbackGeneration.get() == pageGeneration) {
                    checkinBusy = true
                    checkinLabel = done.toString() + "/" + total
                    accounts = store.snapshot()
                }
            } else if (!settled) {
                settled = true
                // 签到收尾不依赖页面是否还在：额度刷新同样跑在应用级作用域上
                val creditsIds = com.ribbon.gateway.store.BatchJobs.startCredits(
                    context, store, channelId)
                if (callbackGeneration.get() == pageGeneration) {
                    checkinBusy = false
                    checkinLabel = checkinButtonLabel(store, channelId)
                    accounts = store.snapshot()
                    if (creditsIds.isNotEmpty()) {
                        creditsBusy = true
                        creditsProgress = 0 to 0
                        attachCredits(creditsIds, pageGeneration)
                    }
                    val summary = runIds.firstNotNullOfOrNull {
                        com.ribbon.gateway.store.BatchJobs.checkinSummary(it)
                    }
                    val reasons = store.lastCheckinReasons[channelId]?.values?.toList().orEmpty()
                    if (summary != null) {
                        chToast(context, checkinSummaryText(summary, reasons, channelId))
                    } else {
                        val ok = per.values.count {
                            it.status == com.ribbon.gateway.data.TaskStatus.success ||
                                it.status == com.ribbon.gateway.data.TaskStatus.alreadyDone
                        }
                        chToast(context, "签到结束：成功 " + ok + " 个，共 " + per.size + " 个")
                    }
                }
            }
        }
        batchSubs.add(sub)
    }

    // 进页只读缓存刷新签到标签，不发起网络查询。
    LaunchedEffect(channelId, revision) {
        accounts = store.snapshot()
        checkinLabel = checkinButtonLabel(store, channelId)
    }

    // 进页补查没有额度快照的号：逐个串行，走共用节流器；切页或手动刷新即停止。
    LaunchedEffect(channelId, revision, mine.size) {
        val generation = creditsQueryGeneration.incrementAndGet()
        val pageGeneration = callbackGeneration.get()
        fun isCurrent() = callbackGeneration.get() == pageGeneration &&
            creditsQueryGeneration.get() == generation
        val nowMs = System.currentTimeMillis()
        val pending = store.snapshot().filter {
            // 从未查过，或失败快照已超过 15 分钟：失败不是终态，过一阵再试
            it.provider == channelId && (it.creditDetail == null ||
                (it.creditDetail.failed && nowMs - it.creditDetail.atMs > CREDIT_FAIL_RETRY_MS)) &&
                    !isProblemAccount(it) &&
                    ChannelRegistry.of(it)?.supportsCredits != false
        }
        for (acc in pending) {
            if (!isCurrent()) return@LaunchedEffect
            runCatching {
                // 循环有 isCurrent 保护，但仍要把协程取消原样抛出，不吞成普通失败
                com.ribbon.gateway.core.BatchThrottle.run(acc.provider) {
                    store.refreshCreditsSuspend(acc, silent = true)
                }
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            if (isCurrent()) accounts = store.snapshot()
        }
    }

    // 重进页面时接上仍在跑的批量任务：任务不随页面销毁，页面只补订阅。
    LaunchedEffect(channelId, revision) {
        val pageGeneration = callbackGeneration.get()
        val creditsRun = com.ribbon.gateway.core.TaskRunner.activeRun(
            context, channelId, com.ribbon.gateway.store.BatchJobs.KIND_CREDITS)
        if (creditsRun != null && attachedRuns.add(creditsRun.runId)) {
            creditsBusy = true
            creditsProgress = creditsRun.done to creditsRun.total
            attachCredits(listOf(creditsRun.runId), pageGeneration)
        }
        val checkinRun = com.ribbon.gateway.core.TaskRunner.activeRun(
            context, channelId, com.ribbon.gateway.store.BatchJobs.KIND_CHECKIN)
        if (checkinRun != null && attachedRuns.add(checkinRun.runId)) {
            checkinBusy = true
            attachCheckin(listOf(checkinRun.runId), pageGeneration)
        }
    }

    val exportLauncher = rememberExportLauncher(store, channelId) { n ->
        dialog = if (n > 0) {
            DetailDialog.Info(
                "导出完成",
                "已导出 " + n + " 个账号。\n文件含明文登录凭据，请妥善保管、不要外传。",
            )
        } else if (n < 0) {
            // 原始异常进日志，界面只给人能处理的话
            com.ribbon.gateway.core.RLog.w(
                "Export", "导出失败: " + com.ribbon.gateway.data.AccountTransfer.lastExportError,
            )
            DetailDialog.Info("导出失败", "导出失败，请检查存储空间后重试")
        } else {
            DetailDialog.Info("导出完成", "没有可导出的账号")
        }
    }

    val importLauncher = rememberImportLauncher(store) { r ->
        accounts = store.snapshot()
        // error 是非空 String（成功为空串），按 isNotEmpty 判失败。
        dialog = DetailDialog.Info(
            if (r.error.isNotEmpty()) "导入失败" else "导入完成",
            r.error.ifEmpty {
                "解析 " + r.total + " 个 · 新增 " + r.added + " 个" +
                        (if (r.updated > 0) " · 更新 " + r.updated + " 个" else "") +
                        (if (r.failed > 0) " · 失败 " + r.failed + " 条" else "") +
                        (if (r.same > 0) " · 凭据相同 " + r.same + " 个" else "") +
                        (if (r.skipped > 0) " · 跳过旧凭据 " + r.skipped + " 个" else "")
            },
        )
    }

    val detailState = androidx.compose.foundation.lazy.rememberLazyListState()

    com.ribbon.gateway.ui.core.WbGlassScrollEffects(scrolling = detailState.isScrollInProgress) {
    LazyColumn(
        state = detailState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = WbTheme.dimens.pageMargin,
            end = WbTheme.dimens.pageMargin,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "header") {
            Spacer(Modifier.height(ChSpace.topInset))
            DetailHeader(
                title = channel?.let { ChannelRegistry.labelOf(it.id) } ?: channelId,
                subtitle = (channel?.vendor ?: "") + " · " + mine.size + " 个账号",
                onBack = onBack,
                onImport = {
                    // 只传 */*：多 MIME 数组在部分文件管理器上会把所有文件过滤掉。
                    importLauncher.launch(arrayOf("*/*"))
                },
                onExport = {
                    if (mine.isEmpty()) {
                        chToast(context, "该渠道没有账号可导出")
                    } else {
                        // 文件名用渠道 id（ASCII），显示名可能含中文被个别文件管理器拒收。
                        exportLauncher.launch(
                            "ribbon-accounts-" + channelId + "-" + mine.size + ".zip"
                        )
                    }
                },
            )
            val brokenCount = remember(mine, now) {
                mine.count { isCredentialDead(it, now) }
            }
            if (brokenCount > 0) {
                Spacer(Modifier.height(WbTheme.dimens.xs))
                ChText(
                    text = if (brokenCount == mine.size) {
                        "全部 " + mine.size + " 个账号已失效，请重新登录"
                    } else {
                        brokenCount.toString() + " 个账号已失效，需重新登录"
                    },
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.bad,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        item(key = "actions") {
            DetailActionBar(
                showCheckin = checkinEntryVisible(channel, visibleAccounts),
                checkinLabel = checkinLabel,

                refreshBusy = creditsBusy,
                refreshDone = creditsProgress.first,
                refreshTotal = creditsProgress.second,
                checkinBusy = checkinBusy,
                onRefresh = {
                    if (creditsBusy) return@DetailActionBar
                    val pageGeneration = callbackGeneration.get()
                    val targets = mine.filter { ChannelRegistry.of(it)?.supportsCredits != false }
                    if (targets.isEmpty()) {
                        chToast(
                            context,
                            if (mine.isEmpty()) "该渠道没有账号" else "该渠道不提供积分信息",
                        )
                        return@DetailActionBar
                    }
                    val runIds = runCatching {
                        com.ribbon.gateway.store.BatchJobs.startCredits(context, store, channelId)
                    }.getOrElse {
                        chToast(context, chErrorText(it, "刷新没开始"))
                        emptyList()
                    }
                    if (runIds.isEmpty()) {
                        chToast(context, "刷新没开始")
                        return@DetailActionBar
                    }
                    chToast(context, "正在刷新 " + targets.size + " 个账号积分")
                    creditsBusy = true
                    creditsProgress = 0 to targets.size
                    creditStates = targets.associate {
                        it.provider + "/" + it.uid to
                            com.ribbon.gateway.ui.core.components.WbRefreshState.Waiting
                    }
                    attachCredits(runIds, pageGeneration)
                },
                onCheckin = {
                    if (checkinBusy) return@DetailActionBar
                    val pageGeneration = callbackGeneration.get()
                    val enabledOnes = mine.filter { it.enabled }
                    if (enabledOnes.isEmpty()) {
                        chToast(context, "该渠道没有可用账号")
                        return@DetailActionBar
                    }
                    // 没有签到快照的账号也算待签：还没查过的号不能因为别的号签了就被当成「都已签过」
                    val pending = enabledOnes.count { acc ->
                        val ci = acc.checkinInfo
                        // stale（查询失败）的快照不可信，仍算待签
                        ci == null || (ci.stale && ci.active) ||
                            (!ci.stale && !ci.checkedInToday && ci.active)
                    }
                    val signed = enabledOnes.count {
                        val ci = it.checkinInfo
                        ci != null && !ci.stale && ci.checkedInToday
                    }
                    if (pending == 0 && signed > 0) {
                        chToast(context, "今天都已经签过了 " + signed + " 个账号，明天再来")
                        return@DetailActionBar
                    }
                    if (pending == 0) {
                        chToast(context, "该渠道 " + enabledOnes.size + " 个账号今天没有可参与的签到")
                        return@DetailActionBar
                    }
                    val runIds = runCatching {
                        com.ribbon.gateway.store.BatchJobs.startCheckin(context, store, channelId)
                    }.getOrElse {
                        chToast(context, chErrorText(it, "签到没开始"))
                        emptyList()
                    }
                    if (runIds.isEmpty()) {
                        chToast(context, "签到没开始")
                        return@DetailActionBar
                    }
                    checkinBusy = true
                    checkinLabel = "签到中"
                    attachCheckin(runIds, pageGeneration)
                },

            )
        }

        if (creditsBusy) {
            item(key = "refresh-progress") {
                ChCard {
                    com.ribbon.gateway.ui.core.components.WbRefreshProgress(
                        done = creditsProgress.first,
                        total = creditsProgress.second,
                    )
                }
            }
        }

        if (shown.isEmpty()) {
            item(key = "empty") {
                EmptyBlock(
                    text = when {
                        mine.isEmpty() ->
                            "这个渠道还没有账号\n\n点右上角「导入」添加，或点「登录」"
                        else -> "没有账号"
                    }
                )
            }
        } else {
            items(count = shown.size, key = { shown[it].provider + "/" + shown[it].uid }) { index ->
                val acc = shown[index]
                AccountCard(
                        acc = acc,
                        now = now,
                        onOpen = { onOpenAccount(acc.uid) },
                        onToggle = { checked ->
                            val updated = store.pool.update(acc.provider, acc.uid) {
                                it.copy(enabled = checked)
                            }
                            if (checked && updated != null) {
                                store.armAutoRenew(updated, queryCredits = false)
                            }
                            accounts = store.snapshot()
                        },
                        onUnblock = {
                            // 991a59e 后 TokenExpired 文案是中文不含 401，原 contains("401") 已失效；
                            // 改按 lastErrorKind==AuthInvalid && 无 RT 判定
                            if (store.needsRelogin(acc)) {
                                dialog = DetailDialog.Info(
                                    "这个号需要重新登录一次",
                                    "上游已经不再接受这个号原来的登录状态，而且它没有" +
                                            "自动续期，在这里点解除标记也恢复不了。\n\n" +
                                            "建议：删掉这个号，再重新登录一次。",
                                )
                            } else {
                                store.unblockOne(acc)
                                accounts = store.snapshot()
                                dialog = DetailDialog.Info(
                                    "解除标记",
                                    "已解除「" + acc.nickname + "」的全部标记",
                                )
                            }
                        },
                        onDelete = {
                            dialog = DetailDialog.Confirm(
                                title = "删除账号",
                                // 与账号状态页的删除弹窗说清同样的后果
                                message = "确定删除「" + acc.nickname + "」？删除后无法恢复，需要重新登录或导入。",
                                confirmText = "删除",
                                danger = true,
                                onConfirm = {
                                    // 删除前清熔断器，否则同 provider/uid 重新登录后仍带着旧的熔断计数
                                    com.ribbon.gateway.data.Breakers.default.clear(acc.provider, acc.uid)
                                    store.remove(acc.provider, acc.uid)
                                    accounts = store.snapshot()
                                },
                            )
                        },
                        onReasonClick = { reason ->
                            dialog = DetailDialog.Info("失败原因", reason)
                        },
                        pendingCredit = acc.creditDetail == null && !acc.creditFailed &&
                            ChannelRegistry.of(acc)?.supportsCredits != false,
                        refreshState = creditStates[acc.provider + "/" + acc.uid],
                        checkinState = checkinStateOf(acc),
                )
            }
        }
    }
    }

    dialog?.let { d ->
        when (d) {
            is DetailDialog.Info -> ChDialog(
                title = d.title,
                message = d.message,
                confirmText = "知道了",
                discardText = null,
                onConfirm = { dialog = null },
                onDismiss = { dialog = null },
            )
            is DetailDialog.Confirm -> ChDialog(
                title = d.title,
                message = d.message,
                confirmText = d.confirmText,
                danger = d.danger,
                onConfirm = {
                    d.onConfirm()
                    dialog = null
                },
                onDismiss = { dialog = null },
            )
        }
    }

}

private sealed class DetailDialog {
    data class Info(val title: String, val message: String) : DetailDialog()
    data class Confirm(
        val title: String,
        val message: String,
        val onConfirm: () -> Unit,
        val confirmText: String = "确定",
        val danger: Boolean = false,
    ) : DetailDialog()
}

@Composable
internal fun DetailHeader(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    onImport: () -> Unit = {},
    onExport: () -> Unit = {},
    showImportExport: Boolean = true,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = WbTheme.dimens.md, bottom = WbTheme.dimens.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChIconButton(
            icon = Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = "返回",
            onClick = onBack,
        )
        Column(Modifier.weight(1f)) {
            ChText(
                text = title,
                style = WbTheme.type.heading,
                weight = FontWeight.SemiBold,
                maxLines = 1,
            )
            // 标题下不显示副标题，保持页面头部干净
        }
        if (showImportExport) {
            ChTextButton(text = "导入", tone = ChTone.ACCENT, onClick = onImport, bold = true)
            ChTextButton(text = "导出", onClick = onExport)
        }
    }
}

@Composable
private fun DetailActionBar(
    showCheckin: Boolean,
    checkinLabel: String,

    refreshBusy: Boolean,
    refreshDone: Int,
    refreshTotal: Int,
    checkinBusy: Boolean,
    onRefresh: () -> Unit,
    onCheckin: () -> Unit,

) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(bottom = WbTheme.dimens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChTextButton(
            text = if (refreshBusy) "刷新 $refreshDone/$refreshTotal" else "刷新",
            tone = ChTone.ACCENT,
            enabled = !refreshBusy,
            busy = refreshBusy,
            onClick = onRefresh,
            bold = true,
        )
        if (showCheckin) {
            ChTextButton(
                text = checkinLabel,
                enabled = !checkinBusy,
                busy = checkinBusy,
                onClick = onCheckin,
            )
        }

    }
}

@Composable
internal fun EmptyBlock(text: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = WbTheme.dimens.xl),
        contentAlignment = Alignment.Center,
    ) {
        ChText(
            text = text,
            style = WbTheme.type.label.copy(textAlign = TextAlign.Center),
            color = WbTheme.colors.textSecondary,
            maxLines = 6,
            overflow = TextOverflow.Ellipsis,
        )
    }
}



/** 渠道详情账号列表：固定按积分从高到低。 */
internal fun applySort(accounts: List<Account>, provider: String): List<Account> =
    accounts.filter { it.provider == provider }.sortedByDescending { creditsSortKey(it) }
// 已下沉到 store/AccountHealth.kt（BatchJobs 排序也要用）；此处转发，页面调用方不改
internal fun creditsSortKey(a: Account): Double = com.ribbon.gateway.store.creditsSortKey(a)

internal fun checkinButtonLabel(store: AccountStore, provider: String): String {
    val now = System.currentTimeMillis()
    val mine = store.snapshot().filter {
        it.provider == provider && it.enabled && !isCredentialDead(it, now)
    }
    if (mine.isEmpty()) return "签到"
    // 没有签到快照的账号也算待签，避免别的号签完后按钮提前显示「已签」
    val pending = mine.count { acc ->
        val ci = acc.checkinInfo
        // stale（查询失败）的快照不可信，仍算待签
        ci == null || (ci.stale && ci.active) ||
            (!ci.stale && !ci.checkedInToday && ci.active)
    }
    val done = mine.count {
        val ci = it.checkinInfo
        ci != null && !ci.stale && ci.checkedInToday
    }
    return when {
        pending > 0 -> "签到"
        done > 0 -> "已签"
        else -> "签到"
    }
}

/**
 * 顶部签到入口是否出现。
 *
 * 活动制渠道（[Channel.checkinActivityScoped]）的签到由上游以「活动」形式
 * 按账号灰度下发：没有下发到活动的账号本身就无可签之物。当该渠道当前
 * 没有任何账号拿到进行中的活动时，整个入口都该隐藏，而不是留一个按下
 * 只会提示「没有可参与的活动」的空按钮，也不该在卡片上写「无签到活动」。
 */
internal fun checkinEntryVisible(channel: Channel?, accounts: List<Account>): Boolean {
    if (channel?.supportsCheckin != true) return false
    if (channel.autoDailyGrant) return false
    if (!channel.checkinActivityScoped) return true
    val now = System.currentTimeMillis()
    return accounts.any {
        it.provider == channel.id && it.enabled && !isCredentialDead(it, now) &&
            (it.checkinInfo?.active == true || it.checkinInfo?.checkedInToday == true)
    }
}

internal fun checkinSummaryText(
    s: AccountStore.CheckinSummary,
    reasons: List<String>,
    provider: String = "",
): String {
    if (provider == "raccoon") {
        return when {
            s.claimed > 0 -> "每日网页登录成功 " + s.claimed + " 个，共得 " +
                chNumExact(s.gainedCredits) + " 积分"
            s.already > 0 && s.failed == 0 -> "今日每日积分均已发放，无需重复领取"
            s.failed > 0 -> "每日网页登录失败 " + s.failed + " 个"
            else -> "今日没有新发放的每日积分"
        }
    }
    val suffix = if (reasons.isEmpty()) "" else " · " + reasons.take(2).joinToString("；")
    return when {
        s.claimed == 0 && s.failed == 0 && s.already > 0 ->
            "今天都已经签过了 " + s.already + " 个账号，明天再来"
        s.claimed == 0 && s.failed == 0 && s.inactive > 0 ->
            "该渠道当前没有可参与的签到活动，共 " + s.inactive + " 个账号"
        s.claimed > 0 && s.failed == 0 ->
            "签到成功 " + s.claimed + " 个" +
                    if (s.gainedCredits > 0) {
                        "，共得 " + chNumExact(s.gainedCredits) + " 积分"
                    } else {
                        ""
                    }
        s.claimed == 0 && s.already == 0 && s.failed > 0 ->
            "签到失败 " + s.failed + " 个" + suffix
        else -> "签到：成功 " + s.claimed +
                (if (s.already > 0) " · 已签 " + s.already else "") +
                (if (s.failed > 0) " · 失败 " + s.failed else "") +
                suffix
    }
}

@Composable
internal fun ChSelectRow(
    label: String,
    count: Int,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = WbTheme.dimens.touchMin)
            .clip(RoundedCornerShape(WbTheme.radius.input))
            .wbJellyClickable(onClick = onSelect)
            .padding(vertical = WbTheme.dimens.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChText(
            text = label,
            style = WbTheme.type.body,
            color = WbTheme.colors.textPrimary,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        ChText(
            text = count.toString(),
            style = WbTheme.type.caption,
            color = if (selected) WbTheme.colors.textPrimary else WbTheme.colors.textTertiary,
            maxLines = 1,
        )
    }
}
