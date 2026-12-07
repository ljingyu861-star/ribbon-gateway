package com.ribbon.gateway.ui.screen.channels

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.StLoginDialog
import com.ribbon.gateway.channel.CreditPackage

@androidx.compose.foundation.ExperimentalFoundationApi
@Composable
internal fun AccountDetailScreen(
    store: AccountStore,
    provider: String,
    uid: String,
    revision: Int,
    onBack: () -> Unit,
    onChanged: () -> Unit,
) {
    val accounts = remember(revision) {
        store.snapshot().filter { provider.isEmpty() || it.provider == provider }
    }
    val initial = accounts.indexOfFirst {
        it.uid == uid && (provider.isEmpty() || it.provider == provider)
    }.coerceAtLeast(0)
    if (accounts.isEmpty()) {
        com.ribbon.gateway.ui.core.components.WbEmpty(
            title = "该账号已不在账号池中",
            actionText = "返回",
            onAction = onBack,
        )
        return
    }
    val pager = androidx.compose.foundation.pager.rememberPagerState(
        initialPage = initial,
        pageCount = { accounts.size },
    )
    // 进入账号时显式定位，避免恢复的旧页码覆盖本次 initial
    LaunchedEffect(provider, uid) {
        pager.scrollToPage(initial)
    }
    androidx.compose.foundation.pager.HorizontalPager(
        state = pager,
        modifier = Modifier.fillMaxSize(),
        beyondViewportPageCount = 0,
        key = { index -> accounts[index].provider + "/" + accounts[index].uid },
    ) { index ->
        val account = accounts[index]
        AccountWorkbench(
            store = store,
            provider = account.provider,
            uid = account.uid,
            revision = revision,
            onBack = onBack,
            onChanged = onChanged,
        )
    }
}

