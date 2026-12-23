package com.ribbon.gateway.server

/**
 * 流式转发时「要不要给客户端发心跳」的判定（纯逻辑，可单独检查）。
 *
 * 背景：上游在思考期只发心跳或什么都不发，网关给客户端的字节流是空白。
 * 客户端或中间代理通常有 30–60 秒空闲超时，会先于网关断开，表现为
 * 「出字思考中突然中断」。所以上游静默超过 [IDLE_BEFORE_HEARTBEAT_MS] 时，
 * 网关主动向客户端写一行 SSE 注释（`:` 开头，不是 data，客户端不会当正文）。
 *
 * 约束：
 * - 首帧写出**之前**不发（响应头还没写，发了会污染协议）
 * - 距上次给客户端写任何字节不足间隔的不发（避免刷屏）
 */
object StreamHeartbeat {

    /** 上游静默多久后发第一下心跳。 */
    const val IDLE_BEFORE_HEARTBEAT_MS = 15_000L

    /** 两次心跳之间的最小间隔。 */
    const val HEARTBEAT_INTERVAL_MS = 15_000L

    /**
     * @param headWritten 响应头是否已写给客户端
     * @param lastUpstreamActivityMs 上游最近一次有任何字节（含注释行）的时刻
     * @param lastClientWriteMs 最近一次给客户端写字节（含上一次心跳）的时刻
     */
    fun shouldSend(
        headWritten: Boolean,
        lastUpstreamActivityMs: Long,
        lastClientWriteMs: Long,
        nowMs: Long,
        idleMs: Long = IDLE_BEFORE_HEARTBEAT_MS,
        intervalMs: Long = HEARTBEAT_INTERVAL_MS,
    ): Boolean {
        if (!headWritten) return false
        if (nowMs - lastUpstreamActivityMs < idleMs) return false
        return nowMs - lastClientWriteMs >= intervalMs
    }
}
