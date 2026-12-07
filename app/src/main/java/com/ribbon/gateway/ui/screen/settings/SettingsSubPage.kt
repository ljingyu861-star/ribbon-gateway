package com.ribbon.gateway.ui.screen.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import com.ribbon.gateway.ui.core.WbTheme

@Composable
internal fun StSubScaffold(
    title: String,
    onBack: (() -> Unit)?,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollState = rememberScrollState()
    com.ribbon.gateway.ui.core.WbGlassScrollEffects(scrolling = scrollState.isScrollInProgress) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = WbTheme.dimens.pageMargin),
    ) {
        if (onBack != null) {
            Spacer(Modifier.height(StSpace.sm))
            StBackRow(onBack)
            Spacer(Modifier.height(StSpace.md))
        } else {
            Spacer(Modifier.height(StSpace.pageTop))
        }

        Text(
            text = title,
            style = WbTheme.type.title,
            color = WbTheme.colors.textPrimary,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(StSpace.lg))

        content()

        Spacer(Modifier.height(StSpace.bottomInset))
    }
    }
}

@Composable
private fun StBackRow(onBack: () -> Unit) {
    val shape = RoundedCornerShape(StSpace.cardRadius)
    Row(
        Modifier
            .heightIn(min = StSpace.touchMin)
            .clip(shape)
            .clickable(onClick = onBack)
            .semantics { contentDescription = "返回设置" }
            .padding(end = StSpace.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        Box(
            Modifier
                .clip(RoundedCornerShape(StSpace.pillRadius))
                .background(WbTheme.colors.surface)
                .padding(horizontal = StSpace.sm, vertical = StSpace.xxs),
        ) {
            Text(
                text = "‹",
                style = WbTheme.type.heading,
                color = WbTheme.colors.textPrimary,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(
            text = "设置",
            modifier = Modifier.padding(start = StSpace.xs),
            style = WbTheme.type.label,
            color = WbTheme.colors.textPrimary,
        )
    }
}

internal object StFormat {
    fun sec(seconds: Long): String = seconds.toString() + " 秒"

    fun msToSec(ms: Long): String = sec(ms / 1000L)

    fun times(n: Int): String = n.toString() + " 次"

    fun countOrUnlimited(n: Int): String = if (n <= 0) "不限" else n.toString() + " 个"

    fun secOrUnlimited(seconds: Long): String = if (seconds <= 0L) "不限" else sec(seconds)
}
