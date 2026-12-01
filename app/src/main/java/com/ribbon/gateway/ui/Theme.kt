package com.ribbon.gateway.ui

import androidx.compose.runtime.Composable
import com.ribbon.gateway.ui.core.WbTheme

/** 固定深色外观，不跟随系统浅色/深色切换。 */
@Composable
fun RibbonTheme(
    dark: Boolean = true,
    content: @Composable () -> Unit,
) {
    WbTheme(darkTheme = dark, content = content)
}
