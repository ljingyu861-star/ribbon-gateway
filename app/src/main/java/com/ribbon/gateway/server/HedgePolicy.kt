package com.ribbon.gateway.server

/**
 * 对冲请求（hedged request）的纯判定，不依赖 Android / 网络 / 协程，
 * 可以单独编译做检查（见 `HedgePolicyTest`）。
 *
 * 语义（用户已确认的规格）：
 * - 主路发出后，首帧超过 [DEFAULT_DELAY_MS] 还没回，就并发再发一个号；
 * - 对冲路不占 maxAttempts 重试预算；
 * - 对冲路同样要过闸门 / 熔断 / 冷却，占不到槽位就**不**发对冲；
 * - 先拿到首帧的一路胜出，另一路必须被真正取消。
 */
object HedgePolicy {

    /** 默认对冲触发延迟（毫秒）：主路首帧 5 秒未回就发对冲。 */
    const val DEFAULT_DELAY_MS = 5_000L

    /** 允许的最小延迟：再小就退化成无条件并发，白烧两个号的额度。 */
    const val MIN_DELAY_MS = 500L

    /** 允许的最大延迟：再大就失去对冲的意义（单次首帧上限本来就更短）。 */
    const val MAX_DELAY_MS = 60_000L

    /** 对冲至少要留给对冲路的时间：触发延迟必须比单次首帧上限早这么多。 */
    const val MIN_HEADROOM_MS = 1_000L

    /** 0 或负数 = 关闭对冲（老行为：单路串行故障转移）。 */
    fun enabled(configuredMs: Long): Boolean = configuredMs > 0L

    /**
     * 有效触发延迟（毫秒）。0 = 本次不对冲。
     *
     * - 夹在 [MIN_DELAY_MS]..[MAX_DELAY_MS]；
     * - 必须早于单次尝试的首帧上限至少 [MIN_HEADROOM_MS]，否则对冲还没触发，
     *   主路就已经被单次首帧上限判死换号了，对冲路纯属浪费额度；
     * - 首帧上限本身太短（< MIN + HEADROOM）时直接关闭对冲。
     */
    fun effectiveDelayMs(configuredMs: Long, attemptFirstFrameMs: Long): Long {
        if (!enabled(configuredMs)) return 0L
        val clamped = configuredMs.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
        val latest = attemptFirstFrameMs - MIN_HEADROOM_MS
        if (latest < MIN_DELAY_MS) return 0L
        return minOf(clamped, latest)
    }

    /** 触发判定：到点时是否还「值得考虑」发对冲（还没发过对冲、且闸门之外的本地条件）。 */
    data class Trigger(
        /** 有效触发延迟（毫秒）；<=0 表示对冲已关闭。 */
        val delayMs: Long,
        /** 主路发出后已经过去的毫秒数。 */
        val elapsedMs: Long,
        /** 主路已经写出首帧（已占用客户端响应）。 */
        val firstFrameClaimed: Boolean,
        /** 主路已经结束（成功 / 失败 / 异常）。 */
        val primarySettled: Boolean,
        /** 本次尝试已经发过一路对冲。 */
        val alreadyLaunched: Boolean,
        /** 还有没试过的候选号可发。 */
        val hasCandidate: Boolean,
        /** 客户端已断开。 */
        val clientGone: Boolean = false,
    )

    fun shouldConsider(t: Trigger): Boolean =
        t.delayMs > 0L &&
            !t.firstFrameClaimed &&
            !t.primarySettled &&
            !t.alreadyLaunched &&
            !t.clientGone &&
            t.hasCandidate &&
            t.elapsedMs >= t.delayMs

    /**
     * 放行判定：候选号选出来之后，真正发对冲之前还要过的关卡。
     * 任何一项不满足就**不**发对冲——对冲会同时吃两个号的额度、占两个并发槽，
     * 不能把 maxPerAccount / maxGlobal 打爆，也不能绕过熔断与冷却。
     */
    data class Permit(
        /** 并发闸门拿到了槽位。 */
        val gateAcquired: Boolean,
        /** 熔断器放行（半开时已占到试探槽）。 */
        val breakerAllows: Boolean,
        /** 目标模型在该号上处于冷却期。 */
        val modelCooling: Boolean,
        /** 渠道要求串行发车时，串行锁当前空闲。 */
        val serializeLockFree: Boolean = true,
        /** 账号本身可用（启用 / 未限流 / 未风控）。 */
        val accountAvailable: Boolean = true,
    )

    fun allowedToSend(p: Permit): Boolean =
        p.gateAcquired && p.breakerAllows && !p.modelCooling &&
            p.serializeLockFree && p.accountAvailable
}

/**
 * 先到者胜仲裁：两路谁先写出首帧谁占用客户端响应流，另一路必须作废。
 *
 * 只做 CAS 判定，不持有任何资源；被取消那一路的资源释放由调用方按
 * 「取消 = 关上游流 + 取消协程 + 释放闸门/试探槽/在途记录」执行。
 */
class HedgeArbiter {
    private val owner = java.util.concurrent.atomic.AtomicReference<String?>(null)

    /** 尝试占用客户端响应流；已被别路占用返回 false。 */
    fun tryClaim(who: String): Boolean = owner.compareAndSet(null, who)

    fun owner(): String? = owner.get()

    val claimed: Boolean get() = owner.get() != null
}

/**
 * 候选账本：主路（请求线程）与对冲路（定时器线程）共用，
 * 保证同一个号不会被两路同时取走，也不会被重复尝试。
 *
 * 纯逻辑、无锁外泄：所有读写都在同一把内置锁内完成。
 */
class CandidateLedger(keys: List<String>) {
    private val lock = Any()
    private val order = keys
    private val tried = HashSet<String>()

    /** 原子地认领一个号；已被取过返回 false。 */
    fun claim(key: String): Boolean = synchronized(lock) { tried.add(key) }

    /** 还没试过的候选（保持预排序顺序）。 */
    fun untried(): List<String> = synchronized(lock) { order.filter { it !in tried } }

    /** 是否还有没试过的候选。 */
    fun hasUntried(): Boolean = synchronized(lock) { order.any { it !in tried } }
}
