package com.ribbon.gateway.core

import android.content.Context
import com.ribbon.gateway.data.TaskAccountResult
import com.ribbon.gateway.data.TaskStatus
import com.ribbon.gateway.data.TaskStore
import com.ribbon.gateway.store.Account
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** 渠道任务动作的结果；已领取与本次新成功分开。 */
sealed interface TaskOutcome {
    data class Success(val message: String = "已完成") : TaskOutcome
    data class AlreadyDone(val message: String = "已完成，本次未重复领取") : TaskOutcome
    data class Failed(val message: String) : TaskOutcome
    data class RateLimited(val message: String = "请求过于频繁，请稍后重试") : TaskOutcome
    data class Invalid(val message: String = "凭据已失效，请重新登录") : TaskOutcome
}

/** 现有领取结果转任务结果；失败原因原样保留，null 明确为失败。 */
fun checkinTaskOutcome(result: com.ribbon.gateway.channel.CheckinResult?): TaskOutcome =
    when (result) {
        is com.ribbon.gateway.channel.CheckinResult.Claimed -> TaskOutcome.Success(
            if (result.credit > 0.0) {
                "本次获得 " + result.credit.toString().removeSuffix(".0") + " " +
                    result.unit.ifEmpty { "积分" }
            } else "已完成",
        )
        is com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed -> TaskOutcome.AlreadyDone()
        is com.ribbon.gateway.channel.CheckinResult.NotEligible -> TaskOutcome.Failed(result.reason)
        is com.ribbon.gateway.channel.CheckinResult.Failed -> TaskOutcome.Failed(result.message)
        null -> TaskOutcome.Failed("渠道未返回执行结果")
    }

/** 一个批次的进度；perAccount 以 uid 为 key，只含本渠道账号。 */
data class TaskProgress(
    val runId: String,
    val provider: String,
    val kind: String,
    val done: Int,
    val total: Int,
    val active: Boolean,
    val perAccount: Map<String, TaskAccountResult>,
)

/** 多账号任务执行器；所有动作运行在同一个 appScope 上。 */
object TaskRunner {
    private val lock = Any()
    private val runs = LinkedHashMap<String, Run>()
    private val activeTypes = HashMap<String, String>()
    private val listeners = HashMap<String, MutableSet<(TaskProgress) -> Unit>>()
    // 与 CONCURRENCY_PER_PROVIDER 对齐：许可比并发少时，多出的协程只是空等
    private val crossChannelPermits = Semaphore(CONCURRENCY_PER_PROVIDER)

    /** 单账号动作的硬超时：到点放弃等待，批次继续跑下一个号。 */
    const val ACCOUNT_TIMEOUT_MS = 60_000L

    /**
     * 单渠道批量任务的并发路数（对所有渠道生效）。
     *
     * 原先同渠道完全串行：单号请求约 373ms + 间隔 300ms，
     * 号多的渠道（如 TRAE 175 个）一次刷新要 2 分钟，慢账号每个再等满
     * 60 秒单号超时。现在约 1/CONCURRENCY_PER_PROVIDER 的时间。
     *
     * 调大前注意上游风控：间隔保护仍在，每一路各自按 gapMs 排队。
     */
    const val CONCURRENCY_PER_PROVIDER = 4

    /**
     * 单账号动作跑在独立作用域里：批次超时或被取消时，
     * 卡在网络里的孤儿请求自行收口，不占住批次。
     *
     * 协程取消对阻塞 execute 无效，孤儿请求的硬上限只能靠 OkHttp 的 callTimeout。
     * action 是不接 client 的 suspend lambda，内部各渠道实现直接用 Http.client，
     * 所以这里的上限就是 Http.client 的 callTimeout（见 net/Http.kt）。
     */
    private val actionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var scope: CoroutineScope? = null

    private class Run(
        val id: String,
        val provider: String,
        val kind: String,
        val accounts: List<Account>,
        val action: suspend (Account) -> TaskOutcome,
    ) {
        val states = LinkedHashMap<String, TaskAccountResult>()

        @Volatile
        var active: Boolean = true

        @Volatile
        var cancelled: Boolean = false

        var job: Job? = null
    }

