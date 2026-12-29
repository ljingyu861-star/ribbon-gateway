package com.ribbon.gateway.server

/**
 * 客户端写看门狗的判定。纯逻辑，可单独检查。
 *
 * 背景：流式转发写客户端（`out.write` + `flush`）没有任何超时能打断。
 * `socket.soTimeout` 只约束**读**，对写无效；idle 看门狗关的是**上游**流。
 * 客户端把 App 切后台、暂停读取时，TCP 接收窗口写满，`write` 会永久阻塞：
 * worker 线程、并发闸门槽、账号串行锁、熔断试探槽全部泄漏，
 * 64 个 worker 占满后网关整体无响应。
 *
 * 判定按「距上次成功写客户端多久」，不能用固定时长误杀正常长连接。
 */
object ClientWriteWatchdog {

    /** 距上次成功写客户端超过这么久，就认为客户端已停读，关 socket 解除阻塞写。 */
    const val STALL_MS = 120_000L

    /** 检查周期。 */
    const val CHECK_INTERVAL_MS = 15_000L

    /**
     * @param headWritten 响应头是否已写给客户端（没写就不该判定）
     * @param lastClientWriteMs 最近一次**成功**给客户端写字节的时刻
     * @param clientGone 客户端已确认断开
     */
    fun shouldAbort(
        headWritten: Boolean,
        lastClientWriteMs: Long,
        clientGone: Boolean,
        nowMs: Long,
        stallMs: Long = STALL_MS,
    ): Boolean {
        if (clientGone) return false
        if (!headWritten) return false
        if (lastClientWriteMs <= 0L) return false
        return nowMs - lastClientWriteMs > stallMs
    }
}
