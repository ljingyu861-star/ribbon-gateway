package com.ribbon.gateway.server

import com.ribbon.gateway.core.TimeSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 网关运行时状态容器：启停状态、请求统计、在途请求、日志。
 * [GatewayServer] 在启停和请求完成时更新，UI 只读。
 */
class GatewayRuntime {

    /** 网关是否在运行。 */
    @Volatile var isRunning: Boolean = false
        private set

    /** 正在启动中（还没开始监听）。 */
    @Volatile var isStarting: Boolean = false
        private set

    /** 正在停止中。 */
    @Volatile var isStopping: Boolean = false
        private set

    /** 实际监听的端口。0 = 未启动。 */
    @Volatile var port: Int = 0
        private set

    /** 启动时间。0 = 未启动。 */
    @Volatile var startedAt: Long = 0L
        private set

    /** 最后一次错误信息。空 = 无错误。 */
    @Volatile var lastError: String = ""
        private set

    // ── 请求统计（原子计数，多线程并发写入） ─────────────────────────

    private val totalRequestsCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val successRequestsCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val failedRequestsCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val totalTokensCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val inTokensCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val outTokensCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val cachedTokensCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val todayTokensCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val todayRequestsCounter = java.util.concurrent.atomic.AtomicInteger(0)

    /** 单调请求号分配器，供 RequestRecord.requestId。 */
    private val requestSeq = java.util.concurrent.atomic.AtomicLong(0L)

    val totalRequests: Int get() = totalRequestsCounter.get()
    /** 成功请求累计（进程生命周期内，不受记录窗口上限影响）。 */
    val successRequests: Int get() = successRequestsCounter.get()
    /** 失败请求累计（含中止/本地未完成，与 totalRequests - successRequests 一致）。 */
    val failedRequests: Int get() = failedRequestsCounter.get()
    val totalTokens: Long get() = totalTokensCounter.get()
    val inTokens: Long get() = inTokensCounter.get()
    val outTokens: Long get() = outTokensCounter.get()
    val cachedTokens: Long get() = cachedTokensCounter.get()
    val todayTokens: Long get() = todayTokensCounter.get()
    val todayRequests: Int get() = todayRequestsCounter.get()

    /** 今日统计的日期键。跨天时在 [recordRequest] 里重置。 */
    @Volatile private var todayKey: String = ""

    /** 账号命中次数（安装以来累计）。key = "provider/uid"。 */
    val accountHits = ConcurrentHashMap<String, Int>()

    // ── 请求记录 ────────────────────────────────────────────────────

    /** 成功请求记录。 */
    val records = ConcurrentLinkedDeque<RequestRecord>()

    /** 失败请求记录。 */
    val failedRecords = ConcurrentLinkedDeque<RequestRecord>()

    // ── 日志 ────────────────────────────────────────────────────────

    /** 网关日志（环形，最多 [MAX_LOGS] 条）。 */
    val logs = ConcurrentLinkedDeque<String>()

    companion object {
        const val MAX_LOGS = 500

        /** 在途条目上限，防止泄漏。 */
        const val MAX_IN_FLIGHT = 200

        /** 成功条目在快照里停留多久（让用户看见「刚成功」）。 */
        const val SUCCESS_RETENTION_MS = 1_500L

        /** 失败条目停留更久，用户要能读到原因。 */
        const val FAILED_RETENTION_MS = 8_000L
    }

    // ── 在途请求 ────────────────────────────────────────────────────

    /**
     * 在途（含刚结束仍处停留期的）请求。key = 自增 id。
     *
     * LinkedHashMap + 一把锁：插入顺序即 id 顺序，超限时 O(1) 淘汰最老条目。
     * 原实现是 ConcurrentHashMap + `keys.minOrNull()`，每次驱逐都要 O(n) 扫全表，
     * 高并发下每个请求都要付这个代价；条目上限 200，锁竞争可以忽略。
     */
    private val inFlightLock = Any()
    private val inFlight = LinkedHashMap<Long, InFlight>()
    private val nextInFlightId = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * 登记一条在途请求，返回 id。
     * 调用方必须在 finally 里配对调用 [endInFlight] 标记结局。
     */
    fun beginInFlight(
        providerId: String,
        model: String,
        accountUid: String?,
        streaming: Boolean,
        requestedModel: String = "",
        groupId: String = "",
        candidateKeys: List<String> = emptyList(),
    ): Long {
        val id = nextInFlightId.incrementAndGet()
        val entry = InFlight(
            providerId = providerId,
            model = model,
            accountUid = accountUid,
            startedAtMs = TimeSource.millis(),
            streaming = streaming,
            requestedModel = requestedModel,
            groupId = groupId,
            candidateKeys = candidateKeys,
        )
        synchronized(inFlightLock) {
            inFlight[id] = entry
            while (inFlight.size > MAX_IN_FLIGHT) {
                val oldest = inFlight.keys.firstOrNull() ?: break
                inFlight.remove(oldest)
            }
        }
        return id
    }