    /**
     * 对 [accounts] 中该渠道的全部账号启动一个批次。
     * 同渠道同 kind 已有活跃批次时返回其 runId，不重复调用动作。
     */
    fun start(
        context: Context,
        provider: String,
        kind: String,
        accounts: List<Account>,
        action: suspend (Account) -> TaskOutcome,
    ): String {
        require(provider.isNotBlank()) { "provider 为空" }
        require(kind.isNotBlank()) { "kind 为空" }
        val selected = accounts.filter { it.provider == provider }.distinctBy { it.uid }
        require(selected.isNotEmpty()) { "没有该渠道账号" }
        attach(context)
        val run: Run
        synchronized(lock) {
            activeTypes[typeKey(provider, kind)]?.let { return it }
            val id = UUID.randomUUID().toString()
            run = Run(id, provider, kind, selected, action)
            val now = TimeSource.millis()
            for (account in selected) {
                run.states[account.uid] = TaskAccountResult(
                    runId = id,
                    provider = provider,
                    uid = account.uid,
                    kind = kind,
                    status = TaskStatus.waiting,
                    message = "等待执行",
                    updatedAtMs = now,
                )
            }
            runs.values.removeAll {
                !it.active && it.provider == provider && it.kind == kind && it.id != id
            }
            runs[id] = run
            activeTypes[typeKey(provider, kind)] = id
            TaskStore.saveAll(run.states.values)
            run.job = requireScope().launch { execute(run) }
        }
        emit(run)
        return run.id
    }

    /** 取消批次；等待中的账号标取消，进行中的动作收到协程取消。 */
    fun cancel(runId: String) {
        val job = synchronized(lock) {
            val run = runs[runId] ?: return
            run.cancelled = true
            run.job
        }
        job?.cancel()
    }

    /** 重试一个已保留批次里可重试的账号；没有可重试账号返回 null。 */
    fun retry(runId: String): String? {
        val ctx = appContext ?: return null
        val run = synchronized(lock) { runs[runId] } ?: return null
        if (run.active) return run.id
        val retryable = synchronized(lock) {
            run.accounts.filter { account ->
                run.states[account.uid]?.status in RETRYABLE
            }
        }
        if (retryable.isEmpty()) return null
        return start(ctx, run.provider, run.kind, retryable, run.action)
    }

    /** 从持久化结果选择可重试账号并新建批次；进程重启后也可用。 */
    fun retrySaved(
        context: Context,
        provider: String,
        kind: String,
        accounts: List<Account>,
        action: suspend (Account) -> TaskOutcome,
    ): String? {
        attach(context)
        val saved = TaskStore.byType(provider, kind)
        val retryable = accounts.filter { account ->
            account.provider == provider && saved[account.uid]?.status in RETRYABLE
        }.distinctBy { it.uid }
        if (retryable.isEmpty()) return null
        return start(context, provider, kind, retryable, action)
    }

    /** 订阅批次进度并立即收到当前快照；返回退订函数。回调不做线程切换。 */
    fun observe(
        context: Context,
        runId: String,
        onProgress: (TaskProgress) -> Unit,
    ): () -> Unit {
        attach(context)
        synchronized(lock) {
            listeners.getOrPut(runId) { mutableSetOf() }.add(onProgress)
            val current = progressLocked(runId)
            if (current != null) runCatching { onProgress(current) }
        }
        return {
            synchronized(lock) {
                listeners[runId]?.remove(onProgress)
                if (listeners[runId]?.isEmpty() == true) listeners.remove(runId)
            }
        }
    }

    /** 该渠道同类任务当前活跃批次；没有则返回 null。 */
    fun activeRun(context: Context, provider: String, kind: String): TaskProgress? {
        attach(context)
        return synchronized(lock) {
            val id = activeTypes[typeKey(provider, kind)] ?: return@synchronized null
            runs[id]?.takeIf { it.active }?.let { progressOf(it) }
        }
    }

    /** 当前或已结束批次快照。 */
    fun progress(context: Context, runId: String): TaskProgress? {
        attach(context)
        return synchronized(lock) { progressLocked(runId) }
    }

    /** 订阅某渠道某类任务当前活跃批次；没有活跃批次时返回空退订函数。 */
    fun observeType(
        context: Context,
        provider: String,
        kind: String,
        onProgress: (TaskProgress) -> Unit,
    ): () -> Unit {
        attach(context)
        val runId = synchronized(lock) { activeTypes[typeKey(provider, kind)] } ?: return { }
        return observe(context, runId, onProgress)
    }

