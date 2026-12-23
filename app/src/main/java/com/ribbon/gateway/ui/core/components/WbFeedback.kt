package com.ribbon.gateway.ui.core.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme

enum class WbRefreshState(val label: String) {
    Waiting("等待"),
    Refreshing("刷新中"),
    Success("成功"),
    Failed("失败"),
    RateLimited("限流"),
    Invalid("失效"),
}

@Composable
fun WbStatusDot(
    color: Color,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    Box(modifier.size(20.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(if (active) 18.dp else 16.dp)
                .background(
                    Brush.radialGradient(
                        0f to color.copy(alpha = if (active) 0.32f else 0.22f),
                        1f to Color.Transparent,
                    ),
                    WbShapes.pill(),
                ),
        )
        Box(Modifier.size(6.dp).clip(WbShapes.pill()).background(color))
    }
}

@Composable
/** 动态状态标志；[label] 为空时用状态自带的文案。 */
fun WbRefreshBadge(
    state: WbRefreshState,
    label: String? = null,
    modifier: Modifier = Modifier,
    // 账号卡上它紧挨着「正常」徽标，圆点与徽标语义重复且视觉突兀，可以关掉
    showDot: Boolean = true,
) {
    val colors = WbTheme.colors
    val tone = when (state) {
        WbRefreshState.Success -> WbBadgeTone.Ok
        WbRefreshState.Failed, WbRefreshState.Invalid -> WbBadgeTone.Bad
        WbRefreshState.RateLimited -> WbBadgeTone.Warn
        WbRefreshState.Refreshing -> WbBadgeTone.Accent
        WbRefreshState.Waiting -> WbBadgeTone.Neutral
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.xxs),
    ) {
        if (state == WbRefreshState.Refreshing) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 1.5.dp,
                color = colors.accent,
            )
        } else if (showDot) {
            WbStatusDot(toneColor(tone))
        }
        WbBadge(text = label ?: state.label, tone = tone)
    }
}

@Composable
fun WbRefreshProgress(
    done: Int,
    total: Int,
    modifier: Modifier = Modifier,
) {
    val safeTotal = total.coerceAtLeast(0)
    val safeDone = done.coerceIn(0, safeTotal)
    val target = if (safeTotal == 0) 0f else safeDone.toFloat() / safeTotal
    val progress by animateFloatAsState(
        targetValue = target,
        animationSpec = if (WbTheme.reduceMotion) snap() else spring(
            dampingRatio = 0.82f,
            stiffness = 420f,
        ),
        label = "wbRefreshProgress",
    )
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.xs)) {
        Text(
            text = "已刷新 $safeDone/$safeTotal",
            style = WbTheme.type.caption,
            color = WbTheme.colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth().height(5.dp).clip(WbShapes.pill()),
            color = WbTheme.colors.accent,
            trackColor = WbTheme.colors.accentSoft,
        )
    }
}

@Composable
fun WbSkeleton(
    modifier: Modifier = Modifier,
    rows: Int = 3,
) {
    val sweep = if (WbTheme.reduceMotion) {
        null
    } else {
        val transition = rememberInfiniteTransition(label = "wbSkeleton")
        val phase by transition.animateFloat(
            initialValue = -0.4f,
            targetValue = 1.4f,
            animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
            label = "wbSkeletonSweep",
        )
        phase
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.md)) {
        repeat(rows.coerceAtLeast(1)) { index ->
            Box(
                Modifier
                    .fillMaxWidth(if (index == rows - 1) 0.64f else 1f)
                    .height(WbTheme.dimens.touchRow)
                    .clip(WbShapes.continuous(WbTheme.radius.input))
                    .background(
                        if (sweep == null) {
                            Brush.linearGradient(
                                listOf(WbTheme.colors.cardAlt, WbTheme.colors.cardAlt),
                            )
                        } else {
                            Brush.linearGradient(
                                colors = listOf(
                                    WbTheme.colors.cardAlt,
                                    WbTheme.colors.cardGloss,
                                    WbTheme.colors.cardAlt,
                                ),
                                start = Offset.Zero,
                                end = Offset(360.dp.value * sweep, 0f),
                            )
                        },
                    ),
            )
        }
    }
}

@Composable
fun WbErrorState(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    busy: Boolean = false,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(WbTheme.dimens.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.md),
    ) {
        Text(
            text = message,
            style = WbTheme.type.body,
            color = WbTheme.colors.bad,
            maxLines = 6,
            overflow = TextOverflow.Ellipsis,
        )
        WbButton(
            text = if (busy) "重试中" else "重试",
            onClick = onRetry,
            busy = busy,
            style = WbButtonStyle.Secondary,
        )
    }
}

@Composable
private fun toneColor(tone: WbBadgeTone): Color = when (tone) {
    WbBadgeTone.Ok -> WbTheme.colors.ok
    WbBadgeTone.Warn -> WbTheme.colors.warn
    WbBadgeTone.Bad -> WbTheme.colors.bad
    WbBadgeTone.Accent -> WbTheme.colors.textPrimary
    WbBadgeTone.Neutral -> WbTheme.colors.textTertiary
}
