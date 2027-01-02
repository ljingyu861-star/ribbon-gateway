package com.ribbon.gateway.ui.screen.channels

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.wbJellyClickable
import com.ribbon.gateway.channel.ChannelErrors

internal data class ChannelStats(
    val total: Int,
    val usable: Int,
    val broken: Int,
    val creditSum: Double,
    val creditKnown: Int,
)

/**
 * 各渠道的计数汇总。
 *
 * **`usable` 的口径**：[isUsableForDisplay]（= 启用 + 凭据有效可续 + 不在风控/冷却 + 非新鲜 0 额度），
 * 与控制台互斥分类里的「可用」同一判定，与网关真实可达性一致。
 * 只算 `isAvailable` 会把「续期被隔离 / AT 已过期 / 空 token」的号也算成可用，
 * 而网关会把它们全部挡掉 —— 界面数字会比实际能用的多。
 *
 * 同一个口径的其它使用处：GatewayServer /health、/status、
 * FloatingService、ConsolePage。改这里时那几处要一起看。
 *
 * [pool] 收的是账号池接口而不是 AccountStore：本函数是 Compose 之外的纯函数，
 * 传接口便于测试替身，也避免 UI 层直接依赖具体实现。
 */
internal fun channelStats(
    channels: List<Channel>,
    accounts: List<Account>,
    now: Long,
    pool: AccountPool,
): Map<String, ChannelStats> {
    val grouped = accounts.groupBy { it.provider }
    return channels.associate { ch ->
        val mine = grouped[ch.id].orEmpty()
        ch.id to ChannelStats(
            total = mine.size,
            // 与控制台共用同一口径（isUsableForDisplay），两页「可用」数字一致
            usable = mine.count { it.isUsableForDisplay(now, pool) },
            broken = mine.count { isCredentialDead(it, now) },
            creditSum = mine.filter { it.credits >= 0 }.sumOf { it.credits },
            creditKnown = mine.count { it.credits >= 0 },
        )
    }
}

@Composable
internal fun ChannelAvatar(channel: Channel, size: Dp = WbTheme.dimens.iconBox) {
    val context = LocalContext.current
    val shape = WbShapes.continuous(WbTheme.radius.card * 0.75f)
    val tint = brandColorOf(channel.id)
    val resId = remember(channel.iconName) { channelIconRes(context, channel.iconName) }
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(if (resId != 0) Color.Transparent else tint),
        contentAlignment = Alignment.Center,
    ) {
        if (resId != 0) {
            // 原图铺满圆角容器：不加底色、不内缩
            Image(
                painter = painterResource(id = resId),
                contentDescription = ChannelRegistry.labelOf(channel.id),
                modifier = Modifier.size(size),
                contentScale = ContentScale.Fit,
            )
        } else {
            ChText(
                text = ChannelRegistry.labelOf(channel.id).take(1),
                style = WbTheme.type.heading,
                color = onBrandColor(brandColorOf(channel.id)),
                weight = FontWeight.Bold,
            )
        }
    }
}

