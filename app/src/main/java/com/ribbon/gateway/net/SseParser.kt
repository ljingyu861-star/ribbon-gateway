package com.ribbon.gateway.net

import java.io.InputStream
import java.nio.charset.Charset

/**
 * Server-Sent Events 流式解析器（W3C EventSource），全项目共用。
 * 事件以空行分隔；data:/event:/id:/retry: 为字段，连续 data: 行按换行拼接；
 * `:` 开头是注释（心跳），`[DONE]` 是终止标记。
 * 用法：`for (event in SseParser().parse(stream)) { if (event.isDone) break }`。
 */
class SseParser {

    private companion object {
        /** 单事件 data 累计上限（UTF-8 字节）。 */
        const val MAX_EVENT_BYTES = 8L * 1024L * 1024L

        /** 单行硬上限（字符数）：先挡住无界 StringBuilder 分配，再做字节计费。 */
        const val MAX_LINE_CHARS = 1024 * 1024
    }

    /** 一条 SSE 事件。 */
    data class Event(
        /** 数据载荷（去掉 `data: ` 前缀、多行已按换行拼接）。 */
        val data: String,
        /** `event:` 字段，如 `message` / `error`。空串表示未指定。 */
        val type: String = "",
        /** `id:` 字段，用于断线重连时的 `Last-Event-ID`。 */
        val id: String = "",
    ) {
        /** 是否是 `[DONE]` 终止标记。 */
        val isDone: Boolean get() = data.trim() == "[DONE]"

        /** 是否空事件（只有心跳注释或空 data）。 */
        val isEmpty: Boolean get() = data.isBlank()
    }

    /** 有界读一行：超过 [MAX_LINE_CHARS] 立即抛错，不做无界分配。 */
    private fun readLineBounded(reader: java.io.Reader): String? {
        val sb = StringBuilder()
        while (true) {
            val c = reader.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) {
                if (sb.isNotEmpty() && sb.last() == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(c.toChar())
            if (sb.length > MAX_LINE_CHARS) {
                throw java.io.IOException("SSE 单行超过 1M 字符上限，已中止")
            }
        }
    }

    /**
     * 按行迭代事件。
     *
     * 用 `Sequence` 而不是一次性读完 —— 流式响应是**逐帧到达**的，
     * 调用方拿到一个事件就可以立刻转发，不用等整个流结束。
     *
     * [onActivity] 每读到一行（含注释心跳、空行）都回调，供 idle 看门狗刷新
     * 活动时间：长思考期间的心跳也算活动，不会被误杀。
     *
     * 读完最后一条会自动关闭流。
     */
    fun parse(
        stream: InputStream,
        onActivity: (() -> Unit)? = null,
    ): Sequence<Event> = sequence {
        // UTF-8 是 SSE 的默认编码；`ISO_8859_1` 不会处理中文
        val reader = stream.bufferedReader(Charsets.UTF_8)
        try {
            val dataLines = ArrayList<String>()
            var eventType = ""
            var eventId = ""
            // 单事件 data 累计上限（UTF-8 字节）：防异常上游无限膨胀导致 OOM
            var dataBytes = 0L

            fun flush(): Event? {
                if (dataLines.isEmpty() && eventType.isEmpty() && eventId.isEmpty()) return null
                val e = Event(
                    data = dataLines.joinToString("\n"),
                    type = eventType,
                    id = eventId,
                )
                dataLines.clear()
                eventType = ""
                eventId = ""
                dataBytes = 0L
                return e
            }

            while (true) {
                val line = readLineBounded(reader) ?: break
                onActivity?.invoke()
                when {
                    // 空行 = 事件边界
                    line.isEmpty() -> {
                        flush()?.let { yield(it) }
                    }
                    // 注释行（心跳）：忽略，不产生事件（onActivity 已刷新）
                    line.startsWith(":") -> Unit
                    // data 行
                    line.startsWith("data:") -> {
                        // 规范：去掉前缀后，如果紧跟一个空格再去掉一个空格
                        val v = line.removePrefix("data:")
                        val value = if (v.startsWith(" ")) v.substring(1) else v
                        dataBytes += value.toByteArray(Charsets.UTF_8).size.toLong()
                        if (dataBytes > MAX_EVENT_BYTES) {
                            throw java.io.IOException("SSE 单事件超过 8MB 上限，已中止")
                        }
                        dataLines.add(value)
                    }
                    line.startsWith("event:") -> {
                        eventType = line.removePrefix("event:").trim()
                    }
                    line.startsWith("id:") -> {
                        eventId = line.removePrefix("id:").trim()
                    }
                    // 未知字段按规范忽略
                    else -> Unit
                }
            }
            // 流结束时如果还有未刷出的事件，补一条（有些上游末尾不带空行）
            flush()?.let { yield(it) }
        } finally {
            reader.close()
        }
    }


}

/**
 * 把 [SseParser.Event] 序列化成标准 OpenAI 格式的一行。
 *
 * 上游格式不统一：有的 `data: {json}`，有的直接 `{json}`，有的带 `event:` 前缀。
 * 网关要对外暴露一致的格式，所以在这里归一，而不是在每个渠道里各做一次。
 */
fun SseParser.Event.toOpenAiLine(): String = "data: $data\n\n"
