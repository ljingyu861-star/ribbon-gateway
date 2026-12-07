package com.ribbon.gateway.ui.core.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme

enum class WbBadgeTone {
    Ok,
    Warn,
    Bad,
    Neutral,
    Accent,
}

@Composable
fun WbBadge(
    text: String,
    tone: WbBadgeTone,
    modifier: Modifier = Modifier,
) {
    val colors = WbTheme.colors
    val fg: Color
    val bg: Color
    when (tone) {
        WbBadgeTone.Ok -> {
            fg = colors.okBadgeFg
            bg = colors.okBg
        }
        WbBadgeTone.Warn -> {
            fg = colors.warnBadgeFg
            bg = colors.warn.copy(alpha = BadgeBgAlpha)
        }
        WbBadgeTone.Bad -> {
            fg = colors.bad
            bg = colors.bad.copy(alpha = BadgeBgAlpha)
        }
        WbBadgeTone.Accent -> {
            fg = colors.textPrimary
            bg = colors.accentSoft
        }
        WbBadgeTone.Neutral -> {
            fg = colors.textSecondary
            bg = colors.neutralBg
        }
    }
    BadgeBody(text = text, fg = fg, bg = bg, modifier = modifier)
}

@Composable
fun WbBadge(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    filled: Boolean = false,
) {
    val colors = WbTheme.colors
    val fg = if (filled) colors.onAccent else color
    val bg = if (filled) color else color.copy(alpha = BadgeBgAlpha)
    BadgeBody(text = text, fg = fg, bg = bg, modifier = modifier)
}

@Composable
private fun BadgeBody(
    text: String,
    fg: Color,
    bg: Color,
    modifier: Modifier,
) {
    val dimens = WbTheme.dimens
    val shape = WbShapes.pill()
    androidx.compose.foundation.layout.Box(
        modifier = modifier
            .wrapContentSize()
            .background(
                androidx.compose.ui.graphics.Brush.radialGradient(
                    0f to fg.copy(alpha = 0.14f),
                    1f to Color.Transparent,
                ),
                shape,
            )
            .padding(dimens.xxs),
    ) {
        Text(
            text = text,
            style = WbTheme.type.micro,
            color = fg,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier
                .clip(shape)
                .background(bg)
                .border(0.5.dp, fg.copy(alpha = BadgeBorderAlpha), shape)
                .padding(horizontal = dimens.sm, vertical = dimens.xxs),
        )
    }
}

private const val BadgeBgAlpha = 0.12f
private const val BadgeBorderAlpha = 0.16f
