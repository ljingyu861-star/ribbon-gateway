package com.ribbon.gateway.ui.screen.console

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.ribbon.gateway.ui.core.WbColors
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.wbJellyClickable
import java.util.Locale

@Immutable
internal data class ConsoleTokens(
    val title: androidx.compose.ui.text.TextStyle,
    val stat: androidx.compose.ui.text.TextStyle,
    val heading: androidx.compose.ui.text.TextStyle,
    val body: androidx.compose.ui.text.TextStyle,
    val label: androidx.compose.ui.text.TextStyle,
    val caption: androidx.compose.ui.text.TextStyle,
    val micro: androidx.compose.ui.text.TextStyle,
    val gapXxs: Dp,
    val gapXs: Dp,
    val gapSm: Dp,
    val gapMd: Dp,
    val gapLg: Dp,
    val gapXl: Dp,
    val pageMargin: Dp,
    val cardPadding: Dp,
    val cardGap: Dp,
    val pageTopSpace: Dp,
    val navSpace: Dp,
    val touchMin: Dp,
    val touchButton: Dp,
    val dotSm: Dp,
    val hairline: Dp,
    val radiusCard: Dp,
    val radiusButton: Dp,
    val radiusPill: Dp,
    val wbColors: WbColors,
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val onAccent: Color,
    val ok: Color,
    val warn: Color,
    val bad: Color,
)

@Composable
internal fun consoleTokens(): ConsoleTokens {
    val c = WbTheme.colors
    val d = WbTheme.dimens
    val t = WbTheme.type
    return ConsoleTokens(
        title = t.title,
        stat = t.stat,
        heading = t.heading,
        body = t.body,
        label = t.label,
        caption = t.caption,
        micro = t.micro,
        gapXxs = d.xxs,
        gapXs = d.xs,
        gapSm = d.sm,
        gapMd = d.md,
        gapLg = d.lg,
        gapXl = d.xl,
        pageMargin = d.pageMargin,
        cardPadding = d.cardPadding,
        cardGap = d.cardGap,
        pageTopSpace = d.pageTopSpace,
        navSpace = d.navFloatSpace,
        touchMin = d.touchMin,
        touchButton = d.touchButton,
        dotSm = d.dotSm,
        hairline = d.hairline,
        radiusCard = d.radiusCard,
        radiusButton = d.radiusButton,
        radiusPill = d.radiusPill,
        wbColors = c,
        isDark = c.isDark,
        bg = c.bg,
        surface = c.surface,
        divider = c.divider,
        textPrimary = c.textPrimary,
        textSecondary = c.textSecondary,
        textTertiary = c.textTertiary,
        accent = c.accent,
        onAccent = c.onAccent,
        ok = c.ok,
        warn = c.warn,
        bad = c.bad,
    )
}

internal object HeroGlass {
    fun ambient(isDark: Boolean): Float = if (isDark) 0.05f else 0.07f
}

@Composable
internal fun CcText(
    text: String,
    style: androidx.compose.ui.text.TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    weight: FontWeight? = null,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    align: TextAlign? = null,
    monospace: Boolean = false,
) {
    Text(
        text = text,
        modifier = modifier,
        style = if (monospace) style.copy(fontFamily = FontFamily.Monospace) else style,
        color = color,
        fontWeight = weight,
        maxLines = maxLines,
        overflow = overflow,
        textAlign = align,
    )
}

@Composable
internal fun CcGroupTitle(tokens: ConsoleTokens, text: String, modifier: Modifier = Modifier) {
    CcText(
        text = text,
        style = tokens.label,
        color = tokens.textTertiary,
        modifier = modifier,
        maxLines = 1,
    )
}

@Composable
internal fun CcDivider(tokens: ConsoleTokens, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(tokens.hairline)
            .background(tokens.divider)
    )
}

@Composable
internal fun CcKeyValueRow(
    tokens: ConsoleTokens,
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = tokens.touchMin)
            .then(
                if (onClick != null) {
                    Modifier.wbJellyClickable { onClick() }
                } else Modifier
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CcText(text = label, style = tokens.caption, color = tokens.textTertiary, maxLines = 1)
        CcText(
            text = value,
            style = tokens.caption,
            color = tokens.textSecondary,
            monospace = true,
            align = TextAlign.End,
            modifier = Modifier
                .weight(1f)
                .padding(start = tokens.gapMd, top = tokens.gapSm, bottom = tokens.gapSm),
        )
    }
}

@Composable
internal fun CcStatCell(
    tokens: ConsoleTokens,
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    valueColor: Color = tokens.textPrimary,
) {
    Column(
        modifier = modifier.padding(horizontal = tokens.gapSm),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CcText(
            text = value,
            style = tokens.heading,
            color = valueColor,
            maxLines = 1,
            align = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        CcText(
            text = label,
            style = tokens.caption,
            color = tokens.textTertiary,
            maxLines = 1,
            align = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = tokens.gapXxs),
        )
    }
}

