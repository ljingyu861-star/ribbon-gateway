package com.ribbon.gateway.data

import android.content.Context
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import org.json.JSONArray
import org.json.JSONObject

/** 单个账号在一次任务批次中的持久状态。 */
enum class TaskStatus {
    waiting,
    running,
    success,
    alreadyDone,
    failed,
    rateLimited,
    invalid,
    interrupted,
    cancelled;

    val terminal: Boolean get() = this != waiting && this != running
}

/** 账号任务结果；provider + uid + kind 唯一定位一个账号的同类任务。 */
data class TaskAccountResult(
    val runId: String,
    val provider: String,
    val uid: String,
    val kind: String,
    val status: TaskStatus,
    val message: String,
    val updatedAtMs: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("runId", runId)
        .put("provider", provider)
        .put("uid", uid)
        .put("kind", kind)
        .put("status", status.name)
        .put("message", message)
        .put("updatedAtMs", updatedAtMs)

    companion object {
        fun fromJson(o: JSONObject): TaskAccountResult? {
            val runId = o.optString("runId")
            val provider = o.optString("provider")
            val uid = o.optString("uid")
            val kind = o.optString("kind")
            val status = runCatching {
                TaskStatus.valueOf(o.optString("status"))
            }.getOrNull()
            if (runId.isEmpty() || provider.isEmpty() || uid.isEmpty() ||
                kind.isEmpty() || status == null
            ) return null
            return TaskAccountResult(
                runId = runId,
                provider = provider,
                uid = uid,
                kind = kind,
                status = status,
                message = o.optString("message"),
                updatedAtMs = o.optLong("updatedAtMs", 0L),
            )
        }
    }
}

/** 账号任务结果存储；与 AutoTaskPrefs 的展示日志分开。 */
object TaskStore {
    private const val FILE = "account_task_results"
    private const val KEY_RESULTS = "results"

    private val lock = Any()
    private val records = LinkedHashMap<String, TaskAccountResult>()

    @Volatile
    private var appContext: Context? = null

    /** 损坏内容未留档时阻止覆盖原偏好。 */
    @Volatile
    private var writeBlocked = false

    /** 加载结果，并把上次进程里未完成的账号标为中断。 */
    fun attach(context: Context) {
        synchronized(lock) {
            if (appContext != null) return
            appContext = context.applicationContext
            loadLocked()
            var recovered = false
            val now = TimeSource.millis()
            for ((key, old) in records.toMap()) {
                if (old.status.terminal) continue
                records[key] = old.copy(
                    status = TaskStatus.interrupted,
                    message = "进程重启，执行未完成",
                    updatedAtMs = now,
                )
                recovered = true
            }
            if (recovered) persistLocked()
        }
    }

    fun save(result: TaskAccountResult) = saveAll(listOf(result))

    fun saveAll(results: Iterable<TaskAccountResult>) {
        synchronized(lock) {
            checkAttached()
            var changed = false
            for (result in results) {
                val key = keyOf(result.provider, result.uid, result.kind)
                if (records[key] == result) continue
                records[key] = result
                changed = true
            }
            if (changed) schedulePersistLocked()
        }
    }

    fun latest(provider: String, uid: String, kind: String): TaskAccountResult? =
        synchronized(lock) {
            checkAttached()
            records[keyOf(provider, uid, kind)]
        }

    /** 每账号最后一次同类任务结果，key = uid。 */
    fun byType(provider: String, kind: String): Map<String, TaskAccountResult> =
        synchronized(lock) {
            checkAttached()
            records.values
                .filter { it.provider == provider && it.kind == kind }
                .associateBy { it.uid }
        }

    /** 指定批次里仍保留为各账号最后一次结果的条目，key = uid。 */
    fun byRun(runId: String): Map<String, TaskAccountResult> = synchronized(lock) {
        checkAttached()
        records.values.filter { it.runId == runId }.associateBy { it.uid }
    }

    private fun loadLocked() {
        val text = appContext!!.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_RESULTS, "").orEmpty()
        if (text.isEmpty()) return
        runCatching {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val item = TaskAccountResult.fromJson(arr.optJSONObject(i) ?: continue)
                    ?: continue
                records[keyOf(item.provider, item.uid, item.kind)] = item
            }
        }.onFailure {
            records.clear()
            val backup = java.io.File(
                appContext!!.filesDir,
                "$FILE.corrupt-${System.currentTimeMillis()}.json",
            )
            val backedUp = runCatching { backup.writeText(text, Charsets.UTF_8) }.isSuccess
            if (!backedUp) writeBlocked = true
            RLog.e("TaskStore", "任务结果读取失败，损坏内容留档=$backedUp: ${it.message}")
        }
    }

    /**
     * 去抖落盘：批量期间每个账号两次状态变更（running + 终态），1200 账号 ≈ 2400 次
     * 全量序列化 + 整文件重写；apply() 在页面 onStop 时还会同步等待。合并 500ms 内的
     * 多次写入。进程被杀时窗口内的最后几个状态丢失，重启标 interrupted，可接受。
     */
    private val persistTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "taskstore-persist").apply { isDaemon = true }
    }
    @Volatile private var persistPending: java.util.concurrent.ScheduledFuture<*>? = null

    /** 调用方已持锁。 */
    private fun schedulePersistLocked() {
        persistPending?.cancel(false)
        persistPending = persistTimer.schedule(
            { synchronized(lock) { persistLocked() } },
            500, java.util.concurrent.TimeUnit.MILLISECONDS,
        )
    }

    private fun persistLocked() {
        if (writeBlocked) {
            RLog.e("TaskStore", "损坏任务结果尚未留档，本次保存已跳过")
            return
        }
        val arr = JSONArray()
        records.values.forEach { arr.put(it.toJson()) }
        appContext!!.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RESULTS, arr.toString())
            .apply()
    }

    private fun checkAttached() {
        check(appContext != null) { "TaskStore 未初始化" }
    }

    private fun keyOf(provider: String, uid: String, kind: String): String =
        JSONArray(listOf(provider, uid, kind)).toString()
}
