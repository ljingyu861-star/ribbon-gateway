package com.ribbon.gateway.ui.core.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.wbJellyClickable
import com.ribbon.gateway.ui.core.wbJellyPress

enum class WbCardMaterial {
    Solid,

    Frosted,

    Translucent,
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WbCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    material: WbCardMaterial = WbCardMaterial.Translucent,
    /** 超高卡片关闭背景采样，避免采样纹理超限直接绘制成黑块。 */
    sampleBackdrop: Boolean = true,
    contentPadding: Dp = WbTheme.dimens.cardPadding,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    val shape = WbShapes.continuous(WbTheme.radius.card)
    val fill = when (material) {
        WbCardMaterial.Solid -> colors.card
        WbCardMaterial.Frosted -> colors.cardAlt
        WbCardMaterial.Translucent -> colors.cardTranslucent
    }
    GlassSurface(
        backdrop = if (sampleBackdrop) {
            com.ribbon.gateway.ui.core.LocalGlassBackdrop.current
        } else null,
        shape = shape,
        tint = fill,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .then(
                    when {
                        onLongClick != null -> {
                            val source = remember { MutableInteractionSource() }
                            Modifier
                                .wbJellyPress(source)
                                .combinedClickable(
                                    interactionSource = source,
                                    indication = null,
                                    onClick = { onClick?.invoke() },
                                    onLongClick = onLongClick,
                                )
                        }
                        onClick != null -> Modifier.wbJellyClickable(onClick = onClick)
                        else -> Modifier
                    }
                )
                .padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(dimens.xs),
            content = content,
        )
    }

}

@Composable
fun WbGroupTitle(
    text: String,
    modifier: Modifier = Modifier,
) {
    val dimens = WbTheme.dimens
    Text(
        text = text,
        style = WbTheme.type.label,
        color = WbTheme.colors.textSecondary,
        modifier = modifier.padding(top = dimens.xl, bottom = dimens.sm),
    )
}

@Composable
fun WbRowDivider(
    modifier: Modifier = Modifier,
    startInset: Dp = WbTheme.dimens.cardPadding,
) {
    val dimens = WbTheme.dimens
    Row(modifier.fillMaxWidth()) {
        Box(
            Modifier
                .padding(start = startInset)
                .fillMaxWidth()
                .height(dimens.hairline)
                .background(WbTheme.colors.divider),
        )
    }
}
