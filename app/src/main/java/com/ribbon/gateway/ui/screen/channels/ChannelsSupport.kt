package com.ribbon.gateway.ui.screen.channels

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.ui.Ui
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.wbJellyPress
import com.ribbon.gateway.ui.core.wbJellyClickable
import com.ribbon.gateway.ui.core.components.WbBadge
import com.ribbon.gateway.ui.core.components.WbBadgeTone
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object ChDim {
    val switchW = 44.dp
    val switchH = 26.dp
    val switchKnob = 22.dp
    val buttonMin = 48.dp
    val dialogMax = 520.dp
    val barH = 6.dp
    val barRadius = 3.dp
    val fieldLabel = 96.dp
    val dotOuter = 16.dp
    val dotInner = 6.dp
    val spinner = 12.dp
    val spinnerStroke = 1.5.dp
    val spinnerLg = 14.dp
}

internal object ChSpace {
    val topInset: Dp
        @Composable get() = 16.dp
}

internal enum class ChTone { OK, WARN, BAD, NEUTRAL, ACCENT }

@Composable
internal fun toneColor(tone: ChTone): Color = when (tone) {
    ChTone.OK -> WbTheme.colors.ok
    ChTone.WARN -> WbTheme.colors.warn
    ChTone.BAD -> WbTheme.colors.bad
    ChTone.ACCENT -> WbTheme.colors.textPrimary
    ChTone.NEUTRAL -> WbTheme.colors.textSecondary
}

@Composable
internal fun softAccent(alpha: Float = 0.10f): Color =
    WbTheme.colors.accent.copy(alpha = alpha)

@Composable
internal fun ChText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = WbTheme.type.label,
    color: Color? = null,
    weight: FontWeight? = null,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    Text(
        text = text,
        modifier = modifier,
        color = color ?: WbTheme.colors.textPrimary,
        style = if (weight != null) style.copy(fontWeight = weight) else style,
        maxLines = maxLines,
        overflow = overflow,
    )
}

@Composable
internal fun ChCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    padding: Dp = WbTheme.dimens.cardPadding,
    sampleBackdrop: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    com.ribbon.gateway.ui.core.components.WbCard(
        modifier = modifier,
        onClick = onClick,
        contentPadding = padding,
        sampleBackdrop = sampleBackdrop,
        content = content,
    )
}

@Composable
internal fun ChBadge(
    text: String,
    tone: ChTone,
    modifier: Modifier = Modifier,
) {
    WbBadge(
        text = text,
        tone = when (tone) {
            ChTone.OK -> WbBadgeTone.Ok
            ChTone.WARN -> WbBadgeTone.Warn
            ChTone.BAD -> WbBadgeTone.Bad
            ChTone.ACCENT -> WbBadgeTone.Accent
            ChTone.NEUTRAL -> WbBadgeTone.Neutral
        },
        modifier = modifier,
    )
}

@Composable
internal fun ChDivider(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(WbTheme.dimens.hairline)
            .background(WbTheme.colors.divider)
    )
}