    /** 当前所有活跃批次（页面重进时恢复进度用）。 */
    fun activeRuns(context: Context): List<TaskProgress> {
        attach(context)
        return synchronized(lock) {
            activeTypes.values.mapNotNull { id ->
                runs[id]?.takeIf { it.active }?.let { progressOf(it) }
            }
        }
    }

    /** 重启后读取每账号最后一次同类任务结果。 */
    fun savedResults(
        context: Context,
        provider: String,
        kind: String,
    ): Map<String, TaskAccountResult> {
        attach(context)
        return TaskStore.byType(provider, kind)
    }

    private fun attach(context: Context) {
        if (scope != null) return
        synchronized(lock) {
            if (scope != null) return
            val app = context.applicationContext as? com.ribbon.gateway.RibbonApp
                ?: error("RibbonApp 未初始化")
            appContext = app
            TaskStore.attach(app)
            scope = app.appScope
        }
    }

    private fun requireScope(): CoroutineScope = scope ?: error("TaskRunner 未初始化")

    private suspend fun execute(run: Run) {
        try {
            // 平铺并发：全部账号一次性 launch，用 Semaphore 限同时跑的数量。
            //
            // 原先 chunked(4) + 块内 awaitAll：下一块要等本块最慢的那个号
            // （最坏 60s 单号超时），快的号跑完后路是空着的。改成 Semaphore 后
            // 任一路空出来立刻补下一个号，慢号只拖自己那一路。
            //
            // 间隔保护没有丢：每一路仍各自过 BatchThrottle 的闸门，
            // 同一路内按 gapMs 排队；跨渠道总并发仍受 crossChannelPermits 限制。
            BatchThrottle.beginBatch(run.provider, CONCURRENCY_PER_PROVIDER)
            val providerPermits = Semaphore(CONCURRENCY_PER_PROVIDER)
            coroutineScope {
                for (account in run.accounts) {
                    if (run.cancelled) break
                    launch(Dispatchers.IO) {
                        providerPermits.withPermit {
                            if (run.cancelled) {
                                // 还没领到许可就被取消：按取消记账，不进 runOne
                                transition(run, account.uid, TaskStatus.cancelled, "已取消")
                            } else {
                                runOne(run, account)
                            }
                        }
                    }
                }
            }
        } finally {
            BatchThrottle.endBatch(run.provider)
            synchronized(lock) {
                run.active = false
                val left = run.states.values.filter { !it.status.terminal }.map {
                    it.copy(
                        status = if (run.cancelled) TaskStatus.cancelled else TaskStatus.interrupted,
                        message = if (run.cancelled) "已取消" else "执行中断",
                        updatedAtMs = TimeSource.millis(),
                    )
                }
                for (item in left) run.states[item.uid] = item
                if (left.isNotEmpty()) TaskStore.saveAll(left)
                if (activeTypes[typeKey(run.provider, run.kind)] == run.id) {
                    activeTypes.remove(typeKey(run.provider, run.kind))
                }
            }
            emit(run)
        }
    }

    /** 单账号一轮：状态置执行中 → 跑动作 → 回写结果。可并发调用。 */
    private suspend fun runOne(run: Run, account: Account) {
        transition(run, account.uid, TaskStatus.running, "执行中")
        val result = try {
            crossChannelPermits.withPermit {
                if (run.cancelled) {
                    TaskStatus.cancelled to "已取消"
                } else {
                    val awaited = awaitAction(run, account)
                    if (awaited == null) {
                        // 超时：不阻塞整批，记失败后继续下一个号
                        TaskStatus.failed to
                            "单号超时（" + (ACCOUNT_TIMEOUT_MS / 1000) + " 秒），已跳过"
                    } else {
                        val outcome = awaited.getOrElse { throw it }
                        outcomeOf(outcome)
                    }
                }
            }
        } catch (e: CancellationException) {
            TaskStatus.cancelled to "已取消"
        } catch (e: com.ribbon.gateway.channel.RefreshFailure.TokenExpired) {
            TaskStatus.invalid to realMessage(e, "凭据已失效，请重新登录")
        } catch (e: IOException) {
            TaskStatus.failed to realMessage(e, "网络错误")
        } catch (e: BatchThrottle.GateBusy) {
            // 上一个号的孤儿请求还占着闸门：这个号没发请求，不是它的失败
            TaskStatus.failed to "渠道闸门被上一个请求占用，本轮跳过"
        } catch (e: Throwable) {
            RLog.e("TaskRunner", "${run.provider}/${run.kind} 账号任务失败", e)
            TaskStatus.failed to realMessage(e, e.javaClass.simpleName)
        }
        transition(run, account.uid, result.first, result.second)
    }

