package com.ribbon.gateway.ui.screen.logs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.data.DayStats
import com.ribbon.gateway.ui.core.components.WbCard
import com.ribbon.gateway.ui.core.wbJellyClickable
import kotlin.math.max
import kotlin.math.roundToInt

/** 日志页「统计」视图：卡内只放文字和分隔线，不套带描边的方块。 */
@Composable
internal fun StatsView(
    tokens: LogTokens,
    range: Int,
    onRange: (Int) -> Unit,
    stats: DayStats,
    days: List<DayStats>,
) {
    Column(Modifier.fillMaxWidth()) {
        RangeBar(tokens = tokens, range = range, onRange = onRange)

        WbCard(
            modifier = Modifier.padding(horizontal = tokens.pageMargin),
            contentPadding = tokens.cardPadding,
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = rangeLabel(range),
                    style = TextStyle(
                        fontSize = tokens.textLabel,
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.textPrimary,
                    ),
                    modifier = Modifier.weight(1f),
                )
                RangeBadge(tokens = tokens, today = range <= 1)
            }
            Spacer(Modifier.height(tokens.gapSm))
            // 跟日志页顶部那张卡同一个骨架：四格数字 + 竖分隔线，没有内嵌方块。
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatCell(
                    tokens = tokens,
                    // 与成功率分母一致：有结果的请求数（ok+failed），客户端中止不计入。
                    value = (stats.ok + stats.failed).toString(),
                    label = "有效请求",
                    color = tokens.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                StatDivider(tokens)
                StatCell(
                    tokens = tokens,
                    value = String.format(java.util.Locale.US, "%.1f%%", stats.successRate),
                    label = "成功率",
                    color = rateColor(tokens, stats.successRate, stats.ok + stats.failed),
                    modifier = Modifier.weight(1f),
                )
                StatDivider(tokens)
                StatCell(
                    tokens = tokens,
                    value = formatTokens(stats.tokensTotal.toDouble()),
                    label = "Token",
                    color = tokens.textPrimary,
                    modifier = Modifier.weight(1f),
                )
            }
            if (range > 1) {
                Spacer(Modifier.height(tokens.gapXs))
                Text(
                    // 一位小数：整数除法在总数少于天数时会显示「日均 0 次」，
                    // 而实际是有请求的（7 天 5 次 → 0）。
                    text = "日均 " + String.format(
                        java.util.Locale.US, "%.1f",
                        (stats.ok + stats.failed).toDouble() / max(1, range),
                    ) + " 次 · 失败合计 " +
                        stats.failed + " 次" +
                        (if (stats.requests > stats.ok + stats.failed)
                            " · 警告 " + (stats.requests - stats.ok - stats.failed) else ""),
                    style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
                )
            }
        }

        Spacer(Modifier.height(tokens.gapLg))
        // 按天趋势图，区间跟随上方 RangeBar（今天/7/15/30 天）。
        // 不用「每次请求一个尖峰」的脉冲图：它只覆盖最近几十次请求，看不出按天走向。
        //
        // 「今天」区间粒度下沉到小时：日汇总在今天只有 1-2 条记录，画出来是孤柱。
        // 7/15/30 天仍用日汇总，柱子数正好等于天数（逐项递增）。
        // 小时桶只在区间或数据变化时构建，避免每次重组重建 24 个桶
        val hourQuads = remember(range, days) {
            if (range <= 1) com.ribbon.gateway.data.DailyLogStore.todayHourQuads() else null
        }
        TrendCard(
            tokens = tokens,
            days = days,
            hours = hourQuads,
            rangeLabel = rangeLabel(range),
        )

        Spacer(Modifier.height(tokens.gapLg))
        ChannelBreakdown(
            tokens = tokens,
            channels = stats.channels,
            rangeLabel = rangeLabel(range),
        )

        val reasons = stats.failReasons.entries.sortedByDescending { it.value }.take(5)
        if (reasons.isNotEmpty()) {
            Spacer(Modifier.height(tokens.gapLg))
            FailReasons(tokens = tokens, entries = reasons, total = stats.failed)
        }

        // 日列表只列**有数据**的天：recentDays 现在会补齐空日（供趋势图画空槽），
        // 但列表里列一串「0 次 · 0 tok」没有信息量，反而把真正有数据的日子推下去。
        val activeDays = days.filter { it.requests > 0 }
        if (activeDays.size >= 2) {
            Spacer(Modifier.height(tokens.gapLg))
            DayList(tokens = tokens, days = activeDays)
        }
    }
}