@Composable
private fun AccountWorkbench(
    store: AccountStore,
    provider: String,
    uid: String,
    revision: Int,
    onBack: () -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    val now = rememberNow(intervalMs = 15_000L)

    var accounts by remember(revision) { mutableStateOf(store.snapshot()) }
    // 按现有 15 秒 tick 重取账号，后台续期与健康写回及时反映到详情页
    LaunchedEffect(now) {
        accounts = store.snapshot()
    }
    // provider+uid 复合定位；provider 为空时退回仅按 uid 匹配（兼容只给 uid 的入口）
    val acc = accounts.firstOrNull {
        it.uid == uid && (provider.isEmpty() || it.provider == provider)
    }
    var modelCount by remember(provider, uid) { mutableStateOf<Int?>(null) }
    var modelLoading by remember(provider, uid) { mutableStateOf(false) }
    var modelReload by remember(provider, uid) { androidx.compose.runtime.mutableIntStateOf(0) }
    var dialog by remember(provider, uid) { mutableStateOf<DetailAction?>(null) }
    var creditBusy by remember(provider, uid) { mutableStateOf(false) }
    var creditState by remember(provider, uid) {
        mutableStateOf<com.ribbon.gateway.ui.core.components.WbRefreshState?>(null)
    }
    var checkinBusy by remember(provider, uid) { mutableStateOf(false) }
    var renewing by remember(provider, uid) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(provider, uid, modelReload) {
        modelLoading = true
        val target = store.snapshot().firstOrNull {
            it.uid == uid && (provider.isEmpty() || it.provider == provider)
        } ?: return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            store.fetchAndCacheModels(target)
        }
        if (result.isNotEmpty() && store.snapshot().any {
            it.uid == uid && (provider.isEmpty() || it.provider == provider)
        }) {
            modelCount = result.size
        } else if (result.isEmpty()) {
            modelCount = null
        }
        modelLoading = false
    }

    if (acc == null) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(WbTheme.dimens.pageMargin),
        ) {
            Spacer(Modifier.height(ChSpace.topInset))
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChIconButton(
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    onClick = onBack,
                )
                ChText(
                    text = "返回",
                    style = WbTheme.type.label,
                    color = WbTheme.colors.textSecondary,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.height(WbTheme.dimens.xl))
            ChText(
                text = "该账号已不在账号池中",
                style = WbTheme.type.body,
                color = WbTheme.colors.textSecondary,
                maxLines = 2,
            )
        }
        return
    }

    val ch = ChannelRegistry.of(acc)
    val refresh: () -> Unit = {
        accounts = store.snapshot()
        onChanged()
    }
    var loginChannel by remember(provider, uid) { mutableStateOf<Channel?>(null) }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    com.ribbon.gateway.ui.core.WbGlassScrollEffects(scrolling = listState.isScrollInProgress) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = WbTheme.dimens.pageMargin,
            end = WbTheme.dimens.pageMargin,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "head") {
            Column {
                Spacer(Modifier.height(ChSpace.topInset))
                Row(Modifier.clickable(onClick = onBack), verticalAlignment = Alignment.CenterVertically) {
                    ChIconButton(
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        onClick = onBack,
                    )
                    ChText(
                        text = "返回",
                        style = WbTheme.type.label,
                        color = WbTheme.colors.textSecondary,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(WbTheme.dimens.xs))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChText(
                        text = acc.nickname,
                        modifier = Modifier.weight(1f),
                        style = WbTheme.type.heading,
                        weight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    ChBadge(
                        text = statusOf(acc, now).text,
                        tone = statusOf(acc, now).tone,
                    )
                    creditState?.let {
                        Spacer(Modifier.width(WbTheme.dimens.xs))
                        com.ribbon.gateway.ui.core.components.WbRefreshBadge(state = it)
                    }
                }
                ChText(
                    text = ch?.displayName ?: acc.provider,
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.md))
            }
        }

        val identity = identityRows(acc, ch)
        if (identity.isNotEmpty()) {
            item(key = "identity") {
                FieldCard(title = "身份", rows = identity)
            }
        }

        val creditRows = creditRows(acc)
        if (creditRows.isNotEmpty()) {
            item(key = "credits") {
                // 单位空串 = 未知。卡片标题用中性词「额度」：
                // 这里标的是这张卡片装的内容（可能含次数包/积分），不是某个数值的单位。
                // 不用 `?: "积分"`：空串不是 null，`?:` 接不住它，会原样显示成空标题。
                FieldCard(title = (ch?.creditUnit).orEmpty().ifEmpty { "额度" }, rows = creditRows)
            }
        }

        val d = acc.creditDetail
        // failed 快照没有可信的包数据，跳过包区（避免渲染「可用额度 无」误导）。
        if (d != null && !d.failed) {
            val alive = d.packages.filterNot { isDeadPackage(it, now) }
            val hidden = d.packages.size - alive.size
            items(count = alive.size, key = { index -> "pkg-" + alive[index].name + index }) { index ->
                val p = alive[index]
                val rows = packageRows(p, now)
                if (rows.isNotEmpty()) {
                    FieldCard(
                        title = p.name.ifEmpty { "额度" },
                        rows = rows,
                        progress = packageProgress(p),
                    )
                }
            }
            if (alive.isEmpty()) {
                item(key = "pkg-none") {
                    FieldCard(
                        title = "额度",
                        rows = buildList {
                            add("可用额度" to "无")
                            if (hidden > 0) add("已隐藏" to (hidden.toString() + " 个已过期或用尽的包"))
                        },
                    )
                }
            } else if (hidden > 0) {
                item(key = "pkg-hidden") {
                    FieldCard(
                        title = "其它",
                        rows = listOf("已隐藏" to (hidden.toString() + " 个已过期或用尽的包")),
                    )
                }
            }
        }

        item(key = "models") {
            ChCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChText(
                        text = "模型",
                        style = WbTheme.type.label,
                        color = WbTheme.colors.textPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    if (modelLoading) {
                        com.ribbon.gateway.ui.core.components.WbRefreshBadge(
                            state = com.ribbon.gateway.ui.core.components.WbRefreshState.Refreshing,
                        )
                    } else {
                        ChText(
                            text = modelCount?.let { "$it 个" } ?: "未获取",
                            style = WbTheme.type.label,
                            color = WbTheme.colors.textSecondary,
                        )
                    }
                }
                ChTextButton(
                    text = if (modelCount == null) "获取模型" else "同步模型",
                    tone = ChTone.ACCENT,
                    busy = modelLoading,
                    enabled = !modelLoading,
                    onClick = { modelReload++ },
                )
            }
        }

        item(key = "ops") {
            ChCard {
                ChText(
                    text = "操作",
                    style = WbTheme.type.label,
                    color = WbTheme.colors.textTertiary,
                    weight = FontWeight.Medium,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.xs))
                ChRow(
                    title = "参与选号",
                    trailing = {
                        ChSwitch(
                            checked = acc.enabled,
                            label = acc.nickname + " 参与选号",
                            onCheckedChange = { checked ->
                                store.pool.update(acc.provider, acc.uid) { it.copy(enabled = checked) }
                                if (checked) {
                                    store.armAutoRenew(acc.copy(enabled = true), queryCredits = false)
                                }
                                refresh()
                            },
                        )
                    },
                )
                ChDivider()
                if (ch?.supportsCredits != false) {
                    ChRow(
                        title = "刷新积分",
                        value = acc.creditDetail?.atMs?.takeIf { it > 0 }
                            ?.let { "上次 " + chDate(it) },
                        trailing = {
                            ChTextButton(
                                text = "刷新",
                                tone = ChTone.ACCENT,
                                busy = creditBusy,
                                enabled = !creditBusy,
                                onClick = {
                                    creditBusy = true
                                    creditState = com.ribbon.gateway.ui.core.components.WbRefreshState.Refreshing
                                    store.fetchCredits(acc) { info ->
                                        val latest = store.snapshot().firstOrNull {
                                            it.provider == acc.provider && it.uid == acc.uid
                                        } ?: acc
                                        val kind = com.ribbon.gateway.channel.ChannelErrorText
                                            .kindOf(latest.lastErrorKind)
                                        creditState = when {
                                            info != null -> com.ribbon.gateway.ui.core.components.WbRefreshState.Success
                                            isCredentialDead(latest, System.currentTimeMillis()) ->
                                                com.ribbon.gateway.ui.core.components.WbRefreshState.Invalid
                                            latest.rateLimitedUntilMs > System.currentTimeMillis() ||
                                                kind == com.ribbon.gateway.channel.ErrorKind.RateLimited ||
                                                kind == com.ribbon.gateway.channel.ErrorKind.ModelRateLimited ->
                                                com.ribbon.gateway.ui.core.components.WbRefreshState.RateLimited
                                            else -> com.ribbon.gateway.ui.core.components.WbRefreshState.Failed
                                        }
                                        creditBusy = false
                                        refresh()
                                        chToast(
                                            context,
                                            if (info != null) "积分已刷新" else "积分刷新失败，原因见账号状态",
                                        )
                                    }
                                },
                            )
                        },
                    )
                    ChDivider()
                }
                if (checkinEntryVisible(ch, listOf(acc))) {
                    ChRow(
                        title = "签到",
                        subtitle = acc.checkinInfo?.displayText(),
                        trailing = {
                            ChTextButton(
                                text = "签到",
                                tone = ChTone.ACCENT,
                                busy = checkinBusy,
                                enabled = !checkinBusy,
                                onClick = {
                                    val credential = ch as? com.ribbon.gateway.channel.CredentialChannel
                                        ?: return@ChTextButton
                                    checkinBusy = true
                                    scope.launch {
                                        val result = runCatching { credential.checkin(acc) }.getOrNull()
                                        val previous = acc.checkinInfo
                                        val status = when (result) {
                                            is com.ribbon.gateway.channel.CheckinResult.Claimed,
                                            com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed ->
                                                com.ribbon.gateway.store.CheckinStatus(
                                                    active = true,
                                                    todayCheckedIn = true,
                                                    atMs = System.currentTimeMillis(),
                                                )
                                            is com.ribbon.gateway.channel.CheckinResult.NotEligible ->
                                                com.ribbon.gateway.store.CheckinStatus(
                                                    active = false,
                                                    todayCheckedIn = false,
                                                    atMs = System.currentTimeMillis(),
                                                )
                                            else -> com.ribbon.gateway.store.CheckinStatus(
                                                active = previous?.active ?: true,
                                                todayCheckedIn = previous?.todayCheckedIn ?: false,
                                                atMs = System.currentTimeMillis(),
                                                stale = true,
                                            )
                                        }
                                        store.pool.update(acc.provider, acc.uid) {
                                            it.copy(checkinInfo = status)
                                        }
                                        checkinBusy = false
                                        refresh()
                                        chToast(
                                            context,
                                            when (result) {
                                                is com.ribbon.gateway.channel.CheckinResult.Claimed -> "签到成功"
                                                com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed -> "今天已签到"
                                                is com.ribbon.gateway.channel.CheckinResult.NotEligible -> result.reason
                                                is com.ribbon.gateway.channel.CheckinResult.Failed -> result.message
                                                else -> "签到失败，请稍后重试"
                                            },
                                        )
                                    }
                                },
                            )
                        },
                    )
                    ChDivider()
                }
                if (ch?.supportsRefresh == true) {
                    ChRow(
                        title = "续期凭据",
                        value = chExpiry(acc, now),
                        trailing = {
                            ChTextButton(
                                text = "续期",
                                tone = ChTone.ACCENT,
                                busy = renewing,
                                enabled = !renewing,
                                onClick = {
                                    renewing = true
                                    scope.launch {
                                        val renewed = runCatching { store.renewOne(acc) }.getOrNull()
                                        renewing = false
                                        refresh()
                                        chToast(
                                            context,
                                            if (renewed != null) "凭据已续期" else "续期未成功，请查看续期记录",
                                        )
                                    }
                                },
                            )
                        },
                    )
                    ChDivider()
                }
                // API Key 明文全量显示，点击复制。禁止打码、禁止截断、禁止折叠隐藏。
                run {
                    val ak = acc.extra.optString("meoo_project_ak")
                        .ifEmpty { acc.extra.optString("api_key") }
                        .ifEmpty { acc.extra.optString("apiKey") }
                    if (ak.isNotEmpty()) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(WbShapes.continuous(WbTheme.dimens.radiusInput))
                                .clickable {
                                    copyToClipboard(context, ak)
                                    chToast(context, "已复制 API Key")
                                }
                                .padding(vertical = WbTheme.dimens.xs),
                        ) {
                            ChText(
                                text = "API Key（点击复制）",
                                style = WbTheme.type.body,
                                color = WbTheme.colors.textPrimary,
                                maxLines = 1,
                            )
                            Spacer(Modifier.height(WbTheme.dimens.xxs))
                            // 整串输出，不限行数，不省略号
                            ChText(
                                text = ak,
                                style = WbTheme.type.caption,
                                color = WbTheme.colors.textSecondary,
                                maxLines = Int.MAX_VALUE,
                                overflow = TextOverflow.Clip,
                            )
                        }
                        ChDivider()
                    } else if (ch?.id == "meoo") {
                        ChRow(
                            title = "创建密钥",
                            subtitle = "用当前登录态签发 API Key，之后对话不再依赖 Cookie",
                            onClick = { dialog = DetailAction.CreateApiKey },
                        )
                        ChDivider()
                    }
                }
                if (acc.accessToken.isNotEmpty()) {
                    ChRow(
                        title = "复制 token",
                        subtitle = "当前值 " + chMaskToken(acc.accessToken),
                        onClick = {
                            copyToClipboard(context, acc.accessToken)
                            chToast(context, "已复制 token")
                        },
                    )
                    ChDivider()
                }
                if (ch != null && ch.loginKind != Channel.LoginKind.NONE) {
                    ChRow(
                        title = "重新登录",
                        onClick = { loginChannel = ch },
                    )
                    ChDivider()
                }
                ChRow(
                    title = "优先级",
                    value = acc.priority.toString(),
                    onClick = { dialog = DetailAction.EditPriority },
                )
                ChDivider()
                ChRow(
                    title = "删除账号",
                    danger = true,
                    onClick = { dialog = DetailAction.Delete },
                )
            }
        }
    }
    }

    dialog?.let { dlg ->
        when (dlg) {
            DetailAction.Delete -> ChDialog(
                title = "删除账号",
                message = "确定删除「" + acc.nickname + "」？",
                confirmText = "删除",
                danger = true,
                onConfirm = {
                    store.remove(acc.provider, acc.uid)
                    dialog = null
                    onChanged()
                    onBack()
                },
                onDismiss = { dialog = null },
            )

            DetailAction.EditPriority -> PriorityDialog(
                current = acc.priority,
                onConfirm = { value ->
                    store.setPriority(acc.provider, acc.uid, value)
                    dialog = null
                    onChanged()
                },
                onDismiss = { dialog = null },
            )

            DetailAction.CreateApiKey -> CreateApiKeyDialog(
                account = acc,
                onDone = {
                    dialog = null
                    refresh()
                    onChanged()
                },
                onDismiss = { dialog = null },
            )
        }
    }

    loginChannel?.let { c ->
        StLoginDialog(
            channel = c,
            onDismiss = { loginChannel = null },
            onDone = {
                loginChannel = null
                refresh()
            },
        )
    }
}

