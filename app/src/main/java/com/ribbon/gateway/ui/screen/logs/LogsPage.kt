package com.ribbon.gateway.ui.screen.logs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ribbon.gateway.GatewayService
import com.ribbon.gateway.server.RequestRecord
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.data.ModelCatalog
import com.ribbon.gateway.data.UiPrefs
import com.ribbon.gateway.ui.core.WbGlassScrollEffects
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.components.WbBadge
import com.ribbon.gateway.ui.core.components.WbBadgeTone
import com.ribbon.gateway.ui.core.components.WbButton
import com.ribbon.gateway.ui.core.components.WbButtonStyle
import com.ribbon.gateway.ui.core.components.WbCard
import com.ribbon.gateway.ui.core.components.WbEmpty
import kotlinx.coroutines.delay
import java.util.Collections
import java.util.IdentityHashMap

class LogsPage : WbPage {

    override val title: String = "日志"

    private var visible by mutableStateOf(false)

    private var showTick by mutableIntStateOf(0)

    override fun onShow() {
        visible = true
        showTick++
    }

    override fun onHide() { visible = false }

    @Composable
    override fun Content() {
        val ctx = LocalContext.current
        val tokens = logTokens()
        val store = remember { AccountStore.get(ctx) }

        var showRaw by remember {
            mutableStateOf(UiPrefs.getBool(ctx, UiPrefs.KEY_LOG_RAW_TAB, false))
        }
        // 统计视图独立开关；showRaw 布尔语义保留，升级后页签选择不丢
        var showStats by remember { mutableStateOf(false) }
        var range by remember { mutableIntStateOf(UiPrefs.getInt(ctx, UiPrefs.KEY_LOG_STATS_RANGE, 1)) }
        var statsTick by remember { mutableIntStateOf(0) }
        var rangeStats by remember { mutableStateOf(com.ribbon.gateway.data.DayStats.empty("今天")) }
        var rangeDays by remember { mutableStateOf<List<com.ribbon.gateway.data.DayStats>>(emptyList()) }
        // 请求页/原始页顶部四格的今日口径数据源（rangeStats(1)=今天，内存实时）。
        // 与统计页的 rangeStats 分开：那个随 range 变，这个恒为今日。
        var todayStats by remember { mutableStateOf(com.ribbon.gateway.data.DayStats.empty("今天")) }

        var filter by remember { mutableIntStateOf(UiPrefs.getInt(ctx, UiPrefs.KEY_LOG_FILTER, 0)) }
        var level by remember { mutableStateOf(LogLevel.ALL) }
        // 搜索词：请求页与原始页共用，持久化到 UiPrefs
        var search by remember { mutableStateOf(UiPrefs.logSearch(ctx)) }

        var snap by remember { mutableStateOf(readSnapshot(ctx, store, showRaw, filter, level)) }
        var confirmClear by remember { mutableStateOf(false) }
        var detail by remember { mutableStateOf<RequestRecord?>(null) }

        var expandedRef by remember {
            mutableStateOf(Collections.newSetFromMap(IdentityHashMap<RequestRecord, Boolean>()))
        }

        // 快照版本 = 累计请求数 + 两条环形缓冲条数 + RLog 单调修订号；没变就跳过重建。
        // 修订号在日志满 500 后仍递增，避免条数封顶导致列表停止刷新。
        var snapVersion by remember(showRaw, filter, level) { mutableStateOf(-1L) }
        // 刷新节奏放宽到 2 秒：版本没变时下面直接复用上次的快照引用，不触发列表重组。
        LaunchedEffect(showRaw, showStats, filter, level, showTick, visible) {
            if (!visible || showStats) return@LaunchedEffect
            while (visible) {
                val version = GatewayService.totalRequests * 1_000_003L +
                    (GatewayService.records.size + GatewayService.failedRecords.size) * 31L +
                    com.ribbon.gateway.core.RLog.revision
                if (version != snapVersion) {
                    snapVersion = version
                    snap = readSnapshot(ctx, store, showRaw, filter, level)
                    todayStats = com.ribbon.gateway.data.DailyLogStore.rangeStats(1)
                }
                delay(REFRESH_MS)
            }
        }

        // 统计视图的数据源是每日汇总（永久保留），不是内存环形缓冲。
        // 刷新节奏放宽到 3 秒：这份数据本来按天聚合，没必要每 800ms 重算。
        LaunchedEffect(showStats, range, statsTick, visible) {
            if (!visible || !showStats) return@LaunchedEffect
            while (visible) {
                rangeStats = com.ribbon.gateway.data.DailyLogStore.rangeStats(range)
                rangeDays = com.ribbon.gateway.data.DailyLogStore.recentDays(maxOf(range, 7))
                delay(STATS_REFRESH_MS)
            }
        }

        Column(Modifier.fillMaxSize()) {
            PageHeader(
                tokens = tokens,
                onClear = { confirmClear = true },
            )

            // 统计视图里有自己的汇总卡，顶部这张只留给日志视图
            if (!showStats) StatCard(tokens = tokens, stats = todayStats)

            TabBar(
                tokens = tokens,
                showRaw = showRaw,
                showStats = showStats,
                filter = filter,
                onTab = { raw ->
                    showStats = false
                    if (raw != showRaw) {
                        showRaw = raw
                        UiPrefs.setBool(ctx, UiPrefs.KEY_LOG_RAW_TAB, raw)
                    }
                },
                onStats = { showStats = true; statsTick++ },
                onCycleFilter = {
                    filter = (filter + 1) % 3
                    UiPrefs.setInt(ctx, UiPrefs.KEY_LOG_FILTER, filter)
                },
            )

            if (showStats) {
                ScopeLine(
                    tokens = tokens,
                    // 与 DailyLogStore 保留策略一致：小时桶每天清、失败原因留 30 天、按天汇总永久
                    text = "取自每日汇总 · 日志窗口每天清空，按天统计永久保留",
                )
            } else if (showRaw) {
                LogSearchField(
                    tokens = tokens,
                    value = search,
                    onValueChange = {
                        search = it
                        UiPrefs.setLogSearch(ctx, it)
                    },
                )
                LevelChips(tokens = tokens, selected = level, onSelect = { level = it })
                // 筛选非「全部」时说明估算性质：历史无标记行按文案估级，可能归错档，
                // 让用户知道「筛没了」不等于「日志丢了」（用户反馈"凭空消失"的路径④）。
                if (level != LogLevel.ALL) {
                    ScopeLine(
                        tokens = tokens,
                        text = "历史日志按文案估计级别，可能有偏差 · 切「全部」看完整日志",
                    )
                }
            } else {
                LogSearchField(
                    tokens = tokens,
                    value = search,
                    onValueChange = {
                        search = it
                        UiPrefs.setLogSearch(ctx, it)
                    },
                )
                ScopeLine(
                    tokens = tokens,
                    text = (if (filter == 0) "成功与失败各保留最近 " + snap.windowCap +
                        " 条" else "仅显示最近 " + snap.windowCap + " 条") +
                        " · 累计 " + snap.total + " 次",
                )
            }

            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = tokens.pageMargin)
                    .padding(bottom = tokens.navFloatSpace),
            ) {
                if (showStats) {
                    val scrollState = rememberScrollState()
                    WbGlassScrollEffects(scrolling = scrollState.isScrollInProgress) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(scrollState),
                    ) {
                        StatsView(
                            tokens = tokens,
                            range = range,
                            onRange = { r ->
                                range = r
                                UiPrefs.setInt(ctx, UiPrefs.KEY_LOG_STATS_RANGE, r)
                                statsTick++
                            },
                            stats = rangeStats,
                            days = rangeDays,
                        )
                    }
                    }
                } else if (showRaw) {
                    val q = search.trim()
                    RawLogList(
                        tokens = tokens,
                        lines = if (q.isEmpty()) snap.raw
                        else snap.raw.filter { it.contains(q, ignoreCase = true) },
                        searching = q.isNotEmpty(),
                    )
                } else {
                    val q = search.trim()
                    RequestList(
                        tokens = tokens,
                        records = if (q.isEmpty()) snap.visible
                        else snap.visible.filter { r ->
                            r.model.contains(q, ignoreCase = true) ||
                                r.provider.contains(q, ignoreCase = true) ||
                                r.account.contains(q, ignoreCase = true) ||
                                r.error.contains(q, ignoreCase = true) ||
                                r.detail.contains(q, ignoreCase = true) ||
                                r.groupName.contains(q, ignoreCase = true)
                        },
                        filter = filter,
                        searching = q.isNotEmpty(),
                        isExpanded = { expandedRef.contains(it) },
                        onToggleExpand = { rec ->
                            val next = Collections.newSetFromMap(
                                IdentityHashMap<RequestRecord, Boolean>())
                            next.addAll(expandedRef)
                            if (!next.remove(rec)) next.add(rec)
                            expandedRef = next
                        },
                        onOpenDetail = { detail = it },
                    )
                }
            }
        }

        if (confirmClear) {
            ConfirmDialog(
                title = "清空日志",
                body = "会清空全部请求记录和原始日志 · 累计统计保留，且无法恢复。确定清空？",
                confirmText = "清空",
                onDismiss = { confirmClear = false },
                onConfirm = {
                    confirmClear = false
                    clearAllLogs()
                    if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow("已清空全部日志")) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(ctx, "已清空全部日志", Toast.LENGTH_SHORT)
                },
            )
        }

        detail?.let { rec ->
            RequestDetailDialog(tokens = tokens, rec = rec, onDismiss = { detail = null })
        }
    }

    /** 清空日志唯一入口 [GatewayService.clearLogs]；accountHits 是累计统计，不随日志清。 */
    private fun clearAllLogs() {
        GatewayService.clearLogs()
        // 立即重读快照，不等下一轮定时刷新。
        showTick++
    }

    private companion object {
        const val REFRESH_MS = 2000L
        const val STATS_REFRESH_MS = 3000L
    }
}

