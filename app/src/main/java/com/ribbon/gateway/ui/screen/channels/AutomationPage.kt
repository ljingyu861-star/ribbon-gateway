package com.ribbon.gateway.ui.screen.channels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.channel.impl.AutoClawCNChannel
import com.ribbon.gateway.channel.impl.DumateChannel
import com.ribbon.gateway.channel.impl.LoomyChannel
import com.ribbon.gateway.channel.impl.RaccoonChannel
import com.ribbon.gateway.channel.impl.WorkBuddyBase
import com.ribbon.gateway.channel.impl.WorkBuddyChannel
import com.ribbon.gateway.channel.impl.XfyunChannel
import com.ribbon.gateway.core.TaskOutcome
import com.ribbon.gateway.core.TaskProgress
import com.ribbon.gateway.core.TaskRunner
import com.ribbon.gateway.core.checkinTaskOutcome
import com.ribbon.gateway.data.TaskAccountResult
import com.ribbon.gateway.data.TaskStatus
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** 一类渠道任务的 UI 状态：订阅 runId，历史结果打底，进度覆盖。 */
private class AutomationTaskRun(
    val context: android.content.Context,
    val provider: String,
    val kind: String,
    var allAccounts: List<Account>,
    val allowSavedRetry: Boolean,
    var action: suspend (Account) -> TaskOutcome,
    var onRunFinished: (TaskProgress) -> Unit,
) {
    private val pendingTerminalRuns = mutableSetOf<String>()
    var runId by mutableStateOf<String?>(null)
    var progress by mutableStateOf<TaskProgress?>(null)
    var results by mutableStateOf<Map<String, TaskAccountResult>>(emptyMap())
    private var retryExhausted by mutableStateOf(false)
    val busy: Boolean get() = progress?.active == true

    fun restore() {
        val active = TaskRunner.activeRun(context, provider, kind)
        results = TaskRunner.savedResults(context, provider, kind) + active?.perAccount.orEmpty()
        if (active != null) {
            runId = active.runId
            progress = active
            pendingTerminalRuns.add(active.runId)
            retryExhausted = false
        }
    }

    private fun show(id: String) {
        pendingTerminalRuns.add(id)
        runId = id
        results = TaskRunner.savedResults(context, provider, kind)
        progress = TaskRunner.progress(context, id)
        retryExhausted = false
    }

    fun start(accounts: List<Account>) {
        val active = TaskRunner.activeRun(context, provider, kind)
        if (active != null) {
            pendingTerminalRuns.add(active.runId)
            runId = active.runId
            progress = active
            results = TaskRunner.savedResults(context, provider, kind) + active.perAccount
            retryExhausted = false
            return
        }
        show(TaskRunner.start(context, provider, kind, accounts, action))
    }

    fun retry() {
        var id = runId?.let { TaskRunner.retry(it) }
        if (id == null && allowSavedRetry) {
            id = TaskRunner.retrySaved(context, provider, kind, allAccounts, action)
        }
        if (id != null) show(id) else retryExhausted = true
    }

    fun accept(p: TaskProgress) {
        synchronized(this) {
            if (p.runId != runId) return
            if (p.active) pendingTerminalRuns.add(p.runId)
            progress = p
            results = results + p.perAccount
            if (!p.active && pendingTerminalRuns.remove(p.runId)) onRunFinished(p)
        }
    }

    val canRetry: Boolean
        get() {
            if (retryExhausted || (!allowSavedRetry && runId == null)) return false
            val candidates = if (allowSavedRetry) results.values else {
                results.values.filter { it.runId == runId }
            }
            return candidates.any {
                it.status == TaskStatus.failed || it.status == TaskStatus.rateLimited ||
                    it.status == TaskStatus.interrupted || it.status == TaskStatus.cancelled
            }
        }
}

private val automationTaskRuns = HashMap<String, AutomationTaskRun>()

@Composable
private fun rememberAutomationTaskRun(
    provider: String,
    kind: String,
    accounts: List<Account>,
    allowSavedRetry: Boolean = false,
    onRunFinished: (TaskProgress) -> Unit = {},
    action: suspend (Account) -> TaskOutcome,
): AutomationTaskRun {
    val context = LocalContext.current.applicationContext
    val state = remember(context, provider, kind) {
        automationTaskRuns.getOrPut("$provider/$kind") {
            AutomationTaskRun(context, provider, kind, accounts, allowSavedRetry, action, onRunFinished)
        }
    }
    state.action = action
    state.onRunFinished = onRunFinished
    state.allAccounts = accounts
    LaunchedEffect(context, provider, kind) { state.restore() }
    val runId = state.runId
    DisposableEffect(runId) {
        if (runId == null) return@DisposableEffect onDispose {}
        val unsubscribe = TaskRunner.observe(context, runId) { state.accept(it) }
        onDispose(unsubscribe)
    }
    return state
}

/** 一个账号的一项任务，payload 保留执行所需的原渠道任务对象。 */
private data class AccountTask(
    val key: String,
    val title: String,
    val description: String,
    val detail: String,
    val eligible: Boolean,
    val stateLabel: String,
    val done: Boolean = false,
    val started: Boolean = false,
    val payload: Any? = null,
)

private data class BuddyAccountData(
    val status: WorkBuddyBase.TravelStatus?,
    val locations: List<WorkBuddyBase.TravelLocation>,
)

private data class DumateAccountData(val drawRemaining: Int)

private data class LoomyAccountData(
    val balance: Triple<Int, Int, Int>?,
    val activation: org.json.JSONObject?,
    val invites: List<Triple<String, Int, Int>>,
)

