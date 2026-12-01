package com.ribbon.gateway.ui.screen.logs

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ribbon.gateway.GatewayService
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.data.ModelCatalog
import com.ribbon.gateway.data.NetworkPrefs
import com.ribbon.gateway.data.RoutingGroups
import com.ribbon.gateway.server.InFlightOutcome
import com.ribbon.gateway.server.InFlightPhase
import kotlin.math.sqrt

data class FlowRow(
    val providerId: String,
    val providerName: String,
    val model: String,
    val accountLabel: String,
    val streaming: Boolean,
    val accountKey: String = "",
    val groupName: String = "",
    /** 阶段。界面所有阶段文案由它派生。 */
    val phase: InFlightPhase = InFlightPhase.SELECTING,
    /** 结局。null = 仍在途。非 null 表示这行是刚结束、还在停留期内的条目。 */
    val outcome: InFlightOutcome? = null,
    /** 失败原因。仅 outcome == FAILED 时有内容。 */
    val failReason: String = "",
)

/** 该行是否已结束（结束态要按结局着色、且不计入「在途」数）。 */
internal fun isEndedOf(row: FlowRow): Boolean = row.outcome != null

/** 结束态文案唯一入口：成功 / 失败 / 未完成（本侧没排上，区别于上游失败）。 */
internal fun outcomeLabelOf(outcome: InFlightOutcome): String = when (outcome) {
    InFlightOutcome.SUCCEEDED -> "成功"
    InFlightOutcome.FAILED -> "失败"
    InFlightOutcome.INCOMPLETE -> "未完成"
}

/** 阶段文案唯一入口，行内无障碍 / 列标签 / 紧凑账号名共用。 */
internal fun phaseLabelOf(phase: InFlightPhase): String = when (phase) {
    InFlightPhase.SELECTING -> "选号中"
    InFlightPhase.QUEUING -> "排队中"
    InFlightPhase.REQUESTING -> ""
}

/** 该阶段是否需要顶替账号名显示（REQUESTING 时账号名照常显示，不顶替）。 */
internal fun phaseReplacesAccountOf(phase: InFlightPhase): Boolean =
    phase != InFlightPhase.REQUESTING

/** 账号栏显示文案的唯一判定入口，优先级：结束态 > 阶段 > 账号名。 */
internal fun accountColumnLabelOf(row: FlowRow): String = when {
    row.outcome != null -> outcomeLabelOf(row.outcome)
    phaseReplacesAccountOf(row.phase) ->
        row.accountLabel.ifEmpty { phaseLabelOf(row.phase) }
    else -> row.accountLabel.ifEmpty { "—" }
}

@Composable
fun InFlightFlowView(
    rows: List<FlowRow>,
    portLabel: String,
    modifier: Modifier = Modifier,
    extra: Int = 0,
) {
    if (rows.isEmpty()) return
    val tokens = logTokens()
    val measurer = rememberTextMeasurer()

    val topo = remember(rows) { FlowTopology.of(rows) }
    val rowCount = topo.rowCount.coerceAtLeast(1)

    // 最新一条失败原因（rows 按 startedAtMs 降序，firstOrNull 即最新）。
    // 这里只清理换行；截断在绘制处由 fitLabel 按像素宽度处理，保留开头。
    val failNote = remember(rows) {
        rows.firstOrNull { it.failReason.isNotEmpty() }
            ?.failReason?.replace('\n', ' ').orEmpty()
    }

    val height: Dp = FlowMetrics.headerH + FlowMetrics.colHeadH +
        FlowMetrics.rowH * rowCount + FlowMetrics.labelRoom +
        (if (extra > 0 || failNote.isNotEmpty()) FlowMetrics.noteH else 0.dp)

    // 动画相位（0..1 循环），与 row.phase（请求阶段枚举）无关
    val animPhase = if (WbTheme.reduceMotion) FLOW_STILL_PHASE else flowPhase()

    val spoken = remember(rows, extra, portLabel) {
        buildString {
            // 只数仍在途的，不含停留期内的已结束条目
            append("实时流向，共 ").append(rows.count { !isEndedOf(it) } + extra).append(" 条在途。")
            rows.forEach { row ->
                append(if (row.groupName.isEmpty()) "" else row.groupName + "，")
                append(row.providerName).append('，').append(row.model).append('，')
                // 无障碍朗读与视觉显示同走 accountColumnLabelOf
                append(accountColumnLabelOf(row))
                    .append(if (row.streaming) "，流式；" else "，整段；")
            }
            append("端口 ").append(portLabel)
            if (extra > 0) append("，还有 ").append(extra).append(" 条未展开")
        }
    }
    Canvas(modifier.fillMaxWidth().height(height).semantics { contentDescription = spoken }) {
        drawFlow(
            topo = topo,
            rows = rows,
            extra = extra,
            portLabel = portLabel,
            phase = animPhase,
            measurer = measurer,
            tokens = tokens,
            failNote = failNote,
        )
    }
}

