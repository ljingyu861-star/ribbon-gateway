package com.ribbon.gateway.ui.screen.console

import com.ribbon.gateway.ui.screen.channels.creditsSortKey
import com.ribbon.gateway.ui.screen.channels.isCredentialDead
import com.ribbon.gateway.ui.screen.channels.isProblemAccount
import com.ribbon.gateway.ui.screen.channels.channelStats

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbGlassScrollEffects
import com.ribbon.gateway.GatewayService
import com.ribbon.gateway.server.RequestRecord
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.data.ApiKeyStore
import com.ribbon.gateway.data.ModelCatalog
import com.ribbon.gateway.data.NetworkPrefs
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.wbJellyClickable
import com.ribbon.gateway.ui.core.components.WbBadge
import com.ribbon.gateway.ui.core.components.WbBadgeTone
import com.ribbon.gateway.ui.core.components.WbButton
import com.ribbon.gateway.ui.core.components.WbButtonStyle
import com.ribbon.gateway.ui.core.components.WbCard
import com.ribbon.gateway.ui.core.components.WbCardMaterial
import com.ribbon.gateway.ui.screen.logs.InFlightFlowView
import com.ribbon.gateway.ui.screen.logs.buildInFlightRows
import com.ribbon.gateway.ui.screen.logs.currentPortLabel
import androidx.compose.foundation.lazy.itemsIndexed
// 均耗时格式化与日志页共用同一个函数（LogTokens.kt），避免控制台再写一套格式。
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 控制台账号聚合一趟遍历的结果：积分进度与账号健康各计数共用一次扫描。 */
private data class ConsoleAgg(
    val pointCount: Int,
    val queriedCount: Int,
    val totalCredits: Double,
    val usable: Int,
    val risk: Int,
    val dead: Int,
    val cooldown: Int,
    val disabled: Int,
    val expired: Int,
)

