package com.ribbon.gateway.ui.core.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ribbon.gateway.ui.core.LocalGlassBackdrop
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.wbDialogEnter
import com.ribbon.gateway.ui.core.wbDialogExit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun WbDialog(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    message: String? = null,
    confirmText: String? = null,
    onConfirm: (() -> Unit)? = null,
    cancelText: String? = "取消",
    onCancel: (() -> Unit)? = null,
    confirmEnabled: Boolean = true,
    confirmBusy: Boolean = false,
    danger: Boolean = false,
    cancelable: Boolean = true,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    var visible by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val reduceMotion = WbTheme.reduceMotion
    fun close() {
        if (!cancelable || closing) return
        closing = true
        visible = false
        scope.launch {
            if (!reduceMotion) delay(130)
            onDismiss()
        }
    }
    LaunchedEffect(Unit) { visible = true }
    Dialog(
        onDismissRequest = ::close,
        properties = DialogProperties(
            dismissOnBackPress = cancelable,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(WbTheme.colors.bg.copy(alpha = 0.58f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = ::close,
                )
                .imePadding(),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedVisibility(
                visible = visible,
                enter = wbDialogEnter(),
                exit = wbDialogExit(),
            ) {
                val shape = WbShapes.continuous(WbTheme.radius.card)
                GlassSurface(
                    backdrop = LocalGlassBackdrop.current,
                    shape = shape,
                    tint = WbTheme.colors.card,
                    modifier = modifier
                        .padding(horizontal = 24.dp, vertical = 32.dp)
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {},
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            text = title,
                            style = WbTheme.type.heading,
                            color = WbTheme.colors.textPrimary,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(
                                start = WbTheme.dimens.xl,
                                end = WbTheme.dimens.xl,
                                top = WbTheme.dimens.xl,
                                bottom = WbTheme.dimens.md,
                            ),
                        )
                        val scrollState = rememberScrollState()
                        com.ribbon.gateway.ui.core.WbGlassScrollEffects(
                            scrolling = scrollState.isScrollInProgress,
                        ) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 480.dp)
                                .verticalScroll(scrollState)
                                .padding(horizontal = WbTheme.dimens.xl),
                            verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.md),
                        ) {
                            if (!message.isNullOrEmpty()) {
                                Text(
                                    text = message,
                                    style = WbTheme.type.body,
                                    color = WbTheme.colors.textSecondary,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            content?.invoke(this)
                        }
                        }
                        if (confirmText != null || cancelText != null) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(WbTheme.dimens.lg),
                                horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
                            ) {
                                if (cancelText != null) {
                                    WbButton(
                                        text = cancelText,
                                        onClick = { if (onCancel != null) onCancel() else close() },
                                        enabled = cancelable,
                                        style = WbButtonStyle.Secondary,
                                        modifier = Modifier.weight(1f),
                                        fillWidth = true,
                                    )
                                }
                                if (confirmText != null) {
                                    WbButton(
                                        text = confirmText,
                                        onClick = { onConfirm?.invoke() },
                                        enabled = confirmEnabled,
                                        busy = confirmBusy,
                                        style = if (danger) WbButtonStyle.Danger else WbButtonStyle.Primary,
                                        modifier = Modifier.weight(1f),
                                        fillWidth = true,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