private const val PHASE_MS = 2400

private const val FLOW_STILL_PHASE = 0.42f

@Composable
private fun flowPhase(): Float {
    val transition = rememberInfiniteTransition(label = "inflight")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = PHASE_MS, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase",
    )
    return phase
}

internal class FlowTopology(
    val groups: List<String>,
    val providers: List<String>,
    val models: List<String>,
    val accounts: List<String>,
    val hasGroups: Boolean,
) {
    val rowCount: Int
        get() = maxOf(groups.size, providers.size, models.size, accounts.size)

    companion object {
        fun of(rows: List<FlowRow>): FlowTopology {
            val providers = ArrayList<String>()
            val models = ArrayList<String>()
            val accounts = ArrayList<String>()
            val groups = ArrayList<String>()
            for (r in rows) {
                if (r.providerId !in providers) providers.add(r.providerId)
                val mk = r.providerId + NUL + r.model
                if (mk !in models) models.add(mk)
                val ak = r.providerId + NUL + r.accountKey
                if (ak !in accounts) accounts.add(ak)
                if (r.groupName.isNotEmpty() && r.groupName !in groups) groups.add(r.groupName)
            }
            return FlowTopology(
                groups = groups.take(FlowMetrics.MAX_NODES_PER_COL),
                providers = providers.take(FlowMetrics.MAX_NODES_PER_COL),
                models = models.take(FlowMetrics.MAX_NODES_PER_COL),
                accounts = accounts.take(FlowMetrics.MAX_NODES_PER_COL),
                hasGroups = groups.isNotEmpty(),
            )
        }
    }
}

private const val NUL = "\u0000"

private object FlowMetrics {
    const val MAX_NODES_PER_COL = 6

    val headerH: Dp = 20.dp
    val colHeadH: Dp = 14.dp
    val rowH: Dp = 26.dp
    val labelRoom: Dp = 14.dp
    val noteH: Dp = 16.dp
    val sidePad: Dp = 4.dp
    val labelDy: Dp = 5.dp
    val colHeadDy: Dp = 4.dp
    val nodeR: Dp = 3.dp
    val portR: Dp = 4.dp
    val portRing: Dp = 7.dp
    val portTextDy: Dp = 2.dp
    val labelGap: Dp = 10.dp
    val sparkR: Dp = 2.dp
    val sparkHalo: Dp = 6.dp
    val trailLen: Dp = 26.dp
    val litR: Dp = 16.dp
    val haloStep: Dp = 6.dp
    val edgePad: Dp = 2.dp
    val minSpan: Dp = 60.dp
    val minLabelW: Dp = 10.dp

    val railW: Dp = 0.8.dp
    val flowW: Dp = 1.4.dp
    val ringW: Dp = 1.dp
    val portRingW: Dp = 1.2.dp
    const val RING_SCALE = 2.2f
}

