package com.ribbon.gateway.server

import kotlinx.coroutines.runBlocking
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.redactForDisplay
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.ErrorClearPolicy
import com.ribbon.gateway.store.PolicyDecision
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ThreadPoolExecutor
import org.json.JSONObject

/**
 * 本地 OpenAI 兼容网关：收 HTTP 请求、API Key 鉴权、按路径分发、写响应。
 * 路由选号在 [Router]，上游转发在 [Forwarder]，模型表聚合在 ModelCatalog。
 */
class GatewayServer(
    private val pool: AccountPool,
    private val router: Router,
    private val forwarder: Forwarder,
    private val runtime: GatewayRuntime = GatewayRuntime(),
    /** 监听端口供应器，每次 start 读最新值（设置页改端口后重启即生效）。 */
    private val port: () -> Int = { com.ribbon.gateway.data.NetworkPrefs.DEFAULT_PORT },
    /** 绑定地址供应器，每次 start 读最新值。 */
    private val bindAddress: () -> String = { "127.0.0.1" },
    /**
     * 账号续期入口（对话路径 401 时用）。由 RibbonApp 绑定到 AccountStore.renewOne(force=true)，
     * 与手动/自动续期走同一把账号锁、同一段写回逻辑。默认 null = 不续期。
     */
    private val renew: (suspend (Account) -> Account?)? = null,
    /** 调试接口；null = 不启用（默认）。 */
    private val debugApi: DebugApi? = null,
    /** 调试开关供应器，每次请求读最新值（设置页改了立即生效）。 */
    private val debugEnabled: () -> Boolean = { false },
    /** API Key 供应器，每次鉴权读最新值。空串 = 不鉴权。 */
    private val apiKey: () -> String = { "" },
    /** 模型可见性供应器：/v1/models 只输出用户未关闭的模型。默认全可见。 */
    private val modelVisible: (String) -> Boolean = { true },
) {
    /** 「模型在某渠道上游不可用」的短期缓存（TRAE 列了但不放量的模型每次白试 2 个号）。 */
    private val modelGoneCache = ModelGoneCache()
    /** 上游响应头静默超时的短冷却：2 分钟（不超过用户设定的冷却上限）。 */
    private fun prefsShortCoolMs(): Long =
        com.ribbon.gateway.data.StrategyPrefs.accountCooldownCapMs
            .let { if (it > 0L) minOf(2 * 60_000L, it) else 2 * 60_000L }

    private fun nowLocal(): Long = com.ribbon.gateway.core.TimeSource.millis()

    /** 「某渠道处理不了带图片的请求」的学习缓存（实测学习，不靠声明）。 */
    private val imageUnsupportedCache = ImageUnsupportedCache()

    companion object {
        /** 请求体上限 32MB。超出直接 413，不读进内存。 */
        const val MAX_BODY_BYTES = 32L * 1024 * 1024

        /** 最大失败重试次数上限。 */
        const val MAX_ATTEMPTS_LIMIT = 100

        /** 默认请求超时（毫秒）。 */
        const val DEFAULT_REQUEST_TIMEOUT_MS = 120_000L


        /** 串行发车锁，按渠道+模型分桶，只对 serializeUpstream 渠道生效。 */
        private val serialLocks =
            java.util.concurrent.ConcurrentHashMap<
                String, java.util.concurrent.locks.ReentrantLock
            >()

        fun serializeLockOf(provider: String, model: String): java.util.concurrent.locks.ReentrantLock {
            val key = provider + "/" + model
            return serialLocks.computeIfAbsent(key) {
                java.util.concurrent.locks.ReentrantLock()
            }
        }

        /** 故障转移的最大重试次数，从偏好读取。 */
        val maxAttempts: Int
            get() = com.ribbon.gateway.data.StrategyPrefs.maxAttempts

        /** 单次上游请求超时（毫秒）；流式响应由 OkHttp readTimeout 单独控制。 */
        val requestTimeoutMs: Long
            get() = com.ribbon.gateway.data.StrategyPrefs.requestTimeoutMs

        /** 保存最大重试次数。 */
        fun saveMaxAttempts(ctx: android.content.Context, v: Int) {
            com.ribbon.gateway.data.StrategyPrefs.setMaxAttempts(
                ctx, v.coerceIn(1, MAX_ATTEMPTS_LIMIT))
        }

        /** 保存请求超时。 */
        fun saveRequestTimeout(ctx: android.content.Context, ms: Long) {
            com.ribbon.gateway.data.StrategyPrefs.setRequestTimeoutSec(
                ctx, (ms / 1000).coerceAtLeast(0))
        }

        /** 模型名 → 渠道 id；裸名返回空串（路由时才确定）。 */
        fun providerOfModel(model: String): String {
            val idx = model.indexOf('/')
            if (idx > 0) return model.substring(0, idx)
            return ""
        }

        /** 模型缓存标过期，触发重拉。路由组变更后调用。 */
        fun invalidateModelsCache() {
            com.ribbon.gateway.data.ModelCatalog.invalidate()
        }
    }

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    @Volatile private var executor: java.util.concurrent.ExecutorService? = null
    /** 启动世代号；旧 accept 线程退出时不得覆盖新一轮状态。 */
    @Volatile private var generation = 0L
    /** 生命周期互斥：并发 start（UI 开关 / 保活自动拉起 / 开机广播）与 stop 不能交错。 */
    private val lifecycleLock = Any()
    /** 在途客户端连接；stop 时必须逐个关闭，阻塞中的读写不响应 shutdownNow 的中断。 */
    private val activeSockets: MutableSet<Socket> =
        java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    /** 在途请求协程：stop 时 cancel，取消传播到渠道的 executeCancellable，能真正取消上游 OkHttp 调用。 */
    private val activeRequestJobs: MutableSet<kotlinx.coroutines.Job> =
        java.util.concurrent.ConcurrentHashMap.newKeySet<kotlinx.coroutines.Job>()

    fun start() {
        synchronized(lifecycleLock) {
        if (running) return
        running = true
        val gen = ++generation
        val listenPort = port()
        val addr = bindAddress()
        runtime.markStarting(listenPort)
        // 每次启动重建线程池：stop 时被 shutdownNow 的池不能复用
        // 有界线程池：64 worker + 200 排队；满载立即 503 关闭，不占 accept 线程
        val workers = java.util.concurrent.ThreadPoolExecutor(
            64, 64, 60L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(200),
            java.util.concurrent.ThreadFactory { r ->
                Thread(r, "gateway-worker").apply { isDaemon = true }
            },
            java.util.concurrent.RejectedExecutionHandler { r, _ ->
                if (r is ConnectionTask) r.reject()
            },
        )
        executor = workers
        Thread({
            // bind 失败短退避重试：重启时旧 socket 可能还没释放
            var ss: ServerSocket? = null
            var lastErr: Exception? = null
            for (attempt in 1..3) {
                if (!running || generation != gen) break
                try {
                    val s = ServerSocket()
                    s.reuseAddress = true
                    s.bind(
                        java.net.InetSocketAddress(
                            java.net.InetAddress.getByName(addr), listenPort
                        ),
                        50,
                    )
                    ss = s
                    break
                } catch (e: Exception) {
                    lastErr = e
                    if (attempt < 3) runCatching { Thread.sleep(300L * attempt) }
                }
            }
            if (ss == null) {
                if (running && generation == gen) {
                    running = false
                    runtime.markStopped()
                    runtime.recordError(
                        "启动失败：无法监听 $addr:$listenPort（${lastErr?.message ?: "未知原因"}）。" +
                            "请在设置里更换端口或关闭占用端口的应用，再重新打开网关开关"
                    )
                    RLog.e("Gateway", "绑定失败 $addr:$listenPort", lastErr)
                    com.ribbon.gateway.GatewayService.notifyStateChanged()
                }
                return@Thread
            }
            if (!running || generation != gen) {
                runCatching { ss.close() }
                return@Thread
            }
            serverSocket = ss
            try {
                if (generation == gen) {
                    runtime.markRunning(listenPort)
                    RLog.i("Gateway", "监听 $addr:$listenPort")
                    com.ribbon.gateway.GatewayService.notifyStateChanged()
                }
                while (running && generation == gen) {
                    val socket = ss.accept()
                    if (!running || generation != gen) {
                        runCatching { socket.close() }
                        break
                    }
                    activeSockets.add(socket)
                    workers.execute(ConnectionTask(socket))
                }
            } catch (e: Exception) {
                // accept 异常（非主动 stop）：只有当前世代才能收口运行态与前台服务
                if (running && generation == gen) {
                    RLog.e("Gateway", "服务异常", e)
                    running = false
                    runtime.markStopped()
                    runtime.recordError(
                        "网关异常停止：${e.message ?: "未知原因"}。请重新打开网关开关重试"
                    )
                    com.ribbon.gateway.GatewayService.notifyStateChanged()
                }
            } finally {
                runCatching { ss.close() }
            }
        }, "gateway-accept").start()
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
        // 递增世代，旧 accept 线程随后退出时只关闭自己的 socket
        generation++
        runtime.markStopping()
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        // 主动关闭全部在途连接：shutdownNow 的中断对阻塞中的 Socket 读写无效，
        // 不关的话旧请求会在「已停止」后继续转发、继续写回账号健康/粘性/统计。
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        // 取消在途转发协程：渠道里的 executeCancellable 会随之 cancel OkHttp Call，
        // 让阻塞在「上游迟迟不回响应头」的请求尽快退出，而不是等连接超时。
        activeRequestJobs.forEach { it.cancel() }
        activeRequestJobs.clear()
        executor?.shutdownNow()
        executor = null
        runtime.markStopped()
        }
    }

    fun isRunning(): Boolean = running

    /** 连接任务；线程池拒绝时直接回 503，不把 handle 放到 accept 线程跑。 */
    private inner class ConnectionTask(private val socket: Socket) : Runnable {
        override fun run() {
            try {
                if (running) handle(socket) else runCatching { socket.close() }
            } finally {
                activeSockets.remove(socket)
            }
        }

        fun reject() {
            try {
                if (!running) {
                    runCatching { socket.close() }
                    return
                }
                socket.use { s ->
                    runCatching {
                        s.soTimeout = 3_000
                        val out = BufferedOutputStream(s.getOutputStream())
                        writeJson(out, 503, errorJson("server_busy", "网关繁忙，请稍后重试"))
                    }
                }
            } finally {
                activeSockets.remove(socket)
            }
        }
    }

    /** 记录是否已向客户端写过任何字节：已写响应头后不能再追加第二套 HTTP 错误。 */
    private class TrackedOutputStream(raw: java.io.OutputStream) : BufferedOutputStream(raw) {
        @Volatile var committed = false
            private set

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > 0) committed = true
            super.write(b, off, len)
        }

        override fun write(b: Int) {
            committed = true
            super.write(b)
        }
    }

    private fun handle(socket: Socket) {
        val requestJob = kotlinx.coroutines.Job()
        activeRequestJobs.add(requestJob)
        try {
        socket.soTimeout = 30_000
        socket.use { s ->
            val input = BufferedInputStream(s.getInputStream())
            val output = TrackedOutputStream(s.getOutputStream())
            try {
                // 读请求行
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val rawPath = parts[1]
                val path = rawPath.split("?")[0]
                val query = rawPath.substringAfter("?", "")

                // 读请求头
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx <= 0) continue
                    val name = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    headers[name] = value
                }

                // 鉴权（/v1/ 下的所有路由，包括 /v1/debug/*，都需要 API Key；
                // 「无 Key 调用」模式下 apiKey() 返回空串，authorized 放行）
                val routePath = if (path.length > 1 && path.endsWith("/")) path.dropLast(1) else path
                if (routePath.startsWith("/v1/") && !authorized(headers)) {
                    writeJson(output, 401, errorJson("invalid_api_key", "缺少或错误的 API Key"))
                    return
                }

                // 读请求体：支持 Content-Length 与 chunked，上限 32MB
                val clHeader = headers["content-length"]?.trim()
                val contentLength = clHeader?.toLongOrNull()
                val chunked = headers["transfer-encoding"]
                    ?.contains("chunked", ignoreCase = true) == true
                if (clHeader != null && (contentLength == null || contentLength < 0L)) {
                    writeJson(output, 400, errorJson("invalid_request", "Content-Length 非法"))
                    return
                }
                if (contentLength != null && contentLength > MAX_BODY_BYTES) {
                    writeJson(output, 413, errorJson("payload_too_large",
                        "请求体 $contentLength 字节超过上限 $MAX_BODY_BYTES"))
                    return
                }
                if (method == "POST" && !chunked && contentLength == null) {
                    writeJson(output, 411, errorJson("length_required",
                        "缺少 Content-Length，且未使用 chunked 编码"))
                    return
                }
                val body = when {
                    chunked -> {
                        val bytes = readChunkedBody(input)
                        if (bytes == null) {
                            writeJson(output, 413, errorJson("payload_too_large",
                                "请求体超过上限 $MAX_BODY_BYTES"))
                            return
                        }
                        String(bytes, Charsets.UTF_8)
                    }
                    contentLength != null && contentLength > 0L -> {
                        val buf = ByteArray(contentLength.toInt())
                        var read = 0
                        while (read < buf.size) {
                            val n = input.read(buf, read, buf.size - read)
                            if (n < 0) break
                            read += n
                        }
                        String(buf, 0, read, Charsets.UTF_8)
                    }
                    else -> ""
                }

                // 对话转发期间用 30s 空闲读超时：两帧间隔可能超过普通请求，
                // 但不能无限等——静默死连会一直占 worker
                if (routePath == "/v1/chat/completions") {
                    s.soTimeout = 30_000
                }

                // 分发
                route(method, routePath, body, output, headers, query, s, requestJob)
            } catch (e: Exception) {
                // 网关主动停止或客户端已断开：不是请求处理异常，也不再往已关闭的 socket 写 500
                if (!running || socket.isClosed) return
                RLog.e("Gateway", "处理请求失败", e)
                if (output.committed) {
                    // 已提交响应：只记录并收口（socket.use 关流），不追加第二套 HTTP 头
                    RLog.w("Gateway", "响应已提交，连接直接关闭")
                } else {
                    // e.message 可能带本地路径/类名，只进日志，不回给客户端
                    runCatching {
                        writeJson(output, 500, errorJson("internal",
                            "网关内部错误，请重启网关；若持续出现请导出日志反馈"))
                    }
                }
            }
        }
        } finally {
            activeRequestJobs.remove(requestJob)
        }
    }

    private fun route(
        method: String, path: String, body: String,
        out: BufferedOutputStream, headers: Map<String, String>, query: String,
        socket: Socket,
        requestJob: kotlinx.coroutines.Job,
    ) {
        // 调试接口：开关关着、或不是本机回环来源，一律 404（不暴露接口存在）
        if (path == "/v1/debug" || path.startsWith("/v1/debug/")) {
            val api = debugApi
            val loopback = socket.inetAddress?.isLoopbackAddress == true
            if (api == null || !debugEnabled() || !loopback) {
                writeJson(out, 404, errorJson("not_found", "未找到"))
                return
            }
            val q = query.split("&").filter { it.isNotEmpty() }.associate {
                val k = it.substringBefore("="); val v = it.substringAfter("=", "")
                java.net.URLDecoder.decode(k, "UTF-8") to java.net.URLDecoder.decode(v, "UTF-8")
            }
            val json = if (body.isEmpty()) null else runCatching { JSONObject(body) }.getOrNull()
            val resp = api.handle(method, path, q, json)
            val code = if (resp?.optBoolean("ok", true) == true) 200 else resp?.optInt("code", 500) ?: 500
            writeJson(out, code, resp ?: errorJson("debug_error", "调试接口无响应"))
            return
        }

        when {
            path == "/v1/chat/completions" && method == "POST" -> {
                // 解析请求体
                val json = runCatching { JSONObject(body) }.getOrNull()
                if (json == null) {
                    writeJson(out, 400, errorJson("invalid_request", "请求体不是合法 JSON"))
                    return
                }
                // 取模型名
                val modelRaw = json.optString("model")
                if (modelRaw.isEmpty()) {
                    writeJson(out, 400, errorJson("invalid_request", "缺少 model 字段"))
                    return
                }
                // 请求原文脱敏一次复用：每个失败/跳过分支都要写记录，不能各扫一遍 32MB body
                val redactedBody = body.redactForDisplay().take(8192)
                // 会话标识（用于粘性路由）：x-session-id 缺失时退回 body 的 prompt_cache_key / user
                val sessionKey = headers["x-session-id"].orEmpty().ifEmpty {
                    (json.opt("prompt_cache_key") as? String).orEmpty().ifEmpty {
                        (json.opt("user") as? String).orEmpty()
                    }
                }
                val streaming = json.optBoolean("stream", false)
                // 路由选号
                val resolution = router.resolve(modelRaw, sessionKey)
                if (resolution.candidates.isEmpty()) {
                    // 无渠道提供该模型 → 404；有渠道但账号全不可用 → 503
                    if (resolution.provider == null) {
                        writeJson(out, 404, errorJson("model_not_found", "没有渠道提供模型「$modelRaw」"))
                    } else if (resolution.group != null) {
                        writeJson(out, 503, errorJson("no_available_account",
                            "路由组「${resolution.group.displayName}」内没有可用账号"))
                    } else {
                        writeJson(out, 503, errorJson("no_available_account",
                            "渠道「${resolution.provider}」没有可用账号"))
                    }
                    return
                }

                // 该模型在这个渠道最近被确认「上游不提供」（连续两个号都不可用）：
                // 5 分钟内直接收口，不再白试号。上游恢复后最多 5 分钟自动放开。
                if (resolution.group == null && resolution.provider != null &&
                    modelGoneCache.isGone(resolution.provider, resolution.model, com.ribbon.gateway.core.TimeSource.millis())
                ) {
                    val label = com.ribbon.gateway.channel.ChannelRegistry.labelOf(resolution.provider)
                    writeJson(out, 502, errorJson("model_unavailable",
                        "模型「" + resolution.model + "」在 " + label + " 上游暂不可用，稍后再试"))
                    return
                }

                // 故障转移：候选预排序一次，游标顺序取号；可重试错误换号
                val attemptLimit = maxAttempts.coerceIn(1, MAX_ATTEMPTS_LIMIT)
                var attempts = 0
                // 连续「参数错误」计数：上游常把账号级问题（额度不足、权限）塞进 HTTP 400，
                // 被分类成 ParamError。单个号这样是误判，换号就能好；连续多个号都这样
                // 才认定确实是我们发错了，快速失败。
                var consecutiveParamErrors = 0
                var consecutiveUnknown = 0
                // 带图请求跳过「已知处理不了图片」的渠道（实测学习，不靠声明）
                val reqHasImage = RequestShape.hasImage(json)
                // 同一渠道连续「模型不可用」的次数：跨渠道候选链里按渠道分别计
                val goneByProvider = HashMap<String, Int>()
                var lastOutcome: Forwarder.ForwardOutcome? = null
                // 候选全因「无额度」被排除时，503 文案要说准，不能报成熔断或限流
                var allNoCredits = false
                // 单请求总时限：0 = 不限。超预算后不再开新一轮尝试。
                val budgetMs = requestTimeoutMs
                val deadlineAt = if (budgetMs > 0L)
                    com.ribbon.gateway.core.TimeSource.millis() + budgetMs else Long.MAX_VALUE
                // 单次尝试的上游首帧上限：一个号静默不吃数据时，最多等这么久就判死换号。
                // 不设上限的话（原来直接传剩余总时限），第一个静默的号会把整段预算耗光，
                // 循环回到 while 头就撞上 deadlineAt，客户端等满总时限也换不到号。
                // 空等预算：排队等槽位、等冷却到期、等串行锁的累计上限。
                // 没有立即可用的号时立刻 503（带上最早可用时间），而不是把整个总时限
                // 睡完——那会让本该秒回的请求占住 worker 120 秒，64 个 worker 占满后
                // 整个网关表现为「没有任何反应」。
                val waitBudgetMs = com.ribbon.gateway.data.StrategyPrefs.retryWaitBudgetMs
                var waitedMs = 0L
                // 全局选号策略：路由组优先；无组时稳定优先=FAILOVER+粘性，
                // 额度优先=FAILOVER 不粘，轮询=ROUND_ROBIN 不粘。
                val globalId = com.ribbon.gateway.store.AccountStore.normalizeStrategyId(
                    com.ribbon.gateway.data.StrategyPrefs.strategyId)
                val effectiveStrategy = resolution.group?.strategy ?: when (globalId) {
                    com.ribbon.gateway.store.AccountStore.STRATEGY_ROTATE ->
                        com.ribbon.gateway.store.RoutingGroup.Strategy.ROUND_ROBIN
                    else -> com.ribbon.gateway.store.RoutingGroup.Strategy.FAILOVER
                }
                val stickyOn = resolution.group != null ||
                    globalId == com.ribbon.gateway.store.AccountStore.STRATEGY_STICKY_UNTIL_UNAVAILABLE
                val pickSession = if (stickyOn) sessionKey else ""
                val prevSticky = router.stickyOf(pickSession)
                val ordered = router.orderCandidates(
                    resolution.candidates, effectiveStrategy,
                    resolution.group?.id.orEmpty(), resolution.group,
                ).toMutableList()
                // 粘性命中账号提到队首，游标仍只顺序消费一次
                if (prevSticky != null) {
                    val idx = ordered.indexOfFirst {
                        it.provider + "/" + it.uid == prevSticky
                    }
                    if (idx > 0) ordered.add(0, ordered.removeAt(idx))
                }
                // 候选顺序消费（单线程）；alt 换号也从这里取
                var candidateCursor = 0
                // 还没试过的候选（provider/uid）。主路单线程串行，普通集合足够。
                val untried = ordered.map { it.provider + "/" + it.uid }.toMutableSet()

                while (attempts < attemptLimit) {
                    if (com.ribbon.gateway.core.TimeSource.millis() >= deadlineAt) {
                        lastOutcome = Forwarder.ForwardOutcome(
                            false, 504, reason = "单请求总时限已到（" + (budgetMs / 1000) + " 秒）")
                        break
                    }
                    // 游标取下一个未尝试候选；pick 只做单号过滤，不再全量排序
                    var pickedAccount: Account? = null
                    while (candidateCursor < ordered.size) {
                        val next = ordered[candidateCursor++]
                        val nextKey = next.provider + "/" + next.uid
                        // 已经试过的号（含 alt 换号时消费的）不再选：游标重置后重新扫到它时
                        // 没有这道检查就会重复发请求，白白消耗重试预算
                        if (nextKey !in untried) continue
                        val nowMs = com.ribbon.gateway.core.TimeSource.millis()
                        if (reqHasImage && imageUnsupportedCache.isUnsupported(next.provider, nowMs)) continue
                        // 跨渠道候选链也查模型不可用缓存：不再白试已知回 1005 的渠道
                        if (modelGoneCache.isGone(next.provider, router.modelFor(next, resolution), nowMs)) continue
                        // 从池里重读最新账号，不用请求开始时的快照：快照里的 rateLimitedUntilMs
                        // 是请求开始那一刻的值，本请求刚写进去的冷却在快照里看不到，
                        // 会导致「额度耗尽/超时」的号被同一个请求反复选中。
                        val fresh = pool.get(next.provider, next.uid) ?: next
                        val picked = router.pick(
                            candidates = listOf(fresh),
                            sessionKey = pickSession,
                            strategy = effectiveStrategy,
                            groupKey = resolution.group?.id.orEmpty(),
                            group = resolution.group,
                            requestedModel = resolution.model,
                        )
                        if (picked != null) {
                            untried.remove(nextKey)
                            pickedAccount = picked
                            break
                        }
                    }
                    if (pickedAccount == null) {
                        if (untried.isEmpty()) break
                        // 睡到最近冷却/熔断到期再选；无事件且永久不可用才收口
                        val now = com.ribbon.gateway.core.TimeSource.millis()
                        // 从池里重读：ordered 是请求开始时的快照，看不到刚写进池子的冷却时间。
                        // 用旧快照算 nextReadyDelayMs 会得出「没有冷却」→ readyIn=null →
                        // 误判「所有号永久不可用」直接 503，明明号几分钟后就冷却完了。
                        val freshOrdered = ordered.map { pool.get(it.provider, it.uid) ?: it }
                        val readyIn = router.nextReadyDelayMs(
                            freshOrdered, resolution.model, resolution.group, now)
                        if (readyIn == null && freshOrdered.none { it.isAvailable }) {
                            allNoCredits = freshOrdered.isNotEmpty() &&
                                freshOrdered.all { it.isUsable(now) && !it.riskActive(now) && it.noCreditsNow(now) }
                            break
                        }
                        val left = if (budgetMs > 0L) deadlineAt - now else Long.MAX_VALUE
                        if (left <= 0L) break
                        val sleepMs = minOf(readyIn ?: 250L, left, waitBudgetMs - waitedMs)
                        if (sleepMs <= 0L) {
                            // 空等预算用完：立刻回 503，带上最早可用时间，别再占 worker
                            val soon = readyIn ?: 0L
                            lastOutcome = Forwarder.ForwardOutcome(
                                false, 503,
                                reason = if (soon > 0L)
                                    "所有账号都在冷却，最早 " + (soon / 1000) + " 秒后可用"
                                else "没有立即可用的账号")
                            break
                        }
                        runCatching { Thread.sleep(sleepMs) }
                        waitedMs += sleepMs
                        candidateCursor = 0
                        continue
                    }
                    // 注意：attempts 在真正发出上游请求前才 +1（见 REQUESTING 处）。
                    // 取到号但本地跳过（渠道不支持对话 / 模型冷却 / 排队超时 / 占不到槽位）
                    // 不该吃掉故障转移的重试预算，否则 maxAttempts=1 时一个本地跳过就把
                    // 后面所有可用号挡在门外。
                    var account: Account = pickedAccount ?: break

                    // 半开试探槽账本：在 gate 获取之前建立，外层 finally 覆盖本尝试
                    // 所有出口（客户端断开 return、早退 continue、异常、结果分类）。
                    // 已 acquire 的半开槽必须恰好结算一次（onSuccess/onFailure 或
                    // releaseProbe），否则 halfOpenInflight 永久为 1。
                    var probeSettled = false
                    var probeBreaker = com.ribbon.gateway.data.Breakers.default
                        .breakerFor(account.provider, account.uid)
                    fun settleProbe() {
                        if (!probeSettled) {
                            probeSettled = true
                            runCatching { probeBreaker.releaseProbe() }
                        }
                    }
                    try {

                    // 并发限流占槽位；占不到先在预算内等待重试，再换下一个候选账号。
                    // 等待上限 = min(排队超时, 总时限剩余 - 排队预留)。
                    val gate = com.ribbon.gateway.data.Gate.gate
                    var gateKey = com.ribbon.gateway.data.Gate.key(account.provider, account.uid)
                    var acquired = gate.tryAcquire(gateKey)
                    if (!acquired) {
                        val cfgQueue = com.ribbon.gateway.data.StrategyPrefs.queueTimeoutMs
                        val waitMs = if (budgetMs > 0L) {
                            val reserve = com.ribbon.gateway.data.StrategyPrefs.queueReserveMs
                            val left = deadlineAt -
                                com.ribbon.gateway.core.TimeSource.millis() - reserve
                            if (cfgQueue <= 0L) 0L else minOf(cfgQueue, left.coerceAtLeast(0L))
                        } else cfgQueue
                        // 排队等待同样吃空等预算：占不到槽就换号或立刻 429，
                        // 不让一个请求在闸门前耗掉整个总时限
                        val cappedWaitMs = minOf(waitMs, waitBudgetMs - waitedMs).coerceAtLeast(0L)
                        if (cappedWaitMs > 0L) {
                            val gateStart = com.ribbon.gateway.core.TimeSource.millis()
                            val waitUntil = gateStart + cappedWaitMs
                            while (!acquired &&
                                com.ribbon.gateway.core.TimeSource.millis() < waitUntil &&
                                !socket.isClosed && !socket.isInputShutdown && !socket.isOutputShutdown
                            ) {
                                runCatching { Thread.sleep(200L) }
                                acquired = gate.tryAcquire(gateKey)
                            }
                            // 按实际等待时长记账（等了 200ms 就拿到槽就只记 200ms）
                            waitedMs += com.ribbon.gateway.core.TimeSource.millis() - gateStart
                        }
                    }
                    if (socket.isClosed || socket.isInputShutdown || socket.isOutputShutdown) {
                        // 客户端已断开：并发槽先还（半开槽由外层 finally 兜底），
                        // 然后按 aborted 走统一收口——原先直接 return 跳过了收口，
                        // usage / 成功率统计对不上。
                        if (acquired) gate.release(gateKey)
                        lastOutcome = Forwarder.ForwardOutcome(
                            false, 499, reason = "客户端断开", aborted = true,
                        )
                        break
                    }
                    if (!acquired) {
                        // alt 按在途负载升序，先试最空闲的号
                        val altCandidates = ordered.filter {
                            (it.provider + "/" + it.uid) in untried
                        }.sortedBy { gate.inFlightOf(com.ribbon.gateway.data.Gate.key(it.provider, it.uid)) }
                        for (alt0 in altCandidates) {
                            // 从池里重读最新状态：ordered 是请求开始时的快照，看不到刚写入的冷却
                            val alt = pool.get(alt0.provider, alt0.uid) ?: alt0
                            if (!alt.isAvailable) continue
                            // 换 alt 也要过冷却与熔断：目标模型冷却中或熔断打开的号不换
                            val altModel = router.modelFor(alt, resolution)
                            if (alt.modelCooling(altModel)) continue
                            val breaker = com.ribbon.gateway.data.Breakers.default
                                .breakerFor(alt.provider, alt.uid)
                            if (!breaker.allowRequest()) continue
                            val altKey = com.ribbon.gateway.data.Gate.key(alt.provider, alt.uid)
                            val altGateOk = gate.tryAcquire(altKey)
                            if (altGateOk && untried.remove(alt.provider + "/" + alt.uid)) {
                                // 原 picked 号的试探请求未发出，释放其半开槽
                                com.ribbon.gateway.data.Breakers.default
                                    .breakerFor(account.provider, account.uid).releaseProbe()
                                account = alt
                                probeBreaker = com.ribbon.gateway.data.Breakers.default
                                    .breakerFor(alt.provider, alt.uid)
                                gateKey = altKey
                                acquired = true
                                // 这里**不**写粘性：请求还没发出去，一旦这次尝试失败
                                // （或被下面的模型冷却/排队超时 continue 掉），会话就永久粘在
                                // 一个从没成功过的号上。成功路径会在写回处按实际发请求的号
                                // 更新粘性。
                                break
                            }
                            if (altGateOk) {
                                // 槽位拿到了但号没选中：槽位必须还回去
                                gate.release(altKey)
                            }
                            // 并发槽没拿到：只释放半开试探槽，不计上游失败
                            breaker.releaseProbe()
                        }
                    }
                    // 组命中时按选中账号取对应成员的 model
                    val model = router.modelFor(account, resolution)
                    if (!acquired) {
                        // 所有候选都占不到槽位 → 429（稍后重试）。
                        // 不带 errorKind：本地并发闸门不算上游限流，不写账号冷却。
                        settleProbe()
                        lastOutcome = Forwarder.ForwardOutcome(
                            false, 429, reason = "网关并发已满，请稍后重试")
                        runtime.recordRequest(
                            RequestRecord(
                                provider = account.provider,
                                model = model,
                                ok = false,
                                promptTokens = 0L, completionTokens = 0L,
                                cachedTokens = 0L, totalTokens = 0L,
                                elapsedMs = 0L,
                                error = "并发已满",
                                accountKey = account.provider + "/" + account.uid,
                                groupName = resolution.group?.name.orEmpty(),
                                detail = "并发已满，请稍后重试",
                                localIncomplete = true,
                                attempts = attempts,
                                streaming = streaming,
                                requestBody = redactedBody,
                            )
                        )
                        runtime.addLog("并发已满 " + model + " uid=" + account.uid.take(8))
                        com.ribbon.gateway.data.DailyLogStore.record(
                            provider = account.provider, model = model,
                            ok = false, elapsedMs = 0L, reason = "并发已满",
                            warn = true,
                        )
                        break
                    }

                    // 找渠道实现
                    val channel = com.ribbon.gateway.channel.ChannelRegistry.byId(account.provider)
                        as? com.ribbon.gateway.channel.ChatChannel
                    if (channel == null) {
                        gate.release(gateKey)
                        settleProbe()
                        lastOutcome = Forwarder.ForwardOutcome(
                            false, 501, reason = "渠道「${account.provider}」只支持额度/签到，不支持对话；" +
                                "到「模型」页把模型切到其他渠道")
                        runtime.recordRequest(
                            RequestRecord(
                                provider = account.provider, model = model, ok = false,
                                promptTokens = 0L, completionTokens = 0L,
                                cachedTokens = 0L, totalTokens = 0L, elapsedMs = 0L,
                                error = "渠道不支持对话",
                                accountKey = account.provider + "/" + account.uid,
                                groupName = resolution.group?.name.orEmpty(),
                                detail = "渠道「${account.provider}」不支持对话",
                                localConfigIssue = true,
                                attempts = attempts, streaming = streaming,
                                requestBody = redactedBody,
                            )
                        )
                        runtime.addLog("渠道不支持对话 " + account.provider + "/" + model)
                        com.ribbon.gateway.data.DailyLogStore.record(
                            provider = account.provider, model = model,
                            ok = false, elapsedMs = 0L, reason = "渠道不支持对话",
                            warn = true,
                        )
                        continue
                    }
                    // 上游只认真实模型 id，写回选中账号对应的 model
                    json.put("model", model)
                    // 该模型还在冷却期：跳过这个号换下一个候选，不发注定失败的请求。
                    // 键按忽略大小写匹配：knownModels 与组成员 model 大小写可能不一致。
                    val nowMs = com.ribbon.gateway.core.TimeSource.millis()
                    val coolUntil = account.modelCooldown.entries
                        .firstOrNull { it.key.equals(model, ignoreCase = true) && it.value > nowMs }
                        ?.value ?: 0L
                    if (coolUntil > nowMs) {
                        gate.release(gateKey)
                        settleProbe()
                        // 冷却文案带剩余秒数，让用户知道等多久而不是干等
                        val remainSec = (coolUntil - nowMs + 999L) / 1000L
                        lastOutcome = Forwarder.ForwardOutcome(
                            false, 429, reason = "模型「$model」冷却中，约 $remainSec 秒后可重试")
                        runtime.recordRequest(
                            RequestRecord(
                                provider = account.provider, model = model, ok = false,
                                promptTokens = 0L, completionTokens = 0L,
                                cachedTokens = 0L, totalTokens = 0L, elapsedMs = 0L,
                                error = "模型冷却中",
                                accountKey = account.provider + "/" + account.uid,
                                groupName = resolution.group?.name.orEmpty(),
                                detail = "模型「$model」冷却至 " +
                                    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                                        .format(java.util.Date(coolUntil)),
                                localIncomplete = true,
                                attempts = attempts, streaming = streaming,
                                requestBody = redactedBody,
                            )
                        )
                        runtime.addLog("模型冷却跳过 " + account.provider + "/" + model)
                        com.ribbon.gateway.data.DailyLogStore.record(
                            provider = account.provider, model = model,
                            ok = false, elapsedMs = 0L, reason = "模型冷却中",
                            warn = true,
                        )
                        continue
                    }
                    val flightId = runtime.beginInFlight(
                        providerId = account.provider,
                        model = model,
                        accountUid = account.uid,
                        streaming = streaming,
                        requestedModel = modelRaw,
                        groupId = resolution.group?.id.orEmpty(),
                        // 候选链按 Router 排好的顺序交给界面，动态展示每个候选的状态
                        candidateKeys = ordered.map { it.provider + "/" + it.uid },
                    )
                    // finally 保证槽位与串行锁必释放；在途条目只结束一次
                    var serialLock: java.util.concurrent.locks.ReentrantLock? = null
                    var flightEnded = false
                    fun endFlight(outcome: InFlightOutcome, reason: String) {
                        if (!flightEnded) {
                            flightEnded = true
                            runtime.endInFlight(flightId, outcome, reason)
                        }
                    }
                    try {
                        // 声明串行发车的渠道，同模型排队；排队超过时限就换号或报错。
                        // 排队预算 = min(排队超时, 总时限剩余 - 排队预留)，保证上游有时间返回。
                        if (channel.serializeUpstream) {
                            runtime.updateInFlightPhase(flightId, InFlightPhase.QUEUING)
                            val lock = serializeLockOf(account.provider, model)
                            val configuredQueueMs = com.ribbon.gateway.data.StrategyPrefs.queueTimeoutMs
                            val budgetQueueMs = if (budgetMs > 0L) {
                                val reserve = com.ribbon.gateway.data.StrategyPrefs.queueReserveMs
                                val left = deadlineAt - com.ribbon.gateway.core.TimeSource.millis() - reserve
                                val capped = left.coerceAtLeast(0L)
                                if (configuredQueueMs <= 0L) capped
                                else minOf(configuredQueueMs, capped)
                            } else configuredQueueMs
                            // 串行锁同样吃空等预算。原来「总时限不限 + 排队超时 0」会走到
                            // lock.lock() 无界阻塞，前车卡死时后车永久排队、worker 被占满。
                            val queueMs = minOf(budgetQueueMs, waitBudgetMs - waitedMs)
                                .coerceAtLeast(0L)
                            // 按**实际等待时长**记账，不是按上限：原来无条件 waitedMs += queueMs，
                            // tryLock 立刻拿到锁也按上限记满，串行渠道第一个请求就把空等预算吃光，
                            // 之后的故障转移（闸门排队 / 冷却 sleep / 下一轮串行排队）全拿到 0 预算，
                            // 立刻 503「没有立即可用的账号」——串行渠道的故障转移实际被掐断。
                            val queueStart = com.ribbon.gateway.core.TimeSource.millis()
                            val got = lock.tryLock(queueMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                            waitedMs += com.ribbon.gateway.core.TimeSource.millis() - queueStart
                            if (!got) {
                                // 排队超时是本地调度未完成：记一条本地失败，换下一个候选。
                                // 不带 errorKind：本地排队不算上游限流，不写账号冷却。
                                settleProbe()
                                lastOutcome = Forwarder.ForwardOutcome(
                                    false, 429, reason = "排队超时，请稍后重试")
                                endFlight(InFlightOutcome.INCOMPLETE, "排队超时")
                                runtime.recordRequest(
                                    RequestRecord(
                                        provider = account.provider, model = model, ok = false,
                                        promptTokens = 0L, completionTokens = 0L,
                                        cachedTokens = 0L, totalTokens = 0L, elapsedMs = queueMs,
                                        error = "排队超时",
                                        accountKey = account.provider + "/" + account.uid,
                                        groupName = resolution.group?.name.orEmpty(),
                                        detail = "排队超时，请稍后重试",
                                        localIncomplete = true,
                                        attempts = attempts, streaming = streaming,
                                requestBody = redactedBody,
                                    )
                                )
                                runtime.addLog("排队超时 " + model + " uid=" + account.uid.take(8))
                                com.ribbon.gateway.data.DailyLogStore.record(
                                    provider = account.provider, model = model,
                                    ok = false, elapsedMs = queueMs, reason = "排队超时",
                                    warn = true,
                                )
                                continue
                            }
                            serialLock = lock
                        }
                        runtime.updateInFlightPhase(flightId, InFlightPhase.REQUESTING)
                        // 到这里才真正要发上游请求：重试预算按「实际发出的上游请求数」计。
                        // maxAttempts 含首发：maxAttempts=3 = 首发 1 次 + 换号 2 次（UI 文案由批次G 同步）。
                        attempts++
                        // 转发到上游（Forwarder 是 suspend，在线程里用 runBlocking 桥接）。
                        // 流式预算只限首帧前；非流式保留整段总时限。
                        val startedAt = com.ribbon.gateway.core.TimeSource.millis()
                        // 不设单次尝试的首帧上限：上游起沙箱、深度思考这类正常慢响应
                        // 首帧可能要十几秒，按首帧限时会误判成故障并换号重试。
                        // 上游是否还活着由 Forwarder 的静默看门狗判定。
                        val outcome = if (streaming) {
                            runBlocking(requestJob) {
                                forwarder.forward(channel, account, json, out, socket = socket)
                            }
                        } else if (budgetMs > 0L) {
                            val left = (deadlineAt - startedAt).coerceAtLeast(1L)
                            val r = runBlocking(requestJob) {
                                kotlinx.coroutines.withTimeoutOrNull(left) {
                                    forwarder.forward(channel, account, json, out, socket = socket)
                                }
                            }
                            r ?: Forwarder.ForwardOutcome(
                                false, 504,
                                reason = "单请求总时限已到（" + (budgetMs / 1000) + " 秒）")
                        } else {
                            runBlocking(requestJob) {
                                forwarder.forward(channel, account, json, out, socket = socket)
                            }
                        }
                        val elapsed = com.ribbon.gateway.core.TimeSource.millis() - startedAt
                        endFlight(
                            when {
                                outcome.ok -> InFlightOutcome.SUCCEEDED
                                // 客户端断开与无分类中断都是本地未完成
                                outcome.aborted -> InFlightOutcome.INCOMPLETE
                                // 已写客户端且带错误分类：上游故障
                                outcome.committed && outcome.errorKind != null ->
                                    InFlightOutcome.FAILED
                                outcome.committed -> InFlightOutcome.INCOMPLETE
                                else -> InFlightOutcome.FAILED
                            },
                            outcome.reason,
                        )
                        lastOutcome = outcome

                        // 熔断与账号健康：本地失败（无 errorKind）、客户端中止与参数/模型类错误不计账号
                        val kind = outcome.errorKind
                        if (outcome.ok) {
                            router.reportResult(account, true)
                            // 这个模型在这个渠道能用了：清掉「不可用」记录
                            if (resolution.group == null && resolution.provider != null) {
                                modelGoneCache.clear(resolution.provider, resolution.model)
                            }
                            // 实际成功的渠道 + 上游模型名
                            modelGoneCache.clear(account.provider, model)
                            if (reqHasImage) imageUnsupportedCache.clear(account.provider)
                            probeSettled = true
                            clearAccountError(account)
                            runtime.hitAccount(account.uid, account.provider)
                            // 成功号写回粘性：并发闸门换号后以实际发请求的号为准
                            router.writeSticky(pickSession, account.provider + "/" + account.uid)
                        } else if (!outcome.aborted && kind != null &&
                            !notAnAccountFailure(kind)
                        ) {
                            // Unknown/Queued 是网络抖动或上游排队；RateLimited /
                            // ModelRateLimited / ClientFingerprint / 内容拦截的 PolicyBlocked
                            // 都已由 writeBackHealth 写冷却或风控，再推熔断是重复惩罚
                            // （连续 3 次 429 就把好号 OPEN 6 分钟）。这些都不是「账号坏了」。
                            router.reportResult(account, false)
                            probeSettled = true
                        }
                        if (!outcome.ok && !outcome.aborted && kind != null) {
                            // 401 先当场续期：成功说明只是票据过期，不是账号故障——
                            // writeBackHealth 内部会调 renewAfterAuthInvalid 并在成功时早退，
                            // 这里据它的返回值决定要不要推熔断（否则每次票据过期都记一次失败，
                            // 连续 3 次就把好号 OPEN 6 分钟）。
                            val renewed = kind == ErrorKind.AuthInvalid &&
                                renewAfterAuthInvalid(account)
                            if (renewed) {
                                probeSettled = true
                            } else {
                                writeBackHealth(account, kind, outcome.reason, model,
                                    outcome.retryAfterSec, alreadyTriedRenew = true)
                            }
                        }

                        // 记请求记录：内存列表 + 每日汇总持久化，token 来自上游 usage
                        runtime.recordRequest(
                            RequestRecord(
                                provider = account.provider,
                                model = model,
                                ok = outcome.ok,
                                promptTokens = outcome.promptTokens,
                                completionTokens = outcome.completionTokens,
                                cachedTokens = outcome.cachedTokens,
                                totalTokens = outcome.totalTokens,
                                elapsedMs = elapsed,
                                atMs = startedAt,
                                error = if (outcome.ok) "" else outcome.reason,
                                accountKey = account.provider + "/" + account.uid,
                                groupName = resolution.group?.name.orEmpty(),
                                detail = outcome.reason,
                                account = account.nickname.ifEmpty { account.uid },
                                attempts = attempts,
                                streaming = streaming,
                                // 「原始」页用：客户端发来的请求体（脱敏，截 8K）+ 上游失败原文（脱敏，截 4K）
                                requestBody = redactedBody,
                                responseBody = outcome.raw.take(4096),
                                // 客户端断开：中止档，不算上游故障也不算本地未完成
                                aborted = outcome.aborted,
                                // 上游限流可恢复，单独归档不计失败
                                rateLimited = outcome.errorKind == ErrorKind.RateLimited ||
                                    outcome.errorKind == ErrorKind.ModelRateLimited,
                                // 已写客户端的失败分两类：流内错误帧是上游故障（红），
                                // 转发中断才是本地未完成（黄）。总时限超时也是本地未完成。
                                localIncomplete = !outcome.ok && !outcome.aborted &&
                                    outcome.errorKind == null &&
                                    (outcome.committed || outcome.httpCode == 504),
                            )
                        )
                        com.ribbon.gateway.data.DailyLogStore.record(
                            provider = account.provider,
                            model = model,
                            ok = outcome.ok,
                            elapsedMs = elapsed,
                            reason = outcome.reason,
                            errorKind = outcome.errorKind?.name ?: "",
                            tokens = outcome.totalTokens,
                            tokensIn = outcome.promptTokens,
                            cachedTokens = outcome.cachedTokens,
                            counted = !outcome.aborted &&
                                outcome.errorKind != ErrorKind.RateLimited &&
                                outcome.errorKind != ErrorKind.ModelRateLimited && !(
                                !outcome.ok && outcome.errorKind == null &&
                                    (outcome.committed || outcome.httpCode == 504)),
                            // 警告档：中止 / 上游限流 / 本地未完成，与 RequestRecord 同口径
                            warn = outcome.aborted ||
                                outcome.errorKind == ErrorKind.RateLimited ||
                                outcome.errorKind == ErrorKind.ModelRateLimited ||
                                (!outcome.ok && outcome.errorKind == null &&
                                    (outcome.committed || outcome.httpCode == 504)),
                        )
                        // 原始日志：请求走哪个渠道、哪个账号、耗时多少
                        runtime.addLog(
                            (if (outcome.ok) "OK" else "FAIL") + " " +
                                account.provider + "/" + model +
                                " uid=" + account.uid.take(8) +
                                " " + elapsed + "ms" +
                                if (outcome.reason.isEmpty()) "" else " " + outcome.reason
                        )
                        // 对话失败原因写进 ChannelErrors，账号卡据此显示；
                        // 客户端中止、本地未完成（流截断/总时限到，errorKind=null）不算账号错误
                        val localIncomplete = !outcome.ok && outcome.errorKind == null
                        if (!outcome.ok && !outcome.aborted && !localIncomplete && outcome.reason.isNotEmpty()) {
                            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                                account.provider, account.uid,
                                com.ribbon.gateway.channel.ChannelErrors.CHAT,
                                outcome.reason, outcome.raw,
                            )
                        }

                        // 成功或响应头已写给客户端：不能再重试
                        if (outcome.ok || outcome.committed) break
                        if (outcome.httpCode == 504) {
                            // 上游连响应头都没回（静默黑洞）：按账号故障记一次失败，
                            // 让熔断计数推进——否则这个号下一轮还会被选中，每次都白等
                            // 一个单次上限。响应头已到、只是首帧慢（长思考）不计入，
                            // 避免误伤慢模型。
                            if (outcome.upstreamSilent && !outcome.aborted) {
                                router.reportResult(account, false)
                                probeSettled = true
                                // 上游 25 秒不回响应头 = 当前不响应：写一段短冷却（5 分钟封顶）。
                                // 原来只推熔断计数（要 3 次才熔断），导致同一个号连续超时、每次白等 25 秒。
                                val coolMs = prefsShortCoolMs()
                                pool.update(account.provider, account.uid) { cur ->
                                    val until = (nowLocal() + coolMs)
                                        .coerceAtLeast(cur.rateLimitedUntilMs)
                                    cur.copy(
                                        rateLimitedUntilMs = until,
                                        // 必须写原因：只写冷却的话，账号页与 /v1/status 会把
                                        // 「上游不响应」显示成「限流中」，用户无从判断该等还是该查网络。
                                        lastErrorKind = "UpstreamSilent",
                                        lastErrorMsg = outcome.reason,
                                    )
                                }
                            }
                            // 总时限真的用尽才收口；否则换下一个号继续故障转移。
                            if (com.ribbon.gateway.core.TimeSource.millis() >= deadlineAt) break
                            // 超时不是参数错误、也不是模型不可用，两类计数都打断
                            consecutiveParamErrors = 0
                            goneByProvider.remove(account.provider)
                            continue
                        }
                        // 参数错误多半是我们发错了，换号也一样错；但上游也常把账号级问题
                        // （积分余额不足、权限）塞进 HTTP 400，被分类成 ParamError。
                        // 单个号这样是误判，换号就能好；连续两个号都报参数错误才认定是我们发错了。
                        if (kind == ErrorKind.ParamError) {
                            consecutiveParamErrors++
                            if (consecutiveParamErrors >= 2) break
                            continue
                        }
                        consecutiveParamErrors = 0
                        // Unknown 含 TRAE 4011 access_rejected：上游拒的是请求内容（实测：
                        // 同账号不带某段 system 就通），换号没用。实测一次请求连撞 15 个号全 403，
                        // 白耗账号。连续 2 个号都 Unknown 就认定是请求级问题，直接回客户端。
                        if (kind == ErrorKind.Unknown) {
                            consecutiveUnknown++
                            if (consecutiveUnknown >= 2) break
                            continue
                        }
                        consecutiveUnknown = 0
                        // 渠道对带图请求回明确的图片错误：记住它，之后带图请求不再选它
                        if (reqHasImage && imageUnsupportedCache.looksLikeImageFailure(outcome.reason)) {
                            imageUnsupportedCache.mark(account.provider, com.ribbon.gateway.core.TimeSource.millis())
                        }
                        if (kind == ErrorKind.ModelGone) {
                            // 按渠道分别计：同一渠道两个号都不可用 = 这个渠道没有这个模型，
                            // 记缓存（键用该渠道的上游模型名），本请求跳过它的剩余账号、继续试别的渠道。
                            // 原来是整单收口，跨渠道链会把后面的渠道一起漏掉。
                            val n = (goneByProvider[account.provider] ?: 0) + 1
                            goneByProvider[account.provider] = n
                            if (n >= 2) {
                                modelGoneCache.markGone(
                                    account.provider, model, com.ribbon.gateway.core.TimeSource.millis())
                            }
                        } else {
                            goneByProvider.remove(account.provider)
                        }
                    } finally {
                        // 转发异常尚未结束时按本地未完成收口；已结束则不重复写
                        endFlight(InFlightOutcome.INCOMPLETE, "转发异常")
                        // 未被 onSuccess/onFailure 结算的半开槽统一在此释放：
                        // aborted、无 errorKind、ParamError/ModelGone/Unknown/Queued、异常
                        settleProbe()
                        gate.release(gateKey)
                        serialLock?.unlock()
                    }
                    } finally {
                        // 覆盖 gate 获取前/后的所有出口（含客户端断开 break）
                        settleProbe()
                    }
                }

                val finalOutcome = lastOutcome
                if (finalOutcome == null) {
                    // 没发出去任何请求：记一条熔断跳过再报错
                    runtime.recordRequest(
                        RequestRecord(
                            provider = resolution.provider.orEmpty(),
                            model = modelRaw,
                            ok = false,
                            promptTokens = 0L, completionTokens = 0L,
                            cachedTokens = 0L, totalTokens = 0L, elapsedMs = 0L,
                            error = "所有账号均不可用",
                            groupName = resolution.group?.name.orEmpty(),
                            detail = "候选账号全部被熔断或不可用，未发出请求",
                            breakerSkipped = true,
                            streaming = streaming,
                            requestBody = redactedBody,
                        )
                    )
                    runtime.addLog("熔断跳过 " + modelRaw)
                    com.ribbon.gateway.data.DailyLogStore.record(
                        provider = resolution.provider.orEmpty(), model = modelRaw,
                        ok = false, elapsedMs = 0L, reason = "所有账号均不可用",
                        warn = true,
                    )
                    // 最早恢复时间：取各候选的限流到期 / 风险标记解除 / 模型冷却 / 熔断剩余的最小值
                    val recoverInMs = router.nextReadyDelayMs(
                        ordered, resolution.model, resolution.group,
                        com.ribbon.gateway.core.TimeSource.millis())
                    val recoverHint = if (recoverInMs != null && recoverInMs > 0L) {
                        val minutes = (recoverInMs + 59_999L) / 60_000L
                        if (minutes >= 1L) "约 $minutes 分钟后自动恢复" else "约 1 分钟后自动恢复"
                    } else "稍后自动恢复"
                    writeJson(out, 503, errorJson("no_available_account",
                        if (allNoCredits) "所有账号都无额度(上游返回 0)，充值或等上游发放后再试"
                        else "所有账号暂时不可用(限流/熔断/风控/冷却中)，" +
                            "$recoverHint；可到「问题账号」页查看"))
                    return
                }
                if (finalOutcome.ok || finalOutcome.committed) {
                    // 按「请求」统计：换号后成功也算这个请求成功。
                    // 但 committed 只表示「已经写了客户端」，不代表成功：
                    // 上游截断、流中断、客户端断开都是 committed=true && ok=false，
                    // 原先一律记成功，会让成功率统计失真（客户端断开也算成功）。
                    // 收口仍然照旧（committed 就不重试、不再写 502）。
                    runtime.noteRequestOutcome(finalOutcome.ok, finalOutcome.reason)
                    return
                }
                runtime.noteRequestOutcome(false, finalOutcome.reason)
                // 客户端已断开：不再尝试往关闭的连接写错误响应，避免制造无意义的写失败日志
                if (finalOutcome.aborted || socket.isClosed) return
                // 全部尝试失败且未写客户端：写最终错误
                val type = finalOutcome.errorKind?.name?.lowercase() ?: when {
                    finalOutcome.httpCode == 501 -> "not_implemented"
                    // 本地闸门/排队失败无 errorKind，按限流语义报
                    // 本地闸门/排队满不是上游限流：type 用 server_busy（与线程池满 503 一致），
                    // 避免 SDK 按上游 rate_limited 做退避
                    finalOutcome.httpCode == 429 -> "server_busy"
                    finalOutcome.httpCode == 504 -> "timeout"
                    // 空等预算用完：没有立即可用的号
                    finalOutcome.httpCode == 503 -> "no_available_account"
                    else -> "upstream_error"
                }
                writeJson(out, finalOutcome.httpCode, errorJson(type, finalOutcome.reason))
            }
            path == "/v1/models" && method == "GET" -> {
                // 汇总 ModelCatalog，输出 OpenAI 兼容的 /v1/models 形状；
                // 模型页关掉的模型不输出（显式点名请求仍可路由）。
                val arr = org.json.JSONArray()
                for (key in com.ribbon.gateway.data.ModelCatalog.allKeys()) {
                    if (!modelVisible(key)) continue
                    arr.put(JSONObject().put("id", key).put("object", "model"))
                }
                // 路由组也是一个可请求的模型（group/<组名>），必须列出来——
                // 否则客户端的模型下拉里看不到路由组，只能手打名字。
                // 停用或没有成员的组不列：它们本来就会在解析时报「组内无可用号」。
                for (g in com.ribbon.gateway.data.RoutingGroups.all()) {
                    if (!g.enabled || g.members.isEmpty()) continue
                    arr.put(JSONObject().put("id", g.exposedId).put("object", "model"))
                }
                writeJson(out, 200, JSONObject().put("object", "list").put("data", arr))
            }
            path.startsWith("/v1/models/") && method == "GET" -> {
                val id = runCatching {
                    java.net.URLDecoder.decode(
                        path.removePrefix("/v1/models/").replace("+", "%2B"), "UTF-8")
                }.getOrNull()
                // 路由组与目录里的模型一样可单查（group/<组名>）
                val groupHit = id?.let { raw ->
                    com.ribbon.gateway.data.RoutingGroups.all()
                        .firstOrNull { it.enabled && it.members.isNotEmpty() && it.exposedId == raw }
                }
                if (id.isNullOrEmpty()) {
                    writeJson(out, 400, errorJson("invalid_request", "模型路径编码非法"))
                } else if (groupHit != null ||
                    com.ribbon.gateway.data.ModelCatalog.allKeys().contains(id)
                ) {
                    writeJson(out, 200, JSONObject().put("id", id).put("object", "model"))
                } else {
                    writeJson(out, 404, errorJson("not_found", "模型不存在: $id"))
                }
            }
            path == "/v1/embeddings" -> {
                writeJson(out, 501, errorJson("not_implemented",
                    "本网关暂不支持 embeddings：当前接入的渠道均未提供向量化接口。"))
            }
            path == "/v1/messages" -> {
                writeJson(out, 404, errorJson("not_found",
                    "本网关仅提供 OpenAI 兼容协议(/v1/chat/completions)，不支持 Anthropic /v1/messages。"))
            }
            path == "/v1/status" && method == "GET" -> {
                val now = com.ribbon.gateway.core.TimeSource.millis()
                val snap = pool.all()
                writeJson(out, 200, JSONObject()
                    .put("object", "gateway.status")
                    .put("accounts", snap.size)
                    .put("usable", snap.count { it.enabled && pool.isCredentialUsable(it, now) })
                    .put("quota_limited", snap.count { it.rateLimitedUntilMs > now })
                    .put("policy_blocked", snap.count { it.riskActive(now) })
                    .put("auth_invalid", snap.count { it.authInvalid }))
            }
            path == "/v1/health" && method == "GET" -> {
                val now = com.ribbon.gateway.core.TimeSource.millis()
                val snap = pool.all()
                val usable = snap.count { it.enabled && pool.isCredentialUsable(it, now) }
                writeJson(out, 200, JSONObject()
                    .put("status", if (running && usable > 0) "ok" else "degraded")
                    .put("running", running)
                    .put("port", runtime.port)
                    .put("accounts_total", snap.size)
                    .put("accounts_usable", usable)
                    .put("in_flight", runtime.inFlightSnapshot().size)
                    .put("uptime_ms",
                        if (runtime.startedAt > 0) now - runtime.startedAt else 0)
                    // 调试接口诊断：方便确认开关是否生效（不含敏感信息）
                    .put("debug_switch", debugEnabled())
                    .put("debug_wired", debugApi != null))
            }
            path == "/v1/route" && method == "GET" -> {
                val perProvider = pool.all().groupingBy { it.provider }.eachCount()
                val providers = com.ribbon.gateway.channel.ChannelRegistry.all().map { ch ->
                    JSONObject()
                        .put("id", ch.id)
                        .put("name", ch.displayName)
                        .put("accounts", perProvider[ch.id] ?: 0)
                }
                writeJson(out, 200, JSONObject()
                    .put("note", "本端点只列出渠道与账号分布；具体模型路由在 /v1/models/<model> 查询")
                    .put("providers", org.json.JSONArray(providers)))
            }
            path == "/v1/usage" && method == "GET" -> {
                // 成功/失败用累计计数器，与 total_requests 同口径（不受记录窗口上限影响）
                writeJson(out, 200, JSONObject()
                    .put("total_requests", runtime.totalRequests)
                    .put("success_requests", runtime.successRequests)
                    .put("failed_requests", runtime.failedRequests)
                    .put("total_tokens", runtime.totalTokens)
                    .put("in_tokens", runtime.inTokens)
                    .put("out_tokens", runtime.outTokens)
                    .put("cached_tokens", runtime.cachedTokens))
            }
            path == "/v1/usage/requests" && method == "GET" -> {
                val arr = org.json.JSONArray()
                runtime.records.toList().take(200).forEach { r ->
                    arr.put(JSONObject()
                        .put("model", r.model)
                        .put("provider", r.provider)
                        .put("account", r.accountKey)
                        .put("ok", r.ok)
                        .put("duration_ms", r.elapsedMs)
                        .put("at", r.atMs)
                        .put("error", r.error))
                }
                writeJson(out, 200, JSONObject().put("requests", arr))
            }
            path == "/v1/limit" && method == "GET" -> {
                writeJson(out, 200, JSONObject()
                    .put("limited", false)
                    .put("note", "本网关为单密钥模型，未启用按密钥配额"))
            }
            path == "/healthz" || path == "/" || path == "/health" -> {
                writeJson(out, 200, JSONObject().put("status", if (running) "ok" else "degraded"))
            }
            else -> writeJson(out, 404, errorJson("not_found", "未知路径 $path"))
        }
    }

    /** 读 chunked 请求体；超过上限返回 null。格式非法抛 IOException。 */
    private fun readChunkedBody(input: BufferedInputStream): ByteArray? {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val sizeLine = readLine(input) ?: throw java.io.IOException("chunked 编码不完整")
            val size = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                ?: throw java.io.IOException("非法 chunked 块大小")
            if (size < 0L) throw java.io.IOException("非法 chunked 块大小")
            if (size == 0L) {
                // trailer 段：读到空行为止；限制行数，防止恶意客户端无限发 trailer 拖住 worker
                var trailerLines = 0
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (++trailerLines > 100) throw java.io.IOException("chunked trailer 行数过多")
                }
                break
            }
            if (size > MAX_BODY_BYTES - buf.size()) return null
            var remaining = size
            while (remaining > 0L) {
                val n = input.read(chunk, 0, minOf(remaining, chunk.size.toLong()).toInt())
                if (n < 0) throw java.io.IOException("chunked 编码不完整")
                buf.write(chunk, 0, n)
                remaining -= n
            }
            // 块尾 CRLF
            readLine(input)
        }
        return buf.toByteArray()
    }

    /** 401 后当场续期一次；续期成功返回 true，账号已恢复、不再标凭据失效。 */
    private fun renewAfterAuthInvalid(account: Account): Boolean {
        val renew = renew ?: return false
        val latest = pool.get(account.provider, account.uid) ?: return false
        // 走 AccountStore.renewOne：同号续期锁、锁内重读池、NonCancellable 写回都在那里
        val renewed = runCatching {
            kotlinx.coroutines.runBlocking { renew(latest) }
        }.getOrNull() ?: return false
        pool.update(account.provider, account.uid) { cur ->
            cur.copy(
                accessToken = renewed.accessToken,
                refreshToken = renewed.refreshToken,
                expiresAtMs = renewed.expiresAtMs,
                issuedAtMs = renewed.issuedAtMs,
                refreshExpiresAtMs = renewed.refreshExpiresAtMs,
                // extra 按键合并，不整字段覆盖：各渠道的 refresh() 返回的 extra 可能只带部分键，
                // 整覆盖会丢 device_id / machine_id 等（与 AccountStore.renewOneLocked 同口径）
                extra = if (renewed.extra.length() > 0)
                    org.json.JSONObject(cur.extra.toString()).also { merged ->
                        renewed.extra.keys().forEach { k -> merged.put(k, renewed.extra[k]) }
                    }
                else cur.extra,
                authInvalid = false,
                lastErrorKind = "",
                lastErrorMsg = "",
            )
        } ?: return false
        // 一次性票渠道：新票落盘前进程被杀就丢了
        val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(account.provider)
        if (ch != null && ch.refreshPolicy().oneShot) pool.save()
        return true
    }

    /** 成功请求后清掉账号的上次错误标记。原子读改写。 */
    private fun clearAccountError(account: Account) {
        pool.update(account.provider, account.uid) { latest ->
            // 只清一次性错误；限流/额度/模型类有独立到期字段，保留原因供界面显示
            if (latest.lastErrorKind.isEmpty() || !ErrorClearPolicy.shouldClearOnSuccess(latest.lastErrorKind)) latest
            else latest.copy(lastErrorMsg = "", lastErrorKind = "")
        }
    }

    /**
     * 这类失败**不算账号故障**，不推熔断。
     *
     * - ParamError / ModelGone / Unknown / Queued：请求侧问题、网络抖动或上游排队
     * - RateLimited / ModelRateLimited：writeBackHealth 已写冷却，推熔断是重复惩罚
     * - ClientFingerprint：客户端指纹被拒，是请求侧问题
     * - PolicyBlocked：内容拦截由 PolicyDecision 决定只短冷却；账号级风控也已单独标了
     */
    private fun notAnAccountFailure(kind: ErrorKind): Boolean = when (kind) {
        ErrorKind.ParamError, ErrorKind.ModelGone, ErrorKind.Unknown, ErrorKind.Queued,
        ErrorKind.RateLimited, ErrorKind.ModelRateLimited,
        ErrorKind.ClientFingerprint, ErrorKind.PolicyBlocked -> true
        else -> false
    }

    /**
     * 失败分类写回账号健康字段。原子读改写，防覆盖并发续期。
     * 模型级错误（403/404）只记 lastError，不标凭据失效。
     */
    private fun writeBackHealth(
        account: Account, kind: ErrorKind, reason: String, model: String,
        retryAfterSec: Long = 0L,
        alreadyTriedRenew: Boolean = false,
    ) {
        // 401 先当场续期一次：续期成功说明只是票据过期，不标凭据失效。
        // alreadyTriedRenew：调用方已经试过并失败了，这里不再重复打上游。
        if (kind == ErrorKind.AuthInvalid && !alreadyTriedRenew &&
            renewAfterAuthInvalid(account)) return
        // 401 写回前校验快照：这个请求用旧 token 发出，期间若已被别的路径续期换新，
        // 这个 401 反映的是旧 token 的失效、已经处理过了，不能再把账号标死
        if (kind == ErrorKind.AuthInvalid) {
            val cur = pool.get(account.provider, account.uid)
            if (!com.ribbon.gateway.store.CredentialSnapshot.isStillCurrent(
                    snapshotTok = account.accessToken, snapshotExp = account.expiresAtMs,
                    currentTok = cur?.accessToken, currentExp = cur?.expiresAtMs,
            )) {
                RLog.w("GatewayServer", "401 写回跳过：${account.uid.take(8)} 的凭据已被续期换新")
                return
            }
        }
        val now = com.ribbon.gateway.core.TimeSource.millis()
        val prefs = com.ribbon.gateway.data.StrategyPrefs
        // 上游给了重置时间就按它冷却（不超过本地上限），没给用本地默认
        val raMs = retryAfterSec * 1000L
        // Trae 模型后缀是请求侧别名，冷却键统一用上游基础模型名
        val healthModel = if (account.provider == "trae") model.substringBefore("__") else model
        pool.update(account.provider, account.uid) { latest ->
            when (kind) {
                ErrorKind.AuthInvalid -> {
                    // 续期刚失败时 renewOneLocked 已写「登录已失效，请重新登录」这类真因；
                    // 这里用对话 401 的 reason（HTTP 401: …）覆盖会让用户看不出是票作废还是网络抖动。
                    // 池内已是 AuthInvalid 且带更具体文案时保留。
                    val keepReason = latest.authInvalid &&
                        latest.lastErrorKind == ErrorKind.AuthInvalid.name &&
                        latest.lastErrorMsg.isNotEmpty()
                    latest.copy(
                        authInvalid = true,
                        lastErrorKind = kind.name,
                        lastErrorMsg = if (keepReason) latest.lastErrorMsg else reason,
                    )
                }
                ErrorKind.RateLimited -> latest.copy(
                    rateLimitedUntilMs = (now + (if (raMs > 0) raMs else prefs.rateLimitCooldownMs))
                        .coerceAtMost(now + prefs.accountCooldownCapMs),
                    lastErrorKind = kind.name, lastErrorMsg = reason,
                )
                // 单模型限流只冷却该模型
                ErrorKind.ModelRateLimited -> latest.copy(
                    modelCooldown = latest.modelCooldown +
                        (healthModel to (now + (if (raMs > 0) raMs else prefs.modelCooldownMs))
                            .coerceAtMost(now + prefs.modelCooldownCapMs)),
                    lastErrorKind = kind.name, lastErrorMsg = reason,
                )
                // 额度用尽：整号冷却到本地默认时长，避免每个请求都先撞它一次
                ErrorKind.Quota -> latest.copy(
                    rateLimitedUntilMs = (now + prefs.rateLimitCooldownMs)
                        .coerceAtMost(now + prefs.accountCooldownCapMs),
                    lastErrorKind = kind.name, lastErrorMsg = reason,
                )
                // 策略拦截标风控，沿用限流冷却时长，到期自动解除
                ErrorKind.PolicyBlocked ->
                    if (PolicyDecision.isAccountRisk(reason)) {
                        // 明确指向账号的风控（封禁/非官方客户端等）
                        latest.copy(
                            riskFlagged = true,
                            riskClearAt = (now + prefs.rateLimitCooldownMs)
                                .coerceAtMost(now + prefs.accountCooldownCapMs),
                            lastErrorKind = kind.name, lastErrorMsg = reason,
                        )
                    } else {
                        // 不在 isAccountRisk 关键词里的 PolicyBlocked（如小浣熊的部分拦截）：
                        // 只短冷却，不标风控，免得污染问题账号页。buddy 11140 已改为标风控。
                        latest.copy(
                            rateLimitedUntilMs = (now + minOf(prefs.rateLimitCooldownMs, PolicyDecision.CONTENT_COOLDOWN_CAP_MS))
                                .coerceAtMost(now + prefs.accountCooldownCapMs),
                            lastErrorKind = kind.name, lastErrorMsg = reason,
                        )
                    }
                // Unknown 是网络抖动 / 上游断流 / 排队这类「不是账号的错」：
                // 写 lastErrorKind 会让账号卡挂 24h 红标（渠道的断流错误帧就归这类）。
                // 不记，让账号状态保持干净。
                ErrorKind.Unknown -> latest
                // 其余（含 ModelGone/ParamError）只记错误，不动账号状态
                else -> latest.copy(lastErrorKind = kind.name, lastErrorMsg = reason)
            }
        }
    }

    private fun authorized(headers: Map<String, String>): Boolean {
        val expected = apiKey()
        if (expected.isEmpty()) return true
        val auth = headers["authorization"].orEmpty()
        val bearer = if (auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else ""
        val direct = headers["x-api-key"].orEmpty().trim()
        val exp = expected.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(bearer.toByteArray(Charsets.UTF_8), exp) ||
            MessageDigest.isEqual(direct.toByteArray(Charsets.UTF_8), exp)
    }

    private val MAX_LINE_BYTES = 16 * 1024

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > MAX_LINE_BYTES) throw java.io.IOException("HTTP 行超过长度上限")
        }
        return sb.toString()
    }

    private fun writeJson(out: BufferedOutputStream, status: Int, json: JSONObject) {
        val payload = json.toString().toByteArray(Charsets.UTF_8)
        val head = ("HTTP/1.1 $status ${statusText(status)}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
            .toByteArray(Charsets.US_ASCII)
        out.write(head)
        out.write(payload)
        out.flush()
    }

    private fun errorJson(type: String, message: String): JSONObject =
        JSONObject().put("error", JSONObject()
            .put("message", message)
            .put("type", type)
            .put("param", JSONObject.NULL)
            .put("code", type))

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        404 -> "Not Found"; 411 -> "Length Required"; 413 -> "Payload Too Large"
        429 -> "Too Many Requests"; 499 -> "Client Closed Request"
        500 -> "Internal Server Error"; 501 -> "Not Implemented"
        502 -> "Bad Gateway"; 503 -> "Service Unavailable"
        else -> "Unknown"
    }
}