private data class AccountTaskSnapshot(
    val uid: String,
    val tasks: List<AccountTask> = emptyList(),
    val error: String = "",
    val extra: Any? = null,
)

private data class AggregateTaskRow(
    val key: String,
    val title: String,
    val description: String,
    val detail: String,
    val eligibleAccounts: List<Account>,
    val completedAccounts: Int,
    val startedAccounts: Int,
    val totalAccounts: Int,
    val queriedAccounts: Int,
)

/** 渠道级查询缓存；页面离开后保留，执行进度由 TaskRunner 单独恢复。 */
private class AutomationPageState(
    context: android.content.Context,
    val provider: String,
    var accounts: List<Account>,
) {
    private val scope = (context.applicationContext as com.ribbon.gateway.RibbonApp).appScope
    private val queryPermits = Semaphore(3)
    var snapshots by mutableStateOf<Map<String, AccountTaskSnapshot>>(emptyMap())
    var loading by mutableStateOf(false)
    var loadedAtMs by mutableStateOf(0L)
    var executionVersion by mutableStateOf(0)
    private var forcedRefreshQueued = false
    private val handledRunIds = mutableSetOf<String>()

    val rows: List<AggregateTaskRow>
        get() {
            val grouped = snapshots.values.flatMap { snap ->
                snap.tasks.map { snap.uid to it }
            }.groupBy { it.second.key }
            return grouped.map { (key, entries) ->
                val first = entries.first().second
                val eligibleUids = entries.filter { it.second.eligible }.map { it.first }.toSet()
                AggregateTaskRow(
                    key = key,
                    title = first.title,
                    description = first.description,
                    detail = first.detail,
                    eligibleAccounts = accounts.filter { it.uid in eligibleUids },
                    completedAccounts = entries.count { it.second.done },
                    startedAccounts = entries.count { it.second.started },
                    totalAccounts = accounts.size,
                    queriedAccounts = snapshots.size,
                )
            }.sortedWith(compareBy({ it.title }, { it.key }))
        }

    fun reload(force: Boolean = false) {
        if (loading) {
            if (force) forcedRefreshQueued = true
            return
        }
        val currentAccounts = accounts
        val currentUids = currentAccounts.map { it.uid }.toSet()
        snapshots = snapshots.filterKeys { it in currentUids }
        val pendingAccounts = if (force) currentAccounts else {
            currentAccounts.filter { snapshots[it.uid] == null }
        }
        if (pendingAccounts.isEmpty()) {
            loadedAtMs = System.currentTimeMillis()
            return
        }
        loading = true
        if (force && provider == "dumate") {
            val ch = ChannelRegistry.byId("dumate") as? DumateChannel
            currentAccounts.forEach { ch?.invalidateTaskCache(it.uid) }
        }
        scope.launch {
            try {
                pendingAccounts.map { account ->
                    async {
                        queryPermits.withPermit {
                            val snap = try {
                                queryAccountTasks(provider, account)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                AccountTaskSnapshot(
                                    uid = account.uid,
                                    error = e.message ?: e.javaClass.simpleName,
                                )
                            }
                            synchronized(this@AutomationPageState) {
                                if (accounts.any { it.uid == account.uid }) {
                                    snapshots = snapshots + (account.uid to snap)
                                }
                            }
                        }
                    }
                }.awaitAll()
                loadedAtMs = System.currentTimeMillis()
            } finally {
                loading = false
                if (forcedRefreshQueued) {
                    forcedRefreshQueued = false
                    reload(force = true)
                } else if (accounts.any { snapshots[it.uid] == null }) {
                    reload()
                }
            }
        }
    }

    fun updateDumateRemaining(uid: String, remaining: Int) {
        synchronized(this) {
            val old = snapshots[uid] ?: return
            val data = old.extra as? DumateAccountData ?: return
            snapshots = snapshots + (uid to old.copy(extra = data.copy(drawRemaining = remaining)))
        }
    }

    /** 批次终态只处理一次：先更新本地状态，再强制回查。 */
    fun onRunFinished(key: String, progress: TaskProgress) {
        synchronized(this) {
            if (!handledRunIds.add(progress.runId)) return
            executionVersion++
        }
        applyTaskResults(key, progress)
        reload(force = true)
    }

    private fun applyTaskResults(key: String, progress: TaskProgress) {
        synchronized(this) {
            for ((uid, result) in progress.perAccount) {
                val old = snapshots[uid] ?: continue
                val newTasks = old.tasks.map { task ->
                    if (task.key != key) return@map task
                    when (result.status) {
                        TaskStatus.success, TaskStatus.alreadyDone -> {
                            if (provider == "dumate" && result.status != TaskStatus.success) {
                                task.copy(stateLabel = "未确认完成：" + result.message)
                            } else if (provider == "dumate") {
                                val raw = task.payload as? DumateChannel.ActivityTask
                                if (raw == null) {
                                    task.copy(
                                        eligible = false,
                                        stateLabel = "已确认，待刷新核对",
                                        started = true,
                                    )
                                } else {
                                    val newDone = (raw.done + 1).coerceAtMost(raw.repeat)
                                    task.copy(
                                        eligible = newDone < raw.repeat,
                                        stateLabel = (if (newDone < raw.repeat) "部分完成 " else "已完成 ") +
                                            newDone + "/" + raw.repeat,
                                        done = newDone >= raw.repeat,
                                        started = newDone > 0,
                                        payload = raw.copy(done = newDone),
                                    )
                                }
                            } else {
                                task.copy(
                                    eligible = false,
                                    stateLabel = if (provider == "loomy") "已完成" else "已领取",
                                    done = true,
                                    started = true,
                                )
                            }
                        }
                        TaskStatus.failed, TaskStatus.rateLimited, TaskStatus.invalid,
                        TaskStatus.cancelled, TaskStatus.interrupted ->
                            task.copy(stateLabel = "未完成：" + result.message)
                        TaskStatus.waiting, TaskStatus.running -> task
                    }
                }
                snapshots = snapshots + (uid to old.copy(tasks = newTasks))
            }
        }
    }
}