    /** 更新在途请求的阶段（排队/已发出）。已结束的条目不再改。 */
    fun updateInFlightPhase(id: Long, phase: InFlightPhase) {
        synchronized(inFlightLock) {
            val cur = inFlight[id] ?: return
            if (cur.endedAtMs != null) return
            inFlight[id] = cur.copy(phase = phase)
        }
    }

    /** 标记请求结束。不改变开始时刻，只补结局。 */
    fun endInFlight(id: Long, outcome: InFlightOutcome, failReason: String = "") {
        synchronized(inFlightLock) {
            val cur = inFlight[id] ?: return
            inFlight[id] = cur.copy(
                endedAtMs = TimeSource.millis(),
                outcome = outcome,
                failReason = failReason,
            )
        }
    }

    /**
     * 在途快照（含停留期内的已结束条目：成功 1.5s、失败 8s）。
     * 过期条目在这里顺带清理。
     */
    fun inFlightSnapshot(): List<InFlight> = synchronized(inFlightLock) {
        val now = TimeSource.millis()
        val iter = inFlight.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next().value
            val ended = e.endedAtMs ?: continue
            val keep = if (e.outcome == InFlightOutcome.FAILED) FAILED_RETENTION_MS else SUCCESS_RETENTION_MS
            if (now - ended > keep) iter.remove()
        }
        inFlight.values.toList()
    }

    /** 仅仍在途的条目数（不含停留期内的已结束条目）。 */
    fun inFlightLiveCount(): Int = synchronized(inFlightLock) {
        inFlight.values.count { it.endedAtMs == null }
    }

    // ── 状态更新（由 GatewayServer 调用） ────────────────────────────

    fun markStarting(port: Int) {
        isStarting = true
        isStopping = false
        this.port = port
    }

    fun markRunning(port: Int) {
        isRunning = true
        isStarting = false
        isStopping = false
        this.port = port
        this.startedAt = TimeSource.millis()
    }

    fun markStopping() {
        isStopping = true
        isRunning = false
    }

    fun markStopped() {
        isRunning = false
        isStopping = false
        isStarting = false
        startedAt = 0L
        port = 0
    }

    fun recordError(msg: String) {
        lastError = msg
    }

    /** 记录一次请求完成。 */
    fun recordRequest(rec: RequestRecord) {
        // 单调请求号：列表 key 只用它，不随 GC/内容变化
        val r = if (rec.requestId == 0L) rec.copy(requestId = requestSeq.incrementAndGet()) else rec
        // 跨天重置今日计数器（双检锁，只重置一次）
        val today = dayKey()
        if (todayKey != today) {
            synchronized(this) {
                if (todayKey != today) {
                    todayKey = today
                    todayTokensCounter.set(0L)
                    todayRequestsCounter.set(0)
                }
            }
        }
        totalRequestsCounter.incrementAndGet()
        // 中止/本地未完成/熔断跳过/上游限流不是故障，不计入成功与失败
        val counted = !r.aborted && !r.localIncomplete && !r.localConfigIssue && !r.breakerSkipped && !r.rateLimited
        if (counted) {
            if (r.ok) successRequestsCounter.incrementAndGet()
            else failedRequestsCounter.incrementAndGet()
        }
        totalTokensCounter.addAndGet(r.totalTokens)
        inTokensCounter.addAndGet(r.promptTokens)
        outTokensCounter.addAndGet(r.completionTokens)
        cachedTokensCounter.addAndGet(r.cachedTokens)
        todayRequestsCounter.incrementAndGet()
        todayTokensCounter.addAndGet(r.totalTokens)
        if (r.ok) records.addFirst(r) else failedRecords.addFirst(r)
        // 限长：只保留最近 200 条
        while (records.size > 200) records.pollLast()
        while (failedRecords.size > 200) failedRecords.pollLast()
    }

    /** 账号命中计数。 */
    fun hitAccount(uid: String, provider: String) {
        accountHits.merge("$provider/$uid", 1, Int::plus)
    }

    private fun dayKey(): String {
        val cal = java.util.Calendar.getInstance()
        return "${cal.get(java.util.Calendar.YEAR)}-${cal.get(java.util.Calendar.MONTH) + 1}-${cal.get(java.util.Calendar.DAY_OF_MONTH)}"
    }

    /** 加一条日志。 */
    // ── 按「请求」统计（区别于按「尝试」）：一次请求换多个号最终成功只算一次成功 ──
    @Volatile private var reqTotal = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var reqOk = java.util.concurrent.atomic.AtomicLong(0)
    private val reqFailReasons = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    /** 请求最终收口时调用：按客户端视角记一次结果。 */
    fun noteRequestOutcome(ok: Boolean, reason: String = "") {
        reqTotal.incrementAndGet()
        if (ok) {
            reqOk.incrementAndGet()
        } else {
            val label = reason.replace(Regex("https?://\\S+"), "URL")
                .let { if (it.length > 80) it.take(80) else it }.ifEmpty { "未知" }
            // 失败文案里可能带动态数字/URL，key 数不设上限会随运行时间无限涨；
            // 超过上限后新出现的归入「其他」，保留原有计数。
            val bucket = if (reqFailReasons.containsKey(label) || reqFailReasons.size < 256) label else "其他"
            reqFailReasons.computeIfAbsent(bucket) { java.util.concurrent.atomic.AtomicLong(0) }.incrementAndGet()
        }
    }

    fun requestSummary(): Map<String, Any> {
        val t = reqTotal.get()
        val o = reqOk.get()
        return mapOf(
            "totalRequests" to t, "okRequests" to o,
            "successPct" to (if (t > 0) o * 100 / t else 0),
            "failReasons" to reqFailReasons.entries.sortedByDescending { it.value.get() }
                .take(20).map { it.key to it.value.get() },
        )
    }

    fun addLog(line: String) {
        logs.addFirst(line)
        while (logs.size > MAX_LOGS) logs.pollLast()
    }

    /** 清空日志与请求记录（成功/失败两条环形缓冲）。 */
    fun clearLogs() {
        logs.clear()
        records.clear()
        failedRecords.clear()
    }
}

