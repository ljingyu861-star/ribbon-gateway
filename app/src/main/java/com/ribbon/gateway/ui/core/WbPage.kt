package com.ribbon.gateway.ui.core

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.distinctUntilChanged

@Stable
interface WbPage {

    val title: String

    @Composable
    fun Content()

    fun onShow() {}

    fun onHide() {}
}

@Composable
fun WbPageHost(
    page: WbPage,
    active: Boolean,
) {
    val currentActive by rememberUpdatedState(active)
    var shown by remember(page) { mutableStateOf(false) }

    LaunchedEffect(page) {
        snapshotFlow { currentActive }
            .distinctUntilChanged()
            .collect { activeNow ->
                if (activeNow) {
                    shown = true
                    safeInvoke(page::onShow)
                } else if (shown) {
                    shown = false
                    safeInvoke(page::onHide)
                }
            }
    }

    DisposableEffect(page) {
        onDispose {
            if (shown) {
                shown = false
                safeInvoke(page::onHide)
            }
        }
    }

    page.Content()
}

private inline fun safeInvoke(block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        com.ribbon.gateway.core.RLog.e("WbPage", "页面显示/隐藏回调失败", t)
    }
}

@Stable
class WbPlaceholderPage(
    override val title: String,
) : WbPage {
    @Composable
    override fun Content() {
        val colors = WbTheme.colors
        Column(
            Modifier
                .fillMaxSize()
                .padding(WbTheme.dimens.pageMargin),
            verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.md),
        ) {
            Text(title, style = WbTheme.type.title, color = colors.textPrimary)
            Text(
                "骨架占位页，用于验证主题、导航与组件",
                style = WbTheme.type.caption,
                color = colors.textTertiary,
            )
        }
    }
}