private val automationPageStates = HashMap<String, AutomationPageState>()

@Composable
private fun rememberAutomationPageState(
    provider: String,
    accounts: List<Account>,
): AutomationPageState {
    val context = LocalContext.current
    val state = remember(provider) {
        automationPageStates.getOrPut(provider) {
            AutomationPageState(context.applicationContext, provider, accounts)
        }
    }
    state.accounts = accounts
    val accountKeys = accounts.map { it.uid }
    LaunchedEffect(provider, accountKeys) { state.reload() }
    return state
}

/** 拉取并归一化一个账号的任务。 */
private suspend fun queryAccountTasks(provider: String, account: Account): AccountTaskSnapshot =
    when (provider) {
        "buddy" -> {
            val ch = ChannelRegistry.byId("buddy") as? WorkBuddyChannel
                ?: return AccountTaskSnapshot(account.uid, error = "渠道不可用")
            val status = ch.travelStatus(account)
            val locations = ch.travelLocations(account).orEmpty()
            val travelState = when {
                status == null -> ""
                status.arrived -> "已到达，可领取"
                status.state == "traveling" -> {
                    val seconds = status.remainingSeconds
                    val hours = seconds / 3600
                    val minutes = (seconds % 3600) / 60
                    "旅行中 · 剩余 " + if (hours > 0) "${hours}小时${minutes}分" else "${minutes}分"
                }
                status.dailyLimitReached -> "今日旅行已完成"
                status.state == "idle" -> "未开始旅行"
                else -> "当前不可领取"
            }
            val tasks = if (status == null) emptyList() else listOf(
                AccountTask(
                    key = "travel.claim",
                    title = "旅行奖励",
                    description = "",
                    detail = "",
                    eligible = status.arrived,
                    stateLabel = travelState,
                    done = status.dailyLimitReached && !status.arrived,
                    started = status.state == "traveling" || status.arrived || status.dailyLimitReached,
                ),
            )
            AccountTaskSnapshot(
                uid = account.uid,
                tasks = tasks,
                error = if (status == null) ch.lastTravelError.ifEmpty { "旅行状态查询失败" } else "",
                extra = BuddyAccountData(status, locations),
            )
        }
        "dumate" -> {
            val ch = ChannelRegistry.byId("dumate") as? DumateChannel
                ?: return AccountTaskSnapshot(account.uid, error = "渠道不可用")
            val remaining = ch.drawRemaining(account)
            val extra = DumateAccountData(remaining)
            val tasks = ch.fetchActivityTasks(account)
                ?: return AccountTaskSnapshot(
                    uid = account.uid,
                    error = ch.lastTaskError.ifEmpty { "任务查询失败" },
                    extra = extra,
                )
            AccountTaskSnapshot(
                uid = account.uid,
                tasks = tasks.map { task ->
                    AccountTask(
                        key = task.taskId.toString(),
                        title = task.title,
                        description = task.subTitle,
                        detail = task.taskType + " · " + task.rewardPoints + " 积分",
                        eligible = task.automatable,
                        stateLabel = if (task.automatable) {
                            "可完成 " + task.done + "/" + task.repeat
                        } else "不可自动完成",
                        done = task.repeat > 0 && task.done >= task.repeat,
                        started = task.done > 0,
                        payload = task,
                    )
                },
                extra = extra,
            )
        }
        "raccoon" -> {
            val ch = ChannelRegistry.byId("raccoon") as? RaccoonChannel
                ?: return AccountTaskSnapshot(account.uid, error = "渠道不可用")
            val tasks = ch.fetchLoginTasks(account)
                ?: return AccountTaskSnapshot(
                    account.uid, error = ch.lastTaskError.ifEmpty { "任务查询失败" })
            AccountTaskSnapshot(account.uid, tasks = tasks.map { task ->
                val loginReward = task.key == "desktop_login" || task.key == "mobile_login"
                AccountTask(
                    key = task.key,
                    title = taskTitle(task.key),
                    description = if (loginReward) "客户端登录奖励" else "账号任务",
                    detail = "+" + task.points + " 积分",
                    eligible = loginReward && task.claimable,
                    stateLabel = raccoonTaskState(task),
                    done = task.claimed,
                    started = task.claimed ||
                        task.status.equals("in_progress", ignoreCase = true),
                    payload = task,
                )
            })
        }
        "xfyun" -> {
            val ch = ChannelRegistry.byId("xfyun") as? XfyunChannel
                ?: return AccountTaskSnapshot(account.uid, error = "渠道不可用")
            val tasks = ch.rewardTasks(account)
                ?: return AccountTaskSnapshot(account.uid, error = "奖励任务查询失败")
            AccountTaskSnapshot(account.uid, tasks = tasks.map { task ->
                AccountTask(
                    key = task.key,
                    title = task.title,
                    description = "一次性奖励",
                    detail = "+" + task.points + " 积分",
                    eligible = task.claimed != true,
                    stateLabel = when (task.claimed) {
                        true -> "已领取"
                        false -> "可领取"
                        null -> "状态未知，可尝试领取"
                    },
                    done = task.claimed == true,
                    started = task.claimed == true,
                    payload = task,
                )
            })
        }
        "loomy" -> {
            val ch = ChannelRegistry.byId("loomy") as? LoomyChannel
                ?: return AccountTaskSnapshot(account.uid, error = "渠道不可用")
            val extra = LoomyAccountData(
                balance = ch.pointsBalance(account),
                activation = ch.activationStatus(account),
                invites = ch.invitationCodes(account),
            )
            val state = ch.fetchTasks(account)
                ?: return AccountTaskSnapshot(
                    uid = account.uid,
                    error = ch.lastTaskError.ifEmpty { "新手任务查询失败" },
                    extra = extra,
                )
            AccountTaskSnapshot(
                uid = account.uid,
                tasks = state.done.map { (key, entry) ->
                    AccountTask(
                        key = key,
                        title = entry.first,
                        description = "新手任务",
                        detail = "",
                        eligible = !entry.second,
                        stateLabel = if (entry.second) "已完成" else "可完成",
                        done = entry.second,
                        started = entry.second,
                    )
                },
                extra = extra,
            )
        }
        "autoclaw-cn" -> {
            val ch = ChannelRegistry.byId("autoclaw-cn") as? AutoClawCNChannel
                ?: return AccountTaskSnapshot(account.uid, error = "渠道不可用")
            val tasks = ch.fetchTasks(account)
                ?: return AccountTaskSnapshot(
                    account.uid, error = ch.lastTaskError.ifEmpty { "任务查询失败" })
            AccountTaskSnapshot(account.uid, tasks = tasks.filter { it.type != "daily" }.map { task ->
                val done = task.status == "completed" || task.status == "claimed"
                AccountTask(
                    key = task.id,
                    title = task.title,
                    description = task.desc.ifEmpty { task.statusDesc },
                    detail = if (task.points > 0) "+" + task.points + " 积分" else "",
                    eligible = !done && task.clientTriggered,
                    stateLabel = when {
                        done -> "已领取"
                        !task.clientTriggered -> "需在客户端完成"
                        else -> "可领取"
                    },
                    done = done,
                    started = done,
                    payload = task,
                )
            })
        }
        else -> AccountTaskSnapshot(account.uid, error = "该渠道暂无活动任务")
    }

