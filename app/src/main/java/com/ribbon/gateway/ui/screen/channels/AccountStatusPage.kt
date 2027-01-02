package com.ribbon.gateway.ui.screen.channels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「账号状态」页：所有账号的异常状态在一个地方看。
 *
 * 状态来源有 5 处（账号字段、熔断器、最近错误、签到、额度），由
 * [com.ribbon.gateway.store.AccountStatusKind] 合并成一个主状态。
 * 需人工处理的（凭据失效 / 已过期）排前面，自动恢复的（风控 / 熔断 / 冷却）排后面。
 * 每张卡可以「恢复」（清标记 + 清熔断）、「对话测试」、「删除」。
 */
class AccountStatusPage : WbPage {

    override val title: String = "账号状态"

    private var visible by mutableStateOf(false)

    private var revision by mutableIntStateOf(0)

    override fun onShow() {
        visible = true
        revision++
    }

    override fun onHide() {
        visible = false
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val store = remember { AccountStore.get(context) }
        val scope = rememberCoroutineScope()
        val now = rememberNow(active = visible)
        val rev = revision

        var accounts by remember(rev) { mutableStateOf(store.snapshot()) }
        LaunchedEffect(visible, now, rev) {
            if (visible) accounts = store.snapshot()
        }
        val poolRevision = store.pool.revision
        // 熔断器状态变化不推进 pool.revision，单独读 Breakers.revision 才能触发重绘
        val breakerRevision = com.ribbon.gateway.data.Breakers.default.revision

        // 熔断器状态与账号字段合并判定（AccountStatusKind），按「需人工优先」排序
        val problems = remember(accounts, now, poolRevision, breakerRevision) {
            val breakers = com.ribbon.gateway.data.Breakers.default.snapshot()
                .associate { it.first to (it.second to it.third) }
            accounts.mapNotNull { acc ->
                val (st, remain) = breakers[acc.provider + "/" + acc.uid]
                    ?: (com.ribbon.gateway.data.BreakerState.CLOSED to 0L)
                val status = com.ribbon.gateway.store.AccountStatusKind.of(
                    acc, now, st, remain,
                    supportsRefresh = channelSupportsRefresh(acc.provider))
                if (com.ribbon.gateway.store.AccountStatusKind.shouldList(status)) acc to status else null
            }
            .sortedBy { com.ribbon.gateway.store.AccountStatusKind.order(it.second) }
        }
        val manual = problems.count { it.second.needsManual }

        // 对话测试结果：key = provider/uid。
        var testing by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
        var results by remember { mutableStateOf<Map<String, TestOutcome>>(emptyMap()) }
        var pendingDelete by remember { mutableStateOf<Account?>(null) }

        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        com.ribbon.gateway.ui.core.WbGlassScrollEffects(
            scrolling = listState.isScrollInProgress,
        ) {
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
                item(key = "header") {
                    Column {
                        Spacer(Modifier.height(ChSpace.topInset))
                        ChText(
                            text = title,
                            style = WbTheme.type.title,
                            weight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                        Spacer(Modifier.height(WbTheme.dimens.xxs))
                        ChText(
                            text = if (problems.isEmpty()) {
                                "所有账号状态正常"
                            } else {
                                manual.toString() + " 个需要处理 · " + (problems.size - manual) + " 个将自动恢复"
                            },
                            style = WbTheme.type.caption,
                            color = WbTheme.colors.textTertiary,
                            maxLines = 2,
                        )
                        Spacer(Modifier.height(WbTheme.dimens.md))
                    }
                }

                if (problems.isEmpty()) {
                    item(key = "empty") {
                        EmptyBlock(
                            // 与 AccountStatusKind.shouldList 收录范围一致：DEAD/RISK/EXPIRED/
                            // STALE/BREAKING/COOLING/NO_CREDITS 七类（停用的不进这个列表）
                            text = "所有账号状态正常\n\n" +
                                "凭据失效、风控、过期或待续期、熔断、冷却、无额度的账号会出现在这里",
                        )
                    }
                } else {
                    items(
                        count = problems.size,
                        key = { problems[it].first.provider + "/" + problems[it].first.uid },
                    ) { index ->
                        val (acc, kind) = problems[index]
                        val key = acc.provider + "/" + acc.uid
                        AccountStatusCard(
                            acc = acc,
                            status = kind,
                            now = now,
                            busy = testing[key] == true,
                            outcome = results[key],
                            onTest = {
                                if (testing[key] != true) {
                                    testing = testing + (key to true)
                                results = results - key
                                scope.launch {
                                    val outcome = runCatching { chatTest(acc) }
                                        .getOrElse { e ->
                                            TestOutcome(
                                                text = "请求异常：" +
                                                    (e.message ?: e.javaClass.simpleName),
                                                tone = ChTone.BAD,
                                            )
                                        }
                                    results = results + (key to outcome)
                                    testing = testing - key
                                }
                                }
                            },
                            onRecover = {
                                // 同一个号正在测或正在查时不重复触发
                                if (testing[key] == true) return@AccountStatusCard
                                testing = testing + (key to true)
                                results = results - key
                                val k = kind.kind
                                // 无额度的号没有可清的标记，清了也没用；只重查额度
                                val noCredits = k ==
                                    com.ribbon.gateway.store.AccountStatusKind.Kind.NO_CREDITS
                                val stale = k ==
                                    com.ribbon.gateway.store.AccountStatusKind.Kind.STALE
                                // 凭据过期但可续期：点「续期」就立刻续一次，续完它自己回到正常
                                if (stale) {
                                    scope.launch {
                                        val store = com.ribbon.gateway.store.AccountStore.get(context)
                                        var text = ""
                                        var tone = ChTone.OK
                                        try {
                                            val renewed = store.renewOne(acc, force = true)
                                            when {
                                                renewed != null -> {
                                                    text = "续期成功，凭据已换新"
                                                    // 续期成功后要重新挂调度，否则调度器仍按旧的
                                                    // expiresAtMs 触发点排队，会出现「刚手动续期成功、
                                                    // 调度器又按旧时间再续一次」；自动续期关着则永远不再续。
                                                    runCatching {
                                                        store.armAutoRenew(renewed, queryCredits = false)
                                                    }
                                                }
                                                // renewOne 返回 null 不一定是失败：账号已移除、
                                                // 渠道不支持续期、上游表示「不需要续期」都回 null。
                                                // 原先一律显示红色「续期未成功：原因未知」，
                                                // 用户会反复点、反复看到同一句无法行动的话。
                                                else -> {
                                                    text = "上游表示当前不需要续期"
                                                    tone = ChTone.NEUTRAL
                                                }
                                            }
                                        } catch (e: kotlinx.coroutines.CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            text = "续期未成功：" + (e.message ?: e.javaClass.simpleName)
                                            tone = ChTone.BAD
                                        } finally {
                                            // 复位放 finally：取消时也不能让按钮永久置灰
                                            testing = testing - key
                                            accounts = store.snapshot()
                                        }
                                        results = results + (key to TestOutcome(text, tone))
                                    }
                                    return@AccountStatusCard
                                }
                                // 风控/熔断/冷却：先清标记与熔断器，再顺带查一次额度
                                if (!noCredits) {
                                    store.unblockOne(acc)
                                    com.ribbon.gateway.data.Breakers.default.clear(acc.provider, acc.uid)
                                    accounts = store.snapshot()
                                }
                                // 查完必须给出可见结果：按钮期间变灰，结束后在卡片下方
                                // 写明「已恢复 / 仍是 0 / 查询失败」，不再让人以为点了没反应
                                scope.launch {
                                    var error: String? = null
                                    var total: Double? = null
                                    var unit = ""
                                    runCatching {
                                        val c = com.ribbon.gateway.store.AccountStore.get(context)
                                            .refreshCreditsSuspend(acc, silent = true)
                                        total = c?.total
                                        unit = c?.unit.orEmpty()
                                    }.onFailure { e ->
                                        if (e is kotlinx.coroutines.CancellationException) throw e
                                        error = e.message ?: e.javaClass.simpleName
                                    }
                                    val r = com.ribbon.gateway.store.RecoverFeedback.of(total, unit, error)
                                    results = results + (key to TestOutcome(
                                        r.text,
                                        when (r.tone) {
                                            com.ribbon.gateway.store.RecoverFeedback.Tone.OK -> ChTone.OK
                                            com.ribbon.gateway.store.RecoverFeedback.Tone.WARN -> ChTone.WARN
                                            com.ribbon.gateway.store.RecoverFeedback.Tone.BAD -> ChTone.BAD
                                        },
                                    ))
                                    testing = testing - key
                                    accounts = store.snapshot()
                                }
                            },
                            onDelete = { pendingDelete = acc },
                        )
                    }
                }
            }
        }

        val deleting = pendingDelete
        if (deleting != null) {
            ChDialog(
                title = "删除账号",
                message = "确定删除「" + deleting.nickname + "」？\n\n" +
                    "删除后无法恢复，需要重新登录或导入。",
                confirmText = "删除",
                danger = true,
                onConfirm = {
                    // 删除前清熔断器，否则同 provider/uid 重新登录后仍带着旧的熔断计数
                    com.ribbon.gateway.data.Breakers.default.clear(deleting.provider, deleting.uid)
                    store.remove(deleting.provider, deleting.uid)
                    pendingDelete = null
                    accounts = store.snapshot()
                    revision++
                },
                onDismiss = { pendingDelete = null },
            )
        }
    }
}

