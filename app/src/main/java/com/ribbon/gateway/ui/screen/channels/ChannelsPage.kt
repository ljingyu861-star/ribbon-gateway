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
        var openAutomation by remember { mutableStateOf<String?>(null) }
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
                openRenewalLog != null || openAutomation != null,
        ) {
            when {
                openAccount != null -> openAccount = null
                openRenewalLog != null -> openRenewalLog = null
                openAutomation != null -> openAutomation = null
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
            openAutomation != null -> "automation:" + openAutomation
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

            // 活动页从渠道详情打开，必须先于 detail 分支判断，否则永远进不去
            openAutomation != null -> AutomationPage(
                channelId = openAutomation!!,
                accounts = store.byProvider(openAutomation!!),
                onBack = { openAutomation = null },
            )

            openChannel != null -> ChannelDetailScreen(
                store = store,
                channelId = openChannel!!,
                revision = rev,
                active = visible,
                onBack = { openChannel = null },
                // 详情页所在渠道即 provider，拼成复合键再打开账号
                onOpenAccount = { uid -> openAccount = openChannel!! + "/" + uid },
                onOpenAutomation = { openAutomation = it },
                onOpenLoginTasks = { openAutomation = "raccoon" },
                onOpenLoomyRedeem = { openAutomation = "loomy" },
                onOpenXfyunTasks = { openAutomation = "xfyun" },
                onOpenAutoClawTasks = { openAutomation = "autoclaw-cn" },
                onOpenRenewalLog = { openRenewalLog = openChannel },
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


private const val CREDITS_UI_TIMEOUT_MS = 90_000L
/** 积分刷新并发数：同一渠道最多同时查几个号。 */
private const val CREDITS_REFRESH_WORKERS = 4

/** 同渠道相邻两个号的发出间隔，避免瞬时打满上游。 */
private const val CREDITS_SAME_PROVIDER_GAP_MS = 300L
private const val CHECKIN_UI_TIMEOUT_MS = 90_000L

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
                "  " + (ChannelRegistry.byId(e.key)?.displayName ?: e.key) + "：" + e.value + " 个"
            }
            "解析 " + r.total + " 个\n新增 " + r.added + " 个" +
                    (if (r.updated > 0) "\n更新凭据 " + r.updated + " 个" else "") +
                    (if (r.failed > 0) "\n解析失败 " + r.failed + " 条" else "") +
                    "\n\n渠道分布：\n" + chText
        }
    }

    val allChannels = remember { ChannelRegistry.all() }
    val channels = allChannels
    val totalAccounts = accounts.size
    // pool 传入是为了让「可用 N」与网关真实可达性同口径（isAvailable && isCredentialUsable），
    // 见 ChannelCards.channelStats 的注释。注意 remember 的 key 里要带 store：
    // 账号池状态变化（如续期隔离）时要重算，否则渠道卡数字不更新。
    // 失效渠道数与逐渠道统计同一次计算：一趟遍历收集失效 provider，避免 channels×accounts 笛卡尔扫描。
    val statsBundle = remember(accounts, now, store) {
        val stats = channelStats(channels, accounts, now, store.pool)
        val brokenProviders = HashSet<String>()
        for (a in accounts) {
            if (a.riskActive(now) || isCredentialDead(a, now)) brokenProviders += a.provider
        }
        stats to brokenProviders.size
    }
    val channelStats = statsBundle.first
    val brokenChannels = statsBundle.second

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
            // 真实失败原因（异常类型 + 消息），不再笼统归到权限/空间
            com.ribbon.gateway.data.AccountTransfer.lastExportError
                .ifEmpty { "文件没能写入，请重试" }
        } else {
            "没有符合条件可导出的账号。"
        }
    }

    val orphanAccounts = remember(accounts) {
        accounts.filter { ChannelRegistry.byId(it.provider) == null }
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
                if (brokenChannels > 0) {
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    ChText(
                        text = brokenChannels.toString() + " 个渠道有失效账号，需重新登录",
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.bad,
                        maxLines = 1,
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
        val countEnabled = accounts.count { it.enabled }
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
    onOpenAutomation: (String) -> Unit,
    onOpenLoginTasks: () -> Unit = {},
    onOpenLoomyRedeem: () -> Unit = {},
    onOpenXfyunTasks: () -> Unit = {},
    onOpenAutoClawTasks: () -> Unit = {},
    onOpenRenewalLog: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val now = rememberNow(active = active)
    val channel = remember(channelId) { ChannelRegistry.byId(channelId) }

    var accounts by remember(revision) { mutableStateOf(store.snapshot()) }
    var sortMode by androidx.compose.runtime.saveable.rememberSaveable(channelId) { mutableStateOf(0) }
    var checkinLabel by remember(channelId) { mutableStateOf("签到") }
    var checkinBusy by remember(channelId) { mutableStateOf(false) }
    var creditsBusy by remember(channelId) { mutableStateOf(false) }
    var creditsProgress by remember(channelId) { mutableStateOf(0 to 0) }
    var creditStates by remember(channelId) {
        mutableStateOf<Map<String, com.ribbon.gateway.ui.core.components.WbRefreshState>>(emptyMap())
    }
    var dialog by remember { mutableStateOf<DetailDialog?>(null) }
    var loginChannel by remember { mutableStateOf<Channel?>(null) }

    val mine = accounts.filter { it.provider == channelId }
    val shown = remember(accounts, sortMode) { applySort(accounts, channelId, sortMode) }
    val callbackGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val creditsQueryGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val manualCheckinGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val manualCreditsGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    androidx.compose.runtime.DisposableEffect(channelId) {
        onDispose { callbackGeneration.incrementAndGet() }
    }

    // 进页只读缓存刷新签到标签，不发起网络查询。
    LaunchedEffect(channelId, revision) {
        accounts = store.snapshot()
        checkinLabel = checkinButtonLabel(store, channelId)
    }

    // 进页补查没有额度快照的号：逐个串行，同渠道间隔 2s；切页或手动刷新即停止。
    LaunchedEffect(channelId, revision, mine.size) {
        val generation = creditsQueryGeneration.incrementAndGet()
        val pageGeneration = callbackGeneration.get()
        fun isCurrent() = callbackGeneration.get() == pageGeneration &&
            creditsQueryGeneration.get() == generation
        val pending = store.snapshot().filter {
            it.provider == channelId && it.creditDetail == null &&
                    !it.creditFailed &&
                    ChannelRegistry.of(it)?.supportsCredits != false
        }
        var lastProvider = ""
        for (acc in pending) {
            if (!isCurrent()) return@LaunchedEffect
            if (acc.provider == lastProvider) delay(CREDITS_SAME_PROVIDER_GAP_MS)
            lastProvider = acc.provider
            withContext(Dispatchers.IO) {
                runCatching { store.refreshCreditsBlocking(acc, silent = true) }
            }
            if (isCurrent()) accounts = store.snapshot()
        }
    }

    val exportLauncher = rememberExportLauncher(store, channelId) { n ->
        dialog = if (n > 0) {
            DetailDialog.Info(
                "导出完成",
                "已导出 " + n + " 个账号。\n文件含明文登录凭据，请妥善保管、不要外传。",
            )
        } else if (n < 0) {
            // 真实失败原因（异常类型 + 消息）
            DetailDialog.Info(
                "导出失败",
                com.ribbon.gateway.data.AccountTransfer.lastExportError
                    .ifEmpty { "文件没能写入，请重试" },
            )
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
                        (if (r.failed > 0) " · 失败 " + r.failed + " 条" else "")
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
                title = channel?.displayName ?: channelId,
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
                showCheckin = checkinEntryVisible(channel, accounts),
                checkinLabel = checkinLabel,
                sortLabel = sortLabel(sortMode),
                sortActive = sortMode != 0,
                showLogin = channel != null && channel.loginKind != Channel.LoginKind.NONE,
                // 判据与列表页卡片一致（ChannelCards 的 ChannelCard：有账号 且 渠道支持续期）。
                // 只判 mine.isNotEmpty() 会让不支持续期的渠道也显示
                // 「续期设置」，点进去是一句「此渠道不支持续期」——入口通向死页面。
                showRenewalLog = mine.isNotEmpty() && channel?.supportsRefresh == true,
                allDisabled = mine.isNotEmpty() && mine.none { it.enabled },
                refreshBusy = creditsBusy,
                refreshDone = creditsProgress.first,
                refreshTotal = creditsProgress.second,
                checkinBusy = checkinBusy,
                onRefresh = {
                    if (creditsBusy) return@DetailActionBar
                    val generation = manualCreditsGeneration.incrementAndGet()
                    val pageGeneration = callbackGeneration.get()
                    fun isCurrent() = callbackGeneration.get() == pageGeneration &&
                        manualCreditsGeneration.get() == generation
                    val targets = mine.filter { ChannelRegistry.of(it)?.supportsCredits != false }
                    creditsProgress = 0 to targets.size
                    creditStates = targets.associate {
                        it.provider + "/" + it.uid to
                            com.ribbon.gateway.ui.core.components.WbRefreshState.Waiting
                    }
                    val started = runCatching {
                        refreshCredits(
                            context = context,
                            store = store,
                            mine = mine,
                            onChanged = {
                                if (isCurrent()) accounts = store.snapshot()
                            },
                            onProgress = { done, total ->
                                if (isCurrent()) creditsProgress = done to total
                            },
                            onAccountStart = { acc ->
                                if (isCurrent()) {
                                    creditStates = creditStates + (
                                        acc.provider + "/" + acc.uid to
                                            com.ribbon.gateway.ui.core.components.WbRefreshState.Refreshing
                                    )
                                }
                            },
                            onAccountResult = { acc, info ->
                                if (isCurrent()) {
                                    val latest = store.snapshot().firstOrNull {
                                        it.provider == acc.provider && it.uid == acc.uid
                                    } ?: acc
                                    val kind = com.ribbon.gateway.channel.ChannelErrorText
                                        .kindOf(latest.lastErrorKind)
                                    val state = when {
                                        info != null ->
                                            com.ribbon.gateway.ui.core.components.WbRefreshState.Success
                                        isCredentialDead(latest, System.currentTimeMillis()) ->
                                            com.ribbon.gateway.ui.core.components.WbRefreshState.Invalid
                                        latest.rateLimitedUntilMs > System.currentTimeMillis() ||
                                            kind == com.ribbon.gateway.channel.ErrorKind.RateLimited ||
                                            kind == com.ribbon.gateway.channel.ErrorKind.ModelRateLimited ->
                                            com.ribbon.gateway.ui.core.components.WbRefreshState.RateLimited
                                        else -> com.ribbon.gateway.ui.core.components.WbRefreshState.Failed
                                    }
                                    creditStates = creditStates + (acc.provider + "/" + acc.uid to state)
                                }
                            },
                            onDone = {
                                if (isCurrent()) {
                                    creditsBusy = false
                                    creditStates = emptyMap()
                                }
                            },
                        )
                    }.getOrElse {
                        chToast(context, chErrorText(it, "刷新没开始"))
                        false
                    }
                    if (started) {
                        creditsBusy = true
                        val g = generation
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (callbackGeneration.get() == pageGeneration &&
                                manualCreditsGeneration.get() == g && creditsBusy) {
                                creditsBusy = false
                                creditStates = emptyMap()
                                chToast(context, "刷新超时，已解除等待；可再点一次重试")
                            }
                        }, CREDITS_UI_TIMEOUT_MS)
                    }
                },
                onCheckin = {
                    if (checkinBusy) return@DetailActionBar
                    val generation = manualCheckinGeneration.incrementAndGet()
                    val pageGeneration = callbackGeneration.get()
                    fun isCurrent() = callbackGeneration.get() == pageGeneration &&
                        manualCheckinGeneration.get() == generation
                    val result = runCatching {
                        startCheckin(
                        context = context,
                        store = store,
                        channelId = channelId,
                        mine = mine,
                        isCurrent = ::isCurrent,
                        onProgress = { done, total ->
                            if (isCurrent()) checkinLabel = done.toString() + "/" + total
                        },
                        onLabelChange = { label ->
                            // busy 与标签都只在当前任务写回：旧任务的迟到回调不能解除新任务的 busy
                            if (isCurrent()) {
                                checkinBusy = false
                                checkinLabel = label
                            }
                        },
                        onAccountsChanged = { if (isCurrent()) accounts = store.snapshot() },
                        )
                    }.getOrElse {
                        chToast(context, chErrorText(it, "签到没开始"))
                        false
                    }
                    if (result) {
                        checkinBusy = true
                        val g = generation
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (callbackGeneration.get() == pageGeneration &&
                                manualCheckinGeneration.get() == g && checkinBusy) {
                                checkinBusy = false
                                checkinLabel = checkinButtonLabel(store, channelId)
                                chToast(context, "签到超时，已解除等待；可再点一次重试")
                            }
                        }, CHECKIN_UI_TIMEOUT_MS)
                    }
                },
                onLogin = { channel?.let { loginChannel = it } },
                onSort = { sortMode = (sortMode + 1) % 5 },
                onRenewalLog = { onOpenRenewalLog(channelId) },
                onToggleAll = {
                    val allDisabled = mine.isNotEmpty() && mine.none { it.enabled }
                    val n = mine.size
                    if (n == 0) {
                        chToast(context, "该渠道没有账号")
                    } else {
                        dialog = DetailDialog.Confirm(
                            title = if (!allDisabled) {
                                "全部停用 " + n + " 个账号"
                            } else {
                                "全部启用 " + n + " 个账号"
                            },
                            message = if (!allDisabled) {
                                "停用后这些账号不再参与选号，该渠道将没有可用账号。可以随时再启用。"
                            } else {
                                "启用后这些账号会立刻参与选号。"
                            },
                            onConfirm = {
                                store.setProviderEnabled(channelId, allDisabled)
                                accounts = store.snapshot()
                            },
                        )
                    }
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

        // 活动任务入口的准入。
        //
        // 主路径看能力标记 supportsActivityAutomation；
        // 以下 id 字面量必须保留，删了它们的入口直接消失：
        // 这些渠道的 supportsActivityAutomation 为 false，标记指不到它们。
        // 它们各有专用任务页，下面 when 里也有对应分支把它们导向专用页。
        if (channelId == "raccoon" || channel?.supportsActivityAutomation == true ||
            channelId == "autoclaw-cn" || channelId == "loomy" || channelId == "xfyun" ||
            channelId == "buddy") {
            item(key = "activity-tasks-entry") {
                ChCard(onClick = {
                    when (channelId) {
                        "raccoon" -> onOpenLoginTasks()
                        "loomy" -> onOpenLoomyRedeem()
                        "xfyun" -> onOpenXfyunTasks()
                        "autoclaw-cn" -> onOpenAutoClawTasks()
                        else -> onOpenAutomation(channelId)
                    }
                }) {
                    ChRow(
                        title = when (channelId) {
                            "raccoon" -> "登录任务"
                            "loomy" -> "积分与邀请"
                            "xfyun" -> "一次性奖励"
                            "autoclaw-cn" -> "一次性任务"
                            else -> "活动任务"
                        },
                        subtitle = when (channelId) {
                            "raccoon" -> "桌面端、移动端一次性登录奖励"
                            "loomy" -> "兑换码充值、邀请码绑定与新手任务"
                            "xfyun" -> "客户端下载奖励，每个号只能领一次"
                            "autoclaw-cn" -> "下载客户端、新手任务等，每个号只能领一次"
                            "buddy" -> "伙伴旅行与奖励领取"
                            else -> "成长计划任务自动完成"
                        },
                        trailing = { ChChevron() },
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
                        sortMode == 4 ->
                            "这个渠道的额度都确认为 0\n\n点「刷新」重新查询，或再点排序切回全部"
                        else -> "没有账号"
                    }
                )
            }
        } else {
            items(count = shown.size, key = { shown[it].uid }) { index ->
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
                            if (isCredentialDead(acc, now) && acc.lastErrorMsg.contains("401", true) &&
                                acc.refreshToken.isEmpty()
                            ) {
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
                                message = "确定删除「" + acc.nickname + "」？",
                                confirmText = "删除",
                                danger = true,
                                onConfirm = {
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
    sortLabel: String,
    sortActive: Boolean,
    showLogin: Boolean,
    showRenewalLog: Boolean,
    allDisabled: Boolean,
    refreshBusy: Boolean,
    refreshDone: Int,
    refreshTotal: Int,
    checkinBusy: Boolean,
    onRefresh: () -> Unit,
    onCheckin: () -> Unit,
    onLogin: () -> Unit,
    onSort: () -> Unit,
    onRenewalLog: () -> Unit,
    onToggleAll: () -> Unit,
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
        if (showLogin) {
            ChTextButton(text = "登录", onClick = onLogin)
        }
        ChTextButton(
            text = sortLabel,
            onClick = onSort,
            tone = if (sortActive) ChTone.ACCENT else ChTone.NEUTRAL,
        )
        // 这两个参数自 task-15 删 showAutomation 起就没被读过，是摆设参数：
        // 调用点一直在传，函数体一次没读。补渲染而不是删参数——
        // 调用点传的「有账号才显示续期入口」表达的是真实设计意图，
        // 且列表页卡片上的同名按钮是活的（ChannelCards 的 ChannelCard）。
        if (showRenewalLog) {
            ChTextButton(text = "续期设置", onClick = onRenewalLog)
        }
        ChTextButton(
            text = if (allDisabled) "全部启用" else "全部停用",
            onClick = onToggleAll,
            tone = if (allDisabled) ChTone.ACCENT else ChTone.NEUTRAL,
        )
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

private fun refreshCredits(
    context: android.content.Context,
    store: AccountStore,
    mine: List<Account>,
    onChanged: () -> Unit,
    onProgress: (Int, Int) -> Unit,
    onAccountStart: (Account) -> Unit,
    onAccountResult: (Account, com.ribbon.gateway.channel.Credits?) -> Unit,
    onDone: () -> Unit,
): Boolean {
    val targets = mine.filter { ChannelRegistry.of(it)?.supportsCredits != false }
    if (mine.isEmpty()) {
        chToast(context, "该渠道没有账号")
        onDone()
        return false
    }
    if (targets.isEmpty()) {
        chToast(context, "该渠道不提供积分信息")
        onDone()
        return false
    }
    chToast(context, "正在刷新 " + targets.size + " 个账号积分")
    val ok = java.util.concurrent.atomic.AtomicInteger(0)
    val bad = java.util.concurrent.atomic.AtomicInteger(0)
    val done = java.util.concurrent.atomic.AtomicInteger(0)
    val main = android.os.Handler(android.os.Looper.getMainLooper())
    onProgress(0, targets.size)
    // 最多 4 个号并发，同渠道相邻两个号错开 300ms 发出：比逐个串行快，又不会瞬时打满上游
    val started = runCatching {
        Thread {
            val workers = java.util.concurrent.Executors.newFixedThreadPool(CREDITS_REFRESH_WORKERS)
            val gate = java.util.concurrent.Semaphore(CREDITS_REFRESH_WORKERS)
            var lastProvider = ""
            for (a in targets) {
                if (a.provider == lastProvider) {
                    runCatching { Thread.sleep(CREDITS_SAME_PROVIDER_GAP_MS) }
                }
                lastProvider = a.provider
                if (runCatching { gate.acquire() }.isFailure) return@Thread
                workers.execute {
                    try {
                        main.post { onAccountStart(a) }
                        val info = runCatching { store.refreshCreditsBlocking(a) }.getOrNull()
                        if (info != null) ok.incrementAndGet() else bad.incrementAndGet()
                        val finished = done.incrementAndGet()
                        main.post {
                            onAccountResult(a, info)
                            onProgress(finished, targets.size)
                            onChanged()
                        }
                    } finally {
                        gate.release()
                    }
                }
            }
            workers.shutdown()
            runCatching { workers.awaitTermination(15, java.util.concurrent.TimeUnit.MINUTES) }
            main.post {
                val msg = when {
                    bad.get() == 0 -> "积分已刷新 " + ok.get() + " 个"
                    ok.get() == 0 -> "积分刷新失败：" + bad.get() + " 个账号都没查到，原因见卡片"
                    else -> "积分已刷新 " + ok.get() + " 个，失败 " + bad.get() + " 个"
                }
                chToast(context, msg)
                onDone()
            }
        }.start()
    }.isSuccess
    if (!started) onDone()
    return started
}

private fun startCheckin(
    context: android.content.Context,
    store: AccountStore,
    channelId: String,
    mine: List<Account>,
    isCurrent: () -> Boolean,
    onProgress: (Int, Int) -> Unit,
    onLabelChange: (String) -> Unit,
    onAccountsChanged: () -> Unit,
): Boolean {
    val enabledOnes = mine.filter { it.enabled }
    if (enabledOnes.isEmpty()) {
        chToast(context, "该渠道没有可用账号")
        return false
    }
    // 没有签到快照的账号也算待签：还没查过的号不能因为别的号签了就被当成「都已签过」
    val pending = enabledOnes.count { acc ->
        val ci = acc.checkinInfo
        ci == null || (!ci.checkedInToday && ci.active)
    }
    val done = enabledOnes.count { it.checkinInfo?.checkedInToday == true }
    if (pending == 0 && done > 0) {
        chToast(context, "今天都已经签过了 " + done + " 个账号，明天再来")
        return false
    }
    if (pending == 0) {
        chToast(context, "该渠道 " + enabledOnes.size + " 个账号今天没有可参与的签到")
        return false
    }
    onLabelChange("签到中")
    store.checkinAll(
        provider = channelId,
        onProgress = { done, total -> onProgress(done, total) },
        onDone = { s ->
            // checkinAll 已把结果写回 checkinInfo，标签直接按快照计算。
            onLabelChange(checkinButtonLabel(store, channelId))
            if (!isCurrent()) return@checkinAll
            onAccountsChanged()
            // 签到结束后用并发刷新本渠道全部账号的积分，新领的积分才会显示出来
            refreshCredits(
                context = context,
                store = store,
                mine = enabledOnes,
                onChanged = { if (isCurrent()) onAccountsChanged() },
                onProgress = { _, _ -> },
                onAccountStart = { },
                onAccountResult = { _, _ -> },
                onDone = { },
            )
            // lastCheckinReasons 是 provider -> (uid -> 原因)，这里只取本渠道的原因值
            val reasons = store.lastCheckinReasons[channelId]?.values?.toList().orEmpty()
            chToast(context, checkinSummaryText(s, reasons, channelId))
        },
    )
    return true
}

internal fun sortLabel(mode: Int): String = when (mode) {
    1 -> "积分↓"
    2 -> "积分↑"
    3 -> "状态"
    4 -> "只看有额度"
    else -> "排序"
}

internal fun applySort(accounts: List<Account>, provider: String, mode: Int): List<Account> {
    var mine = accounts.filter { it.provider == provider }
    if (mode == 4) mine = mine.filter { it.credits != 0.0 }
    return when (mode) {
        1 -> mine.sortedByDescending { creditsSortKey(it) }
        2 -> {
            val (hasQuota, noQuota) = mine.partition { it.credits > 0 }
            hasQuota.sortedBy { it.credits } + noQuota.sortedByDescending { it.priority }
        }
        3 -> mine.sortedBy {
            when {
                it.riskActive(System.currentTimeMillis()) ||
                    isCredentialDead(it, System.currentTimeMillis()) -> 0
                System.currentTimeMillis() < it.rateLimitedUntilMs -> 1
                it.enabled -> 2
                else -> 3
            }
        }
        else -> mine
    }
}

internal fun creditsSortKey(a: Account): Double = when {
    a.credits > 0 -> a.credits
    a.credits == 0.0 -> -1.0
    else -> -0.5
}

internal fun checkinButtonLabel(store: AccountStore, provider: String): String {
    val now = System.currentTimeMillis()
    val mine = store.snapshot().filter {
        it.provider == provider && it.enabled && !isCredentialDead(it, now)
    }
    if (mine.isEmpty()) return "签到"
    // 没有签到快照的账号也算待签，避免别的号签完后按钮提前显示「已签」
    val pending = mine.count { acc ->
        val ci = acc.checkinInfo
        ci == null || (!ci.checkedInToday && ci.active)
    }
    val done = mine.count { it.checkinInfo?.checkedInToday == true }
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