class ConsolePage(
    private val onOpenChannels: () -> Unit = {},
    // 跨页传递 provider/uid 复合键，打开对应账号详情。
    private val onOpenAccount: (String) -> Unit = {},
) : WbPage {

    override val title: String = "控制台"

    private var visible by mutableStateOf(false)

    // 网关状态版本号：启停/异常停止时由 stateListeners 递增，驱动界面立即重读。
    private var gateTick by mutableIntStateOf(0)

    override fun onShow() { visible = true }

    override fun onHide() { visible = false }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val tokens = consoleTokens()
        val store = remember { AccountStore.get(context) }
        val scrollState = rememberScrollState()
        val reduceMotion = WbTheme.reduceMotion
        val offsetPx = with(LocalDensity.current) { tokens.gapSm.toPx() }

        androidx.compose.runtime.DisposableEffect(Unit) {
            val listener: () -> Unit = { gateTick++ }
            GatewayService.stateListeners.add(listener)
            onDispose { GatewayService.stateListeners.remove(listener) }
        }

        // 积分显示每 2 秒重读一次账号池版本：刷新积分的结果落池后，卡片数字在 2 秒内跟上。
        val now by produceState(initialValue = System.currentTimeMillis(), visible) {
            if (!visible) return@produceState
            while (visible) {
                value = System.currentTimeMillis()
                delay(CREDITS_TICK_MS)
            }
        }

            val creditsGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
        androidx.compose.runtime.DisposableEffect(Unit) {
            onDispose { creditsGeneration.incrementAndGet() }
        }

        // 账号池快照按 revision 失效：数据没变就复用同一份列表，不每次 tick 重建整组派生。
        // 问题账号（凭据失效 / 风控中 / 凭据已过期且无法续期）在控制台一律不显示，
        // 统一走 isProblemAccount 这一个入口；它们只在「问题账号」页出现。
        val poolRevision = remember(now) { store.pool.revision }
        val accounts = remember(poolRevision, now) {
            store.snapshot().filter { !isProblemAccount(it, now) }
        }
        // 额度只读池内缓存显示；进 Tab 不自动查上游，用户点刷新才查。

        val gateRev = gateTick
        val running = remember(gateRev, now) { GatewayService.isRunning }
        val starting = remember(gateRev, now) { GatewayService.isStarting }
        val startError = remember(gateRev, now) { GatewayService.lastError }
        // 存储降级：状态位在 AccountStore 实例上，读一次即可，不以 now key 周期重读。
        val storageDegraded = remember(store) { store.isStorageDegraded() }
        val port = if (running && GatewayService.port > 0) GatewayService.port
        else NetworkPrefs.port(context)
        val localEndpoint = "127.0.0.1:" + port + "/v1"
        // 网卡枚举在 IO 线程做，可见时每 15s 复查一次（切换 WiFi/流量会换地址）。
        val lanIp by produceState(initialValue = "", context) {
            // 只查一次；网络切换后由页面重新进入或下拉刷新更新，避免每次切页都跑网卡枚举。
            value = withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.ribbon.gateway.data.LanAddress.realIp()
            }
        }
        val lanEndpoint = if (lanIp.isEmpty()) "" else lanIp + ":" + port + "/v1"
        // API Key 来自 SharedPreferences：读一次 + 回前台时重读，不随 tick 轮询。
        val apiKey = remember(context, visible) { ApiKeyStore.get(context) }
        val noKey = remember(context, visible) { ApiKeyStore.isNoKey(context) }

        // 账号聚合拆两段：与时间无关的计数只在账号数据变化时重算；
        // 新鲜额度 / 风控 / 冷却这些随时间翻转的读数才跟 15s tick。
        val staticAgg = remember(accounts) {
            var pointCount = 0
            var queriedCount = 0
            var deadCount = 0
            var disabledCount = 0
            for (a in accounts) {
                val registered = ChannelRegistry.byId(a.provider)
                if (a.enabled && !a.authInvalid && registered?.creditUnit == "积分") {
                    pointCount++
                    if (a.credits >= 0.0) queriedCount++
                }
                // 失效判定读结构化标记（authInvalid/lastErrorKind），不随时间翻转。
                if (isCredentialDead(a, now)) deadCount++
                if (!a.enabled) disabledCount++
            }
            ConsoleAgg(
                pointCount = pointCount,
                queriedCount = queriedCount,
                totalCredits = 0.0,
                usable = 0,
                risk = 0,
                dead = deadCount,
                cooldown = 0,
                disabled = disabledCount,
                expired = 0,
            )
        }
        val agg = remember(accounts, staticAgg, now) {
            var creditSum = 0.0
            var riskCount = 0
            var coolCount = 0
            var usableNow = 0
            var expiredCount = 0
            var deadNow = 0
            for (a in accounts) {
                val registered = ChannelRegistry.byId(a.provider)
                if (a.enabled && !a.authInvalid && registered?.creditUnit == "积分" &&
                    a.creditsCheckedAtMs > 0 && now - a.creditsCheckedAtMs < 6 * 3600_000L) {
                    creditSum += a.credits.coerceAtLeast(0.0)
                }
                // 互斥分类：停用 > 失效 > 过期 > 风控 > 冷却 > 可用，各项之和等于账号总数
                when {
                    !a.enabled -> Unit
                    isCredentialDead(a, now) -> deadNow++
                    registered == null || !store.isCredentialUsable(a) -> expiredCount++
                    a.riskActive(now) -> riskCount++
                    now < a.rateLimitedUntilMs -> coolCount++
                    else -> usableNow++
                }
            }
            staticAgg.copy(
                totalCredits = creditSum,
                usable = usableNow,
                risk = riskCount,
                dead = deadNow,
                cooldown = coolCount,
                expired = expiredCount,
            )
        }
        val unqueried = agg.pointCount - agg.queriedCount
        // totalCredits 只在点刷新时从上游拉；查询时间随账号数据变化更新
        val creditsCheckedAt = remember(poolRevision) { store.lastCreditsCheckedAtMs() }
        // 「从没探测过」的判定：失败分类在 Account.lastErrorKind，
        // 没有任何错误分类且从没查到过额度 = 还没探测过。
        val allUnknown = accounts.isNotEmpty() &&
            accounts.all { it.lastErrorKind == null && it.creditsCheckedAtMs == 0L }

        // 今日维度唯一来源：DailyLogStore.rangeStats(1)。
        // 与 LogsPage（StatCard）和 MorePage 用同一个入口，不在这里另算一套：
        // 双来源必然漂移，今日命中率/均耗时也只有 DayStats 有。
        val today = remember(now) { com.ribbon.gateway.data.DailyLogStore.rangeStats(1) }

        val hasAccounts = accounts.isNotEmpty()
        val hasRequested = GatewayService.totalRequests > 0

        var missingShown by remember { mutableStateOf(false) }

        var creditsProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }

        Box(Modifier.fillMaxSize()) {
            CcAmbientBackdrop(tokens)

            WbGlassScrollEffects(scrolling = scrollState.isScrollInProgress) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(
                        start = tokens.pageMargin,
                        end = tokens.pageMargin,
                        top = tokens.pageTopSpace,
                        bottom = tokens.navSpace + tokens.gapLg,
                    ),
            ) {
                CcText(
                    text = title,
                    style = tokens.title,
                    color = tokens.textPrimary,
                    weight = FontWeight.Bold,
                    maxLines = 1,
                    modifier = introModifier(0, reduceMotion, offsetPx),
                )
                Spacer(Modifier.height(tokens.gapMd))

                HeroCard(
                    tokens = tokens,
                    modifier = introModifier(1, reduceMotion, offsetPx),
                    running = running,
                    starting = starting,
                    startError = startError,
                    storageDegraded = storageDegraded,
                    uptime = if (running) formatUptime(GatewayService.startedAt, now) else "",
                    creditsTotal = agg.totalCredits,
                    creditsCheckedAt = creditsCheckedAt,
                    creditsDone = agg.queriedCount,
                    unqueriedCount = unqueried,
                    localEndpoint = localEndpoint,
                    lanEndpoint = lanEndpoint,
                    apiKey = if (noKey) "" else apiKey,
                    noKey = noKey,
                    onToggle = { toggleGateway(context, store) },
                    onCopyEndpoint = { copyText(context, "端点", "http://" + it) },
                    onCopyKey = { copyText(context, "API Key", apiKey) },
                    onShowMissing = { if (unqueried > 0) missingShown = true },
                    onRefreshCredits = {
                        if (running && creditsProgress == null) {
                            creditsProgress = 0 to 0
                            refreshAllCredits(
                                context = context,
                                store = store,
                                generation = creditsGeneration.incrementAndGet(),
                                isCurrent = { creditsGeneration.get() == it },
                                onProgress = { d, t -> creditsProgress = d to t },
                                onDone = { creditsProgress = null },
                            )
                        }
                    },
                    creditsRefreshing = creditsProgress,
                )

                Spacer(Modifier.height(tokens.cardGap))
                OverviewCard(
                    tokens = tokens,
                    modifier = introModifier(2, reduceMotion, offsetPx),
                    usable = agg.usable,
                    allUnknown = allUnknown,
                    accountCount = accounts.size,
                    today = today,
                disabledCount = agg.disabled,
                expiredCount = agg.expired,
                    riskCount = agg.risk,
                    authCount = agg.dead,
                    cooldownCount = agg.cooldown,
                    onOpenChannels = onOpenChannels,
                )

                Spacer(Modifier.height(tokens.cardGap))
                CandidatesCard(
                    tokens = tokens,
                    modifier = introModifier(8, reduceMotion, offsetPx),
                    store = store,
                    now = now,
                )

                Spacer(Modifier.height(tokens.cardGap))
                ChannelQuotaCard(
                    tokens = tokens,
                    modifier = introModifier(9, reduceMotion, offsetPx),
                    store = store,
                    accounts = accounts,
                    now = now,
                )

                Spacer(Modifier.height(tokens.cardGap))
                ModelSummaryCard(
                    tokens = tokens,
                    modifier = introModifier(10, reduceMotion, offsetPx),
                    context = context,
                    now = now,
                )

                if (!hasAccounts) {
                    Spacer(Modifier.height(tokens.cardGap))
                    GuideImportCard(
                        tokens = tokens,
                        modifier = introModifier(3, reduceMotion, offsetPx),
                        onOpenChannels = onOpenChannels,
                    )
                } else if (!hasRequested) {
                    Spacer(Modifier.height(tokens.cardGap))
                    GuideClientCard(
                        tokens = tokens,
                        modifier = introModifier(4, reduceMotion, offsetPx),
                        running = running,
                        localEndpoint = localEndpoint,
                        lanEndpoint = lanEndpoint,
                        apiKey = if (noKey) "" else apiKey,
                        noKey = noKey,
                        now = now,
                        onCopyEndpoint = { copyText(context, "端点", "http://" + it) },
                        onCopyKey = { copyText(context, "API Key", apiKey) },
                    )
                }

                if (GatewayService.tokenSamples.isNotEmpty() && GatewayService.totalTokens > 0) {
                    Spacer(Modifier.height(tokens.cardGap))
                    TokenCard(
                        tokens = tokens,
                        modifier = introModifier(5, reduceMotion, offsetPx),
                        total = GatewayService.totalTokens,
                        inTokens = GatewayService.inTokens,
                        outTokens = GatewayService.outTokens,
                        cachedTokens = GatewayService.cachedTokens,
                        cachedSamples = GatewayService.cachedSamples.size.toLong(),
                        todayTokens = GatewayService.todayTokens,
                        samples = GatewayService.tokenSamples.size.toLong(),
                    )
                }

                // 在途/最近请求按数据版本 key：请求计数或缓冲条数没变就复用上次的行，
                // 账号昵称表只在账号数据变化时重建（传给 buildInFlightRows 的 store 内部读快照）。
                val recordsVersion = remember(now) {
                    GatewayService.totalRequests * 1_000_003L +
                        (GatewayService.records.size + GatewayService.failedRecords.size) * 31L
                }
                val (flowRows, flowExtra) = remember(recordsVersion, poolRevision) {
                    buildInFlightRows(store)
                }
                if (flowRows.isNotEmpty()) {
                    Spacer(Modifier.height(tokens.cardGap))
                    WbCard(
                        modifier = introModifier(6, reduceMotion, offsetPx),
                        material = WbCardMaterial.Translucent,
                    ) {
                        InFlightFlowView(
                            rows = flowRows,
                            portLabel = currentPortLabel(context),
                            modifier = Modifier.fillMaxWidth(),
                            extra = flowExtra,
                            active = visible,
                        )
                    }
                }

                val recent = remember(recordsVersion) { GatewayService.records.toList().take(5) }
                if (recent.isNotEmpty()) {
                    Spacer(Modifier.height(tokens.cardGap))
                    RecentCard(tokens, introModifier(7, reduceMotion, offsetPx), recent)
                }
            }
            }
        }

        if (missingShown) {
            // 与 unqueried 计数同一过滤口径：只列积分渠道里未查到额度的号
            val missing = accounts.filter {
                it.enabled && !it.authInvalid &&
                    ChannelRegistry.byId(it.provider)?.creditUnit == "积分" &&
                    it.credits < 0.0
            }
            CcMissingAccountsDialog(
                tokens = tokens,
                accounts = missing,
                onOpenAccount = { uid ->
                    missingShown = false
                    onOpenAccount(uid)
                },
                onDismiss = { missingShown = false },
            )
        }
    }
}


