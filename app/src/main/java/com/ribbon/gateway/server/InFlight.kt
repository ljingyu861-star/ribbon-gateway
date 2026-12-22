package com.ribbon.gateway.server

/**
 * 在途请求的阶段。
 *
 * 与 [InFlightOutcome] 分开：阶段是过程，结果是终点，混在一枚举会互相污染。
 * 用户看到「选号中」会去查账号池，而实际该等排队或调并发，两种处置完全不同。
 */
enum class InFlightPhase {
    /** 还没选定账号。窗口极短（一次 pick 的耗时）。 */
    SELECTING,

    /** 账号已选定，正在等并发许可。窗口可达数十秒，是用户真正该看到的那一段。 */
    QUEUING,

    /** 并发许可已拿到，请求已发出。 */
    REQUESTING,
}

/**
 * 请求结束后的结果。与 [InFlightPhase] 分开：阶段是过程，结果是终点。
 */
enum class InFlightOutcome {
    /** 成功。 */
    SUCCEEDED,

    /** 失败。 */
    FAILED,

    /** 本地未完成（超时/并发排队没排上/客户端断开）——不是上游故障。 */
    INCOMPLETE,
}

/**
 * 一条在途（或刚结束）的请求。
 *
 * 结束态故意与在途分开：已结束的条目在快照里多留 1.5~8 秒，
 * 让用户看见「刚才那条成了没有」，而不是凭空消失。
 */
data class InFlight(
    val providerId: String,
    val model: String,
    val accountUid: String?,
    val startedAtMs: Long,
    val streaming: Boolean,
    val requestedModel: String = "",
    val groupId: String = "",
    /** 阶段。默认 SELECTING：构造时不传即为「还没选到号」。 */
    val phase: InFlightPhase = InFlightPhase.SELECTING,
    /** 结束时刻。null = 仍在途。 */
    val endedAtMs: Long? = null,
    /** 结束结果。仅 endedAtMs != null 时有意义。 */
    val outcome: InFlightOutcome? = null,
    /** 失败原因。仅 outcome == FAILED 时有意义，来自本地收口判断，不猜。 */
    val failReason: String = "",
    /**
     * 这次请求的候选账号链（`provider/uid`，按 Router 排好的顺序，含粘性提到队首后的顺序）。
     *
     * 只存 key、不存状态快照：候选的冷却/熔断/风控状态随时在变，界面每次渲染都重新算。
     * 空列表 = 这次请求没有候选（或还没登记）。
     */
    val candidateKeys: List<String> = emptyList(),
)