@Composable
internal fun ChTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tone: ChTone = ChTone.NEUTRAL,
    enabled: Boolean = true,
    busy: Boolean = false,
    bold: Boolean = false,
) {
    val color = if (enabled && !busy) toneColor(tone) else WbTheme.colors.textTertiary
    Box(
        modifier = modifier
            .heightIn(min = WbTheme.dimens.touchMin)
            .clip(WbShapes.continuous(WbTheme.radius.button))
            .background(if (busy) WbTheme.colors.accentSoft else Color.Transparent)
            .wbJellyClickable(enabled = enabled && !busy, onClick = onClick)
            .padding(horizontal = WbTheme.dimens.sm),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.xs),
        ) {
            if (busy) {
                androidx.compose.material3.CircularProgressIndicator(
                    modifier = Modifier.size(ChDim.spinnerLg),
                    strokeWidth = ChDim.spinnerStroke,
                    color = color,
                )
            }
            ChText(
                text = text,
                style = WbTheme.type.label,
                color = color,
                weight = if (bold) FontWeight.SemiBold else null,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun ChPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    com.ribbon.gateway.ui.core.components.WbButton(
        text = text,
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        busy = busy,
        fillWidth = true,
    )
}

@Composable
internal fun ChSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: String? = null,
) {
    val track by animateColorAsState(
        targetValue = when {
            !enabled -> WbTheme.colors.surfaceHighest
            checked -> WbTheme.colors.accentSolid
            else -> WbTheme.colors.surfaceHighest
        },
        animationSpec = if (WbTheme.reduceMotion) {
            androidx.compose.animation.core.snap()
        } else {
            androidx.compose.animation.core.tween(160)
        },
        label = "chSwitchTrack",
    )
    val knobOffset by animateDpAsState(
        targetValue = if (checked) {
            ChDim.switchW - ChDim.switchKnob - WbTheme.dimens.xxs
        } else {
            WbTheme.dimens.xxs
        },
        animationSpec = if (WbTheme.reduceMotion) {
            androidx.compose.animation.core.snap()
        } else {
            spring(dampingRatio = 0.72f, stiffness = 700f)
        },
        label = "chSwitchKnob",
    )
    Box(
        modifier = modifier
            .size(width = ChDim.switchW, height = ChDim.switchH)
            .clip(WbShapes.pill())
            .toggleable(
                value = checked,
                enabled = enabled,
                role = androidx.compose.ui.semantics.Role.Switch,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onValueChange = onCheckedChange,
            )
            .semantics {
                label?.let { if (it.isNotEmpty()) contentDescription = it }
            }
            .background(track)
            .border(WbTheme.dimens.hairline, WbTheme.colors.divider, WbShapes.pill()),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset(x = knobOffset)
                .size(ChDim.switchKnob)
                .clip(CircleShape)
                .background(
                    if (enabled) WbTheme.colors.onAccent
                    else WbTheme.colors.onAccent.copy(alpha = 0.6f)
                )
        )
    }
}

@Composable
internal fun ChIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color? = null,
    enabled: Boolean = true,
) {
    Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        tint = if (!enabled) WbTheme.colors.textTertiary else (tint ?: WbTheme.colors.textSecondary),
        modifier = modifier
            .size(WbTheme.dimens.touchMin)
            .clip(WbShapes.continuous(WbTheme.radius.button))
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() }
            .padding(WbTheme.dimens.md),
    )
}

@Composable
internal fun ChChevron(
    modifier: Modifier = Modifier,
    tint: Color? = null,
    down: Boolean = false,
) {
    Icon(
        imageVector = if (down) Icons.Filled.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = tint ?: WbTheme.colors.textTertiary,
        modifier = modifier.size(WbTheme.dimens.iconNav),
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun ChRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    danger: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = WbTheme.dimens.touchRow)
            .then(
                if (onClick != null || onLongClick != null) {
                    Modifier
                        .wbJellyPress(interactionSource)
                        .combinedClickable(
                            interactionSource = interactionSource,
                            indication = null,
                            onClick = { onClick?.invoke() },
                            onLongClick = onLongClick,
                        )
                } else Modifier
            )
            .padding(vertical = WbTheme.dimens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(WbTheme.dimens.md))
        }
        Column(Modifier.weight(1f)) {
            ChText(
                text = title,
                style = WbTheme.type.body,
                color = if (danger) WbTheme.colors.bad else WbTheme.colors.textPrimary,
                maxLines = 2,
            )
            // 副标题统一不显示，行内只保留标题与右侧信息
        }
        if (value != null) {
            ChText(
                text = value,
                // 与标题平分剩余宽度，过长时省略，不把标题挤没
                modifier = Modifier.weight(1f, fill = false).padding(start = WbTheme.dimens.sm),
                style = WbTheme.type.label,
                color = WbTheme.colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (trailing != null) {
            Spacer(Modifier.width(WbTheme.dimens.sm))
            trailing()
        }
    }
}