private object FlowAlpha {
    const val RAIL = 0.22f
    const val FLOW = 0.70f
    const val SPARK_HALO = 0.22f
    const val NODE_IDLE = 0.40f
    const val GLOW_HALO = 0.35f
    const val GLOW_LIFT = 0.50f
    const val RING_MAX = 0.30f
    const val RING_MIN = 0.10f
    const val PORT_RING = 0.35f
    const val STAGGER = 0.17f
    const val CURVE = 0.42f
    const val FONT_SHRINK_MIN = 0.7f
    const val FONT_SHRINK_STEP = 0.06f
    const val GROUP_NODE_SCALE = 1.15f
}

private fun DrawScope.drawColumnHead(
    text: String,
    columnX: Float,
    y: Float,
    canvasW: Float,
    edgePad: Float,
    style: TextStyle,
    measurer: TextMeasurer,
) {
    val tw = measureWidth(text, style, measurer)
    val x = (columnX - tw / 2f).coerceIn(edgePad, (canvasW - tw - edgePad).coerceAtLeast(edgePad))
    drawText(textMeasurer = measurer, text = text, topLeft = Offset(x, y), style = style)
}

private fun DrawScope.drawFlow(
    topo: FlowTopology,
    rows: List<FlowRow>,
    extra: Int,
    portLabel: String,
    phase: Float,
    measurer: TextMeasurer,
    tokens: LogTokens,
    failNote: String,
) {
    val w = size.width
    val h = size.height
    if (w <= 0f || h <= 0f) return

    val sidePad = FlowMetrics.sidePad.toPx()
    val nodeR = FlowMetrics.nodeR.toPx()
    val labelDy = FlowMetrics.labelDy.toPx()
    val edgePad = FlowMetrics.edgePad.toPx()

    val labelStyle = TextStyle(fontSize = tokens.textMicro, color = tokens.textPrimary)
    val headStyle = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary)
    val portStyle = TextStyle(fontSize = tokens.textMicro, color = tokens.textPrimary)

    val colCount = if (topo.hasGroups) 4 else 3
    val firstLabel = topo.groups.firstOrNull() ?: topo.providers.firstOrNull().orEmpty()
    val firstLabelHalf = measureWidth(firstLabel, labelStyle, measurer) / 2f
    val portText = portLabel.ifEmpty { "—" }
    val portHalf = measureWidth(portText, portStyle, measurer) / 2f
    val edgeMin = sidePad + nodeR + edgePad
    val firstX = maxOf(edgeMin, firstLabelHalf + edgePad)
    val lastX = (w - maxOf(edgeMin, portHalf + edgePad))
        .coerceAtLeast(firstX + FlowMetrics.minSpan.toPx())
    val step = (lastX - firstX) / colCount
    val xs = FloatArray(colCount + 1) { firstX + step * it }

    val top = (FlowMetrics.headerH + FlowMetrics.colHeadH).toPx()
    val colH = FlowMetrics.rowH.toPx() * topo.rowCount.coerceAtLeast(1)

    fun xsIdx(col: Int): Int = if (topo.hasGroups) col else col - 1

    fun yOf(col: Int, i: Int): Float {
        val n = when (col) {
            0 -> topo.groups.size
            1 -> topo.providers.size
            2 -> topo.models.size
            else -> topo.accounts.size
        }.coerceAtLeast(1)
        val slot = colH / n
        return top + slot * i + slot / 2f
    }

    drawText(textMeasurer = measurer, text = "实时流向", topLeft = Offset(sidePad, 0f), style = headStyle)
    // 「在途」只数仍在途的（outcome == null），与 extra（hiddenLive）同一口径。
    // 原写法用「行数 + 隐藏数」相加，把刚结束、还在 1.5~8 秒停留期内显示「成功/失败」的条目也算成在途，
    // 于是同一屏出现两个数字：标题说 N 条在途、行里却有几个已标「成功」。
    // 判据复用 isEndedOf（全文件唯一入口），不在这里另写一套。
    val total = rows.count { !isEndedOf(it) } + extra
    drawRightAligned("$total 条在途", headStyle, w - sidePad, 0f, measurer)

    val colHeadY = FlowMetrics.headerH.toPx() + FlowMetrics.colHeadDy.toPx()
    if (topo.hasGroups) {
        drawColumnHead("路由组", xs[xsIdx(0)], colHeadY, w, edgePad, headStyle, measurer)
    }
    drawColumnHead("渠道", xs[xsIdx(1)], colHeadY, w, edgePad, headStyle, measurer)
    drawColumnHead("模型", xs[xsIdx(2)], colHeadY, w, edgePad, headStyle, measurer)
    drawColumnHead("账号", xs[xsIdx(3)], colHeadY, w, edgePad, headStyle, measurer)

    val portY = top + colH / 2f
    val portX = xs.last()

    val rail = Path()
    val seg = Path()
    val measure = PathMeasure()
    val glow = HashMap<Long, Float>()

    rows.forEachIndexed { idx, r ->
        val gi = if (topo.hasGroups) topo.groups.indexOf(r.groupName) else -1
        val pi = topo.providers.indexOf(r.providerId)
        val mi = topo.models.indexOf(r.providerId + NUL + r.model)
        val ai = topo.accounts.indexOf(r.providerId + NUL + r.accountKey)
        if (pi < 0 || mi < 0 || ai < 0) return@forEachIndexed
        val useGroup = topo.hasGroups && gi >= 0

        val y1 = yOf(1, pi)
        val y2 = yOf(2, mi)
        val y3 = yOf(3, ai)
        val startX = if (useGroup) xs[xsIdx(0)] else xs[xsIdx(1)]
        val startY = if (useGroup) yOf(0, gi) else y1

        rail.reset()
        rail.moveTo(startX, startY)
        var px = startX
        var py = startY
        if (useGroup) {
            curve(rail, px, py, xs[xsIdx(1)], y1)
            px = xs[xsIdx(1)]
            py = y1
        }
        curve(rail, px, py, xs[xsIdx(2)], y2)
        curve(rail, xs[xsIdx(2)], y2, xs[xsIdx(3)], y3)
        curve(rail, xs[xsIdx(3)], y3, portX, portY)

        drawPath(
            path = rail,
            color = tokens.textTertiary.copy(alpha = FlowAlpha.RAIL),
            style = Stroke(width = FlowMetrics.railW.toPx(), cap = StrokeCap.Round),
        )

        measure.setPath(rail, false)
        val len = measure.length
        if (len <= 0f) return@forEachIndexed

        val progress = (phase + idx * FlowAlpha.STAGGER) % 1f
        val head = len * progress
        val tail = (head - FlowMetrics.trailLen.toPx()).coerceAtLeast(0f)
        seg.reset()
        measure.getSegment(tail, head, seg, true)
        // 着色按结构化结局分派：失败红 / 未完成黄（本侧原因）/ 成功与在途用原色
        val flowColor = when (r.outcome) {
            InFlightOutcome.FAILED -> tokens.bad
            InFlightOutcome.INCOMPLETE -> tokens.warn
            InFlightOutcome.SUCCEEDED -> tokens.accent
            null -> if (r.streaming) tokens.accent else tokens.textPrimary
        }
        drawPath(
            path = seg,
            color = flowColor.copy(alpha = FlowAlpha.FLOW),
            style = Stroke(width = FlowMetrics.flowW.toPx(), cap = StrokeCap.Round),
        )

        val pos = measure.getPosition(head)
        drawCircle(flowColor.copy(alpha = FlowAlpha.SPARK_HALO), FlowMetrics.sparkHalo.toPx(), pos)
        if (r.streaming) {
            drawCircle(flowColor, FlowMetrics.sparkR.toPx(), pos)
        } else {
            drawCircle(flowColor, FlowMetrics.sparkR.toPx(), pos,
                style = Stroke(FlowMetrics.ringW.toPx()))
        }

        val litR = FlowMetrics.litR.toPx()
        fun light(col: Int, nodeIdx: Int, nx: Float, ny: Float) {
            if (nodeIdx < 0) return
            val dx = pos.x - nx
            val dy = pos.y - ny
            val d = sqrt(dx * dx + dy * dy)
            if (d >= litR) return
            val g = 1f - d / litR
            val k = glowKey(col, nodeIdx)
            if (g > (glow[k] ?: 0f)) glow[k] = g
        }
        if (useGroup) light(0, gi, xs[xsIdx(0)], yOf(0, gi))
        light(1, pi, xs[xsIdx(1)], y1)
        light(2, mi, xs[xsIdx(2)], y2)
        light(3, ai, xs[xsIdx(3)], y3)
    }

    val columns: List<Int> = if (topo.hasGroups) listOf(0, 1, 2, 3) else listOf(1, 2, 3)
    for (col in columns) {
        val list = when (col) {
            0 -> topo.groups
            1 -> topo.providers
            2 -> topo.models
            else -> topo.accounts
        }
        list.forEachIndexed { i, key ->
            val x = xs[xsIdx(col)]
            val y = yOf(col, i)
            val busy = when (col) {
                0 -> rows.any { it.groupName == key }
                1 -> rows.any { it.providerId == key }
                2 -> rows.any { it.providerId + NUL + it.model == key }
                else -> rows.any { it.providerId + NUL + it.accountKey == key }
            }
            val g = glow[glowKey(col, i)] ?: 0f
            val r = if (col == 0) nodeR * FlowAlpha.GROUP_NODE_SCALE else nodeR
            val base = if (busy) tokens.accent else tokens.textTertiary.copy(alpha = FlowAlpha.NODE_IDLE)

            if (g > 0f) {
                drawCircle(
                    color = tokens.accent.copy(alpha = FlowAlpha.GLOW_HALO * g),
                    radius = r + FlowMetrics.haloStep.toPx() * g,
                    center = Offset(x, y),
                )
            }
            drawCircle(
                color = if (g > 0f) lerpColor(base, tokens.highlight, FlowAlpha.GLOW_LIFT * g) else base,
                radius = r,
                center = Offset(x, y),
            )
            if (busy || g > 0f) {
                drawCircle(
                    color = tokens.accent.copy(alpha = (FlowAlpha.RING_MAX * (1f - g)).coerceAtLeast(FlowAlpha.RING_MIN)),
                    radius = r * FlowMetrics.RING_SCALE,
                    center = Offset(x, y),
                    style = Stroke(FlowMetrics.ringW.toPx()),
                )
            }

            val myIdx = xsIdx(col)
            val distPrev = if (myIdx > 0) xs[myIdx] - xs[myIdx - 1] else Float.MAX_VALUE
            val distNext = if (myIdx < xs.size - 1) xs[myIdx + 1] - xs[myIdx] else Float.MAX_VALUE
            val edgeLimit = minOf(x, w - x) * 2f
            val maxW = (minOf(step, distPrev, distNext, edgeLimit) - FlowMetrics.labelGap.toPx())
                .coerceAtLeast(FlowMetrics.minLabelW.toPx())
            val fitted = fitLabel(labelOf(col, key, rows), labelStyle, maxW, measurer)
            val tw = measureWidth(fitted.first, fitted.second, measurer)
            val drawX = (x - tw / 2f).coerceIn(edgePad, (w - tw - edgePad).coerceAtLeast(edgePad))
            drawText(
                text = fitted.first,
                topLeft = Offset(drawX, y + labelDy),
                style = fitted.second,
                textMeasurer = measurer,
            )

        }
    }

    drawCircle(tokens.accent, FlowMetrics.portR.toPx(), Offset(portX, portY))
    drawCircle(
        color = tokens.accent.copy(alpha = FlowAlpha.PORT_RING),
        radius = FlowMetrics.portRing.toPx(),
        center = Offset(portX, portY),
        style = Stroke(FlowMetrics.portRingW.toPx()),
    )
    run {
        val pw = measureWidth(portText, portStyle, measurer)
        val px = (portX - pw / 2f).coerceIn(edgePad, (w - pw - edgePad).coerceAtLeast(edgePad))
        drawText(
            text = portText,
            topLeft = Offset(px, portY + FlowMetrics.portTextDy.toPx()),
            style = portStyle,
            textMeasurer = measurer,
        )
    }

    if (extra > 0) {
        drawText(
            text = "还有 $extra 条未展开",
            topLeft = Offset(sidePad, h - FlowMetrics.noteH.toPx()),
            style = headStyle,
            textMeasurer = measurer,
        )
    }

    // 最新失败原因：note 区右对齐（与「还有 N 条」左对齐错开，互不遮挡）。
    // 这是 failReason 的**唯一展示点**。
    // 颜色用 warn，与 LogsPage 里「客户端配置问题」同色系——失败但可读。
    //
    // 截断按**像素宽度**走既有 fitLabel（先缩字号、再砍尾加「…」，保留开头）。
    // 不用字符数截断：drawRightAligned 按 right-tw 定位，宽度超出会把文本推到屏幕外，
    // 丢的是开头。可用宽度 = 整宽 - 两侧 padding -「还有 N 条」占位（若存在）。
    if (failNote.isNotEmpty()) {
        val noteStyle = TextStyle(fontSize = tokens.textMicro, color = tokens.warn)
        val extraW = if (extra > 0) {
            measureWidth("还有 $extra 条未展开", headStyle, measurer) + FlowMetrics.labelGap.toPx()
        } else 0f
        val maxW = (w - sidePad * 2 - extraW).coerceAtLeast(0f)
        val (shown, shownStyle) = fitLabel(failNote, noteStyle, maxW, measurer)
        drawRightAligned(
            text = shown,
            style = shownStyle,
            right = w - sidePad,
            y = h - FlowMetrics.noteH.toPx(),
            measurer = measurer,
        )
    }
}