@Composable
private fun PageHeader(
    tokens: LogTokens,
    onClear: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(
                start = tokens.pageMargin,
                end = tokens.pageMargin,
                top = tokens.pageTopSpace,
                bottom = tokens.gapMd,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "日志",
            style = TextStyle(
                fontSize = tokens.textTitle,
                fontWeight = FontWeight.Bold,
                color = tokens.textPrimary,
            ),
            modifier = Modifier.weight(1f),
        )
        // 顶部不放「统计」按钮：下方 tab 已有统计页，两个入口重复。
        WbButton(
            text = "清空",
            onClick = onClear,
            style = WbButtonStyle.Secondary,
        )
    }
}

/**
 * 顶部四格，按时间段口径：统计页传 rangeStats，请求/原始页传 todayStats。
 * 「均耗时」是该时间段的均值；无数据显示 0/--。
 */
@Composable
private fun StatCard(tokens: LogTokens, stats: com.ribbon.gateway.data.DayStats) {
    // 总请求 = ok+failed（与成功率分母一致），客户端中止不计入
    val total = stats.ok + stats.failed
    val okCount = stats.ok
    val failCount = stats.failed
    val avgText = if (stats.ok + stats.failed > 0) formatDuration(stats.avgMs) else "--"
    val avgLabel = "均耗时"
    WbCard(
        modifier = Modifier.padding(horizontal = tokens.pageMargin),
        contentPadding = tokens.cardPadding,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatCell(
                tokens = tokens,
                value = total.toString(),
                label = "有效请求",
                color = tokens.textPrimary,
                modifier = Modifier.weight(1f),
            )
            StatDivider(tokens)
            StatCell(
                tokens = tokens,
                value = okCount.toString(),
                label = "成功",
                color = tokens.textPrimary,
                modifier = Modifier.weight(1f),
            )
            StatDivider(tokens)
            StatCell(
                tokens = tokens,
                value = failCount.toString(),
                label = "失败",
                color = if (failCount > 0) tokens.bad else tokens.textPrimary,
                modifier = Modifier.weight(1f),
            )
            StatDivider(tokens)
            StatCell(
                tokens = tokens,
                value = avgText,
                label = avgLabel,
                color = tokens.textPrimary,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun StatDivider(tokens: LogTokens) {
    Box(
        Modifier
            .width(tokens.hairline)
            .height(tokens.gapXl)
            .background(tokens.divider),
    )
}

@Composable
private fun StatCell(
    tokens: LogTokens,
    value: String,
    label: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = tokens.gapXs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val size = when {
            value.length <= 4 -> tokens.textStat
            value.length <= 6 -> tokens.textHeading
            else -> tokens.textBody
        }
        Text(
            text = value,
            style = TextStyle(
                fontSize = size,
                fontWeight = FontWeight.Bold,
                color = color,
                fontFamily = FontFamily.Monospace,
            ),
            maxLines = 1,
            softWrap = false,
        )
        Spacer(Modifier.height(tokens.gapXxs))
        Text(
            text = label,
            style = TextStyle(
                fontSize = tokens.textMicro,
                color = tokens.textTertiary,
                textAlign = TextAlign.Center,
            ),
            maxLines = 2,
        )
    }
}

@Composable
private fun TabBar(
    tokens: LogTokens,
    showRaw: Boolean,
    showStats: Boolean,
    filter: Int,
    onTab: (Boolean) -> Unit,
    onStats: () -> Unit,
    onCycleFilter: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = tokens.pageMargin, end = tokens.pageMargin, top = tokens.gapMd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LogTab(tokens, "请求", !showRaw && !showStats) { onTab(false) }
        Spacer(Modifier.width(tokens.gapSm))
        LogTab(tokens, "原始", showRaw && !showStats) { onTab(true) }
        Spacer(Modifier.width(tokens.gapSm))
        LogTab(tokens, "统计", showStats) { onStats() }
        Spacer(Modifier.weight(1f))
        if (!showRaw && !showStats) {
            FilterButton(tokens, filter, onCycleFilter)
        }
    }
}

@Composable
private fun LogTab(tokens: LogTokens, label: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .heightIn(min = tokens.touchMin)
            .clip(RoundedCornerShape(tokens.radiusInput))
            .clickable(onClick = onClick)
            .padding(horizontal = tokens.gapMd),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontSize = tokens.textLabel,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) tokens.textPrimary else tokens.textSecondary,
            ),
        )
        Spacer(Modifier.height(tokens.gapXs))
        Box(
            Modifier
                .width(tokens.gapXl)
                .height(logUnderlineHeight())
                .background(if (selected) tokens.accent else Color.Transparent),
        )
    }
}

