package com.ribbon.gateway.ui.screen.console

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChannelErrors
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.data.ModelCatalog
import com.ribbon.gateway.data.ModelPrefs
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.wbJellyClickable
import com.ribbon.gateway.ui.core.components.WbBadge
import com.ribbon.gateway.ui.core.components.WbBadgeTone
import com.ribbon.gateway.ui.core.components.WbCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class ModelsPage : WbPage {

    override val title: String = "模型"

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val tokens = consoleTokens()
        val store = remember { AccountStore.get(context) }

        val channels = remember { ChannelRegistry.all() }
        var selectedId by remember(channels) { mutableStateOf(channels.firstOrNull()?.id ?: "") }
        val cache = remember { mutableStateMapOf<String, List<ModelItem>>() }
        val warningCache = remember { mutableStateMapOf<String, List<String>>() }
        var items by remember { mutableStateOf<List<ModelItem>?>(null) }
        var loading by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var noAccount by remember { mutableStateOf(false) }
        var reloadKey by remember { mutableIntStateOf(0) }
        var askProbe by remember { mutableStateOf(false) }
        var probing by remember { mutableStateOf(false) }
        var probeDone by remember { mutableIntStateOf(0) }
        var probeTotal by remember { mutableIntStateOf(0) }
        var probeVersion by remember { mutableIntStateOf(0) }
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        val appContext = context.applicationContext

        suspend fun load(force: Boolean) {
            val pid = selectedId
            if (pid.isEmpty()) {
                items = emptyList()
                return
            }
            val cached = cache[pid]
            if (!force && cached != null) {
                items = cached
                error = null
                noAccount = false
                return
            }
            loading = true
            error = null
            noAccount = false
            val result = runCatching {
                withContext(Dispatchers.IO) { fetchModels(appContext, store, pid) }
            }.getOrElse { LoadResult.Failed(it.message ?: it.javaClass.simpleName) }
            loading = false
            when (result) {
                is LoadResult.Ok -> {
                    cache[pid] = result.items
                    warningCache[pid] = result.failures
                    items = result.items
                }
                is LoadResult.NoAccount -> {
                    items = emptyList()
                            noAccount = true
                }
                is LoadResult.Failed -> {
                    cache.remove(pid)
                    warningCache.remove(pid)
                    items = emptyList()
                            error = result.detail
                }
            }
        }

        LaunchedEffect(selectedId, reloadKey) { load(force = reloadKey > 0) }

        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(
                        start = tokens.pageMargin,
                        end = tokens.pageMargin,
                        top = tokens.pageTopSpace,
                        bottom = tokens.gapMd,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    CcText(
                        text = title,
                        style = tokens.title,
                        color = tokens.textPrimary,
                        weight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
                // 「同步」= 重新拉清单（只读，不消耗额度）；长按 = 深度校验模型可用性。
                SyncButton(
                    loading = loading,
                    onClick = {
                        if (!loading) {
                            cache.clear()
                            warningCache.clear()
                            reloadKey += 1
                        }
                    },
                    onLongClick = { if (!probing && !loading) askProbe = true },
                )
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = tokens.pageMargin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                channels.forEachIndexed { index, ch ->
                    if (index > 0) Spacer(Modifier.width(tokens.gapSm))
                    ChannelTab(
                        tokens = tokens,
                        text = ch.displayName,
                        selected = ch.id == selectedId,
                        onClick = {
                            if (ch.id != selectedId) {
                                selectedId = ch.id
                                reloadKey = 0
                            }
                        },
                    )
                }
            }
            Spacer(Modifier.height(tokens.cardGap))

            val current = items
            if (askProbe) {
                com.ribbon.gateway.ui.core.components.WbDialog(
                    title = "深度校验模型",
                    message = "对「" + channelName(selectedId) + "」的 " +
                        (current?.size ?: 0) + " 个模型逐个发起一次最小对话，确认真实可用。" +
                        "不可用的模型会自动关闭开关，可手动重新打开。",
                    confirmText = "开始校验",
                    onConfirm = {
                        askProbe = false
                        if (!probing && !current.isNullOrEmpty()) {
                            probing = true
                            probeDone = 0
                            probeTotal = current.size
                            val done = java.util.concurrent.atomic.AtomicInteger(0)
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        probeModels(appContext, store, selectedId, current) { _, _ ->
                                            probeDone = done.incrementAndGet()
                                            probeVersion += 1
                                        }
                                    }
                                } finally {
                                    probing = false
                                    probeVersion += 1
                                }
                            }
                        }
                    },
                    onDismiss = { askProbe = false },
                )
            }
            if (probing) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = tokens.pageMargin, vertical = tokens.gapXs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CcText(
                        text = "校验中 " + probeDone + "/" + probeTotal,
                        style = tokens.label,
                        color = tokens.textSecondary,
                    )
                }
            }
            Box(Modifier.fillMaxSize()) {
                when {
                    loading -> WbCard(
                        modifier = Modifier.padding(tokens.pageMargin),
                    ) {
                        com.ribbon.gateway.ui.core.components.WbSkeleton(rows = 4)
                    }
                    noAccount -> CenterHint(
                        tokens,
                        "「" + channelName(selectedId) + "」还没有账号\n\n" +
                            "到「渠道」页登录或导入后，这里会列出它的模型",
                    )
                    error != null -> com.ribbon.gateway.ui.core.components.WbErrorState(
                        message = "拉取模型失败\n" + error.orEmpty(),
                        onRetry = { reloadKey += 1 },
                        modifier = Modifier.align(Alignment.Center),
                    )
                    current == null || current.isEmpty() -> CenterHint(
                        tokens,
                        "「" + channelName(selectedId) + "」没有返回模型\n\n" +
                            "可能是凭据失效或该渠道不支持",
                    )
                    else -> {
                        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                        com.ribbon.gateway.ui.core.WbGlassScrollEffects(
                            scrolling = listState.isScrollInProgress,
                        ) {
                        LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = tokens.pageMargin,
                            end = tokens.pageMargin,
                            bottom = tokens.navSpace + tokens.gapXl,
                        ),
                        verticalArrangement = Arrangement.spacedBy(tokens.cardGap),
                    ) {
                        items(current, key = { it.id }) { item ->
                            ModelCard(
                                tokens = tokens,
                                item = item,
                                providerId = selectedId,
                                context = appContext,
                                probeVersion = probeVersion,
                                onToggle = { visible ->
                                    ModelPrefs.setVisible(
                                        appContext,
                                        selectedId + "/" + item.id,
                                        visible,
                                    )
                                },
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

private data class ModelItem(
    val id: String,
    val name: String,
    val rateText: String,
    val free: Boolean,
)

private sealed class LoadResult {
    class Ok(val items: List<ModelItem>, val failures: List<String>) : LoadResult()
    object NoAccount : LoadResult()
    class Failed(val detail: String) : LoadResult()
}

/** 单次同步只用一个账号确认渠道模型表；账号多时全并行会拖死进程。 */
private const val MODELS_FETCH_ACCOUNTS = 1

private data class AccountFetch(
    val account: com.ribbon.gateway.store.Account,
    val models: List<String>,
    val error: String?,
) {
    val succeeded: Boolean get() = models.isNotEmpty()
}

private suspend fun fetchModels(ctx: android.content.Context, store: AccountStore, pid: String): LoadResult {
    val snap = store.snapshot()
    val candidates = snap.filter { it.provider == pid && it.enabled }
        .ifEmpty { snap.filter { it.provider == pid } }
        .sortedWith(compareByDescending<com.ribbon.gateway.store.Account> {
            !it.authInvalid && !it.riskActive(System.currentTimeMillis()) && it.credits > 0
        }.thenByDescending { it.credits })
    if (candidates.isEmpty()) return LoadResult.NoAccount

    // 只用一个账号拉取渠道模型表：账号多时全并行会打出几十路请求拖死进程。
    val probeSet = candidates.take(MODELS_FETCH_ACCOUNTS)
    val results = coroutineScope {
        probeSet.map { acc ->
            async(Dispatchers.IO) {
                var thrown: Throwable? = null
                val got = runCatching { store.fetchAndCacheModels(acc) }
                    .onFailure { thrown = it }
                    .getOrDefault(emptyList())
                val detail = thrown?.let { it.message ?: it.javaClass.simpleName }
                    ?: if (got.isEmpty()) {
                        ChannelErrors.lastFor(pid, acc.uid, ChannelErrors.MODELS)
                            ?: "上游返回空列表"
                    } else null
                if (detail != null &&
                    ChannelErrors.lastFor(pid, acc.uid, ChannelErrors.MODELS) == null
                ) {
                    ChannelErrors.reportFor(pid, acc.uid, ChannelErrors.MODELS, detail)
                }
                AccountFetch(acc, got, detail)
            }
        }.awaitAll()
    }
    val failures = results.filterNot { it.succeeded }.map { result ->
        val who = result.account.nickname.ifEmpty { result.account.uid }
        who + "：" + result.error.orEmpty()
    }
    if (results.any { it.succeeded }) {
        // 读取该渠道最终并集，不使用单个账号返回值覆盖其它账号。
        val merged = ModelCatalog.entriesOf(pid).keys.toList()
        return LoadResult.Ok(buildItems(ctx, pid, merged), failures)
    }
    return LoadResult.Failed(failures.distinct().joinToString("\n").ifEmpty { "上游返回空列表" })
}

private fun buildItems(
    ctx: android.content.Context,
    pid: String,
    models: List<String>,
): List<ModelItem> {
    // 新接口 fetchModels 只给模型 id（元数据由 ModelCatalog 维护）。
    // 名字与费率此时未知：名字先用 id，费率交给 ModelPrefs 的本地标记。
    val alive = models.filter { id ->
        id.isNotEmpty() && !ModelPrefs.isModelGone(ctx, pid + "/" + id)
    }
    return alive.map { id ->
        val quotaFree = ModelPrefs.isFreeQuota(ctx, "$pid/$id")
        val entry = ModelCatalog.entryOf(pid, id)
        val name = entry?.name?.ifEmpty { id } ?: id
        // 元数据可能缺失（渠道列表接口只给 id）：未知费率不标免费，rateText 留空。
        val creditsText = entry?.credits.orEmpty()
        val free = quotaFree || entry?.isFree == true
        ModelItem(
            id = id,
            name = name,
            rateText = if (creditsText.isNotBlank()) creditsText else if (free) "免费" else "",
            free = free,
        )
    }
}

private fun channelName(id: String): String =
    ChannelRegistry.byId(id)?.displayName ?: id

@Composable
private fun ChannelTab(
    tokens: ConsoleTokens,
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .heightIn(min = tokens.touchMin)
            .wbJellyClickable { onClick() },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Bottom,
    ) {
        CcText(
            text = text,
            style = tokens.label,
            color = if (selected) tokens.textPrimary else tokens.textSecondary,
            weight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            modifier = Modifier.padding(
                start = tokens.gapXs,
                end = tokens.gapXs,
                top = tokens.gapMd,
                bottom = tokens.gapSm,
            ),
        )
        Box(
            Modifier
                .padding(horizontal = tokens.gapXs)
                .width(tokens.touchMin)
                .height(tokens.gapXxs)
                .background(if (selected) tokens.accent else Color.Transparent)
        )
    }
}

/** 同步按钮：点击重新拉模型清单（只读，不产生调用）；长按进入深度校验。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SyncButton(
    loading: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
) {
    // 内层按钮会吃掉按下事件；长按在外层用 Initial pass 计时，按住超过阈值即触发
    Box(
        Modifier.pointerInput(loading) {
            if (loading) return@pointerInput
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    waitForUpOrCancellation(pass = PointerEventPass.Initial)
                }
                if (up == null) {
                    onLongClick()
                    // 吃掉抬起事件，避免内层按钮再触发一次点击
                    waitForUpOrCancellation(pass = PointerEventPass.Initial)?.consume()
                }
            }
        },
    ) {
        com.ribbon.gateway.ui.core.components.WbButton(
            text = if (loading) "同步中" else "同步",
            onClick = onClick,
            busy = loading,
            style = com.ribbon.gateway.ui.core.components.WbButtonStyle.Secondary,
        )
    }
}

@Composable
private fun ModelCard(
    tokens: ConsoleTokens,
    item: ModelItem,
    providerId: String,
    context: android.content.Context,
    probeVersion: Int,
    onToggle: (Boolean) -> Unit,
) {
    val modelKey = providerId + "/" + item.id
    // 开关状态完全由用户决定，读写 ModelPrefs.isVisible。
    var checked by remember(modelKey) {
        mutableStateOf(ModelPrefs.isVisible(context, modelKey))
    }
    // 校验结果随 probeVersion 重新读取（在校验完成后刷新徽章与开关）。
    val probe = remember(modelKey, probeVersion) { ModelPrefs.probeState(context, modelKey) }
    LaunchedEffect(modelKey, probeVersion) { checked = ModelPrefs.isVisible(context, modelKey) }

    WbCard() {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                CcText(
                    text = item.name,
                    style = tokens.body,
                    // 用户关闭的模型名字压暗
                    color = if (checked) tokens.textPrimary else tokens.textTertiary,
                    weight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item.rateText.isNotEmpty()) {
                        WbBadge(
                            text = item.rateText,
                            tone = if (item.free) WbBadgeTone.Ok else WbBadgeTone.Neutral,
                            modifier = Modifier.padding(top = tokens.gapXs),
                        )
                    }
                    if (probe != 0) {
                        Spacer(Modifier.width(tokens.gapXs))
                        WbBadge(
                            text = if (probe == 1) "可用" else "不可用",
                            tone = if (probe == 1) WbBadgeTone.Ok else WbBadgeTone.Bad,
                            modifier = Modifier.padding(top = tokens.gapXs),
                        )
                    }
                }
            }
            com.ribbon.gateway.ui.screen.channels.ChSwitch(
                checked = checked,
                onCheckedChange = { v ->
                    checked = v
                    onToggle(v)
                },
                label = item.name + " 显示",
                modifier = Modifier.padding(start = tokens.gapMd),
            )
        }
    }
}

@Composable
private fun CenterHint(tokens: ConsoleTokens, text: String) {
    Box(
        Modifier
            .fillMaxSize()
            .padding(horizontal = tokens.pageMargin)
            .padding(bottom = tokens.navSpace),
        contentAlignment = Alignment.Center,
    ) {
        CcText(
            text = text,
            style = tokens.label,
            color = tokens.textSecondary,
            align = TextAlign.Center,
        )
    }
}

/**
 * 深度校验：对每个模型用真实 chat 请求验证可用性。
 * 只把「上游真的返回了数据」判为可用；模型级错误（不存在/无权限）判为不可用，
 * 账号级问题（凭据失效、限流、额度）换下一个账号重试，避免误判模型。
 */
private suspend fun probeModels(
    ctx: android.content.Context,
    store: AccountStore,
    pid: String,
    models: List<ModelItem>,
    onProgress: (Int, String) -> Unit,
) {
    val snap = store.snapshot()
    val accounts = snap.filter { it.provider == pid && it.enabled }
        .ifEmpty { snap.filter { it.provider == pid } }
        .sortedWith(compareByDescending<com.ribbon.gateway.store.Account> {
            !it.authInvalid && !it.riskActive(System.currentTimeMillis()) && it.credits > 0
        }.thenByDescending { it.credits })
    if (accounts.isEmpty()) return
    val ch = ChannelRegistry.byId(pid) as? ChatChannel ?: return

    // 每个模型按顺序最多试 3 个账号，账号级错误继续换号，模型级错误直接判不可用
    val sem = Semaphore(3)
    val counter = java.util.concurrent.atomic.AtomicInteger(0)
    kotlinx.coroutines.coroutineScope {
        models.map { item ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    val ok = probeOne(ch, accounts, item.id)
                    ModelPrefs.applyProbeResult(ctx, "$pid/${item.id}", ok)
                    onProgress(counter.incrementAndGet(), item.id)
                }
            }
        }.awaitAll()
    }
}

/** 单模型探测：返回 true 表示上游确实能返回内容。 */
private suspend fun probeOne(
    ch: ChatChannel,
    accounts: List<com.ribbon.gateway.store.Account>,
    modelId: String,
): Boolean {
    for (acc in accounts.take(3)) {
        val body = org.json.JSONObject()
            .put("model", modelId)
            .put("stream", true)
            .put("max_tokens", 16)
            .put(
                "messages",
                org.json.JSONArray().put(
                    org.json.JSONObject().put("role", "user").put("content", "hi"),
                ),
            )
        val result: com.ribbon.gateway.channel.ChatResult = try {
            ch.chat(acc, body)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            continue
        }
        when (result) {
            is com.ribbon.gateway.channel.ChatResult.Streaming -> {
                // 读到任意字节即认为模型可正常返回；读不到算失败
                val stream = result.stream
                val ok = runCatching {
                    val buf = ByteArray(256)
                    var read = 0
                    val deadline = System.currentTimeMillis() + 30_000L
                    while (read <= 0 && System.currentTimeMillis() < deadline) {
                        val n = stream.read(buf)
                        if (n > 0) { read = n; break }
                        if (n < 0) break
                    }
                    read > 0
                }.getOrDefault(false)
                runCatching { stream.close() }
                if (ok) return true
            }
            is com.ribbon.gateway.channel.ChatResult.Failed -> {
                when (result.kind) {
                    // 模型本身不可用：不存在、无权限、参数被拒
                    com.ribbon.gateway.channel.ErrorKind.ModelGone,
                    com.ribbon.gateway.channel.ErrorKind.PolicyBlocked,
                    com.ribbon.gateway.channel.ErrorKind.ParamError,
                    -> return false
                    // 账号级问题：换下一个账号再判断
                    else -> Unit
                }
            }
        }
    }
    return false
}