/** 执行聚合行中的一个账号任务。 */
private suspend fun executeAccountTask(
    state: AutomationPageState,
    key: String,
    account: Account,
): TaskOutcome = when (state.provider) {
    "buddy" -> {
        val ch = ChannelRegistry.byId("buddy") as? WorkBuddyChannel
        val result = ch?.travelClaim(account)
        if (result != null) TaskOutcome.Success("领取成功，获得 " + result.credit + " 积分")
        else TaskOutcome.Failed(ch?.lastTravelError.orEmpty().ifEmpty { "领取失败" })
    }
    "dumate" -> {
        val task = state.snapshots[account.uid]?.tasks?.firstOrNull { it.key == key }
            ?.payload as? DumateChannel.ActivityTask
            ?: return TaskOutcome.Failed("任务状态已变化，请刷新后重试")
        val ch = ChannelRegistry.byId("dumate") as? DumateChannel
        val result = ch?.completeTask(account, task)
        if (result?.verified == true) TaskOutcome.Success(result.message.ifEmpty { "已完成" })
        else TaskOutcome.Failed(result?.message.orEmpty().ifEmpty { "任务未确认完成" })
    }
    "raccoon" -> {
        val ch = ChannelRegistry.byId("raccoon") as? RaccoonChannel
        val result = when (key) {
            "desktop_login" -> ch?.claimLoginReward(account, "desktop")
            "mobile_login" -> ch?.claimLoginReward(account, "mobile")
            else -> return TaskOutcome.Failed("该任务没有自动领取入口")
        }
        checkinTaskOutcome(result)
    }
    "xfyun" -> {
        val ch = ChannelRegistry.byId("xfyun") as? XfyunChannel
        checkinTaskOutcome(ch?.claimReward(account, key))
    }
    "loomy" -> {
        val ch = ChannelRegistry.byId("loomy") as? LoomyChannel
        checkinTaskOutcome(ch?.completeTask(account, key))
    }
    "autoclaw-cn" -> {
        val ch = ChannelRegistry.byId("autoclaw-cn") as? AutoClawCNChannel
        checkinTaskOutcome(ch?.claimTask(account, key))
    }
    else -> TaskOutcome.Failed("该渠道暂无可执行任务")
}

/** 批次真实进度与逐账号结果。 */
@Composable
private fun AutomationRunDetails(run: AutomationTaskRun, accounts: List<Account>) {
    val p = run.progress
    if (p != null) {
        ChText(
            text = (if (p.active) "正在执行 " else "本批完成 ") + p.done + "/" + p.total,
            weight = FontWeight.Medium,
        )
    }
    accounts.forEach { account ->
        val result = run.results[account.uid] ?: return@forEach
        ChText(
            text = account.nickname.ifEmpty { account.uid } + "：" + result.message,
            style = WbTheme.type.caption,
            color = when (result.status) {
                TaskStatus.success -> WbTheme.colors.ok
                TaskStatus.failed, TaskStatus.invalid -> WbTheme.colors.bad
                TaskStatus.rateLimited, TaskStatus.interrupted, TaskStatus.cancelled ->
                    WbTheme.colors.warn
                else -> WbTheme.colors.textSecondary
            },
            maxLines = 3,
        )
    }
    if (p?.active == true) {
        ChTextButton(text = "取消本批", onClick = { TaskRunner.cancel(p.runId) })
    } else if (run.canRetry) {
        ChTextButton(text = "重试失败账号", tone = ChTone.ACCENT, onClick = { run.retry() })
    }
}