@Composable
private fun HeroCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    running: Boolean,
    starting: Boolean,
    startError: String,
    storageDegraded: Boolean,
    uptime: String,
    creditsTotal: Double,
    creditsCheckedAt: Long,
    creditsDone: Int,
    unqueriedCount: Int,
    localEndpoint: String,
    lanEndpoint: String,
    apiKey: String,
    noKey: Boolean,
    onToggle: () -> Unit,
    onCopyEndpoint: (String) -> Unit,
    onCopyKey: () -> Unit,
    onShowMissing: () -> Unit,
    onRefreshCredits: () -> Unit,
    creditsRefreshing: Pair<Int, Int>?,
) {
    val shape = remember(tokens.radiusCard) { WbShapes.continuous(tokens.radiusCard) }

    // 状态文案：启动中/运行中/存储降级/启动失败/未启动；存储降级与运行中可并存。
    val statusText = when {
        storageDegraded && running -> "运行中 · 存储降级"
        storageDegraded -> "存储降级"
        running -> "运行中"
        starting -> "启动中"
        startError.isNotEmpty() -> "启动失败"
        else -> "未启动"
    }
    val statusColor = when {
        storageDegraded -> tokens.warn
        running -> tokens.textSecondary
        starting -> tokens.textSecondary
        startError.isNotEmpty() -> tokens.bad
        else -> tokens.textTertiary
    }

    com.ribbon.gateway.ui.core.components.GlassSurface(
        backdrop = com.ribbon.gateway.ui.core.LocalGlassBackdrop.current,
        shape = shape,
        tint = tokens.wbColors.card,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(tokens.cardPadding)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                com.ribbon.gateway.ui.core.components.WbStatusDot(
                    color = when {
                        storageDegraded -> tokens.warn
                        running -> tokens.ok
                        starting -> tokens.accent
                        startError.isNotEmpty() -> tokens.bad
                        else -> tokens.textTertiary
                    },
                    active = starting,
                )
                CcText(
                    text = statusText,
                    style = tokens.caption,
                    color = statusColor,
                    maxLines = 1,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = tokens.gapSm),
                )
                if (uptime.isNotEmpty()) {
                    CcText(
                        text = uptime,
                        style = tokens.caption,
                        color = tokens.textTertiary,
                        monospace = true,
                        maxLines = 1,
                    )
                }
            }

            if (creditsDone > 0) {
                // 积分旁只留「积分」二字，不挂时间词 —— 要刷新点下面的按钮。
                Row(
                    Modifier.padding(top = tokens.gapLg),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    CcText(
                        text = formatCredits(creditsTotal),
                        style = tokens.stat,
                        color = tokens.textPrimary,
                        maxLines = 1,
                    )
                    CcText(
                        text = "积分",
                        style = tokens.caption,
                        color = tokens.textTertiary,
                        maxLines = 1,
                        modifier = Modifier.padding(start = tokens.gapXs, bottom = tokens.gapXxs),
                    )
                }
                // 异常态副标题的文案来源。**正常态返回空串**：
                // 正常态不挂说明文字；异常提示保留 —— 那是用户要采取行动的
                // （点 onShowMissing 看缺哪些号）。
                val subBase = when {
                    unqueriedCount > 0 -> unqueriedCount.toString() + " 个账号余额未获取"
                    creditsTotal <= 0.0 -> "额度均已用尽"
                    else -> ""
                }
                // 副标题只在**异常态**出现（余额未获取 / 已用尽），正常时整块不渲染 ——
                // 正常态的用户要看的就是「766,291.43 积分 · 刚刚」这一行，不该再多一行字。
                // 时间词已并进上面「积分」那个标签（见 :积分标签），这里不再重复。
                if (subBase.isNotEmpty()) {
                    CcText(
                        text = subBase,
                        style = tokens.caption,
                        color = if (unqueriedCount > 0) tokens.warn else tokens.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .padding(top = tokens.gapXxs)
                            .then(
                                if (unqueriedCount > 0) {
                                    // 热区≥44dp：heightIn 在 clickable 之前。
                                    Modifier
                                        .heightIn(min = tokens.touchMin)
                                        .wbJellyClickable { onShowMissing() }
                                } else Modifier
                            ),
                    )
                }
            }


            if (!running && !starting && startError.isNotEmpty()) {
                CcText(
                    text = gatewayErrorText(startError),
                    style = tokens.caption,
                    color = tokens.bad,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = tokens.gapSm),
                )
            }

            // 存储降级独立提示行（可发生在运行中）：给后果与两个恢复出口（重启 / 登录导入账号）
            if (storageDegraded) {
                CcText(
                    text = "账号存储已降级：改动暂时只存在内存，重启会丢失。" +
                        "重启 App，或到渠道页登录/导入一个账号可尝试恢复；若仍降级请检查存储空间。",
                    style = tokens.caption,
                    color = tokens.warn,
                    modifier = Modifier.padding(top = tokens.gapSm),
                )
            }

            CcDivider(tokens, Modifier.padding(top = tokens.gapMd))

            CcKeyValueRow(
                tokens = tokens,
                label = "本机地址",
                value = localEndpoint,
                onClick = { onCopyEndpoint(localEndpoint) },
            )
            if (lanEndpoint.isNotEmpty()) {
                CcKeyValueRow(
                    tokens = tokens,
                    label = "局域网地址",
                    value = lanEndpoint,
                    onClick = { onCopyEndpoint(lanEndpoint) },
                )
            }
            if (apiKey.isNotEmpty()) {
                CcKeyValueRow(
                    tokens = tokens,
                    label = "API 密钥",
                    value = apiKey,
                    onClick = onCopyKey,
                )
            } else {
                CcKeyValueRow(
                    tokens = tokens,
                    label = "API 密钥",
                    value = if (noKey) "未启用 · 已开启无 Key 调用" else "未配置 API 密钥",
                )
            }

            val refreshing = creditsRefreshing
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = tokens.gapLg),
                horizontalArrangement = Arrangement.spacedBy(tokens.gapSm),
            ) {
                WbButton(
                    text = when {
                        running -> "暂停网关"
                        starting -> "启动中"
                        else -> "启动网关"
                    },
                    onClick = onToggle,
                    enabled = !starting,
                    busy = starting,
                    modifier = Modifier.weight(1f),
                    style = if (running) WbButtonStyle.Secondary else WbButtonStyle.Primary,
                    fillWidth = true,
                )
                WbButton(
                    text = when {
                        refreshing != null -> {
                            val (d, t) = refreshing
                            "刷新中 " + d + "/" + t
                        }
                        !running -> "刷新积分 · 需启动"
                        else -> "刷新积分"
                    },
                    onClick = onRefreshCredits,
                    enabled = running && refreshing == null,
                    busy = refreshing != null,
                    style = WbButtonStyle.Secondary,
                    modifier = Modifier.weight(1f),
                    fillWidth = true,
                )
            }
            if (refreshing != null) {
                Spacer(Modifier.height(tokens.gapSm))
                com.ribbon.gateway.ui.core.components.WbRefreshProgress(
                    done = refreshing.first,
                    total = refreshing.second,
                )
            }
            if (!running) {
                Spacer(Modifier.height(tokens.gapXs))
                CcText(
                    text = "启动网关后可刷新各家账号的积分额度",
                    style = tokens.micro,
                    color = tokens.textTertiary,
                    maxLines = 2,
                )
            }
        }
    }
}