@Composable
internal fun CcRingStatCell(
    tokens: ConsoleTokens,
    /** null = 该时段没有样本，显示「—」而不是 0（0 会被误读成「真的 0% 命中」）。 */
    percent: Int?,
    label: String,
    modifier: Modifier = Modifier,
    color: Color = tokens.accent,
) {
    val p = (percent ?: 0).coerceIn(0, 100)
    Column(
        modifier = modifier.padding(horizontal = tokens.gapSm),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(tokens.touchButton)) {
                val stroke = size.minDimension * 0.10f
                val inset = stroke / 2f
                val arcSize = androidx.compose.ui.geometry.Size(
                    size.width - stroke, size.height - stroke)
                drawArc(
                    color = tokens.divider,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                    size = arcSize,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(
                        width = stroke,
                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                    ),
                )
                if (p > 0 && percent != null) {
                    drawArc(
                        color = color,
                        startAngle = -90f,
                        sweepAngle = 360f * (p / 100f),
                        useCenter = false,
                        topLeft = androidx.compose.ui.geometry.Offset(inset, inset),
                        size = arcSize,
                        style = androidx.compose.ui.graphics.drawscope.Stroke(
                            width = stroke,
                            cap = androidx.compose.ui.graphics.StrokeCap.Round,
                        ),
                    )
                }
            }
            CcText(
                text = if (percent == null) "—" else p.toString() + "%",
                style = tokens.caption,
                color = tokens.textPrimary,
                weight = FontWeight.SemiBold,
                maxLines = 1,
                align = TextAlign.Center,
            )
        }
        CcText(
            text = label,
            style = tokens.caption,
            color = tokens.textTertiary,
            maxLines = 1,
            align = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = tokens.gapXxs),
        )
    }
}

@Composable
internal fun CcStatDivider(tokens: ConsoleTokens) {
    Box(
        Modifier
            .padding(vertical = tokens.gapXs)
            .width(tokens.hairline)
            .height(tokens.touchButton)
            .background(tokens.divider)
    )
}

@Composable
internal fun CcAmbientBackdrop(tokens: ConsoleTokens) {
    val accent = tokens.accent
    val ok = tokens.ok
    val alpha = HeroGlass.ambient(tokens.isDark)
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val c1 = Offset(w * 0.16f, h * 0.05f)
        val r1 = w * 0.85f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(accent.copy(alpha = alpha), Color.Transparent),
                center = c1,
                radius = r1,
            ),
            radius = r1,
            center = c1,
        )
        val c2 = Offset(w * 0.98f, h * 0.44f)
        val r2 = w * 0.72f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(ok.copy(alpha = alpha * 0.8f), Color.Transparent),
                center = c2,
                radius = r2,
            ),
            radius = r2,
            center = c2,
        )
    }
}

// 「余额未获取」弹窗：结构化可滚列表，每行「中文渠道名：昵称」+ 右箭头，点击跳该账号详情。
// 材料：弹窗外壳用实色 surface + 1dp 描边（内容卡材料）；
// 列表项只用 Row + divider 分隔，不套玻璃卡。
// 中文名取 ChannelRegistry.of(acc)?.displayName（一个概念一份权威），不编映射表；
// displayName 本身含英文（如「腾讯 WorkBuddy」）保持原样。触控区 >= touchMin(44dp)。
@Composable
internal fun CcMissingAccountsDialog(
    tokens: ConsoleTokens,
    accounts: List<Account>,
    onOpenAccount: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    com.ribbon.gateway.ui.core.components.WbDialog(
        title = accounts.size.toString() + " 个账号余额未获取",
        onDismiss = onDismiss,
        cancelText = null,
        confirmText = "知道了",
        onConfirm = onDismiss,
    ) {
        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        com.ribbon.gateway.ui.core.WbGlassScrollEffects(scrolling = listState.isScrollInProgress) {
        LazyColumn(
            state = listState,
            modifier = Modifier.heightIn(
                max = with(LocalDensity.current) {
                    LocalWindowInfo.current.containerSize.height.toDp()
                } * 0.45f,
            ),
        ) {
            items(accounts, key = { it.provider + "/" + it.uid }) { acc ->
                val channelName = ChannelRegistry.labelOf(acc.provider)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = tokens.touchMin)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onOpenAccount(acc.provider + "/" + acc.uid) }
                        // 整行可点但读屏只能读到文字，行为语义挂在这行上；
                        // 箭头图标标 null，否则会「渠道：昵称」+「查看账号详情」读两遍。
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = "查看账号详情：" + channelName + "：" + acc.nickname
                        }
                        .padding(vertical = tokens.gapSm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CcText(
                        text = channelName + "：" + acc.nickname,
                        style = tokens.label,
                        color = tokens.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = tokens.textTertiary,
                        modifier = Modifier.size(WbTheme.dimens.iconList),
                    )
                }
            }
        }
        }
    }
}

internal fun formatCredits(v: Double): String {
    val rounded = Math.round(v * 100) / 100.0
    return if (rounded == Math.floor(rounded)) String.format(Locale.US, "%,.0f", rounded)
    else String.format(Locale.US, "%,.2f", rounded)
}

internal fun formatTokenCount(v: Double): String {
    val abs = Math.abs(v)
    fun trimmed(x: Double): String {
        val r = Math.round(x * 10.0) / 10.0
        return if (r == Math.floor(r)) String.format(Locale.US, "%.0f", r)
        else String.format(Locale.US, "%.1f", r)
    }
    return when {
        abs >= 1_000_000_000 -> trimmed(v / 1_000_000_000) + "B"
        abs >= 1_000_000 -> trimmed(v / 1_000_000) + "M"
        abs >= 1_000 -> trimmed(v / 1_000) + "K"
        else -> Math.round(v).toString()
    }
}

internal fun formatUptime(startedAtMs: Long, nowMs: Long): String {
    if (startedAtMs <= 0L) return "刚刚"
    val sec = ((nowMs - startedAtMs) / 1000).coerceAtLeast(0)
    if (sec < 60) return "刚刚"
    val h = sec / 3600
    val m = sec % 3600 / 60
    val s = sec % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)
}

internal fun maskApiKey(k: String): String =
    if (k.length <= 14) k else k.take(9) + "…" + k.takeLast(4)
