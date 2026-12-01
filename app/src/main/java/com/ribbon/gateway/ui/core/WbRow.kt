package com.ribbon.gateway.ui.core.components

import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import com.ribbon.gateway.ui.core.WbTheme

@Composable
fun WbRow(
    title: String,
    modifier: Modifier = Modifier,
    hint: String? = null,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    subtitle: String? = null,
) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    // 全局不渲染副标题：行内只保留标题与右侧信息，避免重复说明文字
    val second: String? = null

    val base = modifier
        .fillMaxWidth()
        .heightIn(min = dimens.touchRow)
    val clickable = if (onClick != null) base.clickable(onClick = onClick) else base

    Row(
        modifier = clickable.padding(
            horizontal = dimens.cardPadding,
            vertical = dimens.md,
        ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dimens.md),
    ) {
        if (leading != null) {
            leading()
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = WbTheme.type.body,
                color = colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!second.isNullOrEmpty()) {
                Spacer(Modifier.height(dimens.xxs))
                Text(
                    text = second,
                    style = WbTheme.type.caption,
                    color = colors.textTertiary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!value.isNullOrEmpty()) {
            Text(
                text = value,
                style = WbTheme.type.label,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        trailing?.invoke()
    }
}

@Composable
fun WbRowArrow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    value: String? = null,
    subtitle: String? = null,
) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    WbRow(
        title = title,
        hint = hint,
        subtitle = subtitle,
        value = value,
        onClick = onClick,
        modifier = modifier,
        trailing = {
            Icon(
                imageVector = Icons.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.textTertiary,
                modifier = Modifier.size(dimens.iconList),
            )
        },
    )
}

@Composable
fun WbRowSwitch(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    val second = hint ?: subtitle
    val switchColors = SwitchDefaults.colors(
        checkedThumbColor = colors.onAccent,
        checkedTrackColor = colors.accentSolid,
        checkedBorderColor = Color.Transparent,
        checkedIconColor = colors.onAccent,
        uncheckedThumbColor = colors.surface,
        uncheckedTrackColor = colors.surfaceHighest,
        uncheckedBorderColor = colors.divider,
        uncheckedIconColor = Color.Transparent,
    )

    WbRow(
        title = title,
        hint = second,
        onClick = if (enabled) ({ onCheckedChange(!checked) }) else null,
        modifier = modifier,
        trailing = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                enabled = enabled,
                colors = switchColors,
            )
        },
    )
}

@Composable
fun WbSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    WbRowSwitch(
        title = title,
        checked = checked,
        onCheckedChange = onCheckedChange,
        hint = hint,
        modifier = modifier,
        subtitle = subtitle,
        enabled = enabled,
    )
}

@Composable
fun WbRowIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier,
    tint: Color = WbTheme.colors.textSecondary,
) {
    val dimens = WbTheme.dimens
    Box(Modifier.size(dimens.iconBox), contentAlignment = Alignment.Center) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(dimens.iconList),
        )
    }
}