@Composable
internal fun ChDialog(
    title: String,
    onDismiss: () -> Unit,
    message: String? = null,
    confirmText: String? = null,
    onConfirm: (() -> Unit)? = null,
    discardText: String? = "取消",
    onDiscard: (() -> Unit)? = null,
    confirmEnabled: Boolean = true,
    confirmBusy: Boolean = false,
    danger: Boolean = false,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    com.ribbon.gateway.ui.core.components.WbDialog(
        title = title,
        onDismiss = onDismiss,
        message = message,
        confirmText = confirmText,
        onConfirm = onConfirm,
        cancelText = discardText,
        onCancel = onDiscard,
        confirmEnabled = confirmEnabled,
        confirmBusy = confirmBusy,
        danger = danger,
        content = content,
    )
}

@Composable
internal fun ChTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String = "",
    singleLine: Boolean = true,
    numeric: Boolean = false,
    minHeight: Dp = WbTheme.dimens.touchMin,
) {
    val shape = WbShapes.continuous(WbTheme.radius.input)
    var fieldValue by remember {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(
            value, selection = androidx.compose.ui.text.TextRange(value.length)))
    }
    if (fieldValue.text != value) {
        fieldValue = fieldValue.copy(
            text = value, selection = androidx.compose.ui.text.TextRange(value.length))
    }
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .clip(shape)
            .background(WbTheme.colors.surfaceHigh)
            .border(WbTheme.dimens.hairline, WbTheme.colors.divider, shape)
            .padding(horizontal = WbTheme.dimens.md, vertical = WbTheme.dimens.sm),
    ) {
        if (value.isEmpty() && hint.isNotEmpty()) {
            ChText(
                text = hint,
                style = WbTheme.type.label,
                color = WbTheme.colors.textTertiary,
                maxLines = 1,
            )
        }
        BasicTextField(
            value = fieldValue,
            onValueChange = {
                fieldValue = it
                onValueChange(it.text)
            },
            singleLine = singleLine,
            textStyle = WbTheme.type.label.copy(color = WbTheme.colors.textPrimary),
            cursorBrush = SolidColor(WbTheme.colors.accent),
            keyboardOptions = KeyboardOptions(
                keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun rememberNow(intervalMs: Long = 15_000L, active: Boolean = true): Long {
    val now by produceState(
        initialValue = System.currentTimeMillis(),
        intervalMs,
        active,
    ) {
        if (!active) return@produceState
        value = System.currentTimeMillis()
        while (active) {
            delay(intervalMs)
            value = System.currentTimeMillis()
        }
    }
    return now
}

internal fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

internal fun chToast(context: Context, message: String) {
    if (com.ribbon.gateway.ui.core.WbToastBridge.tryShow(message)) return
    com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(
        context, message, Toast.LENGTH_SHORT)
}

@Composable
internal fun brandColorOf(provider: String): Color {
    val raw = com.ribbon.gateway.channel.ChannelRegistry.byId(provider)?.brandColor ?: 0L
    return if (raw != 0L) Color(raw.toInt()) else WbTheme.colors.accent
}

internal fun channelIconRes(context: Context, iconName: String): Int {
    if (iconName.isEmpty()) return 0
    val res = context.resources
    val d = res.getIdentifier(iconName, "drawable", context.packageName)
    return if (d != 0) d else res.getIdentifier(iconName, "mipmap", context.packageName)
}

internal fun chNum(v: Double): String = Ui.formatNum(v)

internal fun chNumExact(v: Double): String = Ui.formatNumExact(v)

internal fun chCapacity(t: Int): String = Ui.formatCapacity(t)

internal fun chRemain(ms: Long): String {
    val s = ms / 1000
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m"
        s < 86400 -> {
            val h = s / 3600
            val m = s % 3600 / 60
            if (m == 0L) "${h}h" else "${h}h${m}m"
        }
        else -> {
            val d = s / 86400
            val h = s % 86400 / 3600
            if (h == 0L) "${d}d" else "${d}d${h}h"
        }
    }
}

/**
 * 「多久以前」。
 *
 * 与 [chRemain] 的区别：那个答「还有多久」，这个答「已经过去多久」。
 * 文案也要区分（"3m 前" vs "3m"），否则用户看反了。
 */
internal fun chAgo(ms: Long): String {
    if (ms <= 0) return "刚刚"
    val s = ms / 1000
    return when {
        s < 60 -> "${s}s 前"
        s < 3600 -> "${s / 60}m 前"
        s < 86400 -> {
            val h = s / 3600
            val m = s % 3600 / 60
            if (m == 0L) "${h}h 前" else "${h}h${m}m 前"
        }
        else -> "${s / 86400}d 前"
    }
}

internal fun chClock(atMs: Long): String = runCatching {
    java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(atMs))
}.getOrDefault("")

internal fun chDate(ms: Long): String = runCatching {
    // 用本机时区：用户在国外时 GMT+8 会显示成「错误的时间」
    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
        timeZone = java.util.TimeZone.getDefault()
    }.format(java.util.Date(ms))
}.getOrDefault("")