@Composable
private fun OverviewCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    usable: Int,
    allUnknown: Boolean,
    accountCount: Int,
    /** 今日汇总。唯一来源 = DailyLogStore.rangeStats(1)，与日志页同源。 */
    today: com.ribbon.gateway.data.DayStats,
    riskCount: Int,
    authCount: Int,
    cooldownCount: Int,
    disabledCount: Int,
    expiredCount: Int,
    onOpenChannels: () -> Unit,
) {
    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            CcStatCell(
                tokens = tokens,
                value = usable.toString(),
                label = if (allUnknown) "可用·未探测" else "可用",
                modifier = Modifier.weight(1f),
            )
            CcStatDivider(tokens)
            CcStatCell(
                tokens = tokens,
                value = accountCount.toString(),
                label = "账号",
                modifier = Modifier.weight(1f),
            )
            CcStatDivider(tokens)
            // 第三格放「今日请求」，标签直接写明「今日」；累计数降为同行小字。
            // 同屏数字口径必须自洽：不能一格累计、一格今日却都不标。
            // 今日数取 today.requests（DayStats）。
            CcStatCell(
                tokens = tokens,
                value = today.requests.toString(),
                label = "今日请求",
                modifier = Modifier.weight(1f),
            )
            CcStatDivider(tokens)
            // 第四格：缓存命中率，与第三格同为今日口径（today.tokensCached / today.tokensIn）。
            // label 不标「今日」—— 四格整体都是今日口径，只给一格标注反而暗示其余三格不是。
            //
            // 分母是 tokensIn（输入）不是 tokensTotal（输入+输出）：缓存只可能命中输入，
            // 与累计侧 lifetimeCacheHitPercent 用 inTokens 同源。别按 tokensTotal 去「修」DailyStats。
            // 无样本时返回 null → 显示「—」，不显示 0（0 会被读成「真的 0% 命中」）。
            val todayCacheRate: Int? = today.cacheHitPercent
            CcRingStatCell(
                tokens = tokens,
                percent = todayCacheRate,
                label = "缓存命中",
                modifier = Modifier.weight(1f),
                color = when {
                    todayCacheRate == null -> tokens.divider
                    todayCacheRate >= 50 -> tokens.ok
                    todayCacheRate >= 20 -> tokens.warn
                    else -> tokens.bad
                },
            )
        }

        if (accountCount > 0 && !allUnknown) {
            CcDivider(tokens, Modifier.padding(vertical = tokens.gapMd))
            CcText(
                text = "可用 " + usable + " · 停用 " + disabledCount + " · 风控 " + riskCount +
                    " · 失效 " + authCount + " · 冷却 " + cooldownCount + " · 过期 " + expiredCount,
                style = tokens.caption,
                color = tokens.textTertiary,
                maxLines = 2,
            )
            // 不重复展示「今日 N 请求 · 失败 · 均耗时」「累计 N 请求 · 命中」：
            // 四格已有今日请求/缓存命中；要看明细去日志页统计视图。
            if (authCount > 0) {
                Row(
                    Modifier
                        .padding(top = tokens.gapXs)
                        .heightIn(min = tokens.touchMin)
                        .wbJellyClickable { onOpenChannels() },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    WbBadge(
                        text = authCount.toString() + " 个需重新登录",
                        tone = WbBadgeTone.Accent,
                    )
                    CcText(
                        text = "去渠道页 ›",
                        style = tokens.caption,
                        color = tokens.textPrimary,
                        weight = FontWeight.Medium,
                        maxLines = 1,
                        modifier = Modifier.padding(start = tokens.gapSm),
                    )
                }
            }
        }
    }
}

