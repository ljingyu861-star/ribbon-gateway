package com.ribbon.gateway.store

/**
 * 拉取渠道模型表时的账号轮换规则（纯逻辑，可单独检查）。
 *
 * 原来的问题是模型页只问**一个**账号（`MODELS_FETCH_ACCOUNTS = 1`），它一失败
 * （上游读超时、当时限流/风控），整个渠道的模型标签就空着，其余账号根本没被问过。
 * 账号多时全并行会拖死进程，但「失败后接着问下一个」没有这个代价。
 *
 * 规则：按优先级排好的候选里最多试 [maxAttempts] 个，某个账号拿到非空列表就停；
 * 全失败时把每个账号的失败原因都带回来，便于区分「某个号抽风」还是「上游整体问题」。
 */
object ModelProbePlan {

    /** 默认最多试几个账号：够跳过个别抽风的号，又不会把号全打一遍。 */
    const val MAX_ATTEMPTS = 3

    /** 一次尝试的结果。 */
    data class Attempt<T>(
        val candidate: T,
        /** 拿到的模型列表；空 = 这次失败。 */
        val models: List<String>,
        /** 失败原因（成功时为 null）。 */
        val error: String? = null,
    )

    /**
     * 依次尝试候选，直到某个返回非空列表。返回所有尝试过的记录（含成功的那个）。
     *
     * @param probe 对某个账号发一次拉取；抛异常按失败处理（异常消息作为原因）
     */
    suspend fun <T> probeInOrder(
        candidates: List<T>,
        maxAttempts: Int = MAX_ATTEMPTS,
        label: (T) -> String,
        probe: suspend (T) -> List<String>,
    ): List<Attempt<T>> {
        val out = mutableListOf<Attempt<T>>()
        for (c in candidates.take(maxAttempts.coerceAtLeast(1))) {
            var thrown: Throwable? = null
            // 不能用 runCatching 吞掉 CancellationException：否则上游取消（切页/超时）
            // 后还会继续 probe 后面的账号，把取消变成继续打上游。
            val got = try {
                probe(c)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                thrown = t
                emptyList()
            }
            if (got.isNotEmpty()) {
                out.add(Attempt(c, got))
                break
            }
            out.add(
                Attempt(
                    c, emptyList(),
                    thrown?.let { it.message ?: it.javaClass.simpleName }
                        ?: "${label(c)} 上游返回空列表",
                ),
            )
        }
        return out
    }

    /** 失败值得继续试下一个的账号（排除已知不可用的：停用 / 凭据失效 / 风控中）。 */
    fun eligible(provider: String, accounts: List<Account>, now: Long = 0L): List<Account> =
        accounts.filter {
            it.provider == provider && it.enabled && !it.authInvalid &&
                !(now > 0L && it.riskActive(now))
        }
}