/** 主状态的标签文案。 */
private fun kindLabel(kind: com.ribbon.gateway.store.AccountStatusKind.Kind): String = when (kind) {
    com.ribbon.gateway.store.AccountStatusKind.Kind.DEAD -> "凭据失效"
    com.ribbon.gateway.store.AccountStatusKind.Kind.RISK -> "风控中"
    com.ribbon.gateway.store.AccountStatusKind.Kind.EXPIRED -> "已过期"
    com.ribbon.gateway.store.AccountStatusKind.Kind.STALE -> "待续期"
    com.ribbon.gateway.store.AccountStatusKind.Kind.BREAKING -> "熔断中"
    com.ribbon.gateway.store.AccountStatusKind.Kind.DISABLED -> "已停用"
    com.ribbon.gateway.store.AccountStatusKind.Kind.COOLING -> "冷却中"
    com.ribbon.gateway.store.AccountStatusKind.Kind.NO_CREDITS -> "无额度"
    com.ribbon.gateway.store.AccountStatusKind.Kind.FINE -> "正常"
}

/** 一次对话测试的结论：文案 + 颜色。 */
private data class TestOutcome(val text: String, val tone: ChTone)

@Composable
private fun AccountStatusCard(
    acc: Account,
    status: com.ribbon.gateway.store.AccountStatusKind.Status,
    now: Long,
    busy: Boolean,
    outcome: TestOutcome?,
    onTest: () -> Unit,
    onRecover: () -> Unit,
    onDelete: () -> Unit,
) {
    val reason = status.detail
    val lastError = chBriefErr(acc.lastErrorMsg)
    val channelName = ChannelRegistry.labelOf(acc.provider).ifEmpty { acc.provider }

    ChCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                ChText(
                    text = channelName,
                    style = WbTheme.type.body,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                ChText(
                    text = acc.nickname.ifEmpty { acc.uid } + " · " + acc.uid,
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
            }
            ChBadge(
                text = kindLabel(status.kind),
                tone = when (status.kind) {
                    com.ribbon.gateway.store.AccountStatusKind.Kind.DEAD,
                    com.ribbon.gateway.store.AccountStatusKind.Kind.EXPIRED -> ChTone.BAD
                    com.ribbon.gateway.store.AccountStatusKind.Kind.RISK -> ChTone.BAD
                    com.ribbon.gateway.store.AccountStatusKind.Kind.BREAKING -> ChTone.WARN
                    else -> ChTone.WARN
                },
            )
        }

        Spacer(Modifier.height(WbTheme.dimens.xs))
        ChText(
            text = reason,
            style = WbTheme.type.micro,
            color = WbTheme.colors.textSecondary,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (lastError.isNotEmpty() && !reason.contains(lastError)) {
            Spacer(Modifier.height(WbTheme.dimens.xxs))
            ChText(
                text = "最后错误：" + lastError,
                style = WbTheme.type.micro,
                color = WbTheme.colors.textTertiary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (outcome != null) {
            Spacer(Modifier.height(WbTheme.dimens.xs))
            ChText(
                text = outcome.text,
                style = WbTheme.type.micro,
                color = toneColor(outcome.tone),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(WbTheme.dimens.sm))
        ChDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChTextButton(
                text = "对话测试",
                tone = ChTone.ACCENT,
                enabled = !busy,
                busy = busy,
                bold = true,
                onClick = onTest,
            )
            if (status.kind == com.ribbon.gateway.store.AccountStatusKind.Kind.DEAD) {
                // 凭据失效：清标记只会把账号洗成「正常」而上游仍 401，引导重新登录
                ChText(
                    text = "需要重新登录",
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                    maxLines = 1,
                )
            } else {
                Spacer(Modifier.width(WbTheme.dimens.xs))
                // 无额度的号点「恢复」清不掉状态（上游仍返回 0），文案要说准它实际做的事
                ChTextButton(
                    text = when (status.kind) {
                        com.ribbon.gateway.store.AccountStatusKind.Kind.NO_CREDITS -> "重查额度"
                        com.ribbon.gateway.store.AccountStatusKind.Kind.STALE -> "续期"
                        else -> "恢复"
                    },
                    tone = ChTone.OK,
                    enabled = !busy,
                    busy = busy,
                    onClick = onRecover,
                )
            }
            Spacer(Modifier.width(WbTheme.dimens.xs))
            ChTextButton(text = "删除", tone = ChTone.BAD, onClick = onDelete)
            Spacer(Modifier.weight(1f))
        }
    }
}

/**
 * 用该账号发一条最小请求（max_tokens=1、内容「hi」），返回结果文案与耗时。
 *
 * 走现有渠道的 `chat()` 接口；读到任意字节即算成功。
 */
private suspend fun chatTest(acc: Account): TestOutcome = withContext(Dispatchers.IO) {
    val ch = ChannelRegistry.byId(acc.provider) as? ChatChannel
        ?: return@withContext TestOutcome("这个渠道不支持对话测试", ChTone.NEUTRAL)
    val model = acc.knownModels.firstOrNull { it.isNotBlank() }
        ?: ch.defaultModel.takeIf { it.isNotEmpty() }
        ?: return@withContext TestOutcome("这个账号没有可用模型，发不出测试请求", ChTone.NEUTRAL)

    val body = org.json.JSONObject()
        .put("model", model)
        .put("stream", true)
        .put("max_tokens", 1)
        .put(
            "messages",
            org.json.JSONArray().put(
                org.json.JSONObject().put("role", "user").put("content", "hi"),
            ),
        )

    val started = System.currentTimeMillis()
    val result: ChatResult = try {
        ch.chat(acc, body)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        com.ribbon.gateway.core.RLog.w("Test", "对话测试异常: ${e.javaClass.name}: ${e.message}")
        return@withContext TestOutcome(
            chErrorText(e, "对话测试失败"),
            ChTone.BAD,
        )
    }
    val cost = System.currentTimeMillis() - started
    when (result) {
        is ChatResult.Streaming -> {
            val ok = runCatching {
                val buf = ByteArray(256)
                var read = 0
                val deadline = System.currentTimeMillis() + 30_000L
                while (read <= 0 && System.currentTimeMillis() < deadline) {
                    val n = result.stream.read(buf)
                    if (n > 0) { read = n; break }
                    if (n < 0) break
                }
                read > 0
            }.getOrDefault(false)
            runCatching { result.stream.close() }
            if (ok) {
                TestOutcome("成功 · " + cost + "ms · 模型 " + model, ChTone.OK)
            } else {
                TestOutcome(
                    "失败：上游连上了但 30 秒内没有返回内容 · " + cost + "ms",
                    ChTone.WARN,
                )
            }
        }
        is ChatResult.Failed -> TestOutcome(
            "失败：" + testNoteOf(result) + " · " + cost + "ms",
            ChTone.BAD,
        )
    }
}

/** 把上游失败归一成一句原因（不带原始响应体）。 */
private fun testNoteOf(result: ChatResult.Failed): String {
    val base = when (result.kind) {
        ErrorKind.ModelGone -> "上游没有这个模型"
        ErrorKind.PolicyBlocked -> "上游拒绝了这次请求"
        ErrorKind.ParamError -> "上游拒绝了请求参数"
        ErrorKind.Quota -> "账号额度已用尽"
        ErrorKind.AuthInvalid -> "账号登录已过期"
        ErrorKind.RateLimited, ErrorKind.ModelRateLimited -> "被上游限流"
        ErrorKind.ClientFingerprint -> "客户端指纹被上游拒绝"
        ErrorKind.Queued -> "上游排队中，没有轮到"
        ErrorKind.Unknown -> "上游返回了无法识别的错误"
    }
    return if (result.code > 0) base + "(HTTP " + result.code + ")" else base
}