internal fun chExpiry(acc: Account, now: Long, renewAllowed: Boolean = true): String {
    if (acc.expiresAtMs <= 0) {
        // 到期时间未知：区分「非 JWT 拿不到 exp」与「JWT 未解出」
        val raw = acc.accessToken.trim().removePrefix("Bearer ").removePrefix("bearer ")
        val looksJwt = raw.startsWith("eyJ") && raw.count { it == '.' } == 2
        return when {
            looksJwt -> "凭据到期时间待解析，重启后按 token 校正"
            else -> "凭据寿命上游不告知"
        }
    }
    val remain = acc.expiresAtMs - now
    val min = remain / 60_000
    // 自动续期判定：渠道支持续期 + 本机存了续期票 + 该渠道「自动续期」开关开着。
    // 开关是 RenewalLogPage 里的唯一续期总闸（关掉后调度器不会再续），由调用方传入；
    // 纯函数默认 true 便于测试与无 Context 场景。
    val canAutoRenew = channelSupportsRefresh(acc.provider) && acc.refreshToken.isNotEmpty()
    val willAutoRenew = canAutoRenew && renewAllowed
    val tail = when {
        willAutoRenew -> " · 到期前自动续期"
        // 有票有渠道但用户关了开关：不能再说「到期前自动续期」，要提示真实状态
        canAutoRenew -> " · 自动续期已关"
        else -> ""
    }
    // 「N 分钟后过期」的边界：不足 1 分钟时 min 算出 0，显示「0 分钟后过期」是废话
    return when {
        remain <= 0 -> if (willAutoRenew) "凭据已过期，等待自动续期" else "凭据已过期"
        remain < 60_000 -> "凭据即将过期" + tail
        min < 60 -> "凭据 ${min} 分钟后过期" + tail
        // 整点小时不带「0 分」，否则「2 小时 0 分」读起来像两个时间
        min < 1440 -> if (min % 60 == 0L) "凭据 ${min / 60} 小时后过期" + tail
            else "凭据 ${min / 60} 小时 ${min % 60} 分后过期" + tail
        // 整天不带「0 小时」，同理
        min % 60 == 0L -> if ((min % 1440) / 60 == 0L) "凭据 ${min / 1440} 天后过期" + tail
            else "凭据 ${min / 1440} 天 ${(min % 1440) / 60} 小时后过期" + tail
        else -> "凭据 ${min / 1440} 天 ${(min % 1440) / 60} 小时 ${min % 60} 分后过期" + tail
    }
}

/**
 * 界面「可用」的唯一口径：与控制台的分类一致——启用、凭据有效且可续、不在风控/冷却、不是新鲜 0 额度。
 * 渠道卡与控制台共用，避免同一个词在两个页面给出不同数字。
 * 需要 [pool] 判「凭据能否真的用」（续期隔离 / AT 过期 / 空 token 都由它挡）。
 */
internal fun Account.isUsableForDisplay(
    now: Long,
    pool: com.ribbon.gateway.store.AccountPool,
): Boolean = enabled &&
    !isCredentialDead(this, now) &&
    pool.isCredentialUsable(this) &&
    !riskActive(now) &&
    (rateLimitedUntilMs <= 0 || now >= rateLimitedUntilMs) &&
    !noCreditsNow(now)

internal fun chBriefErr(raw: String): String {
    val start = raw.indexOf('{')
    if (start < 0 || !raw.contains("\"message\"")) return raw
    return runCatching {
        val o = org.json.JSONObject(raw.substring(start))
        val msg = o.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: o.optString("message").takeIf { it.isNotBlank() }
        msg ?: raw
    }.getOrDefault(raw)
}

