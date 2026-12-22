package com.ribbon.gateway.server

/**
 * 候选账号在本次请求里的状态。
 *
 * 判定优先级（高 → 低）：在用 > 已从池里消失 > 已试过 > 风控 > 熔断 > 冷却 > 不可用 > 待命。
 * 「在用」排最前：它就是这次请求正在用的号，别的标签会误导。
 * 「已试过」排在故障状态之前：这次请求已经试过它了，它现在冷却还是熔断不重要。
 */
enum class CandidateState {
    /** 这次请求正在用的号。 */
    ACTIVE,

    /** 账号已从账号池里消失（被删/被清）。 */
    GONE,

    /** 排在在用之前：这次请求已经试过它了。 */
    TRIED,

    /** 风控中。 */
    RISK,

    /** 熔断中（含半开）。 */
    BROKEN,

    /** 该模型在这个号上处于冷却期。 */
    COOLING,

    /** 账号本身不可用（限流、停用等），但没到风控/熔断/冷却。 */
    UNAVAILABLE,

    /** 待命：可以随时顶上。 */
    STANDBY,
}

/**
 * 账号当前状态的外部查询结果。
 *
 * 纯数据：状态判定不碰 Android、不碰账号池，调用方把账号的实时状态喂进来。
 * 状态会随时变，所以**不存快照**，每次渲染都重新查。
 */
data class CandidateStatus(
    /** 账号还在账号池里吗。 */
    val exists: Boolean,
    /** 该模型在这个号上冷却中。 */
    val cooling: Boolean = false,
    /** 熔断器处于打开或半开。 */
    val broken: Boolean = false,
    /** 风控中。 */
    val risk: Boolean = false,
    /** 账号本身可用（启用、未限流等）。 */
    val available: Boolean = true,
)

/** 候选链上的一个节点。 */
data class CandidateNode(
    /** provider/uid 复合键。 */
    val key: String,
    val state: CandidateState,
)

/**
 * 候选链状态判定（纯逻辑，不依赖 Android / Compose / 网络）。
 *
 * 「已试过」按候选顺序推断：排在在用号之前的都是这次请求已经试过的。
 * 串行故障转移下这是准确的；对冲会并发取号，对冲路的号如果排在在用号之后，
 * 不会被标成已试过——宁可少标，也不误标。
 */
object CandidateStates {

    fun compute(
        candidateKeys: List<String>,
        activeKey: String?,
        lookup: (String) -> CandidateStatus,
    ): List<CandidateNode> {
        if (candidateKeys.isEmpty()) return emptyList()
        val activeIndex = if (activeKey == null) -1 else candidateKeys.indexOf(activeKey)
        return candidateKeys.mapIndexed { index, key ->
            CandidateNode(key, stateOf(key, index, activeIndex, lookup(key)))
        }
    }

    private fun stateOf(
        key: String,
        index: Int,
        activeIndex: Int,
        status: CandidateStatus,
    ): CandidateState {
        // 在用优先于一切：它就是这次请求正在用的号
        if (activeIndex >= 0 && index == activeIndex) return CandidateState.ACTIVE
        // 已从池里消失：UI 上要能看出这个候选已经不存在了
        if (!status.exists) return CandidateState.GONE
        // 排在在用之前：这次请求已经试过它
        if (activeIndex >= 0 && index < activeIndex) return CandidateState.TRIED
        return when {
            status.risk -> CandidateState.RISK
            status.broken -> CandidateState.BROKEN
            status.cooling -> CandidateState.COOLING
            !status.available -> CandidateState.UNAVAILABLE
            else -> CandidateState.STANDBY
        }
    }
}