private sealed class DetailAction {
    data object Delete : DetailAction()
    data object EditPriority : DetailAction()
    data object CreateApiKey : DetailAction()
}

/** 用当前登录态签发 API Key：Cookie → 个人 AK → 建项目 → 开云服务 → 项目 AK。 */
@Composable
private fun CreateApiKeyDialog(
    account: com.ribbon.gateway.store.Account,
    onDone: () -> Unit,
    onDismiss: () -> Unit,
) {
    var busy by remember { mutableStateOf(false) }
    var issued by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("将用当前登录态签发 API Key，签发后对话不再依赖 Cookie") }
    var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val scope = rememberCoroutineScope()
    // 关闭即放弃：终止进行中的签发任务
    val close: () -> Unit = {
        job?.cancel()
        onDismiss()
    }
    ChDialog(
        title = "创建密钥",
        message = status,
        onDismiss = close,
        confirmBusy = busy,
        confirmText = when {
            busy -> "签发中"
            issued -> "完成"
            else -> "开始签发"
        },
        onConfirm = {
            when {
                issued -> onDone()
                !busy -> {
                    busy = true
                    status = "正在签发"
                    job = scope.launch {
                        val r = withContext(Dispatchers.IO) {
                            runCatching {
                                com.ribbon.gateway.channel.impl.MeooChannel.issueApiKey(account)
                            }
                        }
                        busy = false
                        r.onSuccess {
                            issued = true
                            status = "已签发 API Key，在账号详情可查看与复制"
                        }.onFailure {
                            if (it is kotlinx.coroutines.CancellationException) return@onFailure
                            status = "签发失败：" + (it.message ?: "未知错误")
                        }
                    }
                }
            }
        },
        discardText = if (busy) "取消签发" else "取消",
        onDiscard = close,
    )
}

