package com.ribbon.gateway.ui.core.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.wbJellyClickable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme

enum class WbButtonStyle {
    Primary,

    Secondary,

    Danger,
}

@Composable
fun WbButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
    style: WbButtonStyle = WbButtonStyle.Primary,
    fillWidth: Boolean = false,
) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    val shape = WbShapes.continuous(WbTheme.radius.button)

    val active = enabled && !busy
    val background: Color = when (style) {
        WbButtonStyle.Danger -> colors.badSolid.copy(alpha = if (active) 0.82f else DisabledAlpha)
        WbButtonStyle.Primary -> colors.accentSolid.copy(alpha = if (active) 0.82f else DisabledAlpha)
        WbButtonStyle.Secondary -> colors.accentSoft.copy(alpha = if (active) 0.72f else DisabledAlpha)
    }
    val contentColor: Color = when (style) {
        WbButtonStyle.Danger, WbButtonStyle.Primary -> colors.onAccent
        // 次要按钮底色是半透明强调色，文字用与主按钮相同的对比色（深色主题下为白）
        WbButtonStyle.Secondary -> if (active) colors.onAccent else colors.textTertiary
    }
    val borderColor: Color = when (style) {
        WbButtonStyle.Secondary -> if (active) colors.accentBorder else colors.divider
        else -> colors.cardSpecular.copy(alpha = 0.24f)
    }

    val widthModifier = if (fillWidth) Modifier else Modifier.wrapContentWidth()
    Box(
        modifier = modifier
            .then(widthModifier)
            .alpha(if (active) 1f else DisabledAlphaSecondary)
            .defaultMinSize(minHeight = dimens.touchButton)
            .clip(shape)
            .background(background)
            .border(dimens.hairline, borderColor, shape)
            .wbJellyClickable(enabled = active, onClick = onClick)
            .padding(horizontal = dimens.lg, vertical = dimens.md),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.layout.Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(dimens.sm),
        ) {
            if (busy) {
                androidx.compose.material3.CircularProgressIndicator(
                    modifier = Modifier.size(dimens.iconList),
                    color = contentColor,
                    strokeWidth = 2.dp,
                )
            }
            Text(
                text = text,
                style = WbTheme.type.label,
                color = contentColor,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
    }
}

@Deprecated("改用 style = WbButtonStyle.Primary / Secondary / Danger", level = DeprecationLevel.WARNING)
@Composable
fun WbButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = true,
    danger: Boolean = false,
    fillWidth: Boolean = false,
) {
    WbButton(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        style = when {
            danger -> WbButtonStyle.Danger
            primary -> WbButtonStyle.Primary
            else -> WbButtonStyle.Secondary
        },
        fillWidth = fillWidth,
    )
}

private const val DisabledAlpha = 0.4f

private const val DisabledAlphaSecondary = 0.34f