/** 同一任务跨账号的聚合行。 */
@Composable
private fun AggregateTaskRowView(state: AutomationPageState, row: AggregateTaskRow) {
    val kind = state.provider + ".task." + row.key
    val run = rememberAutomationTaskRun(
        state.provider, kind, state.accounts, allowSavedRetry = true,
        onRunFinished = { state.onRunFinished(row.key, it) },
    ) { account -> executeAccountTask(state, row.key, account) }
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        ChText(text = row.title, weight = FontWeight.SemiBold, maxLines = 2)
        if (row.description.isNotEmpty()) {
            ChText(
                text = row.description,
                style = WbTheme.type.caption,
                color = WbTheme.colors.textSecondary,
                maxLines = 2,
            )
        }
        if (row.detail.isNotEmpty()) {
            ChText(
                text = row.detail,
                style = WbTheme.type.micro,
                color = WbTheme.colors.textTertiary,
                maxLines = 2,
            )
        }
        val batchStatus = run.progress?.let {
            (if (it.active) " · 执行中 " else " · 本批 ") + it.done + "/" + it.total
        }.orEmpty()
        val taskStatus = when {
            run.busy -> "执行中"
            row.totalAccounts > 0 && row.completedAccounts == row.totalAccounts -> "已完成"
            row.completedAccounts > 0 || row.startedAccounts > 0 -> "部分完成"
            row.queriedAccounts < row.totalAccounts -> "部分查询"
            else -> "未完成"
        }
        val travelSummary = if (state.provider == "buddy") {
            val statuses = state.snapshots.values.mapNotNull {
                (it.extra as? BuddyAccountData)?.status
            }
            val traveling = statuses.filter { it.state == "traveling" && !it.arrived }
            val nearest = traveling.map { it.remainingSeconds }.filter { it > 0L }.minOrNull()
            "可领取 " + statuses.count { it.arrived } + " · 旅行中 " + traveling.size +
                " · 未开始 " + statuses.count { it.state == "idle" && !it.dailyLimitReached } +
                nearest?.let { " · 最近到达 " + (it / 3600) + "小时" + ((it % 3600) / 60) + "分" }.orEmpty()
        } else {
            "可完成 " + row.eligibleAccounts.size + " · 账号 ×" + row.totalAccounts +
                " · " + taskStatus + batchStatus
        }
        ChText(
            text = travelSummary,
            style = WbTheme.type.caption,
            color = if (row.eligibleAccounts.isNotEmpty()) WbTheme.colors.accent
            else WbTheme.colors.textSecondary,
            maxLines = 2,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm)) {
            ChTextButton(
                text = if (expanded) "收起明细" else "账号明细",
                onClick = { expanded = !expanded },
            )
            if (row.eligibleAccounts.isNotEmpty() || run.busy) {
                ChTextButton(
                    text = if (run.busy) {
                        "执行中 " + (run.progress?.done ?: 0) + "/" + (run.progress?.total ?: 0)
                    } else if (state.provider == "buddy") "一键领取" else "一键完成",
                    tone = ChTone.ACCENT,
                    enabled = !run.busy,
                    bold = true,
                    onClick = { run.start(row.eligibleAccounts) },
                )
            }
        }
        if (expanded) {
            state.accounts.forEach { account ->
                val snap = state.snapshots[account.uid]
                val task = snap?.tasks?.firstOrNull { it.key == row.key }
                if (snap?.error?.isNotEmpty() == true) {
                    ChText(
                        text = account.nickname.ifEmpty { account.uid } + "：" + snap.error,
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.bad,
                        maxLines = 3,
                    )
                } else if (task != null) {
                    ChText(
                        text = account.nickname.ifEmpty { account.uid } + "：" + task.stateLabel,
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                    )
                }
            }
            AutomationRunDetails(run, state.accounts)
        }
    }
}

/** 一个渠道的主任务卡，内部按稳定任务 key 分行。 */
@Composable
private fun AggregateTaskCard(state: AutomationPageState) {
    val failedCount = state.snapshots.values.count { it.error.isNotEmpty() }
    // 任务行数量不可控，卡片高度会远超背景采样纹理，关闭采样避免整卡绘制成黑块
    ChCard(sampleBackdrop = false) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                ChText(text = "渠道任务", weight = FontWeight.SemiBold)
                ChText(
                    text = "已查询 " + state.snapshots.size + "/" + state.accounts.size +
                        " 个账号" + if (failedCount > 0) " · 失败 $failedCount" else "",
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                )
                if (state.loading) {
                    ChText(
                        text = "后台小批查询中，任务随结果逐步显示",
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                    )
                }
            }
            ChTextButton(
                text = "刷新",
                enabled = !state.loading,
                onClick = { state.reload(force = true) },
            )
        }
        val rows = state.rows
        if (rows.isEmpty() && !state.loading) {
            Spacer(Modifier.height(WbTheme.dimens.sm))
            ChText(
                text = "没有可显示的任务；可点上方刷新重试",
                color = WbTheme.colors.textSecondary,
            )
        }
        rows.forEach { row ->
            ChDivider(Modifier.padding(vertical = WbTheme.dimens.sm))
            AggregateTaskRowView(state, row)
        }
    }
}

