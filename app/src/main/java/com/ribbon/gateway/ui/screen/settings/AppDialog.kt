package com.ribbon.gateway.ui.screen.settings

import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.WindowManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.drawable.toDrawable
import androidx.compose.ui.window.DialogWindowProvider
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.delay

internal sealed class StDialogSpec {

    abstract val title: String

    data class Alert(
        override val title: String,
        val message: String,
        val positive: String = "好",
    ) : StDialogSpec()

    data class Confirm(
        override val title: String,
        val message: String,
        val confirmText: String = "确定",
        val danger: Boolean = false,
        val onConfirm: () -> Unit,
    ) : StDialogSpec()

    data class NumberInput(
        override val title: String,
        val desc: String,
        val current: String,
        val min: Int,
        val max: Int,
        val allowZeroUnlimited: Boolean,
        /** 范围行里 0 的含义说明；默认「不限」，像排队超时这种 0=拒绝的要单独传。 */
        val zeroLabel: String = "不限",
        val onSave: (Int) -> Unit,
    ) : StDialogSpec()

    data class TextInput(
        override val title: String,
        val desc: String,
        val current: String,
        val hint: String = "",
        val numeric: Boolean = false,
        val onSave: (String) -> Unit,
    ) : StDialogSpec()

    data class Custom(
        override val title: String,
        val message: String = "",
        val confirmText: String? = null,
        val danger: Boolean = false,
        val onConfirm: (() -> Unit)? = null,
        val discardText: String? = "取消",
        val cancelable: Boolean = true,
        val content: (@Composable ColumnScope.() -> Unit)? = null,
    ) : StDialogSpec()

    companion object {
        fun alert(title: String, message: String, positive: String = "好"): StDialogSpec =
            Alert(title, message, positive)

        fun confirm(
            title: String,
            message: String,
            confirmText: String = "确定",
            danger: Boolean = false,
            onConfirm: () -> Unit,
        ): StDialogSpec = Confirm(title, message, confirmText, danger, onConfirm)

        fun number(
            title: String,
            desc: String,
            current: Int,
            min: Int,
            max: Int,
            allowZeroUnlimited: Boolean = false,
            zeroLabel: String = "不限",
            onSave: (Int) -> Unit,
        ): StDialogSpec =
            NumberInput(title, desc, current.toString(), min, max, allowZeroUnlimited, zeroLabel, onSave)
    }
}

@Composable
internal fun StDialogHost(
    spec: StDialogSpec?,
    onDismiss: () -> Unit,
    onDismissIfCurrent: (StDialogSpec) -> Unit = { onDismiss() },
) {
    if (spec == null) return
    when (spec) {
        is StDialogSpec.Alert -> StDialogFrame(onDismiss = onDismiss, title = spec.title) {
            StDialogMessage(spec.message)
            StDialogButtons(primaryText = spec.positive, onPrimary = onDismiss)
        }

        is StDialogSpec.Confirm -> StDialogFrame(onDismiss = onDismiss, title = spec.title) {
            StDialogBody { StDialogMessage(spec.message) }
            StDialogButtons(
                primaryText = spec.confirmText,
                danger = spec.danger,
                onPrimary = {
                    spec.onConfirm()
                    onDismissIfCurrent(spec)
                },
            )
        }

        is StDialogSpec.NumberInput -> StNumberInputBody(spec, onDismiss)
        is StDialogSpec.TextInput -> StTextInputBody(spec, onDismiss)
        is StDialogSpec.Custom -> StDialogFrame(
            onDismiss = onDismiss,
            title = spec.title,
            cancelable = spec.cancelable,
        ) {
            StDialogBody {
                if (spec.message.isNotEmpty()) StDialogMessage(spec.message)
                spec.content?.let { body ->
                    Spacer(Modifier.height(StSpace.md))
                    body()
                }
            }
            StDialogButtons(
                primaryText = spec.confirmText,
                danger = spec.danger,
                onPrimary = spec.onConfirm?.let { cb ->
                    {
                        cb()
                        onDismissIfCurrent(spec)
                    }
                },
                discardText = spec.discardText,
                onDiscard = onDismiss,
            )
        }
    }
}

@Composable
private fun StNumberInputBody(spec: StDialogSpec.NumberInput, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(spec.current) }
    val parsed = text.trim().toIntOrNull()
    val inRange = parsed != null && parsed >= spec.min && parsed <= spec.max
    val rangeText = if (spec.allowZeroUnlimited) "${spec.min} - ${spec.max} · 0 = ${spec.zeroLabel}"
    else "${spec.min} - ${spec.max}"
    val bad = text.isNotEmpty() && !inRange

    StDialogFrame(onDismiss = onDismiss, title = spec.title) {
        StDialogMessage(spec.desc)
        Spacer(Modifier.height(StSpace.md))
        StTextField(
            value = text,
            onValueChange = { v -> text = v.filter { it.isDigit() } },
            numeric = true,
            autoFocus = true,
        )
        Spacer(Modifier.height(StSpace.xs))
        Text(
            text = "允许范围：$rangeText",
            style = WbTheme.type.caption,
            color = if (bad) WbTheme.colors.warn else WbTheme.colors.textTertiary,
        )
        StDialogButtons(
            primaryText = "保存",
            enabled = inRange,
            onDiscard = onDismiss,
            onPrimary = {
                parsed?.let {
                    spec.onSave(it)
                    onDismiss()
                }
            },
        )
    }
}