@Composable
private fun RangeBar(tokens: LogTokens, range: Int, onRange: (Int) -> Unit) {
    val choices = listOf(1 to "今天", 7 to "7 天", 15 to "15 天", 30 to "30 天")
    val idx = choices.indexOfFirst { it.first == range }.coerceAtLeast(0)
    // 高亮块位置按槽位比例滑动，spring 带过冲回弹产生黏滞感
    val pos by androidx.compose.animation.core.animateFloatAsState(
        targetValue = idx.toFloat(),
        animationSpec = androidx.compose.animation.core.spring(
            dampingRatio = androidx.compose.animation.core.Spring.DampingRatioMediumBouncy,
            stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow,
        ),
        label = "rangeSlide",
    )
    val pillShape = remember(tokens.radiusPill) {
        com.ribbon.gateway.ui.core.WbShapes.continuous(tokens.radiusPill)
    }
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = tokens.pageMargin, vertical = tokens.gapSm)
            .heightIn(min = tokens.touchMin)
            .clip(pillShape),
    ) {
        val slotW = maxWidth / choices.size
        val pillH = tokens.touchMin
        // 滑动高亮块：液态玻璃材质；offset 在 placement 期读 pos，动画不触发重组
        com.ribbon.gateway.ui.core.components.GlassSurface(
            backdrop = com.ribbon.gateway.ui.core.LocalGlassBackdrop.current,
            shape = pillShape,
            modifier = Modifier
                .offset { androidx.compose.ui.unit.IntOffset((slotW.toPx() * pos).roundToInt(), 0) }
                .width(slotW)
                .height(pillH),
            refract = 8.dp,
        ) {}
        Row(Modifier.fillMaxWidth()) {
            for ((i, pair) in choices.withIndex()) {
                val (v, label) = pair
                val on = i == idx
                val fg by androidx.compose.animation.animateColorAsState(
                    targetValue = if (on) tokens.textPrimary else tokens.textSecondary,
                    label = "rangeFg",
                )
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = pillH)
                        .wbJellyClickable { onRange(v) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = TextStyle(
                            fontSize = tokens.textCaption,
                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                            color = fg,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun RangeBadge(tokens: LogTokens, today: Boolean) {
    val shape = RoundedCornerShape(tokens.radiusPill)
    val fg = if (today) tokens.ok else tokens.textTertiary
    val bg = if (today) tokens.ok.copy(alpha = 0.14f) else Color.Transparent
    Text(
        text = if (today) "明细保留中" else "已归档",
        style = TextStyle(fontSize = tokens.textMicro, color = fg),
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .padding(horizontal = tokens.gapXs, vertical = tokens.gapXxs),
    )
}

/** 与日志页 StatCell 同一套写法：不套容器，靠字号和字重拉层级。 */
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
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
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
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            ),
            maxLines = 2,
        )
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
private fun ChannelBreakdown(
    tokens: LogTokens,
    channels: Map<String, com.ribbon.gateway.data.ChannelDay>,
    rangeLabel: String,
) {
    val list = channels.entries.sortedByDescending { it.value.calls }.take(8)
    if (list.isEmpty()) return
    WbCard(
        modifier = Modifier.padding(horizontal = tokens.pageMargin),
        contentPadding = tokens.cardPadding,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
        ) {
            SectionLabel(tokens = tokens, text = "按渠道", modifier = Modifier.weight(1f))
            Text(
                text = rangeLabel,
                style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
            )
        }
        Spacer(Modifier.height(tokens.gapSm))
        list.forEachIndexed { idx, (id, v) ->
            if (idx > 0) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = tokens.gapXs)
                        .height(tokens.hairline)
                        .background(tokens.divider),
                )
            }
            val calls = v.calls
            val okCount = v.ok
            val failCount = v.fail
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = tokens.gapXxs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 只有真出过错才标警示色。全绿一片红点等于没有信号。
                Box(
                    Modifier
                        .size(tokens.dotMd)
                        .clip(RoundedCornerShape(tokens.radiusPill))
                        .background(if (failCount == 0) tokens.ok else tokens.warn),
                )
                Spacer(Modifier.width(tokens.gapSm))
                Text(
                    text = channelName(id),
                    style = TextStyle(fontSize = tokens.textLabel, color = tokens.textPrimary),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                Text(
                    // 百分比分母与顶部「成功率」同口径（ok + fail，不含警告/中止）：
                    // calls 含 warn，用它做分母会让渠道行的百分比与顶部对不上，
                    // 同屏两个 % 数字却各算各的。calls 仍然原样显示为「N 次」。
                    text = calls.toString() + " 次 · " +
                        (if (okCount + failCount > 0)
                            Math.round(okCount * 100.0 / (okCount + failCount)) else 0) + "%" +
                        if (failCount > 0) " · 失败 " + failCount else "",
                    style = TextStyle(fontSize = tokens.textMicro, color = tokens.textSecondary),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun FailReasons(
    tokens: LogTokens,
    entries: List<Map.Entry<String, Int>>,
    total: Int,
) {
    WbCard(
        modifier = Modifier.padding(horizontal = tokens.pageMargin),
        contentPadding = tokens.cardPadding,
    ) {
        SectionLabel(tokens = tokens, text = "失败原因")
        Spacer(Modifier.height(tokens.gapSm))
        for ((reason, count) in entries) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = tokens.gapXxs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = reason,
                    style = TextStyle(fontSize = tokens.textLabel, color = tokens.textSecondary),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                Text(
                    text = count.toString() + " 次",
                    style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
                )
            }
        }
        Spacer(Modifier.height(tokens.gapXs))
        Text(
            text = "合计失败 " + total + " 次",
            style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
        )
    }
}

@Composable
private fun DayList(tokens: LogTokens, days: List<DayStats>) {
    WbCard(
        modifier = Modifier.padding(horizontal = tokens.pageMargin),
        contentPadding = tokens.cardPadding,
    ) {
        // days 是「所选范围内有数据的那些天」：直接写「最近 N 天」会被误读成
        // 范围缩到了 N 天（例如选了 30 天却只剩 5 个有数据的日子）。
        SectionLabel(tokens = tokens, text = "有数据的 " + days.size + " 天")
        Spacer(Modifier.height(tokens.gapSm))
        days.forEachIndexed { idx, d ->
            if (idx > 0) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = tokens.gapXs)
                        .height(tokens.hairline)
                        .background(tokens.divider),
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = tokens.gapXxs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = d.day.takeLast(5),
                    style = TextStyle(fontSize = tokens.textLabel, color = tokens.textPrimary),
                    modifier = Modifier.width(52.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        text = d.requests.toString() + " 次 · " +
                            String.format(java.util.Locale.US, "%.1f%%", d.successRate) +
                            " · " + formatTokens(d.tokensTotal.toDouble()) + " tok",
                        style = TextStyle(fontSize = tokens.textCaption, color = tokens.textSecondary),
                        maxLines = 1,
                    )
                    if (d.failed > 0) {
                        Spacer(Modifier.height(tokens.gapXxs))
                        Text(
                            text = topReason(d),
                            style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(
    tokens: LogTokens,
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = TextStyle(
            fontSize = tokens.textLabel,
            fontWeight = FontWeight.SemiBold,
            color = tokens.textPrimary,
        ),
        modifier = modifier,
    )
}

private fun topReason(d: DayStats): String {
    val e = d.failReasons.entries.maxByOrNull { it.value } ?: return "未分类"
    return e.key + " " + e.value + " 次"
}

/**
 * 趋势图：一根柱 = 一个时间桶，柱内按结果三段堆叠。
 *
 * ## 两种粒度
 * · **今天** → 24 个小时桶（[hours] 非 null），取 [com.ribbon.gateway.data.HourStat]。
 * · **7/15/30 天** → 每天一个桶，取 [DayStats] 的 ok/warn/failed。
 * 四个区间共用同一套绘制与刻度逻辑，只在桶来源和标签文字上分叉。
 *
 * ## 三段堆叠
 * 从底到顶：成功（绿 tokens.ok）/ 警告（黄 tokens.warn）/ 失败（红 tokens.bad），
 * 各段高度 = 该段数量 / maxTotal × 绘图高；整柱总高表达请求量。
 * 色值与 [rateColor] 同一套。某段为 0 不画；空桶画 3dp 淡灰短横占位。
 *
 * ## 左侧刻度
 * 绘图区左边留固定宽度画 Y 轴数字：0 / 中间值 / 最大值三档，
 * 最大值取窗口内最大桶请求数。不画网格线与坐标轴线；底部仍只标首尾时间。
 */
@Composable
private fun TrendCard(
    tokens: LogTokens,
    days: List<DayStats>,
    hours: List<com.ribbon.gateway.data.HourStat>?,
    rangeLabel: String,
) {
    // 统一桶：总数 / 成功 / 警告 / 事件序列 / 标签；失败 = 总数 - 成功 - 警告
    data class Bucket(
        val total: Int, val ok: Int, val warn: Int,
        val seq: List<Int>, val label: String,
    ) {
        val failed: Int get() = (total - ok - warn).coerceAtLeast(0)
        val sampled: Boolean get() = seq.size >= 4096

        // 相邻同色事件合并成段；无序列时按 成功→警告→失败 兜底
        val runs: List<Pair<Int, Int>> = run {
            if (seq.isEmpty()) {
                buildList {
                    if (ok > 0) add(0 to ok)
                    if (warn > 0) add(1 to warn)
                    if (failed > 0) add(2 to failed)
                }
            } else {
                val out = ArrayList<Pair<Int, Int>>()
                var cur = seq[0]
                var cnt = 1
                for (k in 1 until seq.size) {
                    if (seq[k] == cur) cnt++ else {
                        out.add(cur to cnt); cur = seq[k]; cnt = 1
                    }
                }
                out.add(cur to cnt)
                out
            }
        }
        val seqTotal: Int = runs.sumOf { it.second }.coerceAtLeast(1)
    }

    val buckets: List<Bucket> = remember(hours, days) {
        if (hours != null) {
            hours.map { s ->
                val h = java.util.Calendar.getInstance().apply { timeInMillis = s.startMs }
                    .get(java.util.Calendar.HOUR_OF_DAY)
                Bucket(s.total, s.ok, s.warn, s.seq, String.format(java.util.Locale.US, "%02d:00", h))
            }
        } else {
            // recentDays 今天在前，趋势图左旧右新
            days.reversed().map { Bucket(it.requests, it.ok, it.warn, it.seq, it.day.takeLast(5)) }
        }
    }

    val maxTotal = buckets.maxOfOrNull { it.total }?.coerceAtLeast(1) ?: 1
    // 任一桶事件序列达到 4096 上限即按比例采样，副标题如实标注
    val sampled = buckets.any { it.sampled }
    val unitLabel = if (hours != null) "每小时" else "每天"
    val suffix = if (sampled) "(采样)" else ""
    WbCard(
        modifier = Modifier.padding(horizontal = tokens.pageMargin),
        contentPadding = tokens.cardPadding,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = rangeLabel + "趋势",
                style = TextStyle(
                    fontSize = tokens.textLabel,
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.textPrimary,
                ),
                modifier = Modifier.weight(1f),
            )
            Text(
                text = unitLabel + " · 成功/警告/失败" + suffix,
                style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
            )
        }
        Spacer(Modifier.height(tokens.gapSm))
        Canvas(Modifier.fillMaxWidth().height(96.dp)) {
            val w = size.width
            val h = size.height
            val labelH = 16.dp.toPx()
            val plotH = (h - labelH).coerceAtLeast(1f)
            val n = buckets.size
            if (n == 0) return@Canvas
            // 左侧刻度区：三档数字右对齐贴着绘图区
            val axisW = 30.dp.toPx()
            val plotW = (w - axisW).coerceAtLeast(1f)
            val slot = plotW / n
            val barW = (slot * 0.58f).coerceAtMost(26.dp.toPx()).coerceAtLeast(1f)
            val radius = androidx.compose.ui.geometry.CornerRadius(
                1.dp.toPx().coerceAtMost(barW / 2f),
                1.dp.toPx().coerceAtMost(barW / 2f),
            )
            val okCol = tokens.ok
            val warnCol = tokens.warn
            val badCol = tokens.bad
            val tickColor = tokens.textSecondary.toArgb()
            buckets.forEachIndexed { i, b ->
                val cx = axisW + slot * i + slot / 2f
                val left = cx - barW / 2f
                if (b.total <= 0) {
                    // 空桶：3dp 淡灰短横占位
                    drawRect(
                        color = tokens.textTertiary.copy(alpha = 0.30f),
                        topLeft = Offset(left, plotH - 3.dp.toPx()),
                        size = Size(barW, 3.dp.toPx()),
                    )
                    return@forEachIndexed
                }
                val scale = plotH / maxTotal
                val barH = (b.total * scale).coerceAtLeast(6.dp.toPx())
                fun colOf(code: Int) = when (code) {
                    0 -> okCol
                    1 -> warnCol
                    else -> badCol
                }
                // 事件序列段：按发生顺序从柱底往上堆
                val runs = b.runs
                val seqTotal = b.seqTotal
                var y = plotH
                var lastCol = okCol
                for ((code, cnt) in runs) {
                    val segH = barH * cnt / seqTotal
                    if (segH <= 0f) continue
                    y -= segH
                    lastCol = colOf(code)
                    drawRect(color = lastCol, topLeft = Offset(left, y), size = Size(barW, segH))
                }
                // 柱顶 1dp 微圆：取最后一段（时间上最新）的颜色盖圆角帽，底部补方无缝
                val capH = radius.y.coerceAtMost(plotH - y)
                if (capH > 0f) {
                    drawRoundRect(
                        color = lastCol,
                        topLeft = Offset(left, y),
                        size = Size(barW, capH),
                        cornerRadius = radius,
                    )
                    drawRect(
                        color = lastCol,
                        topLeft = Offset(left, y + capH / 2f),
                        size = Size(barW, capH / 2f),
                    )
                }
            }
            // 左侧 Y 轴刻度：0 / 中间值 / 最大值，右对齐
            val tickPaint = android.graphics.Paint().apply {
                color = tickColor
                textSize = 8.dp.toPx()
                isAntiAlias = true
                textAlign = android.graphics.Paint.Align.RIGHT
            }
            val midVal = (maxTotal + 1) / 2
            val tickX = axisW - 4.dp.toPx()
            drawContext.canvas.nativeCanvas.drawText(
                maxTotal.toString(), tickX, 8.dp.toPx(), tickPaint)
            drawContext.canvas.nativeCanvas.drawText(
                midVal.toString(), tickX, plotH / 2f + 3.dp.toPx(), tickPaint)
            drawContext.canvas.nativeCanvas.drawText(
                "0", tickX, plotH, tickPaint)
            // 底部首尾时间标签
            val paint = android.graphics.Paint().apply {
                color = tickColor
                textSize = 9.dp.toPx()
                isAntiAlias = true
            }
            val leftLabel = buckets.first().label
            drawContext.canvas.nativeCanvas.drawText(leftLabel, axisW, h - 4.dp.toPx(), paint)
            val rightLabel = buckets.last().label
            val rw = paint.measureText(rightLabel)
            drawContext.canvas.nativeCanvas.drawText(rightLabel, w - rw, h - 4.dp.toPx(), paint)
        }
    }
}

/**
 * 成功率配色，全统计页唯一判定入口：≥85% 绿 · 30%–85% 黄 · <30% 红；
 * 无请求不标色。
 */
private fun rateColor(tokens: LogTokens, rate: Double, requests: Int): Color = when {
    requests <= 0 -> tokens.textTertiary
    rate >= 85.0 -> tokens.ok
    rate >= 30.0 -> tokens.warn
    else -> tokens.bad
}

private fun rangeLabel(range: Int): String = if (range <= 1) "今天" else "近 " + range + " 天"


private fun channelName(id: String): String {
    if (id == "-" || id.isEmpty()) return "未标注"
    return com.ribbon.gateway.channel.ChannelRegistry.labelOf(id)
}