internal fun chErrorText(t: Throwable, action: String): String {
    val name = t.javaClass.simpleName
    val msg = t.message.orEmpty().lowercase()
    val why = when {
        name.contains("Timeout") || msg.contains("timeout") || msg.contains("timed out") ->
            "网络超时"
        name.contains("UnknownHost") || name.contains("Connect") || name.contains("SSL") ||
            msg.contains("unable to resolve host") || msg.contains("connection refused") ||
            msg.contains("failed to connect") -> "连不上服务器"
        name.contains("JSON") || name.contains("Json") -> "服务器返回的内容看不懂"
        name.contains("Http") || name.contains("IOException") ||
            msg.contains("http") || msg.contains("code ") -> "服务器返回了错误"
        else -> "临时出了点问题"
    }
    return action + "：" + why + "，请检查网络后重试"
}

// 写入用的是复合键 "provider/uid"（GatewayRuntime.hitAccount），这里必须同口径，
// 否则「已用 N 次」永远取不到值。跨渠道可能同 uid，不能只按 uid 查。
internal fun chHits(acc: Account): Int =
    runCatching {
        com.ribbon.gateway.GatewayService.accountHits[acc.provider + "/" + acc.uid] ?: 0
    }.getOrDefault(0)

internal class CreateZipDocumentContract : ActivityResultContract<String, Uri?>() {
    override fun createIntent(context: Context, input: String): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // MIME 用 zip：文件选择器按类型决定默认后缀，
            // 给通用二进制会被自动补成 .bin。文件名仍带 .zip 后缀。
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, input)
        }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        if (resultCode == Activity.RESULT_OK) intent?.data else null
}

@Composable
internal fun rememberImportLauncher(
    store: AccountStore,
    onResult: (com.ribbon.gateway.data.AccountTransfer.ImportResult) -> Unit,
): ManagedActivityResultLauncher<Array<String>, Uri?> {
    val context = LocalContext.current
    // 进程级作用域：切页/退后台不取消解析，结果回调仍回主线程。
    val scope = (context.applicationContext as com.ribbon.gateway.RibbonApp).appScope
    return rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        chToast(context, "正在解析")
        scope.launch(Dispatchers.IO) {
            val r = runCatching {
                com.ribbon.gateway.data.AccountTransfer.import(context, store, uri)
            }.getOrElse { e ->
                com.ribbon.gateway.data.AccountTransfer.ImportResult(
                    total = 0, added = 0, updated = 0, failed = 0, channels = emptyMap(),
                    error = e.message ?: e.javaClass.simpleName,
                )
            }
            withContext(Dispatchers.Main) { onResult(r) }
        }
    }
}

@Composable
internal fun rememberExportLauncher(
    store: AccountStore,
    provider: String?,
    scope: () -> Int = { ExportScope.ALL },
    onDone: (Int) -> Unit,
): ManagedActivityResultLauncher<String, Uri?> {
    val context = LocalContext.current
    // 进程级作用域：写盘中切页/退后台不取消，避免写出半个文件。
    val scopeCtx = (context.applicationContext as com.ribbon.gateway.RibbonApp).appScope
    val latestProvider by rememberUpdatedState(provider)
    val latestScope by rememberUpdatedState(scope)
    val latestStore by rememberUpdatedState(store)
    return rememberLauncherForActivityResult(CreateZipDocumentContract()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        chToast(context, "正在导出")
        scopeCtx.launch(Dispatchers.IO) {
            val n = runCatching {
                val chosen = latestScope()
                val includeDisabled = chosen == ExportScope.ALL
                com.ribbon.gateway.data.AccountTransfer.export(
                    context, latestStore, uri,
                    provider = latestProvider,
                    includeDisabled = includeDisabled,
                )
            }.getOrElse {
                com.ribbon.gateway.core.RLog.e("Gate", "账号导出失败", it)
                -1
            }
            withContext(Dispatchers.Main) { onDone(n) }
        }
    }
}

internal object ExportScope {
    const val ALL = 0
    const val ENABLED_ONLY = 1
}
