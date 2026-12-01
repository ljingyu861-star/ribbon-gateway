package com.ribbon.gateway.ui.core.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow

/** 分层液态玻璃：背景采样、色彩层、内容、表面光泽。 */
@Composable
fun GlassSurface(
    backdrop: Backdrop?,
    shape: Shape,
    modifier: Modifier = Modifier,
    tint: Color? = null,
    refract: Dp = 16.dp,
    content: @Composable () -> Unit = {},
) {
    val colors = com.ribbon.gateway.ui.core.WbTheme.colors
    val fill = tint ?: colors.cardTranslucent
    val edge = colors.cardSpecular
    // 是否执行折射只看滚动状态，绝不切换可组合结构，避免切页或停滚动时整树重建。
    val refractEnabled = com.ribbon.gateway.ui.core.LocalGlassEffectsEnabled.current
    if (backdrop != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Box(
            modifier.drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    if (refractEnabled && size.width.isFinite() && size.height.isFinite() &&
                        size.width > 0f && size.height > 0f) {
                        vibrancy()
                        runCatching { lens(refract.toPx() * 0.55f, refract.toPx() * 0.42f) }
                    }
                },
                highlight = { Highlight(alpha = 0.08f) },
                shadow = { Shadow(radius = 10.dp, alpha = 0.20f) },
                innerShadow = { InnerShadow(radius = 5.dp, alpha = 0.12f) },
                onDrawSurface = { drawRect(fill) },
                onDrawFront = {
                    drawRect(
                        brush = Brush.verticalGradient(
                            0f to colors.cardGloss,
                            0.38f to Color.Transparent,
                            1f to colors.cardAltBottom.copy(alpha = 0.12f),
                        )
                    )
                },
            ).border(0.5.dp, edge.copy(alpha = edge.alpha * 0.55f), shape),
        ) { content() }
    } else {
        Box(
            modifier
                .clip(shape)
                .background(
                    Brush.verticalGradient(
                        0f to fill,
                        1f to colors.cardAltBottom.copy(alpha = fill.alpha * 0.72f),
                    )
                )
                .border(0.5.dp, edge.copy(alpha = edge.alpha * 0.45f), shape),
        ) { content() }
    }
}