/**
 * 候选号卡片：对当前模型做一次 `Router.resolve`，只读展示候选账号的状态分布。
 *
 * 「当前模型」取最近一次请求用的模型；没有请求记录时退回模型目录的第一个 key。
 * 只读：不消费熔断许可、不写粘性（sessionKey 传空串）。
 */
@Composable
private fun CandidatesCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    store: AccountStore,
    now: Long,
) {
    val modelRaw = remember(now) {
        val last = GatewayService.records.firstOrNull()
        if (last != null) last.provider + "/" + last.model
        else ModelCatalog.allKeys().firstOrNull().orEmpty()
    }
    val router = remember(store) {
        com.ribbon.gateway.server.Router(
            store.pool,
            breakers = com.ribbon.gateway.data.Breakers.default,
        )
    }
    val resolution = remember(modelRaw, now, store.pool.revision) {
        router.resolve(modelRaw, "")
    }
    val candidates = resolution.candidates
    val usable = candidates.count { it.isAvailable && store.isCredentialUsable(it) }
    val cooling = candidates.count { acc ->
        now < acc.rateLimitedUntilMs ||
            (resolution.model.isNotEmpty() && acc.modelCooling(resolution.model, now))
    }
    val breakerOpen = candidates.count { acc ->
        com.ribbon.gateway.data.Breakers.default
            .breakerFor(acc.provider, acc.uid).current !=
            com.ribbon.gateway.data.BreakerState.CLOSED
    }
    val risk = candidates.count { it.riskActive(now) }

    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        CcGroupTitle(tokens, "候选号")
        if (modelRaw.isEmpty()) {
            CcText(
                text = "还没有模型可解析",
                style = tokens.caption,
                color = tokens.textTertiary,
                maxLines = 1,
            )
        } else {
            CcText(
                text = modelRaw,
                style = tokens.micro,
                color = tokens.textTertiary,
                monospace = true,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = tokens.gapSm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CcStatCell(
                    tokens = tokens,
                    value = candidates.size.toString(),
                    label = "候选",
                    modifier = Modifier.weight(1f),
                )
                CcStatDivider(tokens)
                CcStatCell(
                    tokens = tokens,
                    value = usable.toString(),
                    label = "可用",
                    modifier = Modifier.weight(1f),
                    valueColor = if (usable > 0) tokens.ok else tokens.bad,
                )
                CcStatDivider(tokens)
                CcStatCell(
                    tokens = tokens,
                    value = cooling.toString(),
                    label = "冷却中",
                    modifier = Modifier.weight(1f),
                    valueColor = if (cooling > 0) tokens.warn else tokens.textPrimary,
                )
                CcStatDivider(tokens)
                CcStatCell(
                    tokens = tokens,
                    value = breakerOpen.toString(),
                    label = "熔断中",
                    modifier = Modifier.weight(1f),
                    valueColor = if (breakerOpen > 0) tokens.warn else tokens.textPrimary,
                )
                CcStatDivider(tokens)
                CcStatCell(
                    tokens = tokens,
                    value = risk.toString(),
                    label = "风控中",
                    modifier = Modifier.weight(1f),
                    valueColor = if (risk > 0) tokens.bad else tokens.textPrimary,
                )
            }
        }
    }
}

/**
 * 渠道卡片：各渠道的可用账号数与额度合计，按额度降序。
 *
 * 计数与渠道页同一入口（channelStats），只读、点击不跳转。
 */
@Composable
private fun ChannelQuotaCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    store: AccountStore,
    accounts: List<Account>,
    now: Long,
) {
    val channels = remember { ChannelRegistry.all() }
    val stats = remember(accounts, now, store) {
        channelStats(channels, accounts, now, store.pool)
    }
    val rows = remember(channels, stats) {
        channels.mapNotNull { ch ->
            val s = stats[ch.id] ?: return@mapNotNull null
            if (s.total == 0) null else ch.id to s
        }.sortedByDescending { it.second.creditSum }
    }

    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        CcGroupTitle(tokens, "渠道")
        if (rows.isEmpty()) {
            CcText(
                text = "还没有账号",
                style = tokens.caption,
                color = tokens.textTertiary,
                maxLines = 1,
            )
        } else {
            rows.forEachIndexed { index, row ->
                if (index > 0) {
                    CcDivider(tokens, Modifier.padding(vertical = tokens.gapXxs))
                }
                val channelId = row.first
                val s = row.second
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CcText(
                        text = ChannelRegistry.labelOf(channelId).ifEmpty { channelId },
                        style = tokens.caption,
                        color = tokens.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    CcText(
                        text = "可用 " + s.usable + "/" + s.total,
                        style = tokens.micro,
                        color = tokens.textTertiary,
                        maxLines = 1,
                    )
                    CcText(
                        // 额度未全部查到的渠道加「+」，与渠道页同一写法
                        text = formatCredits(s.creditSum) +
                            if (s.creditKnown < s.total) "+" else "",
                        style = tokens.caption,
                        color = if (s.creditSum > 0) tokens.textSecondary else tokens.warn,
                        maxLines = 1,
                        modifier = Modifier.padding(start = tokens.gapSm),
                    )
                }
            }
        }
    }
}

/**
 * 模型卡片：模型目录里的模型总数 / 可用数 / 来源渠道数。
 *
 * 可用 = 未被标记为已下线（ModelPrefs.isModelGone）。只读、点击不跳转。
 */
@Composable
private fun ModelSummaryCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    context: Context,
    now: Long,
) {
    val keys = remember(now) { ModelCatalog.allKeys() }
    val providers = remember(keys) { keys.map { it.substringBefore('/') }.distinct().size }
    val usable = remember(keys, context) {
        keys.count { !com.ribbon.gateway.data.ModelPrefs.isModelGone(context, it) }
    }

    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        CcGroupTitle(tokens, "模型")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            CcStatCell(
                tokens = tokens,
                value = keys.size.toString(),
                label = "模型总数",
                modifier = Modifier.weight(1f),
            )
            CcStatDivider(tokens)
            CcStatCell(
                tokens = tokens,
                value = usable.toString(),
                label = "可用",
                modifier = Modifier.weight(1f),
                valueColor = if (usable > 0) tokens.ok else tokens.textPrimary,
            )
            CcStatDivider(tokens)
            CcStatCell(
                tokens = tokens,
                value = providers.toString(),
                label = "来源渠道",
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun GuideImportCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    onOpenChannels: () -> Unit,
) {
    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
            CcText(
                text = "导入账号",
                style = tokens.label,
                color = tokens.textPrimary,
                weight = FontWeight.SemiBold,
                maxLines = 1,
            )
            CcText(
                text = "在「渠道」页选择平台，登录或导入账号文件。" +
                    "支持 Trae / WorkBuddy / Loomy 等渠道，" +
                    "同一渠道可加多个账号，按路由组策略调度。",
                style = tokens.caption,
                color = tokens.textSecondary,
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WbButton(
                    text = "去渠道页",
                    onClick = onOpenChannels,
                    style = WbButtonStyle.Secondary,
                )
                CcText(
                    text = "›",
                    style = tokens.label,
                    color = tokens.textPrimary,
                    modifier = Modifier.padding(start = tokens.gapXs),
                )
            }
    }
}

