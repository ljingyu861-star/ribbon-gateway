package com.ribbon.gateway.server

import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.redactForDisplay
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.SseParser
import kotlinx.coroutines.ensureActive
import com.ribbon.gateway.store.Account
import java.io.BufferedOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * 上游转发：调渠道 chat 发请求，流式逐帧转发 / 非流式聚合成 JSON，
 * 提取 usage 计数随结果回传；失败返回结构化结果，错误响应由调用方写。
 */
class Forwarder {

    /** 非流式聚合上限：整段 JSON 与 SSE 聚合正文共用 32MB，超出即中止防 OOM。 */
    private val maxAggregateBytes = 32L * 1024L * 1024L

    /**
     * 单条流式请求的硬上限（1 小时）：正常对话远达不到，但上游若持续发心跳/慢速数据
     * 却永不结束，没有上限就会永久占住 worker（池只有 64 个）。
     */
    private val maxStreamDurationMs = 60L * 60L * 1000L

    /** 偏好未 attach 时的流式静默超时兜底（毫秒），与 StrategyPrefs 的默认值 120 秒一致。 */
    private val defaultStreamIdleMs = 120_000L

    /** 上游响应超过聚合上限。 */
    private class ResponseTooLarge : java.io.IOException("上游响应超过大小上限")

