package com.ribbon.gateway.server

import kotlinx.coroutines.runBlocking
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.core.RLog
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
    private val port: () -> Int = { 8790 },
    /** 绑定地址供应器，每次 start 读最新值。 */
    private val bindAddress: () -> String = { "127.0.0.1" },
    /** API Key 供应器，每次鉴权读最新值。空串 = 不鉴权。 */
    private val apiKey: () -> String = { "" },
    /** 模型可见性供应器：/v1/models 只输出用户未关闭的模型。默认全可见。 */
    private val modelVisible: (String) -> Boolean = { true },
) {
    companion object {
        /** 请求体上限 32MB。超出直接 413，不读进内存。 */
        const val MAX_BODY_BYTES = 32L * 1024 * 1024

        /** 最大失败重试次数上限。 */
        const val MAX_ATTEMPTS_LIMIT = 100

        /** 默认请求超时（毫秒）。 */
        const val DEFAULT_REQUEST_TIMEOUT_MS = 120_000L

        /** 对冲路被取消后，等它自己收口（释放闸门槽 / 串行锁 / 在途记录）的上限。 */
        private const val HEDGE_JOIN_MS = 5_000L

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

    fun start() {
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
        ) { r, _ ->
            if (r is ConnectionTask) r.reject()
        }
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

    fun stop() {
        // 递增世代，旧 accept 线程随后退出时只关闭自己的 socket
        generation++
        runtime.markStopping()
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
        runtime.markStopped()
    }

    fun isRunning(): Boolean = running

    /** 连接任务；线程池拒绝时直接回 503，不把 handle 放到 accept 线程跑。 */
    private inner class ConnectionTask(private val socket: Socket) : Runnable {
        override fun run() = handle(socket)

        fun reject() {
            socket.use { s ->
                runCatching {
                    s.soTimeout = 3_000
                    val out = BufferedOutputStream(s.getOutputStream())
                    writeJson(out, 503, errorJson("server_busy", "网关繁忙，请稍后重试"))
                }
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

                // 鉴权（/v1/ 下的路由需要 API Key）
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
                route(method, routePath, body, output, headers, query, s)
            } catch (e: Exception) {
                RLog.e("Gateway", "处理请求失败", e)
                if (output.committed) {
                    // 已提交响应：只记录并收口（socket.use 关流），不追加第二套 HTTP 头
                    RLog.w("Gateway", "响应已提交，连接直接关闭")
                } else {
                    runCatching { writeJson(output, 500, errorJson("internal", e.message ?: "error")) }
                }
            }
        }
    }

    private fun route(
        method: String, path: String, body: String,
        out: BufferedOutputStream, headers: Map<String, String>, query: String,
        socket: Socket,
    ) {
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

                // 故障转移：候选预排序一次，游标顺序取号；可重试错误换号
                val attemptLimit = maxAttempts.coerceIn(1, MAX_ATTEMPTS_LIMIT)
                var attempts = 0
                // 连续「参数错误」计数：上游常把账号级问题（额度不足、权限）塞进 HTTP 400，
                // 被分类成 ParamError。单个号这样是误判，换号就能好；连续多个号都这样
                // 才认定确实是我们发错了，快速失败。
                var consecutiveParamErrors = 0
                // 连续「模型不可用」计数：同一个模型在同一个渠道上游不可用时，
                // 换这个渠道的其它账号也一样不可用——试两个确认后就收口，别把号都试一遍
                var consecutiveModelGone = 0
                var lastOutcome: Forwarder.ForwardOutcome? = null
                // 单请求总时限：0 = 不限。超预算后不再开新一轮尝试。
                val budgetMs = requestTimeoutMs
                val deadlineAt = if (budgetMs > 0L)
                    com.ribbon.gateway.core.TimeSource.millis() + budgetMs else Long.MAX_VALUE
                // 单次尝试的上游首帧上限：一个号静默不吃数据时，最多等这么久就判死换号。
                // 不设上限的话（原来直接传剩余总时限），第一个静默的号会把整段预算耗光，
                // 循环回到 while 头就撞上 deadlineAt，客户端等满总时限也换不到号。
                val attemptFirstFrameCapMs =
                    com.ribbon.gateway.data.StrategyPrefs.attemptFirstFrameMs
                fun attemptFirstFrameMs(atMs: Long): Long {
                    val left = if (budgetMs > 0L) (deadlineAt - atMs).coerceAtLeast(1L)
                        else Long.MAX_VALUE
                    return minOf(left, attemptFirstFrameCapMs).coerceAtLeast(1L)
                }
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
                // 主路与对冲路共用一本候选账本：同一个号不会被两路同时取走
                val ledger = CandidateLedger(ordered.map { it.provider + "/" + it.uid })
                var candidateCursor = 0
                var stickyChanged = false
                var stickyExpectedOnRollback = prevSticky

                // ── 对冲选号：从没试过的候选里挑一个，只做「不发请求」的本地过滤 ──
                // 这里**不**认领：闸门/熔断没放行时对冲发不出去，认领了就会把这个号
                // 从主路的故障转移候选里白白扣掉（实测踩过：闸门占不到槽 → 主路
                // 换号时已无候选可试）。认领放到对冲线程真正发请求之前。
                fun pickHedgeAccount(): Account? {
                    val untried = ledger.untried().toSet()
                    for (cand in ordered) {
                        val key = cand.provider + "/" + cand.uid
                        if (key !in untried) continue
                        if (!cand.isAvailable) continue
                        if (cand.modelCooling(router.modelFor(cand, resolution))) continue
                        return cand
                    }
                    return null
                }

                // ── 对冲路：一条完整的「占槽 → 发请求 → 记账 → 释放」独立腿 ──
                // 资源全部在本线程内获取并在本线程 finally 里恰好释放一次；
                // 被取消时（主路先到）由这里的 finally 兜底，不依赖请求线程收尾。
                fun runHedgeLeg(
                    hedgeAccount: Account,
                    legOut: BufferedOutputStream,
                    coordinator: HedgeCoordinator,
                    outcomeRef: java.util.concurrent.atomic.AtomicReference<Forwarder.ForwardOutcome?>,
                    accountRef: java.util.concurrent.atomic.AtomicReference<Account?>,
                    attemptNo: Int,
                ) {
                    val breaker = com.ribbon.gateway.data.Breakers.default
                        .breakerFor(hedgeAccount.provider, hedgeAccount.uid)
                    val breakerOk = breaker.allowRequest()
                    var probeSettled = false
                    fun settleProbe() {
                        if (!probeSettled) {
                            probeSettled = true
                            runCatching { breaker.releaseProbe() }
                        }
                    }
                    val gate = com.ribbon.gateway.data.Gate.gate
                    val gateKey = com.ribbon.gateway.data.Gate.key(
                        hedgeAccount.provider, hedgeAccount.uid)
                    // 占不到槽位就不对冲：绝不把 maxPerAccount / maxGlobal 打爆
                    val gateOk = gate.tryAcquire(gateKey)
                    val channel = com.ribbon.gateway.channel.ChannelRegistry
                        .byId(hedgeAccount.provider) as? com.ribbon.gateway.channel.ChatChannel
                    val hedgeModel = router.modelFor(hedgeAccount, resolution)
                    var serialLock: java.util.concurrent.locks.ReentrantLock? = null
                    if (channel != null && channel.serializeUpstream && breakerOk && gateOk) {
                        val l = serializeLockOf(hedgeAccount.provider, hedgeModel)
                        if (l.tryLock()) serialLock = l
                    }
                    val permit = HedgePolicy.Permit(
                        gateAcquired = gateOk,
                        breakerAllows = breakerOk,
                        modelCooling = hedgeAccount.modelCooling(hedgeModel),
                        serializeLockFree = channel == null || !channel.serializeUpstream ||
                            serialLock != null,
                        accountAvailable = hedgeAccount.isAvailable,
                    )
                    if (channel == null || !HedgePolicy.allowedToSend(permit)) {
                        // 任何一关没过：把已经拿到的东西原样还回去，不发对冲
                        serialLock?.unlock()
                        if (gateOk) gate.release(gateKey)
                        settleProbe()
                        return
                    }
                    // 真正要发对冲了才认领这个号：闸门/熔断/冷却没放行时不能扣掉主路的候选
                    if (!ledger.claim(hedgeAccount.provider + "/" + hedgeAccount.uid)) {
                        serialLock?.unlock()
                        if (gateOk) gate.release(gateKey)
                        settleProbe()
                        return
                    }
                    val flightId = runtime.beginInFlight(
                        providerId = hedgeAccount.provider,
                        model = hedgeModel,
                        accountUid = hedgeAccount.uid,
                        streaming = streaming,
                        requestedModel = modelRaw,
                        groupId = resolution.group?.id.orEmpty(),
                        candidateKeys = ordered.map { it.provider + "/" + it.uid },
                    )
                    var flightEnded = false
                    fun endFlight(outcome: InFlightOutcome, reason: String) {
                        if (!flightEnded) {
                            flightEnded = true
                            runtime.endInFlight(flightId, outcome, reason)
                        }
                    }
                    try {
                        runtime.updateInFlightPhase(flightId, InFlightPhase.REQUESTING)
                        accountRef.set(hedgeAccount)
                        val legJob = kotlinx.coroutines.Job()
                        coordinator.registerHedgeCancel { legJob.cancel() }
                        val started = com.ribbon.gateway.core.TimeSource.millis()
                        val firstMs = attemptFirstFrameMs(started)
                        // 两路共用一个 JSONObject 会互相改写（渠道会 applyDefaults），各自拷一份
                        val bodyCopy = JSONObject(json.toString()).put("model", hedgeModel)
                        val r = try {
                            runBlocking(legJob) {
                                forwarder.forward(
                                    channel, hedgeAccount, bodyCopy, legOut,
                                    firstFrameTimeoutMs = if (streaming) firstMs else 0L,
                                    headerTimeoutMs = firstMs,
                                    onUpstreamStream = { s -> coordinator.registerHedgeStream(s) },
                                )
                            }
                        } catch (c: kotlinx.coroutines.CancellationException) {
                            // 主路先到，对冲路被取消：本地中止，不是上游故障
                            Forwarder.ForwardOutcome(
                                false, 504, reason = "对冲路已取消（主路先到）", aborted = true)
                        }
                        outcomeRef.set(r)
                        val lost = coordinator.primaryWon()
                        val kind = r.errorKind
                        if (!lost) {
                            if (r.ok) {
                                router.reportResult(hedgeAccount, true)
                                probeSettled = true
                                clearAccountError(hedgeAccount)
                                runtime.hitAccount(hedgeAccount.uid, hedgeAccount.provider)
                            } else if (!r.aborted && kind != null &&
                                kind != ErrorKind.ParamError && kind != ErrorKind.ModelGone &&
                                kind != ErrorKind.Unknown && kind != ErrorKind.Queued
                            ) {
                                router.reportResult(hedgeAccount, false)
                                probeSettled = true
                            }
                            if (!r.ok && !r.aborted && kind != null) {
                                writeBackHealth(hedgeAccount, kind, r.reason, hedgeModel,
                                    r.retryAfterSec)
                            }
                        }
                        val elapsed = com.ribbon.gateway.core.TimeSource.millis() - started
                        endFlight(
                            when {
                                r.ok -> InFlightOutcome.SUCCEEDED
                                r.aborted || lost -> InFlightOutcome.INCOMPLETE
                                r.committed && r.errorKind != null -> InFlightOutcome.FAILED
                                r.committed -> InFlightOutcome.INCOMPLETE
                                else -> InFlightOutcome.FAILED
                            },
                            r.reason,
                        )
                        runtime.recordRequest(
                            RequestRecord(
                                provider = hedgeAccount.provider,
                                model = hedgeModel,
                                ok = r.ok,
                                promptTokens = r.promptTokens,
                                completionTokens = r.completionTokens,
                                cachedTokens = r.cachedTokens,
                                totalTokens = r.totalTokens,
                                elapsedMs = elapsed,
                                atMs = started,
                                error = if (r.ok) "" else r.reason,
                                accountKey = hedgeAccount.provider + "/" + hedgeAccount.uid,
                                groupName = resolution.group?.name.orEmpty(),
                                detail = if (lost) "对冲落败（主路先到）" else r.reason,
                                account = hedgeAccount.nickname.ifEmpty { hedgeAccount.uid },
                                attempts = attemptNo,
                                streaming = streaming,
                                aborted = lost || r.aborted,
                                rateLimited = r.errorKind == ErrorKind.RateLimited ||
                                    r.errorKind == ErrorKind.ModelRateLimited,
                                localIncomplete = !r.ok && !r.aborted && !lost &&
                                    r.errorKind == null &&
                                    (r.committed || r.httpCode == 504),
                            )
                        )
                        com.ribbon.gateway.data.DailyLogStore.record(
                            provider = hedgeAccount.provider,
                            model = hedgeModel,
                            ok = r.ok,
                            elapsedMs = elapsed,
                            reason = if (lost) "对冲落败（主路先到）" else r.reason,
                            errorKind = r.errorKind?.name ?: "",
                            tokens = r.totalTokens,
                            cachedTokens = r.cachedTokens,
                            counted = !lost && !r.aborted &&
                                r.errorKind != ErrorKind.RateLimited &&
                                r.errorKind != ErrorKind.ModelRateLimited && !(
                                !r.ok && r.errorKind == null &&
                                    (r.committed || r.httpCode == 504)),
                            warn = lost || r.aborted ||
                                r.errorKind == ErrorKind.RateLimited ||
                                r.errorKind == ErrorKind.ModelRateLimited ||
                                (!r.ok && r.errorKind == null &&
                                    (r.committed || r.httpCode == 504)),
                        )
                        runtime.addLog(
                            (if (r.ok) "OK" else if (lost) "HEDGE-LOST" else "FAIL") + " " +
                                hedgeAccount.provider + "/" + hedgeModel +
                                " uid=" + hedgeAccount.uid.take(8) +
                                " " + elapsed + "ms 对冲" +
                                if (r.reason.isEmpty()) "" else " " + r.reason
                        )
                        if (!lost && !r.ok && !r.aborted && r.reason.isNotEmpty()) {
                            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                                hedgeAccount.provider, hedgeAccount.uid,
                                com.ribbon.gateway.channel.ChannelErrors.CHAT,
                                r.reason,
                            )
                        }
                    } finally {
                        endFlight(InFlightOutcome.INCOMPLETE, "对冲路收口")
                        settleProbe()
                        gate.release(gateKey)
                        serialLock?.unlock()
                    }
                }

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
                        // 账本与对冲路共用：对冲路已取走的号不再重复尝试。
                        // 注意「是否已试过」仍按原来的语义——pick 拒绝（冷却/熔断）的号不算试过，
                        // 睡醒后还能再选，所以认领放在 pick 成功之后。
                        if (nextKey !in ledger.untried()) continue
                        val picked = router.pick(
                            candidates = listOf(next),
                            sessionKey = pickSession,
                            strategy = effectiveStrategy,
                            groupKey = resolution.group?.id.orEmpty(),
                            group = resolution.group,
                            requestedModel = resolution.model,
                        )
                        stickyExpectedOnRollback = router.stickyOf(pickSession)
                        // 认领失败 = 对冲路刚把这个号取走：让给对冲路，换下一个候选
                        if (picked != null && ledger.claim(nextKey)) {
                            pickedAccount = picked
                            break
                        }
                    }
                    if (pickedAccount == null) {
                        if (!ledger.hasUntried()) break
                        // 睡到最近冷却/熔断到期再选；无事件且永久不可用才收口
                        val now = com.ribbon.gateway.core.TimeSource.millis()
                        val readyIn = router.nextReadyDelayMs(
                            ordered, resolution.model, resolution.group, now)
                        if (readyIn == null && ordered.none { it.isAvailable }) break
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
                            val waitUntil = com.ribbon.gateway.core.TimeSource.millis() + cappedWaitMs
                            while (!acquired &&
                                com.ribbon.gateway.core.TimeSource.millis() < waitUntil &&
                                !socket.isClosed && !socket.isInputShutdown && !socket.isOutputShutdown
                            ) {
                                runCatching { Thread.sleep(200L) }
                                acquired = gate.tryAcquire(gateKey)
                            }
                            waitedMs += cappedWaitMs
                        }
                    }
                    if (socket.isClosed || socket.isInputShutdown || socket.isOutputShutdown) {
                        // 客户端已断开：并发槽与半开槽都要还（后者由外层 finally 兜底）
                        if (acquired) gate.release(gateKey)
                        return
                    }
                    if (!acquired) {
                        // alt 按在途负载升序，先试最空闲的号
                        val altCandidates = ordered.filter {
                            (it.provider + "/" + it.uid) in ledger.untried()
                        }.sortedBy { gate.inFlightOf(com.ribbon.gateway.data.Gate.key(it.provider, it.uid)) }
                        for (alt in altCandidates) {
                            if (!alt.isAvailable) continue
                            // 换 alt 也要过冷却与熔断：目标模型冷却中或熔断打开的号不换
                            val altModel = router.modelFor(alt, resolution)
                            if (alt.modelCooling(altModel)) continue
                            val breaker = com.ribbon.gateway.data.Breakers.default
                                .breakerFor(alt.provider, alt.uid)
                            if (!breaker.allowRequest()) continue
                            val altKey = com.ribbon.gateway.data.Gate.key(alt.provider, alt.uid)
                            val altGateOk = gate.tryAcquire(altKey)
                            if (altGateOk && ledger.claim(alt.provider + "/" + alt.uid)) {
                                // 原 picked 号的试探请求未发出，释放其半开槽
                                com.ribbon.gateway.data.Breakers.default
                                    .breakerFor(account.provider, account.uid).releaseProbe()
                                account = alt
                                probeBreaker = com.ribbon.gateway.data.Breakers.default
                                    .breakerFor(alt.provider, alt.uid)
                                gateKey = altKey
                                acquired = true
                                // 这里**不**写粘性：请求还没发出去，写了就会让 stickyChanged
                                // 变 true，把末尾的 rollbackSticky 挡掉——一旦这次尝试失败
                                // （或被下面的模型冷却/排队超时 continue 掉），会话就永久粘在
                                // 一个从没成功过的号上。成功路径会在写回处按实际发请求的号
                                // 更新粘性，失败路径则回滚到原映射。
                                break
                            }
                            if (altGateOk) {
                                // 槽位拿到了但号刚被对冲路取走：槽位必须还回去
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
                            false, 429, reason = "并发已满，请稍后重试")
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
                            false, 501, reason = "渠道「${account.provider}」不支持对话")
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
                        lastOutcome = Forwarder.ForwardOutcome(
                            false, 429, reason = "模型「$model」冷却中，请稍后重试")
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
                            val got = lock.tryLock(queueMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                            waitedMs += queueMs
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
                        attempts++
                        // 转发到上游（Forwarder 是 suspend，在线程里用 runBlocking 桥接）。
                        // 流式预算只限首帧前；非流式保留整段总时限。
                        val startedAt = com.ribbon.gateway.core.TimeSource.millis()
                        // 单次尝试的上游首帧上限 = min(剩余总时限, 单次上限)：
                        // 一个静默的号最多耗掉一个单次上限，剩下的预算留给后面的号。
                        val attemptFirstMs = attemptFirstFrameMs(startedAt)
                        // ── 对冲：主路首帧超过触发延迟还没回，就并发再发一个号 ──
                        // 对冲路不占 maxAttempts（attempts 不变），同样要过闸门 / 熔断 / 冷却；
                        // 谁先写出首帧谁占住客户端响应流，另一路被真正取消。
                        val hedgeDelayMs = HedgePolicy.effectiveDelayMs(
                            com.ribbon.gateway.data.StrategyPrefs.hedgeDelayMs, attemptFirstMs)
                        val coordinator = if (hedgeDelayMs > 0L && ledger.hasUntried())
                            HedgeCoordinator(out, hedgeDelayMs) else null
                        val primaryOut = coordinator?.primaryOutput() ?: out
                        val hedgeOutcomeRef =
                            java.util.concurrent.atomic.AtomicReference<Forwarder.ForwardOutcome?>(null)
                        val hedgeAccountRef =
                            java.util.concurrent.atomic.AtomicReference<Account?>(null)
                        val primaryJob = kotlinx.coroutines.Job()
                        val attemptNo = attempts
                        // 对冲路是否胜出 / 它的最终结果（主路落败时由它收口）
                        var hedgeWon = false
                        var hedgeFinal: Forwarder.ForwardOutcome? = null
                        if (coordinator != null) {
                            coordinator.registerPrimaryCancel { primaryJob.cancel() }
                            coordinator.start {
                                val trig = HedgePolicy.Trigger(
                                    delayMs = hedgeDelayMs,
                                    elapsedMs =
                                        com.ribbon.gateway.core.TimeSource.millis() - startedAt,
                                    firstFrameClaimed = coordinator.arbiter.claimed,
                                    primarySettled = false,
                                    alreadyLaunched = coordinator.hedgeLaunched(),
                                    hasCandidate = ledger.hasUntried(),
                                    clientGone = socket.isClosed || socket.isInputShutdown ||
                                        socket.isOutputShutdown,
                                )
                                if (!HedgePolicy.shouldConsider(trig)) return@start false
                                val cand = pickHedgeAccount() ?: return@start false
                                coordinator.launchHedgeIfActive { legOut ->
                                    runHedgeLeg(cand, legOut, coordinator, hedgeOutcomeRef,
                                        hedgeAccountRef, attemptNo)
                                }
                            }
                        }
                        val outcome = try {
                            if (streaming) {
                                runBlocking(primaryJob) {
                                    forwarder.forward(channel, account, json, primaryOut,
                                        firstFrameTimeoutMs = attemptFirstMs,
                                        onUpstreamStream = { s ->
                                            coordinator?.registerPrimaryStream(s)
                                        })
                                }
                            } else if (budgetMs > 0L) {
                                val left = (deadlineAt - startedAt).coerceAtLeast(1L)
                                val r = runBlocking(primaryJob) {
                                    kotlinx.coroutines.withTimeoutOrNull(left) {
                                        forwarder.forward(channel, account, json, primaryOut,
                                            headerTimeoutMs = attemptFirstMs,
                                            onUpstreamStream = { s ->
                                                coordinator?.registerPrimaryStream(s)
                                            })
                                    }
                                }
                                r ?: Forwarder.ForwardOutcome(
                                    false, 504,
                                    reason = "单请求总时限已到（" + (budgetMs / 1000) + " 秒）")
                            } else {
                                runBlocking(primaryJob) {
                                    forwarder.forward(channel, account, json, primaryOut,
                                        headerTimeoutMs = attemptFirstMs,
                                        onUpstreamStream = { s ->
                                            coordinator?.registerPrimaryStream(s)
                                        })
                                }
                            }
                        } catch (lost: HedgeLostException) {
                            // 对冲路先写出首帧：主路落败，客户端已由对冲路应答
                            Forwarder.ForwardOutcome(
                                false, 200, reason = "对冲落败（对冲路先到）", aborted = true)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            Forwarder.ForwardOutcome(
                                false, 504, reason = "主路已取消（对冲路先到）", aborted = true)
                        }
                        // 主路收尾：定时器作废；对冲路按主路结果决定「等它」还是「取消它」
                        if (coordinator != null) {
                            coordinator.markPrimarySettled()
                            if (coordinator.hedgeLaunched()) {
                                if (outcome.ok || outcome.committed) {
                                    // 主路已应答：对冲路必须真正取消，不留连接与闸门槽
                                    coordinator.cancelHedge()
                                    coordinator.joinHedge(HEDGE_JOIN_MS)
                                } else if (!coordinator.joinHedge(
                                        if (budgetMs > 0L)
                                            (deadlineAt -
                                                com.ribbon.gateway.core.TimeSource.millis())
                                                .coerceAtLeast(0L)
                                        else attemptFirstFrameCapMs)) {
                                    // 对冲路没在预算内收口：强制取消，资源由它自己的 finally 释放
                                    coordinator.cancelHedge()
                                    coordinator.joinHedge(HEDGE_JOIN_MS)
                                }
                                hedgeWon =
                                    coordinator.arbiter.owner() == HedgeCoordinator.HEDGE
                                val ho = hedgeOutcomeRef.get()
                                if (hedgeWon) {
                                    // 对冲路胜出：它已经写了客户端，主路只能收口（记账后 break）
                                    val ha = hedgeAccountRef.get()
                                    if (ho != null && ho.ok && ha != null) {
                                        router.writeSticky(pickSession,
                                            ha.provider + "/" + ha.uid)
                                        stickyChanged = true
                                    }
                                    hedgeFinal = ho ?: Forwarder.ForwardOutcome(
                                        false, 200, reason = "对冲路已应答", committed = true)
                                }
                            }
                        }
                        val elapsed = com.ribbon.gateway.core.TimeSource.millis() - startedAt
                        endFlight(
                            when {
                                outcome.ok -> InFlightOutcome.SUCCEEDED
                                // 对冲路先到：主路是本地中止，不算上游故障
                                hedgeWon -> InFlightOutcome.INCOMPLETE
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
                        lastOutcome = if (hedgeWon) hedgeFinal!! else outcome

                        // 熔断与账号健康：本地失败（无 errorKind）、客户端中止与参数/模型类错误不计账号
                        val kind = outcome.errorKind
                        if (hedgeWon) {
                            // 对冲路先到：主路落败，不写账号健康、不推熔断（它不是上游故障）
                        } else if (outcome.ok) {
                            router.reportResult(account, true)
                            probeSettled = true
                            clearAccountError(account)
                            runtime.hitAccount(account.uid, account.provider)
                            // 成功号写回粘性：并发闸门换号后以实际发请求的号为准
                            router.writeSticky(pickSession, account.provider + "/" + account.uid)
                            stickyChanged = true
                        } else if (!outcome.aborted && kind != null &&
                            kind != ErrorKind.ParamError && kind != ErrorKind.ModelGone &&
                            kind != ErrorKind.Unknown && kind != ErrorKind.Queued
                        ) {
                            // Unknown/Queued 是网络抖动或上游排队，不是账号故障，不推熔断
                            router.reportResult(account, false)
                            probeSettled = true
                        }
                        if (!hedgeWon && !outcome.ok && !outcome.aborted && kind != null) {
                            writeBackHealth(account, kind, outcome.reason, model,
                                outcome.retryAfterSec)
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
                        // 对话失败原因写进 ChannelErrors，账号卡据此显示；客户端中止不算账号错误
                        if (!outcome.ok && !outcome.aborted && outcome.reason.isNotEmpty()) {
                            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                                account.provider, account.uid,
                                com.ribbon.gateway.channel.ChannelErrors.CHAT,
                                outcome.reason,
                            )
                        }

                        // 成功或响应头已写给客户端：不能再重试
                        if (hedgeWon || outcome.ok || outcome.committed) break
                        if (outcome.httpCode == 504) {
                            // 上游连响应头都没回（静默黑洞）：按账号故障记一次失败，
                            // 让熔断计数推进——否则这个号下一轮还会被选中，每次都白等
                            // 一个单次上限。响应头已到、只是首帧慢（长思考）不计入，
                            // 避免误伤慢模型。
                            if (outcome.upstreamSilent && !outcome.aborted) {
                                router.reportResult(account, false)
                                probeSettled = true
                            }
                            // 总时限真的用尽才收口；否则换下一个号继续故障转移。
                            if (com.ribbon.gateway.core.TimeSource.millis() >= deadlineAt) break
                            // 超时不是参数错误，打断「连续参数错误」的计数
                            consecutiveParamErrors = 0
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
                        if (kind == ErrorKind.ModelGone) {
                            consecutiveModelGone++
                            if (consecutiveModelGone >= 2) break
                        } else {
                            consecutiveModelGone = 0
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
                        // 覆盖 gate 获取前/后的所有出口（含 447 客户端断开 return）
                        settleProbe()
                    }
                }

                // 本请求没主动改粘性时才回滚；CAS 防止覆盖并发会话的新映射
                fun rollbackStickyIfNeeded() {
                    if (!stickyChanged) {
                        router.rollbackSticky(pickSession, prevSticky, stickyExpectedOnRollback)
                    }
                }
                val finalOutcome = lastOutcome
                if (finalOutcome == null) {
                    // 没发出去任何请求：恢复原粘性映射，记一条熔断跳过再报错
                    rollbackStickyIfNeeded()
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
                        )
                    )
                    runtime.addLog("熔断跳过 " + modelRaw)
                    com.ribbon.gateway.data.DailyLogStore.record(
                        provider = resolution.provider.orEmpty(), model = modelRaw,
                        ok = false, elapsedMs = 0L, reason = "所有账号均不可用",
                        warn = true,
                    )
                    writeJson(out, 503, errorJson("no_available_account",
                        "所有账号均不可用（熔断或限流中）"))
                    return
                }
                if (finalOutcome.ok || finalOutcome.committed) return
                // 全部尝试失败且未写客户端：回滚粘性映射，写最终错误
                rollbackStickyIfNeeded()
                val type = finalOutcome.errorKind?.name?.lowercase() ?: when {
                    finalOutcome.httpCode == 501 -> "not_implemented"
                    // 本地闸门/排队失败无 errorKind，按限流语义报
                    finalOutcome.httpCode == 429 -> "rate_limited"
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
                writeJson(out, 200, JSONObject().put("object", "list").put("data", arr))
            }
            path.startsWith("/v1/models/") && method == "GET" -> {
                val id = runCatching {
                    java.net.URLDecoder.decode(
                        path.removePrefix("/v1/models/").replace("+", "%2B"), "UTF-8")
                }.getOrNull()
                if (id.isNullOrEmpty()) {
                    writeJson(out, 400, errorJson("invalid_request", "模型路径编码非法"))
                } else if (com.ribbon.gateway.data.ModelCatalog.allKeys().contains(id)) {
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
                    "本网关仅提供 OpenAI 兼容协议（/v1/chat/completions），不支持 Anthropic /v1/messages。"))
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
                        if (runtime.startedAt > 0) now - runtime.startedAt else 0))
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
                        .put("account", r.accountKey)
                        .put("ok", r.ok)
                        .put("duration_ms", r.elapsedMs)
                        .put("at", r.atMs))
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
        while (true) {
            val sizeLine = readLine(input) ?: throw java.io.IOException("chunked 编码不完整")
            val size = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                ?: throw java.io.IOException("非法 chunked 块大小")
            if (size < 0L) throw java.io.IOException("非法 chunked 块大小")
            if (size == 0L) {
                // trailer 段：读到空行为止
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                }
                break
            }
            if (size > MAX_BODY_BYTES - buf.size()) return null
            var remaining = size
            val chunk = ByteArray(8192)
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
        val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(account.provider)
            as? com.ribbon.gateway.channel.CredentialChannel ?: return false
        val caps = com.ribbon.gateway.channel.capabilitiesOf(ch)
        if (!caps.supportsRefresh) return false
        val latest = pool.get(account.provider, account.uid) ?: return false
        if (latest.refreshToken.isEmpty()) return false
        val renewed = runCatching {
            kotlinx.coroutines.runBlocking { ch.refresh(latest) }
        }.getOrNull() ?: return false
        pool.update(account.provider, account.uid) { cur ->
            cur.copy(
                accessToken = renewed.accessToken,
                refreshToken = renewed.refreshToken,
                expiresAtMs = renewed.expiresAtMs,
                issuedAtMs = renewed.issuedAtMs,
                refreshExpiresAtMs = renewed.refreshExpiresAtMs,
                extra = renewed.extra,
                authInvalid = false,
                lastErrorKind = "",
                lastErrorMsg = "",
            )
        } ?: return false
        if (caps.refresh?.oneShot == true) pool.save()
        return true
    }

    /** 成功请求后清掉账号的上次错误标记。原子读改写。 */
    private fun clearAccountError(account: Account) {
        pool.update(account.provider, account.uid) { latest ->
            if (latest.lastErrorMsg.isEmpty() && latest.lastErrorKind.isEmpty()) latest
            else latest.copy(lastErrorMsg = "", lastErrorKind = "")
        }
    }

    /**
     * 失败分类写回账号健康字段。原子读改写，防覆盖并发续期。
     * 模型级错误（403/404）只记 lastError，不标凭据失效。
     */
    private fun writeBackHealth(
        account: Account, kind: ErrorKind, reason: String, model: String,
        retryAfterSec: Long = 0L,
    ) {
        // 401 先当场续期一次：续期成功说明只是票据过期，不标凭据失效
        if (kind == ErrorKind.AuthInvalid && renewAfterAuthInvalid(account)) return
        val now = com.ribbon.gateway.core.TimeSource.millis()
        val prefs = com.ribbon.gateway.data.StrategyPrefs
        // 上游给了重置时间就按它冷却（不超过本地上限），没给用本地默认
        val raMs = retryAfterSec * 1000L
        // Trae 模型后缀是请求侧别名，冷却键统一用上游基础模型名
        val healthModel = if (account.provider == "trae") model.substringBefore("__") else model
        pool.update(account.provider, account.uid) { latest ->
            when (kind) {
                ErrorKind.AuthInvalid -> latest.copy(
                    authInvalid = true,
                    lastErrorKind = kind.name, lastErrorMsg = reason,
                )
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
                ErrorKind.PolicyBlocked -> latest.copy(
                    riskFlagged = true,
                    riskClearAt = (now + prefs.rateLimitCooldownMs)
                        .coerceAtMost(now + prefs.accountCooldownCapMs),
                    lastErrorKind = kind.name, lastErrorMsg = reason,
                )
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
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"; 501 -> "Not Implemented"
        502 -> "Bad Gateway"; 503 -> "Service Unavailable"
        else -> "Unknown"
    }
}