@Composable
private fun FieldCard(
    title: String,
    rows: List<Pair<String, String>>,
    progress: Pair<Float, String>? = null,
) {
    ChCard {
        ChText(
            text = title,
            style = WbTheme.type.label,
            color = WbTheme.colors.textTertiary,
            weight = FontWeight.Medium,
            maxLines = 1,
        )
        Spacer(Modifier.height(WbTheme.dimens.xs))
        for ((k, v) in rows) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = WbTheme.dimens.xxs),
            ) {
                ChText(
                    text = k,
                    modifier = Modifier.width(ChDim.fieldLabel),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                if (k == "uid") {
                    // uid 可选择复制并完整折行，不截断末尾
                    androidx.compose.foundation.text.selection.SelectionContainer(
                        Modifier
                            .weight(1f)
                            .padding(start = WbTheme.dimens.sm),
                    ) {
                        ChText(
                            text = v,
                            style = WbTheme.type.label,
                            color = WbTheme.colors.textPrimary,
                        )
                    }
                } else {
                    ChText(
                        text = v,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = WbTheme.dimens.sm),
                        style = WbTheme.type.label,
                        color = WbTheme.colors.textPrimary,
                        maxLines = 3,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (progress != null) {
            Spacer(Modifier.height(WbTheme.dimens.xs))
            UsageBar(ratio = progress.first, label = progress.second)
        }
    }
}

@Composable
private fun UsageBar(ratio: Float, label: String) {
    val safe = ratio.coerceIn(0f, 1f)
    Column {
        Box(
            Modifier
                .fillMaxWidth()
                .height(ChDim.barH)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(ChDim.barRadius))
                .background(WbTheme.colors.divider),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(safe)
                    .height(ChDim.barH)
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(ChDim.barRadius))
                    .background(WbTheme.colors.accent),
            )
        }
        Spacer(Modifier.height(WbTheme.dimens.xxs))
        ChText(
            text = label,
            style = WbTheme.type.micro,
            color = WbTheme.colors.textTertiary,
            maxLines = 1,
        )
    }
}