    /** 有界读取：累计超过 [maxBytes] 立即抛 [ResponseTooLarge]，由调用方关流中止。 */
    private fun readBounded(stream: java.io.InputStream, maxBytes: Long): ByteArray {
        val sink = java.io.ByteArrayOutputStream(16 * 1024)
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n.toLong()
            if (total > maxBytes) throw ResponseTooLarge()
            sink.write(buf, 0, n)
        }
        return sink.toByteArray()
    }

    /**
     * 首帧超时看门狗 / 空闲看门狗 / 客户端写看门狗共用：到期主动关流，解除底层阻塞读取。
     *
     * 不能用单线程：所有请求的首帧关流任务、空闲检测、客户端写看门狗都排在这一个线程上，
     * 而 `stream.close()` 在坏网络上可能阻塞数秒——一个慢 close 会让其它几十个流的
     * 超时保护整体延后，等于临时放大所有超时，极端情况退化成死等。
     */
    private val timeoutScheduler = java.util.concurrent.Executors.newScheduledThreadPool(4) { r ->
        Thread(r, "forwarder-timeout").apply { isDaemon = true }
    }

    private fun scheduleStreamClose(
        stream: java.io.InputStream,
        delayMs: Long,
    ): java.util.concurrent.ScheduledFuture<*>? {
        if (delayMs <= 0L) return null
        return timeoutScheduler.schedule(
            { runCatching { stream.close() } },
            delayMs,
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
    }

    /** 转发结果，调用方据此记录统计与决定是否换号重试。 */
    data class ForwardOutcome(
        val ok: Boolean,
        val httpCode: Int,
        val errorKind: com.ribbon.gateway.channel.ErrorKind? = null,
        val reason: String = "",
        val promptTokens: Long = 0L,
        val completionTokens: Long = 0L,
        val cachedTokens: Long = 0L,
        val totalTokens: Long = 0L,
        /** 响应头已写给客户端。true 时不能再重试或补写错误响应。 */
        val committed: Boolean = false,
        /** 客户端断开导致的中止（写客户端 IOException），不是上游故障。 */
        val aborted: Boolean = false,
        /** 上游失败响应的原文（脱敏后），排障用；不写给客户端。 */
        val raw: String = "",
        /** 上游限流重置提示（秒）；写回冷却时取 min(该值, 本地上限)。 */
        val retryAfterSec: Long = 0L,
        /**
         * 上游在**响应头阶段**就静默超时（连接建立后一个字节都没回）。
         * 这是账号侧故障（号被上游挂死/黑洞），调用方可以据此换号并计入熔断；
         * 响应头已到、只是首帧慢（长思考）不算，避免误伤慢模型。
         */
        val upstreamSilent: Boolean = false,
    )

    /** 上游 usage 计数。 */
    private data class Usage(
        val prompt: Long,
        val completion: Long,
        val cached: Long,
        val total: Long,
    ) {
        companion object {
            /** 从 usage JSON 提取计数，兼容 OpenAI 与 DeepSeek 的缓存字段。 */
            fun from(o: JSONObject): Usage {
                val prompt = o.optLong("prompt_tokens", 0L)
                val completion = o.optLong("completion_tokens", 0L)
                val cached = o.optJSONObject("prompt_tokens_details")?.optLong("cached_tokens", 0L)
                    ?: o.optLong("prompt_cache_hit_tokens", 0L)
                val total = o.optLong("total_tokens", prompt + completion)
                return Usage(prompt, completion, cached, total)
            }
        }
    }

    /** 错误分类 → 对外 HTTP 码：载荷里没有原始状态码时按分类反推。 */
    private fun httpCodeOf(kind: com.ribbon.gateway.channel.ErrorKind): Int = when (kind) {
        com.ribbon.gateway.channel.ErrorKind.AuthInvalid -> 401
        com.ribbon.gateway.channel.ErrorKind.RateLimited,
        com.ribbon.gateway.channel.ErrorKind.ModelRateLimited,
        com.ribbon.gateway.channel.ErrorKind.Queued -> 429
        com.ribbon.gateway.channel.ErrorKind.Quota -> 402
        com.ribbon.gateway.channel.ErrorKind.PolicyBlocked -> 403
        else -> 502
    }

    /**
     * 判定一帧/一段 JSON 是否错误载荷：error 对象、非空 error_code、
     * 或无 choices 时的非 0 数字 code。返回 (kind, message, httpCode)，非错误返回 null。
     * httpCode 优先取载荷自带的 4xx/5xx 状态码，否则按分类反推。
     */
    private fun errorPayloadOf(o: JSONObject, raw: String): Triple<com.ribbon.gateway.channel.ErrorKind, String, Int>? {
        val errObj = o.optJSONObject("error") ?: (o.opt("error") as? String)
            ?.trim()?.takeIf { it.isNotEmpty() && it != "null" && it != "false" }
            ?.let { org.json.JSONObject().put("message", it) }
        val errorCode = o.optString("error_code").takeIf { it.isNotEmpty() && it != "null" }
        val bizCode = if (!o.has("choices") && o.has("code")) {
            when (val c = o.opt("code")) {
                is Number -> c.toInt().takeIf { it != 0 }
                is String -> c.trim().toIntOrNull()?.takeIf { it != 0 }
                else -> null
            }
        } else null
        if (errObj == null && errorCode == null && bizCode == null) return null
        // Qoder 10605 = 上游排队：必须保留 Queued 分类，对外 429 而不是 200
        val qoderQueued = bizCode == 10605 ||
            (errObj?.opt("code") as? Number)?.toInt() == 10605 ||
            errObj?.optString("code")?.trim() == "10605" ||
            errorCode == "10605"
        val kind = if (qoderQueued) com.ribbon.gateway.channel.ErrorKind.Queued
            else ErrorClassifier.classify(200, raw)
        val msg = errObj?.optString("message")?.takeIf { it.isNotEmpty() }
            ?: o.optString("error_msg").takeIf { it.isNotEmpty() }
            ?: o.optString("message").takeIf { it.isNotEmpty() }
            ?: o.optString("msg").takeIf { it.isNotEmpty() }
            ?: "上游返回错误"
        val embedded = listOfNotNull(
            bizCode,
            (errObj?.opt("code") as? Number)?.toInt(),
            errObj?.optString("code")?.trim()?.toIntOrNull(),
            (o.opt("status") as? Number)?.toInt(),
            (o.opt("status_code") as? Number)?.toInt(),
        ).firstOrNull { it in 400..599 }
        return Triple(kind, msg, embedded ?: httpCodeOf(kind))
    }

    /**
     * 转发一次对话请求。
     *
     * 成功路径把响应写进 [out]；失败路径不写 [out]，由调用方决定重试或写错误。
     *
     * 上游是否还活着只按「静默多久」判定（[com.ribbon.gateway.data.StrategyPrefs.streamIdleTimeoutMs]），
     * **不设首帧超时**：上游起沙箱、深度思考这类正常慢响应首帧可能要十几秒，
     * 按首帧限时会把它们误判成上游故障并换号重试。
     */
    suspend fun forward(
        channel: ChatChannel,
        account: Account,
        body: JSONObject,
        out: BufferedOutputStream,
        socket: java.net.Socket? = null,
    ): ForwardOutcome {
        val wantStream = body.optBoolean("stream", false)
        val startedAt = TimeSource.millis()
        // 静默兜底：总时限设成不限时（0）时也必须有上限。否则上游接受连接后
        // 不回数据会永久占住 worker，客户端什么都收不到——连接池被耗干后
        // 整个网关表现为「没有任何反应」。
        // 静默兜底：上游接受连接后一直不回数据会永久占住 worker，
        // 客户端什么都收不到——连接池被耗干后整个网关表现为「没有任何反应」。
        // 只保留这一条：按「静默多久」判定，不按「首帧必须多久到」判定，
        // 后者会把上游起沙箱、深度思考这类正常慢响应误判成故障。
        val idleMs = runCatching {
            com.ribbon.gateway.data.StrategyPrefs.streamIdleTimeoutMs
        }.getOrNull() ?: defaultStreamIdleMs
        val result = channel.chat(account, body)
        // 登记上游流：落败的那一路要靠它被真正取消（关流解除阻塞读）。
        // 登记必须在任何读取之前——对冲仲裁可能在响应头刚到时就已判出胜负。
        // 非流式读取受外层总时限控制：Job 结束时关闭上游流，读完后解绑
        val nonStreamBinding = (result as? ChatResult.Streaming)
            ?.takeIf { !wantStream }
            ?.let { streaming ->
                // 非流式：到总时限直接关上游流解除阻塞读；正常读完由 Job 完成回调取消定时并关流
                val budgetMs = runCatching {
                    com.ribbon.gateway.data.StrategyPrefs.requestTimeoutMs
                }.getOrNull() ?: 0L
                val closeTask = if (budgetMs > 0L) scheduleStreamClose(streaming.stream, budgetMs) else null
                kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                    ?.invokeOnCompletion {
                        closeTask?.cancel(false)
                        runCatching { streaming.stream.close() }
                    }
            }
        try {
        when (result) {
            is ChatResult.Streaming -> {
                // 上游可能回非流式 JSON（contentType 不是 event-stream），按普通 JSON 处理
                val isSse = result.contentType?.contains("event-stream", ignoreCase = true) == true
                if (!isSse) {
                    val closeTask = scheduleStreamClose(result.stream, idleMs)
                    val text = try {
                        kotlinx.coroutines.withTimeoutOrNull(idleMs) {
                            readBounded(result.stream, maxAggregateBytes).toString(Charsets.UTF_8)
                        }
                    } catch (e: ResponseTooLarge) {
                        runCatching { result.stream.close() }
                        RLog.w("Forwarder", "上游非流式响应超过 32MB 上限，已中止")
                        return ForwardOutcome(false, 502, reason = "上游响应超过大小上限(32MB)，已中止")
                    } catch (e: Exception) {
                        runCatching { result.stream.close() }
                        RLog.e("Forwarder", "读取非流式响应失败", e)
                        return ForwardOutcome(false, 502, reason = "读取上游响应失败")
                    }
                    closeTask?.cancel(false)
                    if (text == null) {
                        runCatching { result.stream.close() }
                        return ForwardOutcome(false, 504, reason = "上游静默超时(${idleMs / 1000} 秒无数据)")
                    }
                    runCatching { result.stream.close() }
                    val parsed = runCatching { JSONObject(text) }.getOrNull()
                    // 200 里夹带错误 JSON（error / error_code / 非 0 code）按失败处理，不当正文转发
                    val errPayload = parsed?.let { errorPayloadOf(it, text) }
                    if (errPayload != null) {
                        return ForwardOutcome(false, errPayload.third, errPayload.first, errPayload.second)
                    }
                    // 空体、非 JSON、或缺少 choices 的其它 JSON（如 {"code":0,"data":...}）：
                    // 都不能当成功正文交给客户端。否则网关会把它当成功、清掉账号错误与
                    // 模型不可用缓存，还把非法 completion 原样返回给调用方。
                    if (parsed == null || parsed.optJSONArray("choices") == null) {
                        return ForwardOutcome(false, 502, reason = "上游返回了无法识别的响应：缺少 choices")
                    }
                    val usage = parsed.optJSONObject("usage")?.let { Usage.from(it) }
                    try {
                        if (wantStream) {
                            // 客户端要 SSE 但上游回普通 JSON：转成标准 chunk + [DONE]
                            val head = ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/event-stream; charset=utf-8\r\n" +
                                "Cache-Control: no-cache\r\nConnection: close\r\n\r\n")
                                .toByteArray(Charsets.US_ASCII)
                            out.write(head)
                            out.write(toSseFrame(completionToStreamChunk(parsed).toString()))
                            out.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                            out.flush()
                        } else {
                            writeJsonResponse(out, text)
                        }
                    } catch (io: java.io.IOException) {
                        RLog.w("Forwarder", "客户端断开，停止转发")
                        return clientAbortOutcome(usage)
                    }
                    return ForwardOutcome(
                        true, 200, committed = true,
                        promptTokens = usage?.prompt ?: 0L,
                        completionTokens = usage?.completion ?: 0L,
                        cachedTokens = usage?.cached ?: 0L,
                        totalTokens = usage?.total ?: 0L,
                    )
                }
                // 客户端要非流式：把上游 SSE 聚合成一个 chat.completion JSON
                if (!wantStream) {
                    return aggregate(result, body, out)
                }
                // SSE 响应头延迟到首帧写出：首帧前的错误还能换号重试。
                val head = ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/event-stream; charset=utf-8\r\n" +
                    "Cache-Control: no-cache\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)

                // 逐帧转发；带 usage 的帧顺手提取 token 计数。
                // 首帧前先判错：还没写响应头时错误可换号重试；写出后只能透传并标失败。
                // 活动时间在 parser 之前声明：注释/空行心跳也刷新，长思考不被 idle 误杀。
                val lastActivity = java.util.concurrent.atomic.AtomicLong(TimeSource.millis())
                val parser = SseParser()
                val events = parser.parse(result.stream) {
                    lastActivity.set(TimeSource.millis())
                }.iterator()
                // 流式分支不受单请求总时限约束（GatewayServer 对 streaming 直接 runBlocking），
                // 长回答不会被总时限掐断。这里绑 Job 完成回调关上游流，覆盖的是：
                // 客户端断开 / 空闲看门狗触发 / forward 异常退出——这些路径上协程被取消，
                // 但阻塞中的 stream.read() 不响应取消，不关流上游连接会一直挂着。
                // 回调只在 forward 返回后触发（读循环就在这个 Job 里），不会中断正在进行的读取。
                val streamCloseOnCancel = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                    ?.invokeOnCompletion { runCatching { result.stream.close() } }
                // 不再预等首帧：上游起沙箱、深度思考等场景下首帧可能要十几秒，
                // 预等首帧会把正常的长思考误判成上游故障。
                // 上游是否还活着交给下面的空闲看门狗（streamIdleTimeoutMs）判定。
                var interrupted = false
                // 看门狗主动关流的具体原因（跨线程写：看门狗线程写，读循环线程读）
                val abortReason = java.util.concurrent.atomic.AtomicReference("")
                // 跨线程可见：心跳线程与客户端写看门狗都在别的线程读这两个值，
                // 普通局部 var 没有 happens-before 边，理论上会一直读到旧值
                // （心跳永远不发 → 退化成「思考中突然中断」）。
                val clientGone = java.util.concurrent.atomic.AtomicBoolean(false)
                val headWritten = java.util.concurrent.atomic.AtomicBoolean(false)
                var doneSeen = false
                // 网关补发 [DONE] 时置 true；与上游真正发来的 [DONE]（doneSeen）分开记，
                // 否则会掩盖「中途错误帧 + finish_reason 但上游没发 DONE」这种半截流。
                var doneSynthesized = false
                // 上游给过的 finish_reason：有些渠道（如千问办公）发完它就直接关流、
                // 从不发 [DONE]。只认 [DONE] 会把完整回答判成截断。
                var finishReason = ""
                var failKind: com.ribbon.gateway.channel.ErrorKind? = null
                var failReason = ""
                var contentAfterError = false
                // 中途错误帧先缓冲、不立即写客户端：上游偶发在错误帧后继续正常出字并 [DONE]，
                // 立刻透传会让客户端在完整回答前多收一个 error。看到后续 choices 帧就丢弃缓冲；
                // 流结束仍没有任何内容才把缓冲的错误帧写出（见循环后 flushBufferedError）。
                var bufferedErrorFrame: String? = null
                var usage: Usage? = null
                // 首帧后的 idle 看门狗：上游静默超过预算即关流，解除阻塞读；
                // 客户端断开由写失败分支关流。预算走 streamIdleTimeoutMs，
                // 与总时限解耦——总时限设成不限时也不能把看门狗一起关掉，
                // 否则移动网络 NAT 回收的静默死连会永久占住 worker。
                val idleWatchdog = timeoutScheduler.scheduleWithFixedDelay(
                    {
                        if (TimeSource.millis() - lastActivity.get() > idleMs) {
                            RLog.w("Forwarder", "上游流静默超过 ${idleMs}ms，主动关流")
                            abortReason.compareAndSet("", "上游静默超过 " + (idleMs / 1000) + " 秒无数据，已主动断开")
                            runCatching { result.stream.close() }
                        }
                    },
                    idleMs, (idleMs / 2L).coerceAtLeast(1_000L),
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                )
                // 单条流的绝对上限：持续有心跳/慢速数据但永不结束的上游连接也不能永久占 worker
                val maxDurationWatchdog = timeoutScheduler.schedule(
                    {
                        RLog.w("Forwarder", "流式请求超过 ${maxStreamDurationMs / 60_000} 分钟上限，主动关流")
                        abortReason.compareAndSet("", "流式请求超过 " + (maxStreamDurationMs / 60_000) + " 分钟上限，已主动断开")
                        runCatching { result.stream.close() }
                    },
                    maxStreamDurationMs,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                )
                // 给客户端的心跳：上游思考期给客户端的是空白，客户端/代理的空闲超时
                // 会先断开（表现为「思考中突然中断」）。上游静默满 15 秒就写一行 SSE 注释。
                // 与读上游并行：读线程阻塞在 read 上时也要能按时写心跳。
                val lastClientWrite = java.util.concurrent.atomic.AtomicLong(TimeSource.millis())
                // 把缓冲的中途错误帧真正写给客户端（流已结束、之后没有正常内容时才调用）。
                // 必须先于 [DONE]（上游的或网关补发的）写出，否则客户端会先收到 [DONE] 再收到 error。
                fun flushBufferedError() {
                    val pending = bufferedErrorFrame ?: return
                    bufferedErrorFrame = null
                    if (!headWritten.get() || clientGone.get()) return
                    try {
                        synchronized(out) {
                            out.write(toSseFrame(pending))
                            out.flush()
                        }
                        lastClientWrite.set(TimeSource.millis())
                    } catch (io: java.io.IOException) {
                        RLog.w("Forwarder", "客户端断开，缓冲的错误帧未写出")
                        clientGone.set(true)
                    }
                }
                val heartbeatStop = java.util.concurrent.atomic.AtomicBoolean(false)
                val heartbeatThread = Thread({
                    while (!heartbeatStop.get()) {
                        runCatching { Thread.sleep(5_000) }
                        if (heartbeatStop.get()) break
                        val now = TimeSource.millis()
                        if (!StreamHeartbeat.shouldSend(headWritten.get(), lastActivity.get(), lastClientWrite.get(), now)) continue
                        try {
                            synchronized(out) {
                                out.write(": keep-alive\n\n".toByteArray(Charsets.US_ASCII))
                                out.flush()
                            }
                            lastClientWrite.set(TimeSource.millis())
                        } catch (io: java.io.IOException) {
                            // 客户端已断开：关上游流让读循环退出，由它按「客户端断开」收口
                            RLog.w("Forwarder", "写心跳失败，客户端已断开")
                            runCatching { result.stream.close() }
                            break
                        }
                    }
                }, "stream-heartbeat").apply { isDaemon = true; start() }
                // 客户端写看门狗：写客户端没有任何超时能打断（soTimeout 只约束读）。
                // 客户端停读时 TCP 窗口写满，write 永久阻塞 → worker、闸门槽、串行锁、
                // 熔断试探槽全部泄漏，64 个 worker 占满后网关整体无响应。
                // 按「距上次成功写客户端多久」判定，关 socket 解除阻塞写。
                val writeWatchdog = if (socket != null) timeoutScheduler.scheduleWithFixedDelay(
                    {
                        if (ClientWriteWatchdog.shouldAbort(
                                headWritten.get(), lastClientWrite.get(), clientGone.get(),
                                TimeSource.millis())) {
                            RLog.w("Forwarder", "客户端超过 " +
                                (ClientWriteWatchdog.STALL_MS / 1000) + " 秒未读，关连接解除阻塞写")
                            runCatching { socket.close() }
                        }
                    },
                    ClientWriteWatchdog.CHECK_INTERVAL_MS, ClientWriteWatchdog.CHECK_INTERVAL_MS,
                    java.util.concurrent.TimeUnit.MILLISECONDS,
                ) else null
                try {
                    for (event in events) {
                        lastActivity.set(TimeSource.millis())
                        if (event.isDone) {
                            doneSeen = true
                            // 写 [DONE] 时客户端可能已断开：归 clientGone，不能记成「转发中断」
                            try {
                                synchronized(out) {
                                    flushBufferedError()
                                    if (!headWritten.get()) {
                                        out.write(head)
                                        headWritten.set(true)
                                    }
                                    out.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                                    out.flush()
                                }
                                lastClientWrite.set(TimeSource.millis())
                            } catch (io: java.io.IOException) {
                                RLog.w("Forwarder", "客户端断开，[DONE] 未写出")
                                clientGone.set(true)
                            }
                            break
                        }
                        if (!event.isEmpty) {
                            val frame = runCatching { JSONObject(event.data) }.getOrNull()
                            if (frame != null) {
                                frame.optJSONObject("usage")?.let { usage = Usage.from(it) }
                                if (finishReason.isEmpty()) {
                                    finishReason = StreamEnding.finishReasonOf(frame)
                                }
                                val errPayload = errorPayloadOf(frame, event.data)
                                if (errPayload != null && !headWritten.get()) {
                                    // 错误先到且未写头：按失败返回，调用方换号
                                    return ForwardOutcome(
                                        false, errPayload.third, errPayload.first, errPayload.second,
                                    )
                                }
                                if (errPayload != null) {
                                    failKind = errPayload.first
                                    failReason = errPayload.second
                                    contentAfterError = false
                                    bufferedErrorFrame = event.data
                                } else if (failKind != null && frame.has("choices")) {
                                    // 错误帧之后又来了正常内容，正常 [DONE] 结束则不算账号故障
                                    contentAfterError = true
                                    bufferedErrorFrame = null
                                }
                                // 错误帧不透传：先缓冲（首个错误帧），等流结束再决定写不写
                                if (errPayload != null) {
                                    continue
                                }
                            }
                            // 写客户端与读上游分开捕获：写失败 = 客户端断开（中止）
                            try {
                                synchronized(out) {
                                    if (!headWritten.get()) {
                                        out.write(head)
                                        out.flush()
                                        headWritten.set(true)
                                    }
                                    out.write(toSseFrame(event.data))
                                    out.flush()
                                }
                                lastClientWrite.set(TimeSource.millis())
                            } catch (io: java.io.IOException) {
                                RLog.w("Forwarder", "客户端断开，停止转发")
                                clientGone.set(true)
                                break
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    RLog.e("Forwarder", "流式转发中断", e)
                    interrupted = true
                } finally {
                    heartbeatStop.set(true)
                    heartbeatThread.interrupt()
                    idleWatchdog?.cancel(false)
                    maxDurationWatchdog?.cancel(false)
                    writeWatchdog?.cancel(false)
                    streamCloseOnCancel?.dispose()
                    runCatching { result.stream.close() }
                }
                // 客户端断开优先于「上游未返回内容」：首帧写客户端就抛 IOException 时
                // headWritten 仍是 false，若先判 !headWritten 会返回 committed=false，
                // 调用方会换下一个号继续发上游请求——客户端已经不在了，白烧重试预算与上游额度。
                if (clientGone.get()) {
                    return ForwardOutcome(
                        false, 200, reason = "客户端断开",
                        promptTokens = usage?.prompt ?: 0L,
                        completionTokens = usage?.completion ?: 0L,
                        cachedTokens = usage?.cached ?: 0L,
                        totalTokens = usage?.total ?: 0L,
                        committed = true, aborted = true,
                    )
                }
                if (!headWritten.get()) {
                    // 上游一帧都没给：未写客户端，按失败处理可换号
                    return ForwardOutcome(false, 502, reason = "上游未返回内容")
                }
                val ending = StreamEnding.of(doneSeen, finishReason, interrupted, clientGone.get())
                // 缓冲的中途错误帧：流已结束且之后再没有正常内容，才真正写给客户端。
                // 写出前响应头必须已发（headWritten=false 时该路径已在循环内提前 return 换号）。
                flushBufferedError()
                // 上游给了 finish_reason 就说明它认为回答已结束，只是没发 [DONE]：
                // 由网关补发 [DONE]，客户端才能正常收尾（否则每次都收到一个错误帧）。
                if (ending == StreamEnding.End.NORMAL && !doneSeen) {
                    try {
                        synchronized(out) {
                            if (!headWritten.get()) {
                                out.write(head)
                                headWritten.set(true)
                            }
                            out.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                            out.flush()
                        }
                        lastClientWrite.set(TimeSource.millis())
                        doneSynthesized = true
                        RLog.i("Forwarder", "上游给了 finish_reason=$finishReason 未发 [DONE]，已补发")
                    } catch (io: java.io.IOException) {
                        RLog.w("Forwarder", "补发 [DONE] 失败，客户端已断开")
                        clientGone.set(true)
                    }
                    // 补发时客户端已断开：必须按 aborted 收口。
                    // 否则 ending 早在补发前就算成了 NORMAL，后面 ok=true、reason=""，
                    // 网关会把它当成功（记成功、写粘性、清熔断），而客户端根本没收到 [DONE]。
                    // 与另两条断开路径（上游发 [DONE] 写失败、普通帧写失败）同一口径。
                    if (clientGone.get()) {
                        return ForwardOutcome(
                            false, 200, reason = "客户端断开",
                            promptTokens = usage?.prompt ?: 0L,
                            completionTokens = usage?.completion ?: 0L,
                            cachedTokens = usage?.cached ?: 0L,
                            totalTokens = usage?.total ?: 0L,
                            committed = true, aborted = true,
                        )
                    }
                }
                // 干净 EOF、既没 [DONE] 也没 finish_reason = 上游截断：不补 DONE、不记成功。
                // 标本地未完成（errorKind=null），committed=true，由调用方只收口不重试。
                var truncatedReason = ""
                if (ending == StreamEnding.End.TRUNCATED) {
                    truncatedReason = "上游流截断(未收到 [DONE])"
                    RLog.w("Forwarder", truncatedReason)
                }
                // 流没有正常结束（截断或中断）：关连接前给客户端写一个错误帧，
                // 否则客户端收到的正文是半截的、却无从知道是被截断了。不加 [DONE]。
                // 上游已发过错误帧（已缓冲并将写出）则不再补 stream_truncated：
                // 否则客户端收到两个 error 却没有 [DONE]。
                val abnormalEnd = (truncatedReason.isNotEmpty() || interrupted) && failKind == null
                if (abnormalEnd && StreamTruncation.shouldWriteErrorFrame(headWritten.get(), doneSeen, clientGone.get())) {
                    val reason = when {
                        truncatedReason.isNotEmpty() -> truncatedReason
                        else -> "上游流中断"
                    }
                    try {
                        synchronized(out) {
                            out.write(StreamTruncation.errorFrame(reason).toByteArray(Charsets.UTF_8))
                            out.flush()
                        }
                    } catch (io: java.io.IOException) {
                        RLog.w("Forwarder", "写截断错误帧失败，客户端已断开")
                    }
                }
                // 中途错误但后续有正常内容并正常结束：视为恢复，不写账号健康
                // 只认上游真正发来的 [DONE]；网关补发的不算，否则半截流会被当成功
                if (doneSeen && !doneSynthesized && contentAfterError) {
                    failKind = null
                    failReason = ""
                }
                // ok 与 ending 同一口径：只有正常结束且没有中途错误帧才算成功
                val ok = ending == StreamEnding.End.NORMAL && failKind == null
                return ForwardOutcome(
                    ok, 200,
                    errorKind = failKind,
                    reason = when {
                        ending == StreamEnding.End.INTERRUPTED ->
                            abortReason.get().ifEmpty { "流式转发中断" }
                        truncatedReason.isNotEmpty() -> truncatedReason
                        failKind != null -> failReason
                        else -> ""
                    },
                    promptTokens = usage?.prompt ?: 0L,
                    completionTokens = usage?.completion ?: 0L,
                    cachedTokens = usage?.cached ?: 0L,
                    totalTokens = usage?.total ?: 0L,
                    committed = true,
                )
            }
            is ChatResult.Failed -> {
                // code=-1 表示没走到网络层（DNS/连接失败），对外映射成 502
                val httpCode = if (result.code < 0) 502 else result.code
                // Retry-After 可能是秒数或 HTTP 日期，只认纯数字秒
                val raSec = result.retryAfter?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                return ForwardOutcome(false, httpCode, result.kind, result.message,
                    retryAfterSec = raSec,
                    raw = result.raw.redactForDisplay())
            }
        }
        } finally {
            nonStreamBinding?.dispose()
        }
    }

    /**
     * 把上游 SSE 帧聚合成一个 OpenAI chat.completion JSON 写给客户端。
     * content 逐帧拼接，usage 取最后一个带 usage 的帧。
     */
    private suspend fun aggregate(
        result: ChatResult.Streaming,
        body: JSONObject,
        out: BufferedOutputStream,
    ): ForwardOutcome {
        val parser = SseParser()
        // 非流式聚合同样要有静默兜底：总时限设成不限时的时候，上游静默死连
        // 会让这次聚合永久阻塞，worker 也跟着被占住。
        val idleMs = runCatching {
            com.ribbon.gateway.data.StrategyPrefs.streamIdleTimeoutMs
        }.getOrNull() ?: defaultStreamIdleMs
        val lastActivity = java.util.concurrent.atomic.AtomicLong(TimeSource.millis())
        val idleWatchdog = timeoutScheduler.scheduleWithFixedDelay(
            {
                if (TimeSource.millis() - lastActivity.get() > idleMs) {
                    RLog.w("Forwarder", "聚合期上游静默超过 ${idleMs}ms，主动关流")
                    runCatching { result.stream.close() }
                }
            },
            idleMs, (idleMs / 2L).coerceAtLeast(1_000L),
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
        // 每个 choice 独立聚合；工具调用按 (choiceIndex, index) 分组，
        // 同一 index 出现新 id 即开始新调用段，避免拼出非法 JSON。
        class ToolAcc {
            var id = ""
            var name = ""
            val args = StringBuilder()
        }
        class ChoiceAcc {
            var role = "assistant"
            val content = StringBuilder()
            val reasoning = StringBuilder()
            var finishReason = ""
            val tools = LinkedHashMap<Int, MutableList<ToolAcc>>()
        }
        val choices = LinkedHashMap<Int, ChoiceAcc>()
        // 聚合字节预算（UTF-8 字节）：content/reasoning/tool arguments 合计超 32MB 即中止
        var aggregateBytes = 0L
        fun charge(part: String) {
            if (part.isNotEmpty()) aggregateBytes += part.toByteArray(Charsets.UTF_8).size.toLong()
        }
        var id = ""
        var model = body.optString("model")
        var created = 0L
        var usage: JSONObject? = null
        var doneSeen = false
        try {
            for (event in parser.parse(result.stream) { lastActivity.set(TimeSource.millis()) }) {
                // 总时限取消（withTimeoutOrNull）时尽快让出：Job 绑定的关流
                // 负责解除底层阻塞读；每个事件边界再主动检查取消状态。
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (event.isDone) {
                    doneSeen = true
                    break
                }
                if (event.isEmpty) continue
                val frame = runCatching { JSONObject(event.data) }.getOrNull() ?: continue
                // 流里夹带的错误帧（error / error_code / 非 0 code）按失败返回，
                // 此时还没写客户端，可以换号重试
                val errPayload = errorPayloadOf(frame, event.data)
                if (errPayload != null) {
                    return ForwardOutcome(false, errPayload.third, errPayload.first, errPayload.second)
                }
                if (id.isEmpty()) id = frame.optString("id")
                frame.optString("model").takeIf { it.isNotEmpty() }?.let { model = it }
                if (created == 0L) created = frame.optLong("created")
                frame.optJSONObject("usage")?.let { usage = it }
                val frameChoices = frame.optJSONArray("choices")
                if (frameChoices != null) {
                    for (ci in 0 until frameChoices.length()) {
                        val choice = frameChoices.optJSONObject(ci) ?: continue
                        val choiceIndex = choice.optInt("index", ci)
                        val acc = choices.getOrPut(choiceIndex) { ChoiceAcc() }
                        val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
                        if (delta != null) {
                            delta.optString("role").takeIf { it.isNotEmpty() }?.let { acc.role = it }
                            // JSONObject.optString 对 JSON null 返回字面 "null"，要显式判空
                            val contentPart = if (delta.isNull("content")) "" else delta.optString("content")
                            val reasoningPart =
                                if (delta.isNull("reasoning_content")) "" else delta.optString("reasoning_content")
                            acc.content.append(contentPart)
                            acc.reasoning.append(reasoningPart)
                            charge(contentPart)
                            charge(reasoningPart)

                            delta.optJSONArray("tool_calls")?.let { calls ->
                                for (i in 0 until calls.length()) {
                                    val tc = calls.optJSONObject(i) ?: continue
                                    val idx = tc.optInt("index", i)
                                    val segments = acc.tools.getOrPut(idx) { mutableListOf() }
                                    val newId = tc.optString("id")
                                    // 真正的新 id 才开新段；同一 id 在后续分片重复出现只续拼 arguments。
                                    // 原条件漏了 !=：上游每帧都带同一 id 时会把一次工具调用拆成两段坏 JSON。
                                    if (segments.isEmpty() ||
                                        (newId.isNotEmpty() && newId != segments.last().id)
                                    ) {
                                        segments.add(ToolAcc())
                                    }
                                    val seg = segments.last()
                                    if (newId.isNotEmpty()) seg.id = newId
                                    val fn = tc.optJSONObject("function")
                                    fn?.optString("name")?.takeIf { it.isNotEmpty() }
                                        ?.let { seg.name = it }
                                    val argPart = fn?.optString("arguments").orEmpty()
                                    if (argPart.isNotEmpty()) {
                                        seg.args.append(argPart)
                                        charge(argPart)
                                    }
                                }
                            }
                        }
                        choice.optString("finish_reason")
                            .takeIf { it.isNotEmpty() && it != "null" }?.let { acc.finishReason = it }
                    }
                }
                if (aggregateBytes > maxAggregateBytes) {
                    RLog.w("Forwarder", "上游 SSE 聚合超过 32MB 上限，已中止")
                    return ForwardOutcome(false, 502, reason = "上游响应超过大小上限(32MB)，已中止")
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 取消（总时限/客户端断开）不是账号故障：交给外层 504/中止口径
            throw e
        } catch (e: Exception) {
            RLog.e("Forwarder", "聚合读取上游流失败", e)
            return ForwardOutcome(false, 502, reason = "读取上游响应失败")
        } finally {
            idleWatchdog.cancel(false)
            runCatching { result.stream.close() }
        }
        // EOF 但没 [DONE] = 截断：不算成功；聚合尚未写客户端，可 failover
        if (!doneSeen && choices.values.none { it.finishReason.isNotEmpty() }) {
            return ForwardOutcome(false, 502, reason = "上游流截断(未收到 [DONE])")
        }
        // 只有 usage 帧（choices 恒空）的退化流：hasContent=false 但 usage 非空会漏过下面的检查，
        // 最终写出 choices:[] 的「成功」补全——标准客户端拿到空 choices 会直接报错。
        // 没有可用的 choice 一律按失败收口，允许调用方换号。
        if (choices.isEmpty()) {
            return ForwardOutcome(false, 502, reason = "上游未返回内容(choices 为空)")
        }
        val hasContent = choices.values.any {
            it.content.isNotEmpty() || it.reasoning.isNotEmpty() || it.tools.isNotEmpty()
        }
        if (!hasContent && usage == null) {
            return ForwardOutcome(false, 502, reason = "上游未返回内容")
        }
        val outChoices = JSONArray()
        choices.keys.sorted().forEach { choiceIndex ->
            val acc = choices.getValue(choiceIndex)
            // content 与 tool_calls 并存，不再互相吞掉
            val message = JSONObject()
                .put("role", acc.role)
                .put("content", acc.content.toString())
            if (acc.reasoning.isNotEmpty()) {
                message.put("reasoning_content", acc.reasoning.toString())
            }
            var finishReason = acc.finishReason.ifEmpty { "stop" }
            if (acc.tools.isNotEmpty()) {
                val calls = JSONArray()
                acc.tools.keys.sorted().forEach { idx ->
                    acc.tools.getValue(idx).forEachIndexed { segIdx, seg ->
                        calls.put(JSONObject()
                            .put("id", seg.id.ifEmpty { "call_${choiceIndex}_${idx}_$segIdx" })
                            .put("type", "function")
                            .put("function", JSONObject()
                                .put("name", seg.name)
                                .put("arguments", seg.args.toString())))
                    }
                }
                message.put("tool_calls", calls)
                // 上游没给 finish_reason 时按工具调用收尾
                if (acc.finishReason.isEmpty()) finishReason = "tool_calls"
            }
            outChoices.put(JSONObject()
                .put("index", choiceIndex)
                .put("message", message)
                .put("finish_reason", finishReason))
        }
        val completion = JSONObject()
            .put("id", id.ifEmpty { "chatcmpl-" + java.util.UUID.randomUUID() })
            .put("object", "chat.completion")
            .put("created", if (created > 0L) created else TimeSource.millis() / 1000)
            .put("model", model)
            .put("choices", outChoices)
        usage?.let { completion.put("usage", it) }
        val u = usage?.let { Usage.from(it) }
        try {
            writeJsonResponse(out, completion.toString())
        } catch (io: java.io.IOException) {
            RLog.w("Forwarder", "客户端断开，停止转发")
            return clientAbortOutcome(u)
        }
        return ForwardOutcome(
            true, 200, committed = true,
            promptTokens = u?.prompt ?: 0L,
            completionTokens = u?.completion ?: 0L,
            cachedTokens = u?.cached ?: 0L,
            totalTokens = u?.total ?: 0L,
        )
    }

    /** 非流式写客户端时断开，与 SSE 使用同一 committed/aborted 口径。 */
    private fun clientAbortOutcome(usage: Usage?) = ForwardOutcome(
        false, 200, reason = "客户端断开",
        promptTokens = usage?.prompt ?: 0L,
        completionTokens = usage?.completion ?: 0L,
        cachedTokens = usage?.cached ?: 0L,
        totalTokens = usage?.total ?: 0L,
        committed = true, aborted = true,
    )

    /** SSE 帧序列化：多行 data 每个物理行都带 `data: ` 前缀。 */
    private fun toSseFrame(data: String): ByteArray =
        (data.split('\n').joinToString("") { "data: $it\n" } + "\n")
            .toByteArray(Charsets.UTF_8)

    /** 普通 chat.completion JSON → chat.completion.chunk（message 改 delta）。 */
    private fun completionToStreamChunk(o: JSONObject): JSONObject {
        val chunk = JSONObject(o.toString())
        chunk.put("object", "chat.completion.chunk")
        val choices = chunk.optJSONArray("choices")
        if (choices != null) {
            for (i in 0 until choices.length()) {
                val c = choices.optJSONObject(i) ?: continue
                val msg = c.optJSONObject("message")
                if (msg != null) {
                    // 流式协议里工具调用分片必须带 index（客户端按它把 arguments 分片归到同一个
                    // 工具调用上）；message.tool_calls 是非流式形状通常没有 index，转 delta 时补上。
                    msg.optJSONArray("tool_calls")?.let { tcs ->
                        for (j in 0 until tcs.length()) {
                            tcs.optJSONObject(j)?.let { tc ->
                                if (!tc.has("index")) tc.put("index", j)
                            }
                        }
                    }
                    c.remove("message")
                    c.put("delta", msg)
                }
            }
        }
        return chunk
    }

    /** 写一个 200 JSON 响应。 */
    private fun writeJsonResponse(out: BufferedOutputStream, text: String) {
        val payload = text.toByteArray(Charsets.UTF_8)
        val head = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
            .toByteArray(Charsets.US_ASCII)
        out.write(head)
        out.write(payload)
        out.flush()
    }
}