@Composable
private fun GuideClientCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    running: Boolean,
    localEndpoint: String,
    lanEndpoint: String,
    apiKey: String,
    noKey: Boolean,
    now: Long,
    onCopyEndpoint: (String) -> Unit,
    onCopyKey: () -> Unit,
) {
    val endpoint = if (lanEndpoint.isNotEmpty()) lanEndpoint else localEndpoint

    val modelKeys = remember(now) { ModelCatalog.allKeys() }
    var modelsExpanded by remember { mutableStateOf(false) }

    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        CcText(
            text = "接入客户端",
            style = tokens.label,
            color = tokens.textPrimary,
            weight = FontWeight.SemiBold,
            maxLines = 1,
        )
        CcText(
            text = "把下面的地址填进任意支持 OpenAI 协议的客户端，" +
                "Cherry Studio / Chatbox / NextChat / Dify / 自写脚本均可。",
            style = tokens.caption,
            color = tokens.textSecondary,
        )

        CcDivider(tokens, Modifier.padding(vertical = tokens.gapXs))

        Row(
            Modifier.fillMaxWidth().heightIn(min = tokens.touchMin),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CcText(
                text = "端点",
                style = tokens.caption,
                color = tokens.textTertiary,
                maxLines = 1,
            )
            CcText(
                text = if (running) "http://" + endpoint else "启动网关后可用",
                style = tokens.caption,
                color = if (running) tokens.textSecondary else tokens.textTertiary,
                monospace = running,
                maxLines = 2,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = tokens.gapMd, top = tokens.gapSm, bottom = tokens.gapSm),
            )
            if (running) {
                GuideCopyChip(tokens, "复制") { onCopyEndpoint(endpoint) }
            }
        }

        if (apiKey.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = tokens.touchMin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CcText(
                    text = "密钥",
                    style = tokens.caption,
                    color = tokens.textTertiary,
                    maxLines = 1,
                )
                CcText(
                    text = apiKey,
                    style = tokens.caption,
                    color = tokens.textSecondary,
                    monospace = true,
                    maxLines = 2,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = tokens.gapMd, top = tokens.gapSm, bottom = tokens.gapSm),
                )
                GuideCopyChip(tokens, "复制", onCopyKey)
            }
        } else {
            CcText(
                text = if (noKey) "密钥：未启用 · 已开启无 Key 调用" else "密钥：未配置 API 密钥",
                style = tokens.caption,
                color = tokens.textTertiary,
            )
        }

        CcDivider(tokens, Modifier.padding(vertical = tokens.gapXs))

        if (modelKeys.isEmpty()) {
            CcText(
                text = "网关启动后会拉取可用模型",
                style = tokens.caption,
                color = tokens.textTertiary,
                maxLines = 1,
            )
        } else {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = tokens.touchMin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CcText(
                    text = if (modelsExpanded) "收起模型列表" else "查看模型列表",
                    style = tokens.caption,
                    color = tokens.textPrimary,
                    weight = FontWeight.Medium,
                    maxLines = 1,
                    modifier = Modifier
                        // 热区≥44dp：heightIn 在 clickable 之前。
                        .heightIn(min = tokens.touchMin)
                        .clip(WbShapes.continuous(tokens.radiusButton))
                        .wbJellyClickable { modelsExpanded = !modelsExpanded }
                        .padding(vertical = tokens.gapSm),
                )
                CcText(
                    text = "›",
                    style = tokens.caption,
                    color = tokens.textPrimary,
                    modifier = Modifier.padding(start = tokens.gapXs),
                )
                CcText(
                    text = modelKeys.size.toString() + " 个",
                    style = tokens.caption,
                    color = tokens.textTertiary,
                    maxLines = 1,
                    modifier = Modifier.padding(start = tokens.gapSm),
                )
            }
            if (modelsExpanded) {
                // 展开区用限高 LazyColumn：几百个模型时只组合可见行，不整列表全部组合
                val sorted = remember(modelKeys) { modelKeys.sorted() }
                val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                WbGlassScrollEffects(scrolling = listState.isScrollInProgress) {
                androidx.compose.foundation.lazy.LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                ) {
                    itemsIndexed(sorted) { index, key ->
                        if (index > 0) {
                            CcDivider(tokens, Modifier.padding(vertical = tokens.gapXxs))
                        }
                        GuideModelRow(tokens, key)
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun GuideModelRow(tokens: ConsoleTokens, key: String) {
    val provider = key.substringBefore('/')
    val modelId = key.substringAfterLast('/')
    val channelName = ChannelRegistry.labelOf(provider)
    val modelName = ModelCatalog.entryOf(provider, modelId)?.name?.takeIf { it.isNotEmpty() }
        ?: modelId
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CcText(
            text = if (channelName.isEmpty()) provider else channelName,
            style = tokens.micro,
            color = tokens.textTertiary,
            maxLines = 1,
        )
        CcText(
            text = modelName,
            style = tokens.micro,
            color = tokens.textSecondary,
            monospace = true,
            maxLines = 1,
            modifier = Modifier
                .weight(1f)
                .padding(start = tokens.gapSm),
        )
    }
}

@Composable
private fun GuideCopyChip(
    tokens: ConsoleTokens,
    text: String,
    onClick: () -> Unit,
) {
    CcText(
        text = text,
        style = tokens.caption,
        color = tokens.textPrimary,
        weight = FontWeight.Medium,
        maxLines = 1,
        modifier = Modifier
            // 热区≥44dp：heightIn 在 clickable 之前。
            .heightIn(min = tokens.touchMin)
            .clip(WbShapes.continuous(tokens.radiusButton))
            .wbJellyClickable { onClick() }
            .padding(horizontal = tokens.gapSm, vertical = tokens.gapSm),
    )
}

@Composable
private fun TokenCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    total: Long,
    inTokens: Long,
    outTokens: Long,
    cachedTokens: Long,
    cachedSamples: Long,
    todayTokens: Long,
    samples: Long,
) {
    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        CcGroupTitle(tokens, "累计 token")
        CcText(
            text = formatTokenCount(total.toDouble()),
            style = tokens.stat,
            color = tokens.textPrimary,
            maxLines = 1,
        )
        val cachedText = if (cachedSamples > 0) {
            " · 缓存命中 " + formatTokenCount(cachedTokens.toDouble())
        } else ""
        CcText(
            text = "输入 " + formatTokenCount(inTokens.toDouble()) + cachedText +
                " · 输出 " + formatTokenCount(outTokens.toDouble()),
            style = tokens.caption,
            color = tokens.textSecondary,
        )
        if (todayTokens > 0) {
            CcText(
                text = "今日 " + formatTokenCount(todayTokens.toDouble()),
                style = tokens.caption,
                color = tokens.textTertiary,
            )
        }
        CcText(
            text = "平均每次 " + formatTokenCount(total.toDouble() / samples) +
                " · " + samples + " 条有值",
            style = tokens.caption,
            color = tokens.textTertiary,
        )
    }
}

