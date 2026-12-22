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
 * 「问题账号」页：只列需要人工处理的账号。
 *
 * 判定口径统一走 [isProblemAccount]（凭据失效 / 风控中 / 凭据已过期且无法续期）。
 * 这些账号在其它所有页面都不显示，只有这里能看到并处理。
 */
class ProblemAccountsPage : WbPage {

    override val title: String = "问题账号"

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

        // 与其它页面同一入口：不各写一套判断。
        val problems = remember(accounts, now) {
            accounts.filter { isProblemAccount(it, now) }
        }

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
                                "凭据失效、风控中、凭据已过期且无法续期的账号会出现在这里"
                            } else {
                                problems.size.toString() + " 个账号需要人工处理"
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
                            text = "没有问题账号\n\n" +
                                "冷却、限流、无额度属于暂时状态，不会被移到这里",
                        )
                    }
                } else {
                    items(
                        count = problems.size,
                        key = { problems[it].provider + "/" + problems[it].uid },
                    ) { index ->
                        val acc = problems[index]
                        val key = acc.provider + "/" + acc.uid
                        ProblemAccountCard(
                            acc = acc,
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

/** 一次对话测试的结论：文案 + 颜色。 */
private data class TestOutcome(val text: String, val tone: ChTone)

@Composable
private fun ProblemAccountCard(
    acc: Account,
    now: Long,
    busy: Boolean,
    outcome: TestOutcome?,
    onTest: () -> Unit,
    onDelete: () -> Unit,
) {
    val status = statusOf(acc, now)
    val reason = failureReason(acc, now)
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
            ChBadge(text = status.text, tone = status.tone)
        }

        Spacer(Modifier.height(WbTheme.dimens.xs))
        ChText(
            text = "原因：" + reason.ifEmpty { status.text },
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
        val cost = System.currentTimeMillis() - started
        return@withContext TestOutcome(
            "失败：请求异常 " + (e.message ?: e.javaClass.simpleName) + " · " + cost + "ms",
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
    return if (result.code > 0) base + "（HTTP " + result.code + "）" else base
}