@Composable
private fun StTextInputBody(spec: StDialogSpec.TextInput, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(spec.current) }
    StDialogFrame(onDismiss = onDismiss, title = spec.title) {
        if (spec.desc.isNotEmpty()) StDialogMessage(spec.desc)
        Spacer(Modifier.height(StSpace.md))
        StTextField(
            value = text,
            onValueChange = { text = it },
            hint = spec.hint,
            numeric = spec.numeric,
            autoFocus = true,
        )
        StDialogButtons(
            primaryText = "保存",
            enabled = text.isNotBlank(),
            onDiscard = onDismiss,
            onPrimary = {
                spec.onSave(text.trim())
                onDismiss()
            },
        )
    }
}

@Composable
internal fun StDialogFrame(
    onDismiss: () -> Unit,
    title: String,
    cancelable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    com.ribbon.gateway.ui.core.components.WbDialog(
        title = title,
        onDismiss = onDismiss,
        cancelText = null,
        cancelable = cancelable,
        content = content,
    )
}

@Composable
internal fun StDialogMessage(message: String) {
    if (message.isEmpty()) return
    Spacer(Modifier.height(StSpace.sm))
    Text(
        text = message,
        style = WbTheme.type.caption,
        color = WbTheme.colors.textSecondary,
    )
}

@Composable
internal fun StDialogBody(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), content = content)
}

@Composable
internal fun StDialogButtons(
    primaryText: String?,
    onPrimary: (() -> Unit)?,
    discardText: String? = "取消",
    onDiscard: (() -> Unit)? = null,
    enabled: Boolean = true,
    danger: Boolean = false,
    extraText: String? = null,
    onExtra: (() -> Unit)? = null,
) {
    Spacer(Modifier.height(StSpace.lg))
    if (primaryText != null) {
        com.ribbon.gateway.ui.core.components.WbButton(
            text = primaryText,
            onClick = { onPrimary?.invoke() },
            enabled = enabled,
            style = if (danger) {
                com.ribbon.gateway.ui.core.components.WbButtonStyle.Danger
            } else {
                com.ribbon.gateway.ui.core.components.WbButtonStyle.Primary
            },
            fillWidth = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (extraText != null && onExtra != null) {
        Spacer(Modifier.height(StSpace.xs))
        com.ribbon.gateway.ui.core.components.WbButton(
            text = extraText,
            onClick = onExtra,
            style = com.ribbon.gateway.ui.core.components.WbButtonStyle.Secondary,
            fillWidth = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (discardText != null && onDiscard != null) {
        Spacer(Modifier.height(StSpace.xs))
        com.ribbon.gateway.ui.core.components.WbButton(
            text = discardText,
            onClick = onDiscard,
            style = com.ribbon.gateway.ui.core.components.WbButtonStyle.Secondary,
            fillWidth = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun StTextField(
    value: String,
    onValueChange: (String) -> Unit,
    hint: String = "",
    numeric: Boolean = false,
    singleLine: Boolean = true,
    autoFocus: Boolean = false,
    obscure: Boolean = false,
) {
    val shape = RoundedCornerShape(StSpace.inputRadius)
    val focusRequester = remember { FocusRequester() }
    var fieldValue by remember {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(
            text = value,
            selection = androidx.compose.ui.text.TextRange(value.length),
        ))
    }
    if (fieldValue.text != value) {
        fieldValue = fieldValue.copy(
            text = value,
            selection = androidx.compose.ui.text.TextRange(value.length),
        )
    }
    LaunchedEffect(Unit) {
        if (autoFocus) {
            delay(80)
            runCatching { focusRequester.requestFocus() }
        }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = StSpace.fieldMin)
            .clip(shape)
            .border(StSpace.hairline, WbTheme.colors.divider, shape)
            .background(StGlass.field())
            .padding(horizontal = StSpace.md, vertical = StSpace.sm),
    ) {
        if (value.isEmpty() && hint.isNotEmpty()) {
            Text(
                text = hint,
                style = WbTheme.type.body,
                color = WbTheme.colors.textTertiary,
            )
        }
        BasicTextField(
            value = fieldValue,
            onValueChange = {
                fieldValue = it
                onValueChange(it.text)
            },
            singleLine = singleLine,
            textStyle = WbTheme.type.body.copy(color = WbTheme.colors.textPrimary),
            cursorBrush = SolidColor(WbTheme.colors.accent),
            visualTransformation = if (obscure) {
                androidx.compose.ui.text.input.PasswordVisualTransformation()
            } else {
                androidx.compose.ui.text.input.VisualTransformation.None
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester),
        )
    }
}