/** 执行一个账号的批量抽奖，剩余次数与奖品全部使用渠道返回值。 */
private suspend fun executeDumateLottery(
    state: AutomationPageState,
    account: Account,
): TaskOutcome {
    val ch = ChannelRegistry.byId("dumate") as? DumateChannel
        ?: return TaskOutcome.Failed("渠道不可用")
    val batch = ch.drawLotteryAll(account)
    state.updateDumateRemaining(account.uid, batch.remaining)
    val prizes = batch.won.joinToString("、") { prize ->
        prize.prizeName + if (prize.prizeValue >= 0) "×" + prize.prizeValue else ""
    }
    val summary = buildString {
        append("抽中 ")
        append(batch.won.size)
        append(" 次")
        if (prizes.isNotEmpty()) append("：").append(prizes)
        append(" · 剩余 ")
        if (batch.remaining >= 0) append(batch.remaining) else append("未知")
        if (batch.message.isNotEmpty()) append(" · ").append(batch.message)
    }
    return when {
        batch.remaining < 0 -> TaskOutcome.Failed(summary)
        batch.remaining > 0 && batch.message.isNotEmpty() -> TaskOutcome.Failed(summary)
        batch.won.isNotEmpty() -> TaskOutcome.Success(summary)
        batch.remaining == 0 -> TaskOutcome.AlreadyDone(summary)
        else -> TaskOutcome.Failed(summary)
    }
}

/** Dumate 成长计划抽奖聚合卡。 */
@Composable
private fun DumateLotteryControls(state: AutomationPageState) {
    val queried = state.accounts.mapNotNull { account ->
        state.snapshots[account.uid]?.let { account to it }
    }
    val remainingRows = queried.map { (account, snapshot) ->
        account to ((snapshot.extra as? DumateAccountData)?.drawRemaining ?: -1)
    }
    val drawable = remainingRows.filter { it.second > 0 }
    val failed = remainingRows.filter { it.second < 0 }
    val totalRemaining = drawable.sumOf { it.second }
    val run = rememberAutomationTaskRun(
        "dumate", "lottery.all", state.accounts, allowSavedRetry = true,
        onRunFinished = { state.onRunFinished("", it) },
    ) { account -> executeDumateLottery(state, account) }
    var expanded by remember { mutableStateOf(false) }
    ChCard(sampleBackdrop = false) {
        ChText(text = "成长计划抽奖", weight = FontWeight.SemiBold)
        ChText(
            text = "可抽账号 " + drawable.size + " · 剩余次数合计 " + totalRemaining +
                if (run.progress != null) {
                    (if (run.busy) " · 抽取账号 " else " · 本批账号 ") +
                        run.progress!!.done + "/" + run.progress!!.total
                } else "",
            style = WbTheme.type.caption,
            color = if (drawable.isNotEmpty()) WbTheme.colors.accent
            else WbTheme.colors.textSecondary,
            maxLines = 2,
        )
        if (failed.isNotEmpty()) {
            ChText(
                text = "次数查询失败 " + failed.size + " 个：" +
                    failed.joinToString("、") { (account, _) ->
                        account.nickname.ifEmpty { account.uid }
                    },
                style = WbTheme.type.caption,
                color = WbTheme.colors.warn,
                maxLines = 3,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm)) {
            ChTextButton(
                text = if (expanded) "收起明细" else "账号明细",
                onClick = { expanded = !expanded },
            )
            if (drawable.isNotEmpty() || run.busy) {
                ChTextButton(
                    text = if (run.busy) "抽取中" else "一键抽取",
                    tone = ChTone.ACCENT,
                    enabled = !run.busy,
                    bold = true,
                    onClick = { run.start(drawable.map { it.first }) },
                )
            }
        }
        if (expanded) {
            remainingRows.forEach { (account, remaining) ->
                ChText(
                    text = account.nickname.ifEmpty { account.uid } + "：" +
                        if (remaining >= 0) "剩余 $remaining 次" else "次数查询失败",
                    style = WbTheme.type.caption,
                    color = if (remaining < 0) WbTheme.colors.warn else WbTheme.colors.textSecondary,
                )
            }
            AutomationRunDetails(run, state.accounts)
        }
    }
}