@Composable
private fun FilterButton(tokens: LogTokens, filter: Int, onClick: () -> Unit) {
    val text = when (filter) {
        1 -> "成功"
        2 -> "失败"
        else -> "全部"
    }
    val active = filter != 0
    val shape = RoundedCornerShape(tokens.radiusButton)
    Box(
        Modifier
            .heightIn(min = tokens.touchMin)
            .clip(shape)
            .border(tokens.hairline, if (active) tokens.accent else tokens.divider, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = tokens.gapMd),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = TextStyle(
                fontSize = tokens.textLabel,
                fontWeight = FontWeight.Medium,
                color = if (active) tokens.textPrimary else tokens.textSecondary,
            ),
        )
    }
}

@Composable
private fun LevelChips(tokens: LogTokens, selected: LogLevel, onSelect: (LogLevel) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(
                start = tokens.pageMargin,
                end = tokens.pageMargin,
                top = tokens.gapSm,
                bottom = tokens.gapSm,
            ),
        horizontalArrangement = Arrangement.spacedBy(tokens.gapSm),
    ) {
        for (lv in LogLevel.entries) {
            val on = lv == selected
            Box(
                Modifier
                    .heightIn(min = tokens.touchMin)
                    .clip(RoundedCornerShape(tokens.radiusPill))
                    .background(if (on) tokens.accent else Color.Transparent)
                    .clickable { onSelect(lv) }
                    .padding(horizontal = tokens.gapMd),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = lv.label,
                    style = TextStyle(
                        fontSize = tokens.textLabel,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (on) tokens.onAccent else tokens.textSecondary,
                    ),
                )
            }
        }
    }
}

