package com.ribbon.gateway.ui.screen.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.wbJellyPress
import com.ribbon.gateway.ui.core.components.WbButton
import com.ribbon.gateway.ui.core.components.WbButtonStyle
import com.ribbon.gateway.ui.core.components.WbCard
import com.ribbon.gateway.ui.core.components.WbGroupTitle
import com.ribbon.gateway.ui.core.components.WbRow
import com.ribbon.gateway.ui.core.components.WbRowArrow
import com.ribbon.gateway.ui.core.components.WbRowDivider
import com.ribbon.gateway.ui.core.components.WbRowSwitch

@Composable
internal fun StSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    WbGroupTitle(text = title)
    StCard {
        content()
    }
    Spacer(Modifier.height(WbTheme.dimens.sm))
}

@Composable
internal fun StCard(content: @Composable ColumnScope.() -> Unit) {
    WbCard(modifier = Modifier.fillMaxWidth(), contentPadding = WbTheme.dimens.none) {
        content()
    }
}

@Composable
internal fun StRowGap() {
    WbRowDivider()
}

@Composable
internal fun StRow(
    title: String,
    hint: String = "",
    value: String = "",
    onClick: (() -> Unit)? = null,
) {
    if (onClick != null) {
        WbRowArrow(
            title = title,
            hint = hint.ifEmpty { null },
            value = value.ifEmpty { null },
            onClick = onClick,
        )
    } else {
        WbRow(
            title = title,
            hint = hint.ifEmpty { null },
            value = value.ifEmpty { null },
        )
    }
}

@Composable
internal fun StSwitchRow(
    title: String,
    hint: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    WbRowSwitch(
        title = title,
        hint = hint.ifEmpty { null },
        checked = checked,
        onCheckedChange = onCheckedChange,
    )
}

@Composable
internal fun StRadioRow(
    title: String,
    hint: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(StSpace.cardRadius)
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = StSpace.rowHeight)
            .clip(shape)
            .wbJellyPress(interactionSource)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = null,
                role = androidx.compose.ui.semantics.Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = StSpace.lg, vertical = StSpace.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StRadioDot(selected = selected)
        Column(
            Modifier
                .padding(start = StSpace.md)
                .weight(1f),
        ) {
            Text(
                text = title,
                style = WbTheme.type.body,
                color = WbTheme.colors.textPrimary,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
            if (hint.isNotEmpty()) {
                Spacer(Modifier.height(StSpace.xxs))
                Text(
                    text = hint,
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                )
            }
        }
    }
}

@Composable
private fun StRadioDot(selected: Boolean) {
    val ringColor = if (selected) WbTheme.colors.accent else WbTheme.colors.divider
    val ring = RoundedCornerShape(StSpace.pillRadius)
    Box(
        Modifier
            .clip(ring)
            .border(StSpace.ringStroke, ringColor, ring)
            .padding(StSpace.xxs + StSpace.hairline),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Box(
                Modifier
                    .size(StSpace.radioDot)
                    .clip(RoundedCornerShape(StSpace.pillRadius))
                    .background(WbTheme.colors.accent),
            )
        } else {
            Spacer(Modifier.size(StSpace.radioDot))
        }
    }
}

@Composable
internal fun StNote(text: String, tone: StTone = StTone.NEUTRAL) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = StSpace.sm, start = StSpace.xxs, end = StSpace.xxs),
        style = WbTheme.type.caption,
        color = when (tone) {
            StTone.NEUTRAL -> WbTheme.colors.textTertiary
            StTone.WARN -> WbTheme.colors.warn
            StTone.BAD -> WbTheme.colors.bad
            StTone.OK -> WbTheme.colors.ok
        },
    )
}

internal enum class StTone { NEUTRAL, OK, WARN, BAD }

@Composable
internal fun StButton(
    text: String,
    onClick: () -> Unit,
    danger: Boolean = false,
    enabled: Boolean = true,
) {
    WbButton(
        text = text,
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        style = if (danger) WbButtonStyle.Danger else WbButtonStyle.Secondary,
        fillWidth = true,
    )
}

internal fun Context.stActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

internal fun stToast(context: Context, message: String) {
    if (com.ribbon.gateway.ui.core.WbToastBridge.tryShow(message)) return
    com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(
        context, message, Toast.LENGTH_SHORT)
}