internal fun identityRows(acc: Account, ch: Channel?): List<Pair<String, String>> {
    val rows = mutableListOf<Pair<String, String>>()
    if (acc.nickname.isNotEmpty()) rows.add("昵称" to acc.nickname)
    if (acc.uid.isNotEmpty()) rows.add("uid" to acc.uid)
    if (ch != null) rows.add("渠道" to ch.displayName)
    if (acc.enterpriseId.isNotEmpty()) rows.add("企业/组织" to acc.enterpriseId)
    if (acc.expiresAtMs > 0) rows.add("有效期" to chDate(acc.expiresAtMs))
    if (acc.refreshExpiresAtMs > 0) rows.add("refresh 有效期" to chDate(acc.refreshExpiresAtMs))
    return rows
}

internal fun creditRows(acc: Account): List<Pair<String, String>> {
    val d = acc.creditDetail ?: return emptyList()
    val rows = mutableListOf<Pair<String, String>>()
    // CreditSummary 只有 total 和 packages 两类额度信息。
    // 按 packages 逐项列，比只给合计数字清楚：
    // 用户能看到「每日积分 4543 / 永久积分 11288」这样的分项。
    d.packages.forEach { p ->
        if (p.remaining != 0.0) {
            val unit = p.unit.takeIf { it.isNotEmpty() }?.let { " " + it } ?: ""
            rows.add(p.name.ifEmpty { "额度" } to chNumExact(p.remaining) + unit)
        }
    }
    // failed 快照的 total=-1 是「未知」，不是数值，不显示合计。
    if (d.total > 0) rows.add("合计" to chNumExact(d.total))
    return rows
}

