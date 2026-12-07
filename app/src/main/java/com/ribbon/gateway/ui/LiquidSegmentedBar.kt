package com.ribbon.gateway.ui.compose

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbTheme
import kotlin.math.roundToInt

private val BarHeight = 44.dp
private val BarInset = 4.dp

@Composable
fun LiquidSegmentedBar(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (labels.isEmpty()) return
    val colors = WbTheme.colors
    val density = LocalDensity.current
    val isDark = colors.isDark
    val reduceMotion = WbTheme.reduceMotion
    val shape = RoundedCornerShape(percent = 50)

    var dockPx by remember { mutableFloatStateOf(0f) }
    var pressed by remember { mutableIntStateOf(-1) }

    val n = labels.size
    val idx = selectedIndex.coerceIn(0, n - 1)
    val insetPx = with(density) { BarInset.toPx() }
    val segPx = if (dockPx > insetPx * 2f * n) dockPx / n else 0f
    val innerPx = if (segPx > 0f) (segPx - insetPx * 2f).coerceAtLeast(1f) else 0f

    val center by animateFloatAsState(
        targetValue = (idx + 0.5f) * segPx,
        animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.62f, stiffness = 520f),
        label = "liquidSegCenter",
    )
    val indWidth by animateFloatAsState(
        targetValue = innerPx * (if (pressed >= 0) 1.06f else 1f),
        animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.72f, stiffness = 660f),
        label = "liquidSegWidth",
    )

    val dockBrush = Brush.verticalGradient(
        listOf(
            // 深色下白色只该是"极淡的提亮"，不是"涂白"：
            // 多层白叠加会把选中项变成一块灰白塑料，与深色界面脱节。
            if (isDark) Color(0x12FFFFFF) else Color(0x3DFFFFFF),
            if (isDark) Color(0x0AFFFFFF) else Color(0x1AFFFFFF),
        )
    )
    val edgeBrush = Brush.verticalGradient(
        listOf(
            colors.textPrimary.copy(alpha = if (isDark) 0.22f else 0.12f),
            colors.textPrimary.copy(alpha = 0.05f),
        )
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(BarHeight)
            .onSizeChanged { dockPx = it.width.toFloat() }
            .clip(shape)
            .background(dockBrush)
            .border(width = 0.8.dp, brush = edgeBrush, shape = shape),
    ) {
        if (indWidth > 1f && segPx > 0f) {
            val leftMax = (dockPx - indWidth - insetPx).coerceAtLeast(insetPx)
            val left = (center - indWidth / 2f)
                .let { if (it.isFinite()) it else insetPx }
                .coerceIn(insetPx, leftMax)
            val indBrush = Brush.verticalGradient(
                listOf(
                    colors.accent.copy(alpha = 0.40f),
                    colors.accent.copy(alpha = 0.16f),
                )
            )
            Box(
                Modifier
                    .offset { IntOffset(left.roundToInt(), 0) }
                    .width(with(density) { indWidth.toDp() })
                    .fillMaxHeight()
                    .padding(vertical = BarInset)
                    .clip(shape)
                    .background(indBrush)
                    .drawWithCache {
                        // 高光与光点用低透明度，叠在 7% 容器底上保持选中项不发白
                        val top = Brush.verticalGradient(
                            listOf(Color(0x1FFFFFFF), Color(0x00FFFFFF)),
                            startY = 0f,
                            endY = size.height * 0.7f,
                        )
                        val dot = Color(0x14FFFFFF)
                        onDrawWithContent {
                            drawContent()
                            drawRect(brush = top)
                            drawCircle(
                                color = dot,
                                radius = size.height * 0.10f,
                                center = Offset(size.width * 0.5f, size.height * 0.26f),
                            )
                        }
                    }
                    .border(
                        width = 0.8.dp,
                        // 选中态描边：40% 白在深色底上会亮成一条白线，
                        // 压到 26% 后才是"玻璃边缘反光"而不是"白框"。
                        brush = Brush.verticalGradient(
                            listOf(Color(0x42FFFFFF), Color(0x0DFFFFFF))
                        ),
                        shape = shape,
                    ),
            )
        }

        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = BarInset),
        ) {
            labels.forEachIndexed { i, label ->
                val active = i == idx
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .pointerInput(i) {
                            detectTapGestures(
                                onPress = {
                                    pressed = i
                                    val released = tryAwaitRelease()
                                    pressed = -1
                                    if (released) onSelect(i)
                                }
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = WbTheme.type.label,
                        color = if (active) colors.textPrimary else colors.textSecondary,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