private fun glowKey(col: Int, index: Int): Long =
    (col.toLong() shl 32) or (index.toLong() and 0xFFFFFFFFL)

private fun curve(p: Path, x0: Float, y0: Float, x1: Float, y1: Float) {
    val dx = (x1 - x0) * FlowAlpha.CURVE
    p.cubicTo(x0 + dx, y0, x1 - dx, y1, x1, y1)
}

private fun measureWidth(text: String, style: TextStyle, measurer: TextMeasurer): Float =
    if (text.isEmpty()) 0f
    else measurer.measure(AnnotatedString(text), style, maxLines = 1).size.width.toFloat()

private fun fitLabel(
    text: String,
    style: TextStyle,
    maxW: Float,
    measurer: TextMeasurer,
): Pair<String, TextStyle> {
    if (text.isEmpty()) return text to style
    if (measureWidth(text, style, measurer) <= maxW) return text to style
    val base = style.fontSize.value
    var size = base
    while (size > base * FlowAlpha.FONT_SHRINK_MIN) {
        size -= base * FlowAlpha.FONT_SHRINK_STEP
        val smaller = style.copy(fontSize = size.sp)
        if (measureWidth(text, smaller, measurer) <= maxW) return text to smaller
    }
    val tight = style.copy(fontSize = (base * FlowAlpha.FONT_SHRINK_MIN).sp)
    var end = text.length
    while (end > 1 && measureWidth(text.substring(0, end) + "…", tight, measurer) > maxW) end--
    return text.substring(0, end) + "…" to tight
}