internal fun packageRows(
    p: CreditPackage,
    nowMs: Long,
): List<Pair<String, String>> {
    val rows = mutableListOf<Pair<String, String>>()
    val unit = p.unit.takeIf { it.isNotEmpty() }?.let { " " + it } ?: ""
    fun num(v: Double) = chNumExact(v) + unit

    // CreditSummary.Package 只有 5 个字段：name / remaining / total / used / unit。
    // 只有一套字段名，不设别名。
    rows.add("剩余" to num(p.remaining))
    if (p.total > 0) {
        rows.add("已用" to (num(p.used) + " / " + num(p.total)))
    }
    if (p.name.isNotEmpty()) rows.add("名称" to p.name)
    return rows
}

internal fun packageProgress(p: CreditPackage): Pair<Float, String>? {
    if (p.total <= 0) return null
    val ratio = (p.used / p.total).toFloat().coerceIn(0f, 1f)
    val pct = (ratio * 100).toInt()
    return ratio to ("已用 " + pct + "%")
}

/**
 * 该额度包是否已耗尽。
 *
 * 判据：剩余 <= 0，且有总量记录（total > 0）。
 * 没有总量记录的包（上游只给剩余不给总量）不判死 ——
 * 那种情况下 remaining=0 可能只是没查到，不代表用完了。
 */
internal fun isDeadPackage(p: CreditPackage, nowMs: Long): Boolean =
    p.total > 0 && p.remaining <= 0.0

private fun copyToClipboard(context: Context, text: String) {
    runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("workbuddy", text))
    }
}

/**
 * 优先级编辑弹窗。用加减按钮而不是输入框。
 */
@Composable
private fun PriorityDialog(
    current: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember(current) { androidx.compose.runtime.mutableIntStateOf(current) }
    ChDialog(
        title = "优先级",
        message = "数字越小越优先选号",
        onDismiss = onDismiss,
        confirmText = "保存",
        onConfirm = { onConfirm(value) },
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChTextButton(text = "-10", modifier = Modifier.width(48.dp), onClick = { value = (value - 10).coerceAtLeast(0) })
            ChTextButton(text = "-1", modifier = Modifier.width(48.dp), onClick = { value = (value - 1).coerceAtLeast(0) })
            ChText(
                text = value.toString(),
                style = WbTheme.type.title,
                weight = FontWeight.Medium,
            )
            ChTextButton(text = "+1", modifier = Modifier.width(48.dp), onClick = { value = (value + 1).coerceAtMost(999) })
            ChTextButton(text = "+10", modifier = Modifier.width(48.dp), onClick = { value = (value + 10).coerceAtMost(999) })
        }
    }
}
