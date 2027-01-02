package com.ribbon.gateway.data

import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import java.util.Calendar
import java.io.File
import org.json.JSONObject

/** 每日请求统计的存储与查询；打点由网关在请求完成时调 [record]。 */
object DailyLogStore {

    private const val FILE = "daily_stats.json"
    private var file: File? = null
    private val days = mutableMapOf<String, DayStats>()
    private val lock = Any()

    /** 落盘串行锁；与计数锁分离，磁盘 IO 不阻塞请求统计。 */
    private val ioLock = Any()

    /** 内存变更版本，用于判断异步落盘期间是否有新计数。 */
    private var changeVersion = 0L

    /** 最后成功写入的快照版本，防止旧快照覆盖新快照。 */
    @Volatile
    private var lastWrittenVersion = 0L

    private val persistScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val persistRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    private val persistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "daily-log-io").apply { isDaemon = true }
    }

    /** 落盘用的不可变快照。 */
    private data class Snapshot(
        val file: File?,
        val version: Long,
        val days: Map<String, DayStats>,
        val hours: Map<String, Map<Int, Int>>,
        val hoursOk: Map<String, Map<Int, Int>>,
        val hoursWarn: Map<String, Map<Int, Int>>,
        val hoursSeq: Map<String, Map<Int, List<Int>>>,
    )

    /** 上次落盘时间与未落盘标记，供 record 节流。 */
    private var lastSaveAtMs = 0L
    private var dirty = false

    /** 落盘节流间隔。 */
    private const val SAVE_INTERVAL_MS = 5_000L

    /** 节流窗口内最后一批计数到期后补落盘，避免突发结束后尾部丢失。 */
    private val trailingExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ribbon-dailylog-trail").apply { isDaemon = true }
    }
    private val trailingScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 失败原因桶上限：超出归入「其他」。 */
    private const val FAIL_REASON_CAP = 50

    /** 失败原因明细保留天数：与统计页/调试接口的「最近 30 天」口径对齐，更早的清。 */
    private const val FAIL_REASON_KEEP_DAYS = 30

    /** 统计主文件（daily_stats.json）占用字节数；未 attach 或不存在返回 0。 */
    fun statsBytes(): Long {
        val f = file ?: return 0L
        return runCatching { if (f.exists()) f.length() else 0L }.getOrDefault(0L)
    }

    /** 字节数转人类可读（1024 进制，一位小数；小于 1KB 显示整数 B）。 */
    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return bytes.toString() + " B"
        val units = arrayOf("KB", "MB", "GB")
        var v = bytes.toDouble() / 1024
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024
            i++
        }
        return String.format(java.util.Locale.US, "%.1f %s", v, units[i])
    }

    /**
     * 清空小时桶（日志窗口）与 30 天前的失败原因明细，保留按天汇总与最近 30 天的失败原因。
     * 先落盘成功再清内存，失败不清。
     */
    fun cleanDetail(): Boolean {
        // 当前内存数据先成功落盘，失败直接中止（内存不动）
        if (!flush()) return false
        // 小时桶只服务「今日分布」，整窗清；失败原因要留给 30 天统计用，
        // 只清今天之前、且已不在最近 30 天窗口里的那些天
        val cutoff = dayKey(TimeSource.millis() - (FAIL_REASON_KEEP_DAYS - 1) * 86_400_000L)
        synchronized(lock) {
            hourBuckets.clear()
            hourOkBuckets.clear()
            hourWarnBuckets.clear()
            hourSeqBuckets.clear()
            days.keys.toList().forEach { k ->
                if (k >= cutoff) return@forEach
                val d = days[k] ?: return@forEach
                if (d.failReasons.isEmpty()) return@forEach
                days[k] = d.copy(failReasons = emptyMap())
            }
            changeVersion++
            dirty = true
        }
        // 把清空后的状态落盘；失败时内存已清但汇总仍在，下轮写盘会补上
        return flush()
    }

    fun attach(dir: File) {
        synchronized(lock) {
            file = File(dir, FILE)
            load()
        }
    }

    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        runCatching {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            for (key in o.keys()) {
                if (key == "__hours" || key == "__hours_ok" ||
                    key == "__hours_warn" || key == "__hours_seq") continue
                days[key] = DayStats.fromJson(o.getJSONObject(key))
            }
            o.optJSONObject("__hours")?.let { hours ->
                for (day in hours.keys()) {
                    val arr = hours.optJSONArray(day) ?: continue
                    val buckets = mutableMapOf<Int, Int>()
                    for (i in 0 until minOf(24, arr.length())) {
                        buckets[i] = arr.optInt(i, 0)
                    }
                    hourBuckets[day] = buckets
                }
            }
            // 成功/警告小时桶；旧文件没有这两个键时视为全 0
            o.optJSONObject("__hours_ok")?.let { hours ->
                for (day in hours.keys()) {
                    val arr = hours.optJSONArray(day) ?: continue
                    val buckets = mutableMapOf<Int, Int>()
                    for (i in 0 until minOf(24, arr.length())) {
                        buckets[i] = arr.optInt(i, 0)
                    }
                    hourOkBuckets[day] = buckets
                }
            }
            o.optJSONObject("__hours_warn")?.let { hours ->
                for (day in hours.keys()) {
                    val arr = hours.optJSONArray(day) ?: continue
                    val buckets = mutableMapOf<Int, Int>()
                    for (i in 0 until minOf(24, arr.length())) {
                        buckets[i] = arr.optInt(i, 0)
                    }
                    hourWarnBuckets[day] = buckets
                }
            }
            // 事件序列：字符串每字符一个状态码；旧文件没有此键时视为空
            o.optJSONObject("__hours_seq")?.let { hours ->
                for (day in hours.keys()) {
                    val arr = hours.optJSONArray(day) ?: continue
                    val buckets = mutableMapOf<Int, MutableList<Int>>()
                    for (i in 0 until minOf(24, arr.length())) {
                        val s = arr.optString(i, "")
                        if (s.isEmpty()) continue
                        val list = ArrayList<Int>(s.length)
                        for (c in s) {
                            val v = c - '0'
                            if (v in 0..2) list.add(v)
                        }
                        if (list.isNotEmpty()) buckets[i] = list
                    }
                    if (buckets.isNotEmpty()) hourSeqBuckets[day] = buckets
                }
            }
        }.onFailure {
            RLog.w("DailyLog", "统计文件加载失败: ${it.message}")
        }
    }

    /** 在计数锁内取不可变快照，随后磁盘 IO 在锁外执行。 */
    /** 供调试接口读取：所有日汇总（含渠道分布与失败原因）。只读拷贝。 */
    fun snapshotDays(): List<DayStats> = synchronized(lock) { days.values.sortedByDescending { it.day } }

    private fun snapshotLocked(): Snapshot = Snapshot(
        file = file,
        version = changeVersion,
        days = LinkedHashMap(days),
        hours = hourBuckets.mapValues { LinkedHashMap(it.value) },
        hoursOk = hourOkBuckets.mapValues { LinkedHashMap(it.value) },
        hoursWarn = hourWarnBuckets.mapValues { LinkedHashMap(it.value) },
        hoursSeq = hourSeqBuckets.mapValues { e ->
            e.value.mapValues { it.value.toList() }
        },
    )

    /** 快照序列化并原子落盘；返回是否成功。旧快照被更新版本替代视为成功。 */
    private fun writeSnapshot(snap: Snapshot): Boolean {
        val f = snap.file ?: return false
        var success = false
        synchronized(ioLock) {
            // 手动 flush 可能已写入更新版本，旧快照直接丢弃（更新的已在盘上）
            if (snap.version < lastWrittenVersion) return true
            runCatching {
                val o = JSONObject()
                snap.days.forEach { (k, v) -> o.put(k, v.toJson()) }
                val hours = JSONObject()
                snap.hours.forEach { (day, buckets) ->
                    val arr = org.json.JSONArray()
                    (0 until 24).forEach { arr.put(buckets[it] ?: 0) }
                    hours.put(day, arr)
                }
                o.put("__hours", hours)
                val hoursOk = JSONObject()
                snap.hoursOk.forEach { (day, buckets) ->
                    val arr = org.json.JSONArray()
                    (0 until 24).forEach { arr.put(buckets[it] ?: 0) }
                    hoursOk.put(day, arr)
                }
                o.put("__hours_ok", hoursOk)
                val hoursWarn = JSONObject()
                snap.hoursWarn.forEach { (day, buckets) ->
                    val arr = org.json.JSONArray()
                    (0 until 24).forEach { arr.put(buckets[it] ?: 0) }
                    hoursWarn.put(day, arr)
                }
                o.put("__hours_warn", hoursWarn)
                val hoursSeq = JSONObject()
                snap.hoursSeq.forEach { (day, buckets) ->
                    val arr = org.json.JSONArray()
                    (0 until 24).forEach { h ->
                        val list = buckets[h]
                        arr.put(if (list.isNullOrEmpty()) "" else
                            buildString(list.size) { list.forEach { append('0' + it) } })
                    }
                    hoursSeq.put(day, arr)
                }
                o.put("__hours_seq", hoursSeq)
                val tmp = File(f.parentFile, "${f.name}.tmp")
                tmp.writeText(o.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(f)) {
                    tmp.copyTo(f, overwrite = true)
                    tmp.delete()
                }
                success = true
            }.onFailure {
                RLog.e("DailyLog", "统计文件保存失败: ${it.message}")
            }
        }
        if (success) {
            lastWrittenVersion = snap.version
            synchronized(lock) {
                lastSaveAtMs = TimeSource.millis()
                if (changeVersion == snap.version) dirty = false
            }
        }
        return success
    }

    /** 到节流时点后排一次异步落盘；执行前清请求标记，写后仅当有更新且仍脏时再排一轮。 */
    private fun schedulePersist() {
        persistRequested.set(true)
        if (!persistScheduled.compareAndSet(false, true)) return
        try {
            persistExecutor.execute {
                var writtenVersion: Long? = null
                try {
                    // 执行前清标记：本轮写入覆盖此前所有请求
                    persistRequested.set(false)
                    val snap = synchronized(lock) { snapshotLocked() }
                    writtenVersion = snap.version
                    writeSnapshot(snap)
                } finally {
                    persistScheduled.set(false)
                    // 仅在写期间有新计数且仍脏时才补排；写失败不空转自排队
                    val again = synchronized(lock) {
                        dirty && writtenVersion != null && changeVersion > writtenVersion
                    }
                    if (again || persistRequested.get()) schedulePersist()
                }
            }
        } catch (t: Throwable) {
            persistScheduled.set(false)
            throw t
        }
    }

    /** 小时桶：day → (hour → 请求数)，供今日分布图。 */
    private val hourBuckets = mutableMapOf<String, MutableMap<Int, Int>>()

    /** 小时成功桶：day → (hour → 成功数)，趋势柱按真实成功率上色。 */
    private val hourOkBuckets = mutableMapOf<String, MutableMap<Int, Int>>()

    /** 小时警告桶：day → (hour → 警告数)。中止/限流/本地未完成等非故障。 */
    private val hourWarnBuckets = mutableMapOf<String, MutableMap<Int, Int>>()

    /** 小时事件序列：day → (hour → 按发生顺序的状态码)。0=成功 1=警告 2=失败。 */
    private val hourSeqBuckets = mutableMapOf<String, MutableMap<Int, MutableList<Int>>>()

    /** 单桶事件序列上限：超出后只累计计数不再存序列。 */
    private const val SEQ_CAP = 4096

    /** 记录一次请求；失败时按错误分类标签入失败原因桶。落盘按 5 秒节流。 */
    fun record(
        provider: String,
        model: String,
        ok: Boolean,
        elapsedMs: Long,
        reason: String = "",
        tokens: Long = 0L,
        tokensIn: Long = 0L,
        cachedTokens: Long = 0L,
        counted: Boolean = true,
        warn: Boolean = false,
        errorKind: String = "",
    ) {
        val now = TimeSource.millis()
        val day = dayKey(now)
        val hour = hourOf(now)
        synchronized(lock) {
            var cur = (days[day] ?: DayStats(day = day))
                .plus(provider, ok, elapsedMs, counted, warn)
            if (tokens > 0L || cachedTokens > 0L || tokensIn > 0L) {
                cur = cur.copy(
                    tokens = cur.tokens + tokens.coerceAtLeast(0L),
                    tokensIn = cur.tokensIn + tokensIn.coerceAtLeast(0L),
                    cachedTokens = cur.cachedTokens + cachedTokens.coerceAtLeast(0L),
                )
            }
            if (!ok && reason.isNotBlank()) {
                // 有错误分类用分类标签归一；没有用原文截断，避免上游文案发散撑爆桶
                val label = errorKind.ifBlank { reason.take(60) }
                val key = if (cur.failReasons.size >= FAIL_REASON_CAP &&
                    !cur.failReasons.containsKey(label)
                ) "其他" else label
                cur = cur.copy(
                    failReasons = cur.failReasons + (key to ((cur.failReasons[key] ?: 0) + 1))
                )
            }
            days[day] = cur
            // 小时桶
            val buckets = hourBuckets.getOrPut(day) { mutableMapOf() }
            buckets[hour] = (buckets[hour] ?: 0) + 1
            if (ok && counted) {
                val okb = hourOkBuckets.getOrPut(day) { mutableMapOf() }
                okb[hour] = (okb[hour] ?: 0) + 1
            } else if (warn || !counted) {
                val wb = hourWarnBuckets.getOrPut(day) { mutableMapOf() }
                wb[hour] = (wb[hour] ?: 0) + 1
            }
            // 事件序列：按发生顺序记状态，趋势柱按时间先后从下往上堆色
            val seq = hourSeqBuckets.getOrPut(day) { mutableMapOf() }
                .getOrPut(hour) { mutableListOf() }
            if (seq.size < SEQ_CAP) {
                seq.add(if (ok && counted) 0 else if (warn || !counted) 1 else 2)
            }
            dirty = true
            changeVersion++
            // 计数锁内不做磁盘 IO，到点由单线程异步落盘
            if (now - lastSaveAtMs >= SAVE_INTERVAL_MS) schedulePersist()
            else if (trailingScheduled.compareAndSet(false, true)) {
                trailingExecutor.schedule({
                    trailingScheduled.set(false)
                    schedulePersist()
                }, SAVE_INTERVAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }
    }

    /** 立即把当前快照写盘；与异步写串行。返回是否真实写成功。 */
    fun flush(): Boolean {
        val snap = synchronized(lock) { snapshotLocked() }
        return writeSnapshot(snap)
    }

    private fun hourOf(ms: Long): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        return cal.get(Calendar.HOUR_OF_DAY)
    }

    /** 最近 n 天的汇总，今天在前，按日历天切分。 */
    fun rangeStats(n: Int): DayStats {
        synchronized(lock) {
            // 今日口径热路径：直接取当天，不做 keys 分配与 merge 折叠
            if (n == 1) {
                return days[dayKey(TimeSource.millis())] ?: DayStats(day = "最近 1 天")
            }
            val keys = (0 until n).map { dayKey(TimeSource.millis() - it * 86_400_000L) }
            return keys.mapNotNull { days[it] }
                .fold(DayStats(day = "最近 $n 天")) { acc, d -> acc.merge(d) }
        }
    }

    /** 最近 n 天的明细，今天在前；缺失的天补零。 */
    fun recentDays(n: Int): List<DayStats> {
        synchronized(lock) {
            return (0 until n).map { i ->
                val key = dayKey(TimeSource.millis() - i * 86_400_000L)
                days[key] ?: DayStats(day = key)
            }
        }
    }

    /** 今日 24 小时分布（00:00 → 23:00），按日历天切分，空槽返回 0。 */
    fun todayHours(): List<Int> {
        val today = dayKey(TimeSource.millis())
        synchronized(lock) {
            val buckets = hourBuckets[today] ?: return List(24) { 0 }
            return (0 until 24).map { buckets[it] ?: 0 }
        }
    }

    /** 今日逐小时 (起始毫秒, 总数, 成功数, 警告数)，趋势柱按三段上色。 */
    fun todayHourQuads(nowMs: Long = TimeSource.millis()): List<HourStat> {
        val today = dayKey(nowMs)
        // 当天 00:00：用 Calendar 算，不再 new SimpleDateFormat 再 parse 回去
        val startOfDay = runCatching {
            Calendar.getInstance().apply {
                timeInMillis = nowMs
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }.getOrDefault(0L)
        synchronized(lock) {
            val buckets = hourBuckets[today]
            val okb = hourOkBuckets[today]
            val wb = hourWarnBuckets[today]
            val seqb = hourSeqBuckets[today]
            return (0 until 24).map { h ->
                HourStat(
                    startMs = startOfDay + h * 3_600_000L,
                    total = buckets?.get(h) ?: 0,
                    ok = okb?.get(h) ?: 0,
                    warn = wb?.get(h) ?: 0,
                    seq = seqb?.get(h)?.toList() ?: emptyList(),
                )
            }
        }
    }

    /** 日期键复用 StrategyPrefs.kt 里线程安全的 DayKey，不再每次 new SimpleDateFormat。 */
    private fun dayKey(ms: Long): String = DayKey.of(ms)
}

/** 一个时间桶的成败拆分；seq 是按发生顺序的状态码（0成功 1警告 2失败），趋势柱按时间从下往上堆色。 */
data class HourStat(
    val startMs: Long,
    val total: Int,
    val ok: Int,
    val warn: Int,
    val seq: List<Int> = emptyList(),
) {
    val failed: Int get() = (total - ok - warn).coerceAtLeast(0)
}

/** 一天的统计：requests / ok / warn / failed / avgMs / tokens 及渠道、失败原因分布。 */
data class DayStats(
    val day: String,
    val requests: Int = 0,
    val ok: Int = 0,
    val failed: Int = 0,
    /** 警告数：中止/限流/本地未完成等非故障请求。 */
    val warn: Int = 0,
    /** 当日事件序列：按发生顺序的状态码（0成功 1警告 2失败），趋势柱按时间堆色。 */
    val seq: List<Int> = emptyList(),
    val totalMs: Long = 0,
    val tokens: Long = 0,
    /** 输入 token 数（prompt）。缓存只可能命中输入，命中率的分母用它。 */
    val tokensIn: Long = 0,
    /** 缓存命中 token 数（用于算命中率）。 */
    val cachedTokens: Long = 0,
    /** 各渠道当日统计：provider → ChannelDay。 */
    val channels: Map<String, ChannelDay> = emptyMap(),
    /** 失败原因分布：原因 → 次数。 */
    val failReasons: Map<String, Int> = emptyMap(),
) {
    /** token 总数（与 [tokens] 同义，UI 用这个名字）。 */
    val tokensTotal: Long get() = tokens

    /**
     * 缓存命中率（0..100），分母是**输入** token（[tokensIn]）。
     *
     * 缓存只可能命中输入，用 tokens（输入+输出）做分母会系统性低估命中率。
     * 没有输入 token 样本时返回 null —— 界面显示「—」，
     * 显示 0 会被读成「真的 0% 命中」。
     */
    val cacheHitPercent: Int?
        get() = if (tokensIn <= 0) null else ((cachedTokens * 100) / tokensIn).toInt()

    /** 平均耗时，分母是 ok + failed。 */
    val avgMs: Long get() = if (ok + failed == 0) 0 else totalMs / (ok + failed)

    /** 成功率 0..100，分母是有结果的请求数（ok + failed）。 */
    val successRate: Double
        get() = if (ok + failed == 0) 0.0 else ok * 100.0 / (ok + failed)

    fun plus(
        provider: String,
        success: Boolean,
        elapsedMs: Long,
        counted: Boolean = true,
        warn: Boolean = false,
    ): DayStats {
        val prev = channels[provider] ?: ChannelDay()
        // 警告档（中止/限流/本地未完成）进 warn，不算 failed；ok/failed 语义保持不变
        val isWarn = !success && (warn || !counted)
        val code = if (success) 0 else if (isWarn) 1 else 2
        return copy(
            requests = requests + 1,
            ok = if (success) ok + 1 else ok,
            failed = if (!success && counted && !warn) failed + 1 else failed,
            warn = if (isWarn) this.warn + 1 else this.warn,
            seq = if (seq.size < 4096) seq + code else seq,
            totalMs = totalMs + elapsedMs,
            // ChannelDay 没有 warn 参数，counted 传 `counted && !isWarn` 保证它的 fail 与上面 failed 一致
            channels = channels + (provider to prev.plus(success, elapsedMs, counted && !isWarn)),
        )
    }

    fun merge(other: DayStats): DayStats {
        val merged = LinkedHashMap(channels)
        other.channels.forEach { (k, v) ->
            merged[k] = (merged[k] ?: ChannelDay()).let { a ->
                ChannelDay(
                    calls = a.calls + v.calls,
                    ok = a.ok + v.ok,
                    fail = a.fail + v.fail,
                    totalMs = a.totalMs + v.totalMs,
                )
            }
        }
        val reasons = LinkedHashMap(failReasons)
        other.failReasons.forEach { (k, v) -> reasons[k] = (reasons[k] ?: 0) + v }
        return copy(
            requests = requests + other.requests,
            ok = ok + other.ok,
            failed = failed + other.failed,
            warn = warn + other.warn,
            seq = (seq + other.seq).let { if (it.size > 8192) it.takeLast(8192) else it },
            totalMs = totalMs + other.totalMs,
            tokens = tokens + other.tokens,
            tokensIn = tokensIn + other.tokensIn,
            cachedTokens = cachedTokens + other.cachedTokens,
            channels = merged,
            failReasons = reasons,
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("day", day)
        put("requests", requests)
        put("ok", ok)
        put("failed", failed)
        put("warn", warn)
        if (seq.isNotEmpty()) {
            put("seq", buildString(seq.size) { seq.forEach { append('0' + it) } })
        }
        put("total_ms", totalMs)
        put("tokens", tokens)
        put("tokens_in", tokensIn)
        put("cached_tokens", cachedTokens)
        val ch = JSONObject()
        channels.forEach { (k, v) ->
            ch.put(k, JSONObject().apply {
                put("calls", v.calls)
                put("ok", v.ok)
                put("fail", v.fail)
                put("total_ms", v.totalMs)
            })
        }
        put("channels", ch)
        if (failReasons.isNotEmpty()) {
            put("fail_reasons", JSONObject().apply {
                failReasons.forEach { (k, v) -> put(k, v) }
            })
        }
    }

    companion object {
        fun empty(label: String): DayStats = DayStats(day = label)

        fun fromJson(o: JSONObject): DayStats {
            val ch = LinkedHashMap<String, ChannelDay>()
            o.optJSONObject("channels")?.let { obj ->
                for (k in obj.keys()) {
                    val c = obj.optJSONObject(k) ?: continue
                    ch[k] = ChannelDay(
                        calls = c.optInt("calls", 0),
                        ok = c.optInt("ok", 0),
                        fail = c.optInt("fail", 0),
                        totalMs = c.optLong("total_ms", 0L),
                    )
                }
            }
            val reasons = LinkedHashMap<String, Int>()
            o.optJSONObject("fail_reasons")?.let { obj ->
                for (k in obj.keys()) reasons[k] = obj.optInt(k, 0)
            }
            return DayStats(
                day = o.optString("day"),
                requests = o.optInt("requests", 0),
                ok = o.optInt("ok", 0),
                failed = o.optInt("failed", 0),
                warn = o.optInt("warn", 0),
                seq = o.optString("seq", "").mapNotNull { c ->
                    (c - '0').takeIf { it in 0..2 }
                },
                totalMs = o.optLong("total_ms", 0L),
                tokens = o.optLong("tokens", 0L),
                tokensIn = o.optLong("tokens_in", 0L),
                cachedTokens = o.optLong("cached_tokens", 0L),
                channels = ch,
                failReasons = reasons,
            )
        }
    }
}