/** 单号操作专用账号选择，不作为页面任务列表。 */
@Composable
private fun AccountDropdown(
    accounts: List<Account>,
    selectedUid: String?,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = accounts.firstOrNull { it.uid == selectedUid } ?: accounts.firstOrNull()
    val selectedName = selected?.let { account ->
        account.nickname.ifEmpty { account.uid }
    } ?: "未选择"
    Box {
        ChTextButton(
            text = "账号：$selectedName",
            onClick = { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            accounts.forEach { account ->
                DropdownMenuItem(
                    text = { ChText(account.nickname.ifEmpty { account.uid }) },
                    onClick = {
                        onSelect(account.uid)
                        expanded = false
                    },
                )
            }
        }
    }
}

/** Buddy 目的地出发保留单号控制。 */
@Composable
private fun BuddyDestinationControls(state: AutomationPageState) {
    var selectedUid by remember { mutableStateOf(state.accounts.firstOrNull()?.uid) }
    val account = state.accounts.firstOrNull { it.uid == selectedUid } ?: state.accounts.firstOrNull()
        ?: return
    val data = state.snapshots[account.uid]?.extra as? BuddyAccountData
    ChCard {
        ChText(text = "旅行目的地", weight = FontWeight.SemiBold)
        AccountDropdown(state.accounts, account.uid) { selectedUid = it }
        val travel = data?.status
        val canDepart = travel?.state == "idle" && !travel.dailyLimitReached
        if (travel != null && travel.state != "idle") {
            ChText(
                text = when {
                    travel.arrived -> "已到达，请先领取奖励"
                    travel.state == "traveling" -> "正在前往 " + travel.locationName +
                        " · 剩余 " + (travel.remainingSeconds / 3600) + "小时" +
                        ((travel.remainingSeconds % 3600) / 60) + "分"
                    else -> "当前不能重复出发"
                },
                style = WbTheme.type.caption,
                color = WbTheme.colors.textSecondary,
            )
        }
        if (data == null) {
            ChText(
                text = "目的地尚未读取",
                style = WbTheme.type.caption,
                color = WbTheme.colors.textSecondary,
            )
        } else {
            // 一键出发：所有空闲账号自动选第一个目的地出发，旅行中/已到达的跳过
            val idleAccounts = state.accounts.filter { acc ->
                val st = (state.snapshots[acc.uid]?.extra as? BuddyAccountData)?.status
                st != null && st.state == "idle" && !st.dailyLimitReached
            }
            val firstLocation = data.locations.firstOrNull()
            val allRun = rememberAutomationTaskRun(
                "buddy", "travel.depart.all", state.accounts,
                onRunFinished = { state.onRunFinished("", it) },
            ) { a ->
                val ch = ChannelRegistry.byId("buddy") as? WorkBuddyChannel
                when {
                    ch == null -> TaskOutcome.Failed("渠道不可用")
                    else -> {
                        val st = ch.travelStatus(a)
                        val target = ch.travelLocations(a).orEmpty().firstOrNull() ?: firstLocation
                        when {
                            st == null -> TaskOutcome.Failed(
                                ch.lastTravelError.ifEmpty { "旅行状态查询失败" })
                            st.state != "idle" || st.dailyLimitReached -> TaskOutcome.AlreadyDone(
                                if (st.arrived) "已到达，无需出发" else "已在旅行中")
                            target == null -> TaskOutcome.Failed("没有可用目的地")
                            else -> {
                                val result = ch.travelDepart(a, target.id)
                                if (result != null) TaskOutcome.Success("已出发前往 " + target.name)
                                else TaskOutcome.Failed(ch.lastTravelError.ifEmpty { "出发失败" })
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm)) {
                ChTextButton(
                    text = if (allRun.busy) {
                        "出发中 " + (allRun.progress?.done ?: 0) + "/" + (allRun.progress?.total ?: 0)
                    } else "一键出发 " + idleAccounts.size + " 个账号",
                    tone = ChTone.ACCENT,
                    bold = true,
                    enabled = idleAccounts.isNotEmpty() && !allRun.busy,
                    onClick = { allRun.start(idleAccounts) },
                )
            }
            if (allRun.runId != null) AutomationRunDetails(allRun, idleAccounts)
            data.locations.forEach { location ->
                val run = rememberAutomationTaskRun(
                    "buddy", "travel.depart." + location.id, state.accounts,
                    onRunFinished = { state.onRunFinished("", it) },
                ) { a ->
                    val ch = ChannelRegistry.byId("buddy") as? WorkBuddyChannel
                    val result = ch?.travelDepart(a, location.id)
                    if (result != null) TaskOutcome.Success("已出发前往 " + location.name)
                    else TaskOutcome.Failed(ch?.lastTravelError.orEmpty().ifEmpty { "出发失败" })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        ChText(text = location.name, weight = FontWeight.Medium)
                        ChText(
                            text = location.hoursMax.toString() + " 小时 · 最高 " +
                                location.rewardMax + " 积分",
                            style = WbTheme.type.caption,
                            color = WbTheme.colors.textSecondary,
                        )
                    }
                    ChTextButton(
                        text = "出发",
                        enabled = canDepart && !run.busy,
                        onClick = { run.start(listOf(account)) },
                    )
                }
                if (run.runId != null) AutomationRunDetails(run, listOf(account))
            }
        }
    }
}

/** 顺序完成一个 Loomy 账号的新手任务及可选邀请绑定。 */
private suspend fun executeLoomyAccountBatch(
    state: AutomationPageState,
    account: Account,
    inviteCode: String,
): TaskOutcome {
    val ch = ChannelRegistry.byId("loomy") as? LoomyChannel
        ?: return TaskOutcome.Failed("渠道不可用")
    var completed = 0
    var already = 0
    var changed = false
    val failures = mutableListOf<String>()
    val taskState = try {
        ch.fetchTasks(account)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        failures.add("新手任务查询：" + (e.message ?: "执行异常"))
        null
    }
    if (taskState == null) {
        if (failures.isEmpty()) failures.add("新手任务查询：" + ch.lastTaskError)
    } else {
        for ((key, entry) in taskState.done) {
            if (entry.second) continue
            val result = try {
                ch.completeTask(account, key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures.add(entry.first + "：" + (e.message ?: "执行异常"))
                continue
            }
            when (result) {
                is com.ribbon.gateway.channel.CheckinResult.Claimed -> {
                    completed++
                    changed = true
                }
                is com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed -> already++
                is com.ribbon.gateway.channel.CheckinResult.NotEligible ->
                    failures.add(entry.first + "：" + result.reason)
                is com.ribbon.gateway.channel.CheckinResult.Failed ->
                    failures.add(entry.first + "：" + result.message)
                null -> failures.add(entry.first + "：渠道未返回结果")
            }
        }
    }

    val extra = state.snapshots[account.uid]?.extra as? LoomyAccountData
    val activation = extra?.activation
    val bound = activation?.optBoolean("activated", false) == true ||
        activation?.optString("appliedInvitationCode").orEmpty().isNotEmpty()
    val inviteSummary = when {
        inviteCode.isBlank() -> "跳过"
        bound -> "已绑定，跳过"
        else -> try {
            val result = ch.activateWithCode(account, inviteCode)
            when {
                result.alreadyActivated -> result.message
                result.ok -> {
                    changed = true
                    result.message.ifEmpty { "绑定成功" }
                }
                else -> {
                    failures.add("邀请绑定：" + result.message)
                    result.message
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures.add("邀请绑定：" + (e.message ?: "执行异常"))
            "失败"
        }
    }

    val summary = "任务：完成 " + completed +
        (if (already > 0) "，此前已完成 $already" else "") +
        " · 邀请：" + inviteSummary +
        if (failures.isEmpty()) "" else " · 失败：" + failures.joinToString("；")
    return when {
        failures.isNotEmpty() -> TaskOutcome.Failed(summary)
        changed -> TaskOutcome.Success(summary)
        else -> TaskOutcome.AlreadyDone(summary)
    }
}

/** Loomy 邀请与新人任务的单号控制。 */
@Composable
private fun LoomySingleAccountControls(state: AutomationPageState) {
    var selectedUid by remember { mutableStateOf(state.accounts.firstOrNull()?.uid) }
    val account = state.accounts.firstOrNull { it.uid == selectedUid } ?: state.accounts.firstOrNull()
        ?: return
    val data = state.snapshots[account.uid]?.extra as? LoomyAccountData
    var inviteInput by remember { mutableStateOf("") }
    var inviteCode by remember { mutableStateOf("") }
    val completeRun = rememberAutomationTaskRun(
        "loomy", "account.complete", state.accounts,
        onRunFinished = { state.onRunFinished("", it) },
    ) { a -> executeLoomyAccountBatch(state, a, inviteCode) }
    ChCard {
        ChText(text = "邀请与新人任务", weight = FontWeight.SemiBold)
        AccountDropdown(state.accounts, account.uid) { selectedUid = it }
        val balance = data?.balance
        ChText(
            text = if (balance != null && balance.first >= 0) {
                buildString {
                    append("可用 ${balance.first}")
                    if (balance.second >= 0) append(" · 永久 ${balance.second}")
                    if (balance.third >= 0) append(" · 今日 ${balance.third}")
                }
            } else "积分余额未读取",
            style = WbTheme.type.caption,
            color = WbTheme.colors.textSecondary,
            maxLines = 2,
        )
        val activation = data?.activation
        val applied = activation?.optString("appliedInvitationCode").orEmpty()
        ChText(
            text = when {
                applied.isNotEmpty() -> "已绑 $applied"
                activation?.optBoolean("activated", false) == true -> "已绑定邀请码"
                activation != null -> "未绑邀请码"
                else -> "邀请码绑定状态未读取"
            },
            style = WbTheme.type.caption,
            color = WbTheme.colors.textSecondary,
        )
        if (activation?.optBoolean("activated", false) != true && applied.isEmpty()) {
            Spacer(Modifier.height(WbTheme.dimens.sm))
            ChTextField(
                value = inviteInput,
                onValueChange = { inviteInput = it.uppercase() },
                hint = "6 位邀请码（可留空，仅完成新人任务）",
            )
        }
        ChTextButton(
            text = if (completeRun.busy) {
                "执行中 " + (completeRun.progress?.done ?: 0) + "/" +
                    (completeRun.progress?.total ?: 0) + " 账号"
            } else "一键完成当前账号",
            tone = ChTone.ACCENT,
            enabled = !completeRun.busy,
            bold = true,
            onClick = {
                inviteCode = inviteInput.trim().uppercase()
                completeRun.start(listOf(account))
            },
        )
        data?.invites.orEmpty().forEach { invite ->
            ChText(
                text = "我的邀请码 ${invite.first} · ${invite.second}/${invite.third}",
                style = WbTheme.type.micro,
                color = WbTheme.colors.textSecondary,
            )
        }
        if (completeRun.runId != null || completeRun.results[account.uid] != null) {
            AutomationRunDetails(completeRun, listOf(account))
        }
    }
}

@Composable
fun AutomationPage(
    channelId: String,
    accounts: List<Account>,
    onBack: () -> Unit,
) {
    val state = rememberAutomationPageState(channelId, accounts)
    Column(Modifier.fillMaxSize()) {
        DetailHeader(
            title = when (channelId) {
                "buddy" -> "活动任务"
                "dumate" -> "成长计划"
                "loomy" -> "积分与邀请"
                "autoclaw-cn" -> "一次性任务"
                "raccoon" -> "登录任务"
                "xfyun" -> "一次性奖励"
                else -> "活动任务"
            },
            subtitle = "",
            onBack = onBack,
            showImportExport = false,
        )
        if (accounts.isEmpty()) {
            EmptyBlock("该渠道没有账号，请先登录")
            return
        }
        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        com.ribbon.gateway.ui.core.WbGlassScrollEffects(scrolling = listState.isScrollInProgress) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = WbTheme.dimens.md,
                top = WbTheme.dimens.md,
                end = WbTheme.dimens.md,
                bottom = WbTheme.dimens.navFloatSpace,
            ),
            verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
        ) {
            item { AggregateTaskCard(state) }
            if (channelId == "dumate") {
                item { DumateLotteryControls(state) }
            }
            if (channelId == "buddy") {
                item { BuddyDestinationControls(state) }
            }
            if (channelId == "loomy") {
                item { LoomySingleAccountControls(state) }
            }
        }
        }
    }
}

/** Raccoon 非领取任务展示上游状态，不把未领取写成可领取。 */
private fun raccoonTaskState(task: RaccoonChannel.LoginTask): String = when {
    task.claimed -> "已领取"
    task.claimable -> "已达成，可领取"
    task.status.equals("in_progress", ignoreCase = true) -> "进行中"
    task.status.equals("pending", ignoreCase = true) -> "待完成"
    task.status.isBlank() || task.status.equals("unknown", ignoreCase = true) -> "状态未知"
    else -> "当前进度：" + task.status
}

/** Raccoon 任务 key 转中文名。 */
private fun taskTitle(key: String): String = when (key) {
    "register_pack" -> "注册奖励"
    "desktop_login" -> "桌面端登录"
    "mobile_login" -> "移动端登录"
    "active_7d" -> "连续活跃 7 天"
    "first_payment" -> "首次付费"
    else -> key
}