@Composable
internal fun ChannelCard(
    channel: Channel,
    stats: ChannelStats,
    onOpen: () -> Unit,
    onLogin: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onRenewalLog: (() -> Unit)? = null,
) {
    ChCard(modifier = modifier, onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChannelAvatar(channel)
            Spacer(Modifier.width(WbTheme.dimens.md))
            Column(Modifier.weight(1f)) {
                ChText(
                    // 用 labelOf 而不是 displayName：同名渠道（同产品多区服）
                    // 要补区服段，否则国内版与国际版在界面上无法区分。
                    text = ChannelRegistry.labelOf(channel.id),
                    style = WbTheme.type.body,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
            if (stats.creditKnown > 0) {
                Column(horizontalAlignment = Alignment.End) {
                    ChText(
                        text = chNum(stats.creditSum) +
                                if (stats.creditKnown < stats.total) "+" else "",
                        style = WbTheme.type.stat,
                        color = if (stats.creditSum > 0) WbTheme.colors.ok else WbTheme.colors.warn,
                        weight = FontWeight.Normal,
                        maxLines = 1,
                    )
                    ChText(
                        // 单位空串 = 未知，用中性词「额度」兜底
                        text = channel.creditUnit.ifEmpty { "额度" },
                        style = WbTheme.type.micro,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 1,
                    )
                }
            }
        }

        Spacer(Modifier.height(WbTheme.dimens.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChBadge(
                text = "账号 " + stats.total,
                tone = if (stats.total > 0) ChTone.NEUTRAL else ChTone.WARN,
            )
            if (stats.total > 0) {
                Spacer(Modifier.width(WbTheme.dimens.xs))
                ChBadge(
                    text = "可用 " + stats.usable,
                    tone = when {
                        stats.usable == stats.total -> ChTone.OK
                        stats.usable > 0 -> ChTone.WARN
                        else -> ChTone.BAD
                    },
                )
            }
            // 熔断标识：熔断器按账号计（key = provider/uid），
            // 渠道卡聚合本渠道所有账号的 OPEN/HALF_OPEN 状态。
            val breakerTick = com.ribbon.gateway.core.TimeSource.millis() / 15_000L
            val breakerOpen = remember(channel.id, stats.total, breakerTick) {
                com.ribbon.gateway.data.Breakers.default.snapshot().any { (k, st, _) ->
                    st != com.ribbon.gateway.data.BreakerState.CLOSED &&
                        k.startsWith(channel.id + "/")
                }
            }
            if (breakerOpen) {
                Spacer(Modifier.width(WbTheme.dimens.xs))
                ChBadge(text = "熔断中", tone = ChTone.WARN)
            }
            Spacer(Modifier.weight(1f))
            if (stats.creditKnown > 0 && stats.creditKnown < stats.total) {
                ChText(
                    text = "已知 " + stats.creditKnown + "/" + stats.total,
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
            }
        }
        if (stats.broken > 0) {
            Spacer(Modifier.height(WbTheme.dimens.xs))
            ChText(
                text = if (stats.usable > 0) {
                    stats.broken.toString() + " 个账号已失效，需重新登录"
                } else {
                    "全部 " + stats.total + " 个账号已失效，请重新登录"
                },
                style = WbTheme.type.micro,
                color = WbTheme.colors.bad,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(WbTheme.dimens.sm))
        ChDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onLogin != null) {
                ChTextButton(text = "登录", tone = ChTone.ACCENT, onClick = onLogin, bold = true)
            }
            if (onRenewalLog != null &&
                com.ribbon.gateway.channel.ChannelRegistry.byId(channel.id)
                    ?.supportsRefresh == true) {
                ChTextButton(text = "续期设置", onClick = onRenewalLog)
            }
            Spacer(Modifier.weight(1f))
            Row(
                Modifier
                    // 热区≥44dp：heightIn 在 clickable 之前。
                    .heightIn(min = WbTheme.dimens.touchMin)
                    .clip(WbShapes.continuous(WbTheme.radius.button))
                    .wbJellyClickable { onOpen() }
                    .padding(
                        start = WbTheme.dimens.sm,
                        end = WbTheme.dimens.xs,
                        top = WbTheme.dimens.sm,
                        bottom = WbTheme.dimens.sm,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChText(
                    text = "管理",
                    style = WbTheme.type.label,
                    color = WbTheme.colors.textSecondary,
                    maxLines = 1,
                )
                ChChevron()
            }
        }
    }
}

internal data class StatusView(val text: String, val tone: ChTone)

/**
 * 凭据是否已死（只能重新登录）：authInvalid 硬判定短路，否则只认
 * lastErrorKind == AuthInvalid；未判定过返回 false。
 */
// 账号健康判定已下沉到 store/AccountHealth.kt（store 层也要用，不能反向依赖 UI）。
// 这里保留同名转发，页面内的调用方不用改 import。
internal fun isCredentialDead(acc: Account, now: Long): Boolean =
    com.ribbon.gateway.store.isCredentialDead(acc, now)

internal fun isCredentialExpired(
    acc: Account, now: Long, supportsRefresh: Boolean = true,
): Boolean = com.ribbon.gateway.store.isCredentialExpired(acc, now, supportsRefresh)

internal fun isCredentialStale(acc: Account, now: Long, supportsRefresh: Boolean): Boolean =
    com.ribbon.gateway.store.isCredentialStale(acc, now, supportsRefresh)

internal fun isProblemAccount(
    acc: Account,
    now: Long = com.ribbon.gateway.core.TimeSource.millis(),
): Boolean = com.ribbon.gateway.store.isProblemAccount(acc, now)

// 优先级与 AccountStatusKind.of 对齐（停用先于冷却、过期先于风控、凭据失效先于风控），
// 避免「卡片」与「问题账号页」对同一个同时停用又在冷却的号给出不同主状态。
// 差异仅在熔断分支：statusOf 不查熔断器（卡片标题栏另显示渠道聚合熔断标）。
internal fun statusOf(acc: Account, now: Long): StatusView = when {
    isCredentialDead(acc, now) -> StatusView("凭据失效", ChTone.BAD)
    acc.riskActive(now) -> StatusView(
        "风控 " + chRemain(acc.riskClearAtMs() - now),
        ChTone.BAD,
    )
    isCredentialExpired(acc, now, channelSupportsRefresh(acc.provider)) -> StatusView("凭据已过期", ChTone.WARN)
    // AT 过期但 RT 仍有效、且渠道支持续期：等续期换新，不按正常账号展示。
    isCredentialStale(acc, now, channelSupportsRefresh(acc.provider)) ->
        StatusView("已过期·待续期", ChTone.WARN)
    !acc.enabled -> StatusView("停用", ChTone.NEUTRAL)
    now < acc.rateLimitedUntilMs -> StatusView(
        "冷却 " + chRemain(acc.rateLimitedUntilMs - now) + " · " + chClock(acc.rateLimitedUntilMs),
        ChTone.WARN,
    )
    // 只认新鲜期内上游明确返回的 0；过期的 0 可能已恢复，不再挂「无额度」
    acc.noCreditsNow(now) -> StatusView("无额度", ChTone.WARN)
    else -> StatusView("正常", ChTone.OK)
}

internal fun isFlagged(acc: Account, now: Long): Boolean =
    acc.riskActive(now) || isCredentialDead(acc, now) || now < acc.rateLimitedUntilMs

internal fun isUnhealthy(acc: Account, now: Long): Boolean =
    isFlagged(acc, now) || isCredentialExpired(acc, now)

internal fun failureReason(acc: Account, now: Long): String {
    if (!isUnhealthy(acc, now)) return ""
    val fromAccount = (acc.riskActive(now) || isCredentialDead(acc, now)) && acc.lastErrorMsg.isNotEmpty()
    val raw = when {
        fromAccount -> acc.lastErrorMsg
        else -> {
            // 依次读四类错误，哪个有就显示哪个
            val snap = listOf(
                com.ribbon.gateway.channel.ChannelErrors.CHAT,
                com.ribbon.gateway.channel.ChannelErrors.CREDITS,
                com.ribbon.gateway.channel.ChannelErrors.CHECKIN,
                com.ribbon.gateway.channel.ChannelErrors.REFRESH,
            ).firstNotNullOfOrNull { cat ->
                com.ribbon.gateway.channel.ChannelErrors
                    .snapshotFor(acc.provider, acc.uid, cat)
                    ?.let { cat to it }
            } ?: return ""
            val age = now - snap.second.atMs
            val prefix = if (snap.first == com.ribbon.gateway.channel.ChannelErrors.CHAT) "" else snap.first + " "
            if (age in 0..86_400_000L) {
                prefix + snap.second.message + " · " + chAgo(age)
            } else {
                prefix + snap.second.message
            }
        }
    }
    val dead = isCredentialDead(acc, now)
    // 渠道能力读能力标记，不写死 id。
    val canRefresh = channelSupportsRefresh(acc.provider)
    val reason = if (dead) {
        if (canRefresh) "登录已过期，请回本渠道重新登录这个号"
        else "登录已过期，请回本渠道重新登录这个号。此渠道不支持自动续期"
    } else chBriefErr(raw)
    val hint = when {
        dead -> ""
        acc.riskActive(now) -> "上游风控拦下了，冷却到期会自动恢复"
        else -> ""
    }
    return if (hint.isEmpty()) reason else reason + " · " + hint
}

internal data class CreditView(val value: String, val note: String, val tone: ChTone)

internal fun creditOf(acc: Account, now: Long): CreditView {
    val d = acc.creditDetail
    // credits 只在上游查询时更新，直接展示 creditDetail；total < 0 是「未知」哨兵
    // failed 快照没有可信数值（total 可能是上次的旧值），走下面的失败分支
    if (d != null && !d.failed && d.total >= 0) {
        val usable = d.packages.filter { it.remaining > 0 }
        val poolLeft = d.packages.sumOf { it.remaining }
        // 分项展示：单包或唯一可用包给「名 剩余/总量」，多包给可用数
        val note = when {
            d.packages.size == 1 -> {
                val p0 = d.packages[0]
                p0.name + " " + chNum(p0.remaining) + "/" + chNum(p0.total)
            }
            usable.size == 1 -> {
                val p0 = usable[0]
                p0.name + " " + chNum(p0.remaining) + "/" + chNum(p0.total)
            }
            usable.isNotEmpty() -> usable.size.toString() + " 个可用套餐"
            d.packages.isEmpty() -> ""
            poolLeft > 0 -> "本期额度已用尽"
            else -> "额度已用尽"
        }
        return CreditView(
            value = chNum(d.total),
            note = note,
            tone = if (d.total > 0) ChTone.OK else ChTone.WARN,
        )
    }
    if (acc.creditFailed || d != null) {
        val why = com.ribbon.gateway.channel.ChannelErrors
            .lastFor(acc.provider, acc.uid, com.ribbon.gateway.channel.ChannelErrors.CREDITS)
        if (acc.credits >= 0.0) {
            return CreditView(
                value = chNum(acc.credits),
                note = "上次已保存 · " + (why ?: "本次暂未更新"),
                tone = ChTone.NEUTRAL,
            )
        }
        // 判定读 kind，原文 why 只用于展示。
        val kind = com.ribbon.gateway.channel.ChannelErrorText.kindOf(acc.lastErrorKind)
        val credentialDead = isCredentialDead(acc, now)
        val value = when {
            credentialDead -> "登录已过期"
            kind == com.ribbon.gateway.channel.ErrorKind.PolicyBlocked -> "被上游拒绝"
            kind == com.ribbon.gateway.channel.ErrorKind.RateLimited -> "查询被限流"
            else -> "没查到"
        }
        // why == null：该账号名下没有错误条目（不带 uid 的 report 键不同），按未判定处理
        val noEntryForThisAccount = why == null
        val note = if (credentialDead) {
            "请回本渠道重新登录这个号"
        } else if (kind == com.ribbon.gateway.channel.ErrorKind.PolicyBlocked) {
            "上游拒绝了这次查询，换个网络或稍后再点刷新"
        } else if (why != null) {
            why
        } else {
            "本次没有记录到具体原因，稍后点刷新重试"
        }
        return CreditView(
            value = value,
            note = note,
            tone = when {
                credentialDead -> ChTone.BAD
                // 未判定用中性色
                noEntryForThisAccount -> ChTone.NEUTRAL
                else -> ChTone.WARN
            },
        )
    }
    // 从未查过额度
    return CreditView(value = "等待查询", note = "", tone = ChTone.NEUTRAL)
}

internal fun infoLineOf(acc: Account, now: Long, renewAllowed: Boolean = true): String {
    val parts = mutableListOf<String>()
    val hits = chHits(acc)
    if (hits > 0) parts.add("已用 " + hits + " 次")

    val ch = ChannelRegistry.of(acc)
    val ci = acc.checkinInfo
    if (ch?.supportsCheckin == true && (ci != null || ch.checkinActivityScoped)) {
        // 活动制渠道未下发活动时不显示签到文案；状态文案统一走 CheckinStatus.displayText()
        val streak = when {
            ci == null -> "签到状态未知"
            !ci.active && ch.checkinActivityScoped -> ""
            else -> ci.displayText()
        }
        if (streak.isNotEmpty()) {
            parts.add(
                if (ci?.hasWeekProgress == true) {
                    // 渠道没给活动名时用通用文案，否则会拼出「·  3/7」这样的空档
                    val title = ci.weekProgressTitle.ifEmpty { "本周签到" }
                    streak + " · " + title + " " + ci.weekCheckinDays + "/7"
                } else {
                    streak
                }
            )
        }
    }

    val exp = chExpiry(acc, now, renewAllowed = renewAllowed)
    if (exp.isNotEmpty()) {
        parts.add(
            when {
                isCredentialDead(acc, now) -> chExpiry(acc, now, renewAllowed = renewAllowed).ifEmpty { "首选凭据已失效" }
                isCredentialExpired(acc, now) -> chExpiry(acc, now, renewAllowed = renewAllowed)
                !channelSupportsRefresh(acc.provider) -> exp + " · 此渠道不支持续期，到期请重新登录"
                acc.refreshToken.isEmpty() ->
                    // 开关关着时「重新登录可恢复自动续期」也不成立：重登只恢复凭据，续期还得先开开关
                    if (renewAllowed) exp + " · 本机未存续期票，重新登录可恢复自动续期"
                    else exp + " · 本机未存续期票，且本渠道自动续期已关"
                else -> exp
            }
        )
    }
    return parts.joinToString(" · ")
}

/**
 * 品牌色上的前景色：按底色亮度选深色或白色。
 *
 * AutoClaw（0xFF60A5FA）、Trae（0xFF00BFA6）等品牌色偏浅，白字叠上去
 * 对比度只有约 2.3:1，低于 WCAG AA 的 4.5:1。深色主题是本应用唯一主题，
 * 浅品牌底 + 白字确实看不清。
 * 阈值与 core/wallpaper/WallpaperTheme 的 onSolid 一致。
 */
internal fun onBrandColor(brand: Color): Color =
    if (brand.luminance() > 0.55f) Color(0xFF0B1014) else Color.White

/** 渠道是否支持续期；internal 供同包 ChannelsSupport 的 chExpiry 使用。 */
internal fun channelSupportsRefresh(provider: String): Boolean =
    com.ribbon.gateway.channel.ChannelRegistry.byId(provider)?.refreshPolicy()?.supported ?: false

@Composable
internal fun infoLineColor(acc: Account, now: Long): Color = when {
    isCredentialDead(acc, now) -> WbTheme.colors.bad
    isCredentialExpired(acc, now) -> WbTheme.colors.warn
    acc.expiresAtMs > 0 && acc.expiresAtMs - now < 86400_000L -> WbTheme.colors.warn
    else -> WbTheme.colors.textTertiary
}

@Composable
internal fun AccountCard(
    acc: Account,
    now: Long,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onUnblock: () -> Unit,
    onDelete: () -> Unit,
    onReasonClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    pendingCredit: Boolean = false,
    refreshState: com.ribbon.gateway.ui.core.components.WbRefreshState? = null,
    checkinState: com.ribbon.gateway.ui.core.components.WbRefreshState? = null,
) {
    val status = statusOf(acc, now)
    val reason = failureReason(acc, now)
    // 续期开关要看该渠道的「自动续期」总闸（关掉后调度器不再续，文案不能还写「自动续期」）
    val ctx = LocalContext.current
    val renewAllowed = remember(acc.provider) {
        com.ribbon.gateway.data.KeepAlivePrefs.isChannelReviveOn(ctx, acc.provider)
    }
    val info = infoLineOf(acc, now, renewAllowed = renewAllowed)
    val channel = ChannelRegistry.of(acc)
    val showCredits = channel?.supportsCredits != false
    val credit = creditOf(acc, now)
    val brand = brandColorOf(acc.provider)

    ChCard(modifier = modifier, onClick = onOpen, padding = WbTheme.dimens.md) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(WbTheme.dimens.iconAvatar)
                    .clip(CircleShape)
                    .background(brand),
                contentAlignment = Alignment.Center,
            ) {
                ChText(
                    text = acc.nickname.take(1).uppercase(),
                    style = WbTheme.type.heading,
                    color = onBrandColor(brandColorOf(acc.provider)),
                    weight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(WbTheme.dimens.md))
            Column(Modifier.weight(1f)) {
                ChText(
                    text = acc.nickname,
                    style = WbTheme.type.body,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
            ChSwitch(checked = acc.enabled, label = acc.nickname + " 启用", onCheckedChange = onToggle)
        }

        if (showCredits) {
            Spacer(Modifier.height(WbTheme.dimens.sm))
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChText(
                    // 同上：空串是「单位未知」不是「没值」，`?:` 接不住空串会显示空标签。
                    // 中性词「额度」对应的是旁边 credit.value 那个数字。
                    text = (channel?.creditUnit).orEmpty().ifEmpty { "额度" },
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                Spacer(Modifier.width(WbTheme.dimens.sm))
                ChText(
                    text = credit.value,
                    style = WbTheme.type.stat,
                    color = when (credit.tone) {
                        ChTone.OK -> WbTheme.colors.ok
                        ChTone.WARN -> WbTheme.colors.warn
                        else -> WbTheme.colors.textPrimary
                    },
                    weight = FontWeight.Normal,
                    maxLines = 1,
                )
                if (credit.note.isNotEmpty()) {
                    Spacer(Modifier.width(WbTheme.dimens.sm))
                    ChText(
                        text = credit.note,
                        modifier = Modifier.weight(1f),
                        style = WbTheme.type.micro,
                        color = if (credit.tone == ChTone.WARN) {
                            WbTheme.colors.warn
                        } else {
                            WbTheme.colors.textTertiary
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (pendingCredit) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .padding(start = WbTheme.dimens.sm)
                            .size(ChDim.spinner),
                        strokeWidth = ChDim.spinnerStroke,
                        color = WbTheme.colors.textTertiary,
                    )
                }
                // 刷新结果标志紧跟积分数字，说明的是旁边这个数字的新鲜度
                if (refreshState != null && !pendingCredit) {
                    Spacer(Modifier.width(WbTheme.dimens.sm))
                    com.ribbon.gateway.ui.core.components.WbRefreshBadge(state = refreshState)
                }
            }
        }

        if (info.isNotEmpty() || reason.isNotEmpty()) {
            Spacer(Modifier.height(WbTheme.dimens.xs))
            Column {
                if (info.isNotEmpty()) {
                    ChText(
                        text = info,
                        style = WbTheme.type.micro,
                        color = infoLineColor(acc, now),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (reason.isNotEmpty()) {
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    ChText(
                        text = reason,
                        modifier = Modifier
                            .fillMaxWidth()
                            .wbJellyClickable { onReasonClick(reason) },
                        style = WbTheme.type.micro,
                        color = if (status.tone == ChTone.BAD) {
                            WbTheme.colors.bad
                        } else {
                            WbTheme.colors.textTertiary
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(WbTheme.dimens.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChBadge(text = status.text, tone = status.tone)
            // 签到动态标志：已签 / 未签 / 签到失败，与账号状态并排
            if (checkinState != null) {
                Spacer(Modifier.width(WbTheme.dimens.xs))
                com.ribbon.gateway.ui.core.components.WbRefreshBadge(
                    state = checkinState,
                    showDot = false,
                    label = when (checkinState) {
                        com.ribbon.gateway.ui.core.components.WbRefreshState.Success -> "已签"
                        com.ribbon.gateway.ui.core.components.WbRefreshState.Failed -> "签到失败"
                        com.ribbon.gateway.ui.core.components.WbRefreshState.Refreshing -> "签到中"
                        else -> "未签"
                    },
                )
            }
            if (acc.priority != DEFAULT_PRIORITY) {
                Spacer(Modifier.width(WbTheme.dimens.xs))
                ChBadge(
                    text = "优先 " + acc.priority,
                    tone = if (acc.priority < DEFAULT_PRIORITY) ChTone.ACCENT else ChTone.NEUTRAL,
                )
            }
            val cooling = acc.modelCooldown.entries.filter { it.value > now }.sortedBy { it.value }
            if (cooling.isNotEmpty()) {
                val longest = cooling.maxOf { it.value }
                val names = cooling.map { it.key.substringAfterLast('/') }
                val nameText = if (names.size <= 2) {
                    names.joinToString("、")
                } else {
                    names.take(2).joinToString("、") + " 等" + names.size + "个"
                }
                Spacer(Modifier.width(WbTheme.dimens.sm))
                ChText(
                    text = nameText + " 冷却 " + chRemain(longest - now),
                    modifier = Modifier.weight(1f),
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.warn,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (isFlagged(acc, now)) {
                ChTextButton(text = "解除", onClick = onUnblock)
            }
            ChTextButton(text = "删除", tone = ChTone.BAD, onClick = onDelete)
        }
    }
}

/**
 * 账号卡片的签到动态标志。渠道不支持签到或由服务端自动发放时返回 null；
 * 活动制渠道没拿到活动的账号也不显示。
 */
internal fun checkinStateOf(
    acc: Account,
): com.ribbon.gateway.ui.core.components.WbRefreshState? {
    val ch = ChannelRegistry.of(acc) ?: return null
    if (!ch.supportsCheckin || ch.autoDailyGrant) return null
    val ci = acc.checkinInfo
    if (ch.checkinActivityScoped && ci?.active != true && ci?.checkedInToday != true) return null
    // 只把今天的失败显示为「签到失败」；昨天的失败隔天自动变回「未签」
    val failedAtDay = com.ribbon.gateway.channel.ChannelErrors.snapshotFor(
        acc.provider, acc.uid, com.ribbon.gateway.channel.ChannelErrors.CHECKIN,
    )?.let { com.ribbon.gateway.data.DayKey.of(it.atMs) }
    return when (CheckinBadge.decideForBadge(
        // 上次查到已签就算已签，stale（这次查询失败）不降级成「签到失败」
        lastKnownCheckedIn = ci?.checkedInToday == true,
        failedAtDay = failedAtDay,
        today = com.ribbon.gateway.data.DayKey.today(),
    )) {
        CheckinBadge.SIGNED -> com.ribbon.gateway.ui.core.components.WbRefreshState.Success
        CheckinBadge.FAILED -> com.ribbon.gateway.ui.core.components.WbRefreshState.Failed
        CheckinBadge.WAITING -> com.ribbon.gateway.ui.core.components.WbRefreshState.Waiting
    }
}

/** 账号默认优先级。Account.priority 的初始值。 */
private const val DEFAULT_PRIORITY = 100