private fun DrawScope.drawRightAligned(
    text: String,
    style: TextStyle,
    right: Float,
    y: Float,
    measurer: TextMeasurer,
) {
    val tw = measureWidth(text, style, measurer)
    drawText(
        text = text,
        topLeft = Offset(right - tw, y),
        style = style,
        textMeasurer = measurer,
    )
}

private fun lerpColor(from: Color, to: Color, t: Float): Color {
    val tt = t.coerceIn(0f, 1f)
    return Color(
        red = from.red + (to.red - from.red) * tt,
        green = from.green + (to.green - from.green) * tt,
        blue = from.blue + (to.blue - from.blue) * tt,
        alpha = from.alpha + (to.alpha - from.alpha) * tt,
    )
}

private fun labelOf(col: Int, key: String, rows: List<FlowRow>): String = when (col) {
    0 -> key
    1 -> shortProviderName(rows.firstOrNull { it.providerId == key }?.providerName ?: key)
    2 -> compactModelName(key.substringAfter(NUL), key.substringBefore(NUL))
    else -> {
        val pid = key.substringBefore(NUL)
        val uid = key.substringAfter(NUL)
        // 阶段顶替与账号名回落统一走 accountColumnLabelOf（QUEUING 显示「排队中」）
        val row = rows.firstOrNull { it.providerId == pid && it.accountKey == uid }
        if (row != null) accountColumnLabelOf(row) else compactAccount(uid)
    }
}