/**
 * 单条请求记录。
 */
data class RequestRecord(
    val provider: String,
    val model: String,
    val ok: Boolean,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    val totalTokens: Long,
    val elapsedMs: Long,
    val atMs: Long = TimeSource.millis(),
    val error: String = "",

    /** 单调请求号，由 GatewayRuntime.recordRequest 分配；0 = 未分配。 */
    val requestId: Long = 0L,

    // ── 请求标识 ────────────────────────────────────────────────────
    /** 实际使用的账号 key（provider/uid）。 */
    val accountKey: String = "",
    /** 路由组名（group/xxx 时非空）。 */
    val groupName: String = "",

    // ── 结果分类 ────────────────────────────────────────────────────

    /** 是否客户端中止。中止的请求不计入成功率分母。 */
    val aborted: Boolean = false,

    /** 是否本地未完成（超时 / 排队没排上 / 客户端断开），不是上游故障。 */
    val localIncomplete: Boolean = false,

    /** 是否本地配置问题（不是上游故障，如没配 API Key）。 */
    val localConfigIssue: Boolean = false,

    /** 是否因熔断跳过（没发出去）。 */
    val breakerSkipped: Boolean = false,

    /** 上游限流（账号级或模型级）。可恢复，不计入失败。 */
    val rateLimited: Boolean = false,

    /** 尝试次数（故障转移重试了几轮）。 */
    val attempts: Int = 1,

    /** 推理 token 数（部分上游单独计）。 */
    val reasoningTokens: Long = 0,

    /** 是否免费额度模型（不消耗额度）。 */
    val freeQuota: Boolean = false,

    /** 请求体（仅调试模式记录，正常为空）。 */
    val requestBody: String = "",

    /** 响应体（仅调试模式记录，正常为空）。 */
    val responseBody: String = "",

    /** 是否流式响应。 */
    val streaming: Boolean = false,

    // ── 日志页详情展示用 ────────────────────────────────────────────

    /** 补充说明：成功时是状态描述，失败时是错误详情。 */
    val detail: String = "",

    /** 耗时分段（如「排队 12ms · 上游 340ms · 首字节 380ms」）。 */
    val timing: String = "",

    /** 账号标识（provider/nickname），显示用。 */
    val account: String = "",

    /** token 数是否为估算值（上游不返回 usage 时按字符数粗估）。 */
    val usageEstimated: Boolean = false,
) {
    // ── 派生读法（UI 兼容命名，getter 必须放类体内）──────────────────

    /** 是否成功（与 [ok] 同义）。 */
    val isSuccess: Boolean get() = ok

    /** 错误文本（与 [error] 同义）。 */
    val errorText: String get() = error

    /** 耗时（与 [elapsedMs] 同义）。 */
    val durationMs: Long get() = elapsedMs

    /** 请求发生的绝对时间（与 [atMs] 同义）。 */
    val time: Long get() = atMs

    /** 是否流式（与 [streaming] 同义）。 */
    val stream: Boolean get() = streaming

    /** 格式化成日志行。 */
    fun formatLog(): String {
        val status = if (ok) "OK" else "FAIL"
        return "[$status] $provider/$model tok=${totalTokens} (in=${promptTokens} out=${completionTokens} cache=${cachedTokens}) ${elapsedMs}ms"
    }
}