@Composable
private fun ScopeLine(tokens: LogTokens, text: String) {
    Text(
        text = text,
        style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
        modifier = Modifier.padding(
            start = tokens.pageMargin,
            end = tokens.pageMargin,
            top = tokens.gapSm,
            bottom = tokens.gapXs,
        ),
    )
}

@Composable
private fun RequestList(
    tokens: LogTokens,
    records: List<RequestRecord>,
    filter: Int,
    searching: Boolean = false,
    isExpanded: (RequestRecord) -> Boolean,
    onToggleExpand: (RequestRecord) -> Unit,
    onOpenDetail: (RequestRecord) -> Unit,
) {
    val state = rememberLazyListState()
    WbGlassScrollEffects(scrolling = state.isScrollInProgress) {
    LazyColumn(
        state = state,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = tokens.pageMargin,
            end = tokens.pageMargin,
            top = tokens.gapXs,
            bottom = tokens.gapMd,
        ),
        verticalArrangement = Arrangement.spacedBy(tokens.cardGap),
    ) {
        if (records.isEmpty()) {
            item {
                WbEmpty(
                    title = when {
                        searching -> "没有匹配的请求"
                        filter == 1 -> "没有成功的请求"
                        filter == 2 -> "没有失败的请求"
                        else -> "还没有请求"
                    },
                    hint = when {
                        searching -> "换个关键词，或清空搜索框看全部"
                        filter == 0 -> "启动网关后，客户端每次调用都会记录在这里"
                        else -> null
                    },
                )
            }
        } else {
            // key 用单调请求号：GatewayRuntime.recordRequest 分配，进程内唯一且稳定
            items(items = records, key = { it.requestId }) { rec ->
                RequestRow(
                    tokens = tokens,
                    rec = rec,
                    expanded = isExpanded(rec),
                    onToggleExpand = { onToggleExpand(rec) },
                    onOpenDetail = { onOpenDetail(rec) },
                )
            }
        }
    }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RequestRow(
    tokens: LogTokens,
    rec: RequestRecord,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onOpenDetail: () -> Unit,
) {
    // 三档：成功绿 / 警告黄（客户端断开、排队超时）/ 上游错误红。
    // 判定走 requestLevelOf（结构化 aborted + 本地未完成句式），不复用日志行级 logLevelOf。
    // 提到函数级：圆点与本行下方的错误文案共用同一判定，避免两处各判一次。
    val level = requestLevelOf(
        RequestLevelInput(
            ok = rec.ok,
            aborted = rec.aborted,
            localIncomplete = rec.localIncomplete,
            localConfigIssue = rec.localConfigIssue,
            breakerSkipped = rec.breakerSkipped,
            rateLimited = rec.rateLimited,
            detail = rec.detail,
            errorText = rec.errorText,
        ),
    )
    WbCard(
        onClick = onOpenDetail,
        onLongClick = onToggleExpand,
        contentPadding = tokens.cardPadding,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            com.ribbon.gateway.ui.core.components.WbStatusDot(
                color = when (level) {
                    RequestLevel.OK -> tokens.ok
                    RequestLevel.WARN -> tokens.warn
                    RequestLevel.ERROR -> tokens.bad
                },
            )
            Spacer(Modifier.width(tokens.gapSm))
            Text(
                text = displayModel(rec),
                style = TextStyle(
                    fontSize = tokens.textBody,
                    fontWeight = FontWeight.Medium,
                    color = tokens.textPrimary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(tokens.gapSm))
            Text(
                text = durationAndTokens(rec),
                style = TextStyle(
                    fontSize = tokens.textCaption,
                    color = tokens.textSecondary,
                    fontFamily = FontFamily.Monospace,
                ),
                maxLines = 1,
            )
        }

        Spacer(Modifier.height(tokens.gapSm))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = formatClock(rec.time),
                style = TextStyle(
                    fontSize = tokens.textCaption,
                    color = tokens.textTertiary,
                    fontFamily = FontFamily.Monospace,
                ),
            )
            Spacer(Modifier.width(tokens.gapMd))
            Text(
                text = channelOf(rec),
                style = TextStyle(fontSize = tokens.textCaption, color = tokens.textSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(tokens.gapSm))
            Text(
                text = rec.account.ifEmpty { "—" },
                style = TextStyle(fontSize = tokens.textCaption, color = tokens.textSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (rec.stream) {
                Spacer(Modifier.width(tokens.gapSm))
                WbBadge(text = "流式", tone = WbBadgeTone.Accent)
            }
        }

        if (!rec.ok && rec.detail.isNotEmpty() && !expanded) {
            Spacer(Modifier.height(tokens.gapSm))
            Text(
                text = rec.detail,
                // 与圆点同档：错误红、警告黄（客户端断开/排队超时属警告）
                style = TextStyle(
                    fontSize = tokens.textCaption,
                    color = if (level == RequestLevel.ERROR) tokens.bad else tokens.warn,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (expanded) {
            Spacer(Modifier.height(tokens.gapSm))
            ExpandedRaw(tokens = tokens, rec = rec)
        }
    }
}

@Composable
private fun ExpandedRaw(tokens: LogTokens, rec: RequestRecord) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(tokens.radiusInput))
            .background(tokens.surfaceHigh)
            .padding(tokens.gapMd),
        verticalArrangement = Arrangement.spacedBy(tokens.gapXs),
    ) {
        val blocks = buildList {
            if (!rec.ok) add("错误" to rec.errorText.ifEmpty { rec.detail })
            if (rec.ok && rec.detail.isNotEmpty()) add("状态" to rec.detail)
            if (rec.timing.isNotEmpty()) add("耗时分段" to rec.timing)
            if (rec.requestBody.isNotEmpty()) add("请求原文" to rec.requestBody)
            if (rec.responseBody.isNotEmpty()) add("返回原文" to rec.responseBody)
            if (isEmpty()) add("原文" to "这条请求没有留存原文")
        }
        for ((title, body) in blocks) {
            Text(
                text = title,
                style = TextStyle(
                    fontSize = tokens.textMicro,
                    fontWeight = FontWeight.Medium,
                    color = tokens.textTertiary,
                ),
            )
            Text(
                text = body,
                style = TextStyle(
                    fontSize = tokens.textCaption,
                    fontFamily = FontFamily.Monospace,
                    color = if (title == "错误") tokens.bad else tokens.textSecondary,
                ),
                maxLines = if (title == "请求原文" || title == "返回原文") 6 else 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 日志搜索输入框：请求页与原始页共用，词持久化在 UiPrefs。 */
@Composable
private fun LogSearchField(
    tokens: LogTokens,
    value: String,
    onValueChange: (String) -> Unit,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = tokens.pageMargin)
            .padding(bottom = tokens.gapXs)
            .clip(RoundedCornerShape(tokens.radiusCard))
            .background(tokens.surface)
            .border(1.dp, tokens.divider, RoundedCornerShape(tokens.radiusCard))
            .padding(horizontal = tokens.gapSm, vertical = tokens.gapXs),
    ) {
        if (value.isEmpty()) {
            Text(
                text = "搜索模型 / 渠道 / 账号 / 错误…",
                style = TextStyle(fontSize = tokens.textCaption, color = tokens.textTertiary),
                maxLines = 1,
            )
        }
        androidx.compose.foundation.text.BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(fontSize = tokens.textCaption, color = tokens.textPrimary),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(tokens.accent),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun RawLogList(tokens: LogTokens, lines: List<String>, searching: Boolean = false) {
    if (lines.isEmpty()) {
        WbEmpty(
            title = if (searching) "没有匹配的日志" else "暂无日志",
            hint = if (searching) "换个关键词，或清空搜索框看全部"
            else "网关运行时的日志会实时出现在这里",
        )
        return
    }
    val state = rememberLazyListState()
    val latestLines by androidx.compose.runtime.rememberUpdatedState(lines)
    var follow by remember { mutableStateOf(true) }

    LaunchedEffect(state) {
        snapshotFlow {
            val info = state.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            lastVisible >= latestLines.lastIndex - 2
        }.collect { atBottom -> follow = atBottom }
    }

    LaunchedEffect(Unit) {
        if (lines.isNotEmpty()) state.scrollToItem(lines.lastIndex)
    }

    LaunchedEffect(lines) {
        if (follow && lines.isNotEmpty() && state.firstVisibleItemIndex < lines.size) {
            state.scrollToItem(lines.lastIndex)
        }
    }
    WbCard(
        modifier = Modifier.fillMaxSize(),
        contentPadding = tokens.gapXs,
    ) {
        Text(
            text = "共 " + lines.size + " 条 \u00b7 新日志在底部",
            style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
            modifier = Modifier.padding(horizontal = tokens.gapXs, vertical = tokens.gapXxs),
        )
        // 顶部计数行与列表之间加细分隔，边界清晰。
        Box(Modifier.fillMaxWidth().height(tokens.hairline).background(tokens.divider))
        WbGlassScrollEffects(scrolling = state.isScrollInProgress) {
        LazyColumn(
            state = state,
            modifier = Modifier.fillMaxSize(),
            // 条目间改用横向分隔线界定（多行折行的日志尤其需要），不再只靠 gapXxs 间距。
            verticalArrangement = Arrangement.spacedBy(tokens.gapXxs),
        ) {
            itemsIndexed(lines) { index, line ->
                val level = logLevelOf(line)
                // 正常行用**正文色 textPrimary**，不用 textSecondary。
                // textSecondary 是「次要/弱化」灰，正常日志用它会显得像被禁用/不可用。
                // 与 StatCell 的数值、标题同用 textPrimary，语义一致。
                val color = when (level) {
                    'E' -> tokens.bad
                    'W' -> tokens.warn
                    else -> tokens.textPrimary
                }
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .padding(end = tokens.gapXs)
                            .width(2.dp)
                            .fillMaxHeight()
                            .background(color.copy(alpha = 0.55f)),
                    )
                    Text(
                        text = line.stripLevelMarker(),
                        style = TextStyle(
                            fontSize = tokens.textCaption,
                            fontFamily = FontFamily.Monospace,
                            color = color,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                }
                // 条目间横向细分隔线：多行折行的日志靠它界定边界，最后一条之后不画。
                // 保留左侧竖色条（标示级别），横线是补充。颜色/粗细走令牌，不玻璃套玻璃。
                if (index < lines.lastIndex) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = tokens.gapXxs)
                            .height(tokens.hairline)
                            .background(tokens.divider),
                    )
                }
            }
        }
        }
    }
}

private fun String.stripLevelMarker(): String =
    if (length >= 11 && this[10] == ' ') substring(11) else this

@Composable
private fun ConfirmDialog(
    title: String,
    body: String,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    com.ribbon.gateway.ui.core.components.WbDialog(
        title = title,
        message = body,
        onDismiss = onDismiss,
        confirmText = confirmText,
        onConfirm = onConfirm,
        danger = true,
    )
}

@Composable
private fun RequestDetailDialog(tokens: LogTokens, rec: RequestRecord, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    com.ribbon.gateway.ui.core.components.WbDialog(
        title = "请求详情",
        onDismiss = onDismiss,
        cancelText = "关闭",
        confirmText = "复制",
        onConfirm = { copyDetail(ctx, rec) },
    ) {
            // 与列表行同一判据 requestLevelOf，详情颜色与圆点一致
            val level = requestLevelOf(
                RequestLevelInput(
                    ok = rec.ok,
                    aborted = rec.aborted,
                    localIncomplete = rec.localIncomplete,
                    localConfigIssue = rec.localConfigIssue,
                    breakerSkipped = rec.breakerSkipped,
                    rateLimited = rec.rateLimited,
                    detail = rec.detail,
                    errorText = rec.errorText,
                ),
            )
            val detailState = rememberLazyListState()
            WbGlassScrollEffects(scrolling = detailState.isScrollInProgress) {
            LazyColumn(
                state = detailState,
                modifier = Modifier.heightIn(max = tokens.dialogMaxHeight),
                verticalArrangement = Arrangement.spacedBy(tokens.gapSm),
            ) {
                item {
                    DetailLine(
                        tokens, "模型",
                        displayModel(rec),
                    )
                }
                item {
                    DetailLine(
                        tokens, "结果",
                        // 文案与圆点/颜色同源：非故障的几类不说「失败」，否则颜色黄了字还写失败。
                        (when {
                            rec.aborted -> "中止"
                            rec.breakerSkipped -> "熔断跳过"
                            rec.rateLimited -> "限流"
                            rec.localIncomplete -> "本地未完成"
                            rec.localConfigIssue -> "本地配置问题"
                            rec.ok -> "成功"
                            level == RequestLevel.ERROR -> "失败"
                            else -> "未完成"
                        }) + " · " +
                            (if (rec.stream) "流式" else "整段") + " · " +
                            formatDuration(rec.durationMs),
                    )
                }
                item { DetailLine(tokens, "渠道", channelOf(rec)) }
                item { DetailLine(tokens, "账号", rec.account.ifEmpty { "—" }) }
                item {
                    DetailLine(
                        tokens, "时间",
                        formatStamp(rec.time) +
                            if (rec.attempts > 1) " · 共试 " + rec.attempts + " 个账号" else "",
                    )
                }
                for ((k, v) in usageLines(rec)) {
                    item { DetailLine(tokens, k, v) }
                }
                if (!rec.ok) {
                    item {
                        // 条件已由 level 统一判定（requestLevelOf 读结构化字段 localConfigIssue）：
                        // 客户端配置陈旧（路由组已删）与客户端断开/排队超时同属警告档 → 黄；
                        // 上游真错误 → 红。**不在这里比对中文字符串**（两端各写一遍会静默失效）。
                        DetailBlock(
                            tokens, "错误",
                            rec.errorText.ifEmpty { rec.detail }.ifEmpty { "未记录错误原因" },
                            color = if (level == RequestLevel.ERROR) tokens.bad else tokens.warn,
                        )
                    }
                }
                if (rec.timing.isNotEmpty()) {
                    item { DetailBlock(tokens, "耗时分段", rec.timing) }
                }
                if (rec.requestBody.isNotEmpty()) {
                    item { DetailBlock(tokens, "请求原文", rec.requestBody) }
                }
                if (rec.responseBody.isNotEmpty()) {
                    item { DetailBlock(tokens, "返回原文", rec.responseBody) }
                }
                if (rec.requestBody.isEmpty() && rec.responseBody.isEmpty() &&
                    rec.errorText.isEmpty()
                ) {
                    item { DetailLine(tokens, "原文", "未保存原文") }
                }
            }
            }
    }
}

@Composable
private fun DetailLine(tokens: LogTokens, label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = TextStyle(fontSize = tokens.textCaption, color = tokens.textTertiary),
            modifier = Modifier.width(tokens.detailLabelWidth),
        )
        Text(
            text = value,
            style = TextStyle(fontSize = tokens.textCaption, color = tokens.textPrimary),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DetailBlock(tokens: LogTokens, title: String, body: String, color: Color? = null) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(tokens.radiusInput))
            .background(tokens.surfaceHigh)
            .padding(tokens.gapMd),
    ) {
        Text(
            text = title,
            style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
        )
        Spacer(Modifier.height(tokens.gapXxs))
        Text(
            text = body,
            style = TextStyle(
                fontSize = tokens.textCaption,
                fontFamily = FontFamily.Monospace,
                color = color ?: tokens.textSecondary,
            ),
        )
    }
}

enum class LogLevel(val label: String, val marker: Char?) {
    ALL("全部", null),
    ERROR("错误", 'E'),
    WARN("警告", 'W'),
    INFO("信息", 'I'),
}

/**
 * 请求卡片三档判定（读 RequestRecord 字段，与日志行级 [logLevelOf] 独立）：
 * 成功 → OK；本侧未完成（断开/排队超时/配置陈旧/熔断拦截）→ WARN；上游错误 → ERROR。
 */
enum class RequestLevel { OK, WARN, ERROR }

/** 判定所需的字段子集，便于纯 JVM 单测。 */
data class RequestLevelInput(
    val ok: Boolean,
    val aborted: Boolean,
    /** 本机没完成（并发排队超时 / 总时限内没排上）。 */
    val localIncomplete: Boolean = false,
    /** 客户端配置陈旧（如 default model 指着已删的路由组），由 GatewayServer 标记。 */
    val localConfigIssue: Boolean = false,
    /** 全部候选被熔断保护拦下，未打到上游；属警告档。 */
    val breakerSkipped: Boolean = false,
    /** 上游限流，可恢复；属警告档。 */
    val rateLimited: Boolean = false,
    val detail: String = "",
    val errorText: String = "",
)

/** 请求级判定：只读结构化字段（aborted / localIncomplete / localConfigIssue / breakerSkipped）。 */
internal fun requestLevelOf(input: RequestLevelInput): RequestLevel {
    if (input.aborted || input.localIncomplete || input.localConfigIssue ||
        input.breakerSkipped || input.rateLimited) return RequestLevel.WARN
    if (input.ok) return RequestLevel.OK
    return RequestLevel.ERROR
}

private data class LogSnapshot(
    val total: Int,
    val windowCap: Int,
    val visible: List<RequestRecord>,
    val raw: List<String>,
)

private const val WINDOW_RECORDS = 200
private const val WINDOW_FAILED = 200

private fun readSnapshot(
    ctx: Context,
    store: AccountStore,
    showRaw: Boolean,
    filter: Int,
    level: LogLevel,
): LogSnapshot {
    // 「全部」合并成功与失败两条环形缓冲，按时间倒序；单侧过滤各读各的。
    val visible = when (filter) {
        1 -> GatewayService.records.toList()
        2 -> GatewayService.failedRecords.toList()
        else -> (GatewayService.records.toList() + GatewayService.failedRecords.toList())
            .sortedByDescending { it.atMs }
    }
    val raw = if (!showRaw) {
        emptyList()
    } else {
        // RLog 快照线程安全且新日志在前；反转成新日志在底部，与列表滚动方向一致。
        val copy = GatewayService.logs.toList().asReversed()
        copy.filter { level.marker == null || logLevelOf(it) == level.marker }
    }
    return LogSnapshot(
        total = GatewayService.totalRequests,
        windowCap = if (filter == 2) WINDOW_FAILED else WINDOW_RECORDS,
        visible = visible,
        raw = raw,
    )
}

private fun providerOf(rec: RequestRecord): String = rec.provider.ifEmpty {
    runCatching {
        com.ribbon.gateway.server.GatewayServer.providerOfModel(rec.model)
    }.getOrNull().orEmpty()
}

private fun displayModel(rec: RequestRecord): String =
    ModelCatalog.entryOf(providerOf(rec), rec.model)?.name?.takeIf { it.isNotEmpty() } ?: rec.model

private fun channelOf(rec: RequestRecord): String {
    val pid = providerOf(rec)
    if (pid.isEmpty()) return "—"
    return ChannelRegistry.labelOf(pid)
}

private fun durationAndTokens(rec: RequestRecord): String {
    val total = totalTokensOf(rec) ?: return formatDuration(rec.durationMs)
    return formatDuration(rec.durationMs) + " · " + formatTokens(total.toDouble())
}

private fun totalTokensOf(rec: RequestRecord): Long? {
    // 0 = 上游没给 usage，不显示「0 tok」；有计数才显示。
    val total = rec.totalTokens
    if (total > 0L) return total
    val sum = rec.promptTokens + rec.completionTokens
    return if (sum > 0L) sum else null
}

private fun usageLines(rec: RequestRecord): List<Pair<String, String>> {
    val out = ArrayList<Pair<String, String>>()
    val p = if (rec.usageEstimated) "≈" else ""
    if (rec.promptTokens > 0L) out.add("输入" to p + formatTokens(rec.promptTokens.toDouble()))
    if (rec.completionTokens > 0L) out.add("输出" to p + formatTokens(rec.completionTokens.toDouble()))
    if (rec.cachedTokens > 0L) out.add("缓存" to formatTokens(rec.cachedTokens.toDouble()))
    if (rec.reasoningTokens > 0L) out.add("推理" to p + formatTokens(rec.reasoningTokens.toDouble()))
    totalTokensOf(rec)?.let { out.add("总计" to p + formatTokens(it.toDouble())) }
    // 免费额度行：true 才显示，判据与文案在 FreeQuotaLine.kt
    freeQuotaLine(rec.freeQuota)?.let { out.add(it) }
    return out
}

private fun copyDetail(ctx: Context, rec: RequestRecord) {
    val text = buildString {
        append("时间：").append(formatStamp(rec.time)).append('\n')
        append("渠道：").append(channelOf(rec)).append('\n')
        append("模型：").append(rec.model).append('\n')
        append("账号：").append(rec.account).append('\n')
        append("耗时：").append(formatDuration(rec.durationMs)).append('\n')
        if (rec.timing.isNotEmpty()) append("分段：").append(rec.timing).append('\n')
        if (!rec.ok) append("错误：").append(rec.errorText.ifEmpty { rec.detail }).append('\n')
        totalTokensOf(rec)?.let { append("token：").append(it).append('\n') }
        // 复制出来的文本必须与详情里看到的一致：详情多一行「免费额度」而复制没有，
        // 用户贴给别人时少了「积分仍按用量扣」这句提醒，对账时会对不上（铁律 22 同一概念两套输出）。
        freeQuotaLine(rec.freeQuota)?.let { (k, v) -> append(k).append("：").append(v).append('\n') }
    }
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("请求详情", text))
    if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow("已复制")) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(ctx, "已复制", Toast.LENGTH_SHORT)
}