private fun shortProviderName(full: String): String = when {
    full.startsWith("WorkBuddy") -> "WorkBuddy"
    full.startsWith("CodeArts") -> "CodeArts"
    full.startsWith("Trae", true) -> "TRAE"
    full.startsWith("Loomy") -> "Loomy"
    full.startsWith("MiniMax") -> "MiniMax"
    full.startsWith("Raccoon") -> "Raccoon"
    full.startsWith("Qoder") -> "Qoder"
    else -> full
}

private fun compactModelName(model: String, providerId: String): String {
    var n = ModelCatalog.entryOf(providerId, model)?.name?.takeIf { it.isNotEmpty() } ?: model
    if (n.startsWith("sn-")) n = n.removePrefix("sn-")
    val parts = n.split('-')
    if (parts.size > 1 && parts.last().all { it.isDigit() } && parts.last().length >= 4) {
        n = parts.dropLast(1).joinToString("-")
    }
    return n
}

private fun compactAccount(uid: String): String {
    // uid 为空说明这一行还没选定账号，**且这条 FlowRow 没带 phase**（带 phase 的走 labelOf 的 accountColumnLabelOf 分支）。
    // 保留「选号中」是兜底：真的没有阶段信息时，就说最少的那件事。
    if (uid.isEmpty()) return phaseLabelOf(InFlightPhase.SELECTING)
    if (uid.length <= 8) return uid
    val core = uid.substringAfterLast('-').ifEmpty { uid }
    return if (core.length <= 8) core else "…" + core.takeLast(6)
}

