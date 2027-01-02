package com.ribbon.gateway.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 全局日志唯一写入口，一次调用同时输出 logcat、内存环形缓冲（界面列表）、
 * 文件追加（导出排障）；单线程执行器串行写文件，调用方立即返回。
 * 级别：E = 上游真实故障；W = 本侧保护动作/过程记录/未完成；I = 正常流转。
 */
object RLog {

    enum class Level(val ch: Char) {
        I('I'), W('W'), E('E');

        fun label(): String = when (this) {
            I -> "INFO"
            W -> "WARN"
            E -> "ERRO"
        }
    }

    /** 界面可读的一条记录。 */
    data class Entry(
        val timeMs: Long,
        val level: Level,
        val tag: String,
        val message: String,
    ) {
        /** 与 [format] 输出逐字符一致，界面列表可以直接用它。 */
        val text: String get() = format(timeMs, level, tag, message)
    }

    /** 内存里最多保留多少条。超出丢最旧的。 */
    private const val MAX_MEMORY = 500

    /** 单个日志文件的字节上限，超出后重开一个。 */
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024

    private val memory = ConcurrentLinkedDeque<Entry>()
    /** 内存条数计数：ConcurrentLinkedDeque.size 是 O(n)，环形裁剪走这条 O(1) 计数。 */
    private val memorySize = java.util.concurrent.atomic.AtomicInteger(0)
    /** 内存队列与计数的同一把锁：条目增删与计数必须原子，否则并发下计数会漂移。 */
    private val memoryLock = Any()
    private val writerLock = Any()
    private var file: File? = null
    private var out: java.io.BufferedWriter? = null
    private var bytesWritten = 0L