@Composable
private fun RecentCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    records: List<RequestRecord>,
) {
    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        CcGroupTitle(tokens, "最近请求")
        records.forEachIndexed { index, r ->
            if (index > 0) {
                CcDivider(tokens, Modifier.padding(vertical = tokens.gapXxs))
            }
            // 三档与日志页共用 requestLevelOf
            val level = com.ribbon.gateway.ui.screen.logs.requestLevelOf(
                com.ribbon.gateway.ui.screen.logs.RequestLevelInput(
                    ok = r.ok,
                    aborted = r.aborted,
                    localIncomplete = r.localIncomplete,
                    localConfigIssue = r.localConfigIssue,
                    breakerSkipped = r.breakerSkipped,
                    detail = r.detail,
                    errorText = r.errorText,
                ),
            )
            // 一行式：左 label（渠道 · 模型）+ 右 meta（耗时 · token）。
            // label 用 weight(1f) 吃掉剩余宽度，meta 自然宽靠右。
            // label 过长时按 Ellipsis 截**模型名尾部**（渠道名比模型名后缀更重要）。
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CcText(
                    text = recentLabel(r),
                    style = tokens.caption,
                    color = tokens.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                CcText(
                    text = recentMeta(r),
                    style = tokens.caption,
                    color = when (level) {
                        com.ribbon.gateway.ui.screen.logs.RequestLevel.OK -> tokens.textTertiary
                        com.ribbon.gateway.ui.screen.logs.RequestLevel.WARN -> tokens.warn
                        com.ribbon.gateway.ui.screen.logs.RequestLevel.ERROR -> tokens.bad
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = tokens.gapSm),
                )
            }
        }
    }
}


/**
 * 列表项右侧元信息：`5203ms · 198.5K tok`，失败时追加 `· 失败`。
 *
 * 耗时在前、token 在后，裸毫秒不缩写。缓存命中率/首字节/耗时分段等明细
 * 日志页详情已有，列表不重复。
 *
 * totalTokens 为 null 时省略 token 部分（不写「0 tok」：null 是上游没报）。
 */
private fun recentMeta(r: RequestRecord): String =
    recentMetaLine(
        // 0 = 上游没报 usage：传 null 省略 token 段，不显示「0 tok」。
        r.totalTokens.takeIf { it > 0L }?.toInt(),
        r.durationMs,
        // 文案与颜色同源：非故障的几类不说「失败」，否则红色降成黄色但字还说失败，自相矛盾。
        status = when {
            r.aborted -> "中止"
            r.breakerSkipped -> "熔断跳过"
            r.localIncomplete -> "本地未完成"
            !r.ok -> "失败"
            else -> ""
        },
    )

private fun recentLabel(r: RequestRecord): String {
    val providerLabel = ChannelRegistry.labelOf(r.provider)
    val niceName = ModelCatalog.entryOf(r.provider, r.model)?.name?.takeIf { it.isNotEmpty() }
        ?: r.model
    // 只显示「渠道 · 模型」，不加组名前缀：
    // 组名不属于列表项「找到这条」需要的字段，跨组明细去日志里查。
    return if (providerLabel.isEmpty()) niceName else providerLabel + " · " + niceName
}

/** 积分卡片的重读间隔：只重读账号池版本，不发网络请求。 */
private const val CREDITS_TICK_MS = 2_000L

/** 全渠道刷新积分的并发数。 */
private const val CREDITS_WORKERS = 12

/** 同渠道相邻两个号之间的间隔。 */
private const val CREDITS_STAGGER_MS = 300L

/** 同渠道相邻两个号的发出间隔，避免瞬时打满上游。 */

/** 整轮刷新的兜底时限（分钟）；到点把没结算的号记为失败并收尾。 */
private const val CREDITS_ALL_TIMEOUT_MIN = 20L