    /**
     * 执行单账号动作：先过共用节流器（最小间隔），再套单号硬超时。
     * 返回 null = 超时；动作异常原样带回给 [runOne] 的分类逻辑。
     */
    private suspend fun awaitAction(run: Run, account: Account): Result<TaskOutcome>? {
        val deferred = CompletableDeferred<Result<TaskOutcome>>()
        val job = actionScope.launch {
            deferred.complete(
                runCatching { BatchThrottle.run(run.provider) { run.action(account) } }
            )
        }
        val awaited = try {
            withTimeoutOrNull(ACCOUNT_TIMEOUT_MS) { deferred.await() }
        } catch (t: Throwable) {
            job.cancel()
            throw t
        }
        if (awaited == null) {
            job.cancel()
            RLog.w(
                "TaskRunner",
                "${run.provider}/${run.kind} 单号动作超时 ${ACCOUNT_TIMEOUT_MS}ms，已跳过等待",
            )
        }
        return awaited
    }

    private fun outcomeOf(outcome: TaskOutcome): Pair<TaskStatus, String> = when (outcome) {
        is TaskOutcome.Success -> TaskStatus.success to outcome.message.ifEmpty { "已完成" }
        is TaskOutcome.AlreadyDone -> TaskStatus.alreadyDone to outcome.message
        is TaskOutcome.Failed -> TaskStatus.failed to outcome.message.ifEmpty { "渠道未返回失败原因" }
        is TaskOutcome.RateLimited -> TaskStatus.rateLimited to outcome.message
        is TaskOutcome.Invalid -> TaskStatus.invalid to outcome.message
    }

    private fun transition(run: Run, uid: String, status: TaskStatus, message: String) {
        val result = synchronized(lock) {
            val result = TaskAccountResult(
                runId = run.id,
                provider = run.provider,
                uid = uid,
                kind = run.kind,
                status = status,
                message = message,
                updatedAtMs = TimeSource.millis(),
            )
            run.states[uid] = result
            result
        }
        TaskStore.save(result)
        emit(run)
    }

    private fun emit(run: Run) {
        // 先在锁内取监听器快照，锁外回调：监听器里若再调 observe/progress 等需要
        // 同一把锁的方法，持锁回调会自死锁。
        val progress: TaskProgress
        val targets: List<(TaskProgress) -> Unit>
        synchronized(lock) {
            progress = progressOf(run)
            targets = listeners[run.id]?.toList().orEmpty()
        }
        for (target in targets) {
            runCatching { target(progress) }.onFailure {
                RLog.w("TaskRunner", "任务进度回调失败: ${it.message}")
            }
        }
    }

    private fun progressLocked(runId: String): TaskProgress? {
        runs[runId]?.let { return progressOf(it) }
        val saved = TaskStore.byRun(runId)
        if (saved.isEmpty()) return null
        val first = saved.values.first()
        return TaskProgress(
            runId = runId,
            provider = first.provider,
            kind = first.kind,
            done = saved.values.count { it.status.terminal },
            total = saved.size,
            active = false,
            perAccount = saved,
        )
    }

    private fun progressOf(run: Run): TaskProgress {
        val states = run.states.toMap()
        return TaskProgress(
            runId = run.id,
            provider = run.provider,
            kind = run.kind,
            done = states.values.count { it.status.terminal },
            total = states.size,
            active = run.active,
            perAccount = states,
        )
    }

    private fun typeKey(provider: String, kind: String): String = "$provider/$kind"

    private fun realMessage(e: Throwable, fallback: String): String =
        e.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallback

    private val RETRYABLE = setOf(
        TaskStatus.failed,
        TaskStatus.rateLimited,
        TaskStatus.interrupted,
        TaskStatus.cancelled,
    )
}