    /** 单线程串行写盘；调用线程只入队，不阻塞在 I/O。 */
    private val diskWriter = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "RLog-Writer").apply { isDaemon = true }
    }

    /** 有界写盘队列：磁盘慢/进程退出时丢弃新条目，不无限膨胀。 */
    private val diskQueue = java.util.concurrent.ArrayBlockingQueue<Entry>(1024)

    /** 单调修订号：缓冲满 500 后条数不再变化，界面靠它感知新日志与清空。 */
    private val revisionCounter = java.util.concurrent.atomic.AtomicLong(0L)

    /** 日志修订号，每次写入或清空递增。 */
    val revision: Long get() = revisionCounter.get()

    /**
     * 初始化文件输出。
     *
     * 只调一次（App.onCreate）。重复调用会先关掉旧文件。
     */
    fun attach(dir: File, name: String = "ribbon.log") {
        diskWriter.execute {
            synchronized(writerLock) {
                closeLocked()
                runCatching {
                    dir.mkdirs()
                    val f = File(dir, name)
                    // 追加模式：不覆盖旧日志，崩溃前的记录保留。
                    // 大小先取再开：FileOutputStream(file, true) 不会截断，但长度要在打开前读，
                    // 与 rotateLocked 的「新文件从 0 起算」口径一致
                    val existing = if (f.exists()) f.length() else 0L
                    file = f
                    out = java.io.FileOutputStream(f, true).bufferedWriter(Charsets.UTF_8)
                    bytesWritten = existing
                }.onFailure {
                    // 写不了文件不代表整个 App 不能用。
                    // 只留 logcat，不静默吞 —— 这条本身也要能被看到。
                    android.util.Log.w("RLog", "日志文件打开失败: ${it.message}")
                    file = null
                    out = null
                }
            }
        }
    }

    fun i(tag: String, msg: String) = write(Level.I, tag, msg)
    fun w(tag: String, msg: String) = write(Level.W, tag, msg)
    fun e(tag: String, msg: String) = write(Level.E, tag, msg)

    /**
     * 带异常的错误日志。
     *
     * 把堆栈压成一行（类名 + message）。完整堆栈对排障有用，
     * 但界面列表一行放不下 —— 需要的细节应该由调用方自己决定留哪些。
     */
    fun e(tag: String, msg: String, t: Throwable?) {
        val detail = t?.let { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }.orEmpty()
        write(Level.E, tag, if (detail.isEmpty()) msg else "$msg ($detail)")
    }

    /** 供 [Level] 传参的通用入口。 */
    fun log(level: Level, tag: String, msg: String) = write(level, tag, msg)

    /**
     * 界面的内存快照。**新日志在前**（列表顶部）。
     *
     * 每次调用现取，不缓存 —— 日志是高频变化的，缓存会让界面看到旧数据。
     */
    fun snapshot(): List<Entry> = memory.toList()

    /** 清空内存里的记录。文件不动 —— 用户点「清空」是清界面，不是删排障证据。 */
    fun clearMemory() {
        synchronized(memoryLock) {
            memory.clear()
            memorySize.set(0)
        }
        revisionCounter.incrementAndGet()
    }

    private fun write(level: Level, tag: String, msg: String) {
        val now = TimeSource.millis()
        // 三个出口都从这一个点产生，不会出现「内存有、文件没有」。
        val entry = Entry(now, level, tag, msg)
        synchronized(memoryLock) {
            memory.addFirst(entry)
            // 条数用计数器维护：size 每次 O(n) 遍历整条队列，日志高频时这里最贵
            if (memorySize.incrementAndGet() > MAX_MEMORY) {
                if (memory.pollLast() != null) memorySize.decrementAndGet()
            }
        }
        revisionCounter.incrementAndGet()

        // logcat 的 tag 与界面一致，方便在两边搜索同一串内容。
        val plain = "[$tag] $msg"
        when (level) {
            Level.I -> android.util.Log.i("Ribbon", plain)
            Level.W -> android.util.Log.w("Ribbon", plain)
            Level.E -> android.util.Log.e("Ribbon", plain)
        }

        appendToFile(entry)
    }

    private fun appendToFile(entry: Entry) {
        // 有界队列：磁盘卡住或退出前积压时丢新条目，调用线程与内存列表不受影响。
        if (!diskQueue.offer(entry)) {
            android.util.Log.w("RLog", "日志写盘队列已满，丢弃一条")
            return
        }
        // 写盘是尽力而为：执行器被关闭/OOM 建不出线程也不能把异常甩给调用方
        // （RLog 常被写在 catch/finally 里，日志自身抛异常会盖掉真正的错误）。
        runCatching {
            diskWriter.execute {
                val next = diskQueue.poll() ?: return@execute
                appendLocked(format(next.timeMs, next.level, next.tag, next.message) + "\n")
            }
        }.onFailure {
            android.util.Log.w("RLog", "日志写盘提交失败: ${it.message}")
        }
    }

    private fun appendLocked(line: String) {
        synchronized(writerLock) {
            val w = out ?: return
            runCatching {
                w.write(line)
                w.flush()
                bytesWritten += line.toByteArray(Charsets.UTF_8).size
                if (bytesWritten >= MAX_FILE_BYTES) rotateLocked()
            }.onFailure {
                // 写失败不能再写日志（会递归）。只留 logcat。
                android.util.Log.w("RLog", "日志写入失败: ${it.message}")
            }
        }
    }

    /** 文件超限后重开一个，旧文件加 `.1` 后缀（只保留一份历史）。 */
    private fun rotateLocked() {
        runCatching {
            val f = file ?: return
            closeLocked()
            val bak = File(f.parentFile, "${f.name}.1")
            bak.delete()
            f.renameTo(bak)
            out = f.outputStream().bufferedWriter(Charsets.UTF_8)
            bytesWritten = 0L
        }
    }

    private fun closeLocked() {
        runCatching { out?.close() }
        out = null
    }

    /**
     * 格式化：**与解析端逐字符对齐**。
     *
     * 格式：`[HH:mm:ss] <ch> <LABEL> [tag] message`
     *
     * 解析端按下标判级别时依赖这个格式的每个字符（`]` 后面是空格）。
     * 格式定死在这里，任何改动都要同步检查所有读取它的地方。
     */
    fun format(timeMs: Long, level: Level, tag: String, msg: String): String {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timeMs))
        return "[$ts] ${level.ch} ${level.label()} [$tag] $msg"
    }
}