private fun refreshAllCredits(
    context: Context,
    store: AccountStore,
    generation: Long,
    isCurrent: (Long) -> Boolean,
    onProgress: (Int, Int) -> Unit,
    onDone: () -> Unit,
) {
    // 刷新顺序与渠道页一致：渠道按积分总和从高到低，渠道内账号按积分从高到低
    val snapshot = store.snapshot()
    val channelCreditSum = snapshot.groupBy { it.provider }
        .mapValues { (_, list) -> list.filter { it.credits >= 0 }.sumOf { it.credits } }
    val targets = snapshot.filter { a ->
        a.enabled && com.ribbon.gateway.channel.ChannelRegistry.of(a)?.supportsCredits != false &&
            // 问题账号不参与批量刷新（统一走 isProblemAccount）
            !isProblemAccount(a)
    }.sortedWith(
        compareByDescending<Account> { channelCreditSum[it.provider] ?: -1.0 }
            .thenByDescending { creditsSortKey(it) }
    )
    if (targets.isEmpty()) {
        if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow("没有可刷新积分的账号")) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(context, "没有可刷新积分的账号", Toast.LENGTH_SHORT)
        onDone()
        return
    }

    val total = targets.size
    val main = android.os.Handler(android.os.Looper.getMainLooper())
    // 与卡片大数字同一口径：只累加积分渠道的新鲜额度。
    fun pointSum(): Double = store.snapshot().filter {
        it.enabled && !it.authInvalid &&
            ChannelRegistry.byId(it.provider)?.creditUnit == "积分" &&
            it.creditsCheckedAtMs > 0 &&
            System.currentTimeMillis() - it.creditsCheckedAtMs < 6 * 3600_000L
    }.sumOf { it.credits.coerceAtLeast(0.0) }
    val before = pointSum()
    val ok = java.util.concurrent.atomic.AtomicInteger(0)
    val fail = java.util.concurrent.atomic.AtomicInteger(0)
    // 每个账号按 provider/uid 记 settled：同渠道多号与跨渠道同 uid 都不会互相顶掉
    val settled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val done = java.util.concurrent.atomic.AtomicInteger(0)
    val finished = java.util.concurrent.atomic.AtomicBoolean(false)

    fun keyOf(a: com.ribbon.gateway.store.Account): String = a.provider + "/" + a.uid

    fun finish() {
        val current = isCurrent(generation)
        // 未全部结算时提前返回，不占 finished 位；陈旧世代直接收尾
        if (current && settled.size < total) return
        if (!finished.compareAndSet(false, true)) return
        if (!current) {
            main.post { onDone() }
            return
        }
        // 0 结果（既没成功也没失败）不能显示成功
        val after = pointSum()
        val gained = after - before
        val okN = ok.get()
        val failN = fail.get()
        val msg = when {
            okN == 0 && failN > 0 -> "刷新失败：" + failN + " 个账号都没查到额度"
            okN == 0 -> "没有账号返回额度结果"
            failN > 0 -> "成功 " + okN + " 个，失败 " + failN + " 个"
            gained > 0.0001 -> "积分已刷新，新增 " + formatCredits(gained)
            else -> "积分已刷新，共 " + formatCredits(after)
        }
        main.post {
            if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow(msg)) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(context, msg, Toast.LENGTH_SHORT)
            onDone()
        }
    }

    // 单账号幂等结算：超时与正常回调谁先到都算一次，后到的不重复计数
    fun settle(a: com.ribbon.gateway.store.Account, success: Boolean) {
        if (!settled.add(keyOf(a))) return
        if (success) ok.incrementAndGet() else fail.incrementAndGet()
        val d = done.incrementAndGet()
        main.post { if (isCurrent(generation)) onProgress(d, total) }
        if (settled.size >= total) finish()
    }

    // 每个渠道一个号同时跑：渠道内串行且相邻两号隔 CREDITS_STAGGER_MS，渠道间并发
    fun submitAll() {
        val groups = targets.groupBy { it.provider }.values.toList()
        val workers = java.util.concurrent.Executors.newFixedThreadPool(
            minOf(CREDITS_WORKERS, groups.size.coerceAtLeast(1))
        )
        Thread {
            try {
                groups.forEach { list ->
                    workers.execute {
                        try {
                            for ((i, a) in list.withIndex()) {
                                if (!isCurrent(generation)) break
                                if (i > 0 && runCatching { Thread.sleep(CREDITS_STAGGER_MS) }.isFailure) break
                                val info = runCatching { store.refreshCreditsBlocking(a) }.getOrNull()
                                settle(a, info != null)
                            }
                        } catch (t: Throwable) {
                            list.forEach { a -> settle(a, false) }
                        }
                    }
                }
            } finally {
                workers.shutdown()
                runCatching {
                    workers.awaitTermination(CREDITS_ALL_TIMEOUT_MIN, java.util.concurrent.TimeUnit.MINUTES)
                }
                // 兜底：没结算的号统一记一次失败（settle 幂等，回调随后到达不会重复计）
                targets.forEach { a -> settle(a, false) }
                finish()
            }
        }.start()
    }

    onProgress(0, total)
    try {
        submitAll()
    } catch (t: Throwable) {
        // 异常中断：剩余账号按失败结算后收尾，不悬挂进度
        targets.forEach { a -> settle(a, false) }
        finish()
    }
}

private fun gatewayErrorText(raw: String): String {
    val low = raw.lowercase()
    return when {
        low.contains("startnotallowed") || low.contains("foregroundservice") ->
            "系统不允许 App 在后台启动网关 · 多半是省电或后台运行限制。" +
                "到「设置 → 后台保活」放行后，再点一次启动"
        low.contains("address already in use") || low.contains("eaddrinuse") ||
            low.contains("bind") ->
            "端口被别的应用占用了。到「设置 → 接入设置 → 端口与网络」换一个端口，再点一次启动"
        low.contains("permission") || low.contains("denied") || low.contains("security") ->
            "系统拒绝了这次启动。到「设置 → 后台保活」检查权限后，再点一次启动"
        else ->
            "网关没能启动。常见原因是端口被占用，或系统不允许后台运行；" +
                "到「设置 → 后台保活」检查后，再点一次启动"
    }
}

private fun toggleGateway(context: Context, store: AccountStore) {
    if (GatewayService.isStopping || GatewayService.isStarting) {
        val message = if (GatewayService.isStarting) "网关正在启动，稍后再试" else "网关正在关闭，稍后再试"
        if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow(message)) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(context, message, Toast.LENGTH_SHORT)
        return
    }
    try {
        if (GatewayService.isRunning) {
            GatewayService.stop(context)
            return
        }
        if (store.size() == 0) {
            if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow("还没有账号，先到「渠道」页登录或导入")) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(context, "还没有账号，先到「渠道」页登录或导入", Toast.LENGTH_SHORT)
            return
        }
        // 清掉上次启动错误再启动，避免旧错误文案盖住新状态。
        GatewayService.recordError("")
        GatewayService.start(context)
    } catch (t: Throwable) {
        val reason = t.message ?: t.javaClass.simpleName
        com.ribbon.gateway.core.RLog.e("Gate", "控制台：网关启停失败", t)
        // 同步异常也写进 lastError，让卡片显示失败态而不是停留在「未启动」。
        GatewayService.recordError(reason)
        GatewayService.notifyStateChanged()
        val shown = gatewayErrorText(reason)
        if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow(shown)) {
            com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(
                context, shown, Toast.LENGTH_LONG)
        }
    }
}

private fun copyText(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow(label + " 已复制")) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(context, label + " 已复制", Toast.LENGTH_SHORT)
}

private var playedIntro = false

@Composable
private fun introModifier(index: Int, reduceMotion: Boolean, offsetPx: Float): Modifier {
    // 只在进程内首次组合时播放一次入场；再次切回控制台直接呈现，避免重复逐卡动画。
    val progress = remember { Animatable(if (reduceMotion || playedIntro) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduceMotion && progress.value < 1f) {
            delay(index * 40L)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
            )
        }
        playedIntro = true
    }
    return Modifier.graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * offsetPx
    }
}