fun buildInFlightRows(store: AccountStore): Pair<List<FlowRow>, Int> {
    val flights = GatewayService.inFlightSnapshot()
    if (flights.isEmpty()) return emptyList<FlowRow>() to 0
    // 昵称 map 用 provider/uid 复合键：不同渠道可能共享同一 uid
    val nickOf = store.snapshot().associate { it.provider + "/" + it.uid to it.nickname }
    val rows = flights
        .sortedByDescending { it.startedAtMs }
        .take(FlowMetrics.MAX_NODES_PER_COL)
        .map {
            val name = ChannelRegistry.byId(it.providerId)?.displayName ?: it.providerId
            val gid = it.groupId
            val gname = if (gid.isEmpty()) "" else RoutingGroups.findAny(gid)?.displayName ?: gid
            val uid = it.accountUid ?: ""
            FlowRow(
                providerId = it.providerId,
                providerName = name,
                model = it.model,
                accountLabel = nickOf[it.providerId + "/" + uid] ?: "",
                streaming = it.streaming,
                accountKey = uid,
                groupName = gname,
                // 阶段直传，界面文案统一由 phaseLabelOf 派生
                phase = it.phase,
                // 结束态直传网关算好的结构化结果
                outcome = it.outcome,
                failReason = it.failReason,
            )
        }
    // 「还有 N 条未展开」只数仍在途的，不含停留期内的已结束条目
    val liveCount = flights.count { it.outcome == null }
    val hiddenLive = (liveCount - rows.count { it.outcome == null }).coerceAtLeast(0)
    return rows to hiddenLive
}

fun currentPortLabel(context: android.content.Context): String {
    val port = if (GatewayService.isRunning && GatewayService.port > 0) {
        GatewayService.port
    } else {
        NetworkPrefs.port(context)
    }
    return ":" + port
}
