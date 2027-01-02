package com.ribbon.gateway.server

import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool

/**
 * 路由选号：把「模型名」变成「用哪个账号发请求」。
 *
 * 职责：解析模型名（`group/组名` / `provider/model` / 裸名）、
 * 按策略选号、熔断过滤、会话粘性。
 */
class Router(
    private val pool: AccountPool,
    private val breakers: com.ribbon.gateway.data.Breakers = com.ribbon.gateway.data.Breakers(),
    /** 会话粘性存储：同一 sessionKey 尽量留在同一账号，保住上游按账号隔离的缓存。null = 不启用。 */
    private val sticky: com.ribbon.gateway.store.StickySessionStore? = null,
    /** 粘性总开关：每次选号读最新值，设置页关掉后立即生效。 */
    private val stickyEnabled: () -> Boolean = { true },
) {
    /** WorkBuddyIntl 的 auto 只是 default-model 的输入别名，所有路由路径统一归一。 */
    private fun routedModel(provider: String, model: String): String =
        if (provider == "buddy_intl" && model.equals("auto", ignoreCase = true)) {
            "default-model"
        } else model

    /** 返回该账号缓存中的真实 id；国际版 auto 查 default-model。 */
    private fun cachedModel(account: Account, model: String): String? {
        val target = routedModel(account.provider, model)
        return account.knownModels.firstOrNull { it.equals(target, ignoreCase = true) }
    }

    /** 轮询计数器：groupKey → 已发次数。ROUND_ROBIN 用它取模。 */
    private val roundRobinCounters = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    /** 裸模型名索引：小写模型名 → 可用账号列表；账号池版本变化时重建。 */
    @Volatile
    private var modelIndex: Map<String, List<Account>> = emptyMap()

    @Volatile
    private var modelIndexRevision = -1L

    /** 裸名候选查询，按池的模型索引版本惰性重建，避免每次全量扫描。 */
    private fun candidatesForModel(model: String): List<Account> {
        // 用 modelRevision 而不是 revision：健康/额度/冷却写回不改变候选集合，
        // 不应触发全量索引重建（账号多、并发高时这里是热点）。
        val rev = pool.modelRevision
        var index = modelIndex
        if (modelIndexRevision != rev) {
            synchronized(this) {
                if (modelIndexRevision != rev) {
                    val next = HashMap<String, MutableList<Account>>()
                    for (acc in pool.usable()) {
                        for (m in acc.knownModels) {
                            if (m.isBlank()) continue
                            next.getOrPut(m.lowercase()) { ArrayList() }.add(acc)
                        }
                    }
                    index = next.mapValues { it.value.toList() }
                    modelIndex = index
                    modelIndexRevision = rev
                } else {
                    index = modelIndex
                }
            }
        }
        // 索引按构建时刻的 usable 集合建立；账号过期是随时间发生的，不经过 pool 变更，
        // 不会触发 modelRevision 重建。查询出口再按当前时间过滤一次，避免把已过期账号
        // 当成该模型的可用候选（否则裸名解析会返回非空 provider，一路走到 503 而不是 404）。
        return index[model.lowercase()].orEmpty()
            .filter { it.isUsable(com.ribbon.gateway.core.TimeSource.millis()) }
    }

    /** 把候选按策略预排序一次，供故障转移游标顺序消费。 */
    fun orderCandidates(
        candidates: List<Account>,
        strategy: com.ribbon.gateway.store.RoutingGroup.Strategy?,
        groupKey: String = "",
        group: com.ribbon.gateway.store.RoutingGroup? = null,
    ): List<Account> = orderBy(candidates, strategy, groupKey, group)

    /** 最近可重试等待毫秒；没有任何到期事件时返回 null，调用方可区分永久不可用。 */
    fun nextReadyDelayMs(
        candidates: List<Account>,
        requestedModel: String = "",
        group: com.ribbon.gateway.store.RoutingGroup? = null,
        nowMs: Long = com.ribbon.gateway.core.TimeSource.millis(),
        capMs: Long = 5_000L,
    ): Long? {
        var earliest = Long.MAX_VALUE
        fun offer(at: Long) {
            if (at > nowMs && at < earliest) earliest = at
        }
        for (acc in candidates) {
            offer(acc.rateLimitedUntilMs)
            if (acc.riskActive(nowMs)) offer(acc.riskClearAt)
            val models = when {
                group != null -> group.members.filter { it.provider == acc.provider }
                    .map { cachedModel(acc, it.model) ?: routedModel(it.provider, it.model) }
                requestedModel.isNotEmpty() -> listOf(requestedModel)
                else -> emptyList()
            }
            if (models.isEmpty()) {
                acc.modelCooldown.values.forEach { offer(it) }
            } else {
                for ((name, until) in acc.modelCooldown) {
                    if (models.any { it.equals(name, ignoreCase = true) }) offer(until)
                }
            }
            val remain = breakers.breakerFor(acc.provider, acc.uid).remainMs(nowMs)
            if (remain > 0) offer(nowMs + remain)
        }
        if (earliest == Long.MAX_VALUE) return null
        return (earliest - nowMs).coerceIn(50L, capMs)
    }

    /**
     * 解析结果。
     *
     * @param provider 渠道 id。null 表示解析失败。
     * @param model 上游真实模型 id。
     * @param candidates 候选账号列表（按优先级排序）。
     */
    data class Resolution(
        val provider: String?,
        val model: String,
        val candidates: List<Account>,
        /**
         * 命中的路由组。null = 没走路由组，按客户端 provider 选。
         *
         * 带上它是为了让 [pick] 知道用哪个策略排序、轮询计数器用哪个 key ——
         * 同一个组内的号共用一个计数器，不同组互不干扰。
         */
        val group: com.ribbon.gateway.store.RoutingGroup? = null,
    )

    /**
     * 解析模型名并选出候选账号。
     *
     * @param raw 客户端写的模型名（`group/组名`、`provider/model`、裸模型 id；含 `auto` 别名）。
     * @param sessionKey 会话标识，用于粘性路由。空串表示不粘。
     */
    fun resolve(raw: String, sessionKey: String = ""): Resolution {
        if (raw.isEmpty()) return Resolution(null, "", emptyList())

        // ① 路由组优先：剥掉 group/ 前缀后按 id 或名字找组。
        // 显式带 group/ 前缀时只认路由组，找不到直接报未知模型，不回落 provider 解析。
        val explicitGroup = raw.startsWith("group/")
        val groupName = if (explicitGroup) raw.removePrefix("group/") else raw
        val group = com.ribbon.gateway.data.RoutingGroups.findAny(groupName)
        if (group != null && group.enabled && group.members.isNotEmpty()) {
            // 组成员是 provider/model 对。
            //
            // 候选**不能**要求「账号的 knownModels 里记录过这个模型名」——
            // 那只是「这个号拉到过模型表」，不是「这个号能用这个模型」。
            // 实测：1091 个账号里 1043 个的 knownModels 为空（没对话过就没拉过表），
            // 按旧口径路由组只剩几个候选号，它们一冷却就报「所有账号都在冷却」，
            // 而其余 1000 多个正常号根本没被考虑。
            // 与 provider/model 路径同口径：按渠道取可用账号，
            // 模型名写法交给 modelFor / cachedModel 兜底。
            // 只取组成员涉及的渠道，避免每次请求对全池账号做全量过滤
            val nowMsForUsable = com.ribbon.gateway.core.TimeSource.millis()
            val accounts = group.members.asSequence()
                .map { it.provider }
                .distinct()
                .flatMap { pool.byProvider(it).asSequence() }
                .filter { it.isUsable(nowMsForUsable) }
                .toList()
            // 组内一个号都没有时不退回 provider 解析，报「组内无可用号」。
            // model 兜底取第一个成员；实际发送时按选中账号用 [modelFor] 取对应成员的 model。
            val fallbackMember = group.members.firstOrNull()
            val fallbackModel = fallbackMember?.let { member ->
                pool.byProvider(member.provider).asSequence()
                    .mapNotNull { cachedModel(it, member.model) }
                    .firstOrNull()
            } ?: fallbackMember?.let { routedModel(it.provider, it.model) }.orEmpty()
            return Resolution(
                provider = group.members.firstOrNull()?.provider,
                model = fallbackModel,
                candidates = accounts,
                group = group,
            )
        }
        if (explicitGroup) {
            RLog.w("Router", "路由组「$groupName」不存在、已停用或没有成员")
            return Resolution(null, raw, emptyList())
        }

        // ② 显式 provider/model
        val idx = raw.indexOf('/')
        if (idx > 0) {
            val provider = raw.substring(0, idx)
            val model = raw.substring(idx + 1)
            if (ChannelRegistry.byId(provider) != null) {
                val accounts = pool.byProvider(provider).filter { it.isUsable() }
                val target = routedModel(provider, model)
                val actual = accounts.asSequence().mapNotNull { cachedModel(it, target) }
                    .firstOrNull() ?: target
                return Resolution(provider, actual, accounts)
            }
        }

        // ② 裸名：注册 provider 前缀已在上面处理；其它含斜杠 id 整体查索引。
        val autoAlias = raw.equals("auto", ignoreCase = true)
        val lookup = if (autoAlias) "default-model" else raw
        val hits = candidatesForModel(lookup).let { found ->
            if (autoAlias) found.filter { it.provider == "buddy_intl" } else found
        }
        if (hits.isNotEmpty()) {
            // 回写 knownModels 中的真实大小写与完整 id，不把用户裸名原样发给上游。
            val actual = hits.asSequence()
                .flatMap { it.knownModels.asSequence() }
                .firstOrNull { it.equals(lookup, ignoreCase = true) } ?: lookup
            return Resolution(hits.first().provider, actual, hits)
        }

        // ③ 找不到
        RLog.w("Router", "模型名「$raw」未匹配到任何渠道")
        return Resolution(null, raw, emptyList())
    }

    /**
     * 从候选列表里选一个账号。
     *
     * 顺序：过滤 `isAvailable` → 粘性命中且熔断放行则用它 →
     * 按 [strategy] 排序取第一个熔断放行的。熔断放行只对选中的账号消费。
     *
     * @param strategy 排序策略。null = FAILOVER（按额度降序）
     * @param groupKey 轮询计数器的 key。同一路由组共用一个计数器。
     */
    fun pick(
        candidates: List<Account>,
        sessionKey: String = "",
        strategy: com.ribbon.gateway.store.RoutingGroup.Strategy? = null,
        groupKey: String = "",
        group: com.ribbon.gateway.store.RoutingGroup? = null,
        requestedModel: String = "",
    ): Account? {
        if (candidates.isEmpty()) return null

        // 组成员按 provider 预分组，账号只查本渠道的少量成员
        val membersByProvider = group?.members?.groupBy { it.provider }
        // ① 过滤：可用且不在风控/限流中；熔断放行在选定那一刻才消费（半开试探槽只有一个）
        var alive = candidates.filter { it.isAvailable }
        // 均衡策略中 weight=0 的成员不参与分配；全为 0 时无可用成员
        if (group != null && strategy == com.ribbon.gateway.store.RoutingGroup.Strategy.BALANCED) {
            val activeKeys = group.members.filter { it.weight > 0 }
                .flatMap {
                    listOf(
                        it.provider + "/" + it.model.lowercase(),
                        it.provider + "/" + routedModel(it.provider, it.model).lowercase(),
                    )
                }.toSet()
            alive = alive.filter { acc ->
                acc.knownModels.any { m ->
                    (acc.provider + "/" + m.lowercase()) in activeKeys
                }
            }
        }
        // 目标模型冷却中的号先剔除；全部冷却时 alive 置空，由调用方等待重试
        if (alive.isNotEmpty()) {
            val nowMs = com.ribbon.gateway.core.TimeSource.millis()
            fun hasLiveModel(acc: Account): Boolean {
                val targets = when {
                    // 与候选过滤同口径：直接列出组内该渠道的成员模型名，
                    // 不要求 knownModels 记录过。旧写法让 knownModels 为空的账号
                    // targets 恒为空 → return true，模型冷却判定对它失效，
                    // 会选中一个目标模型正在冷却的号、白发一次请求。
                    group != null -> membersByProvider?.get(acc.provider).orEmpty().filter { m ->
                        (strategy != com.ribbon.gateway.store.RoutingGroup.Strategy.BALANCED || m.weight > 0)
                    }.map { cachedModel(acc, it.model) ?: routedModel(it.provider, it.model) }
                    requestedModel.isNotEmpty() -> listOf(requestedModel)
                    else -> acc.knownModels
                }
                if (targets.isEmpty()) return true
                return targets.any { m -> !acc.modelCooling(m, nowMs) }
            }
            val live = alive.filter { hasLiveModel(it) }
            // 单候选冷却中也剔除，交由调用方等待到期，不发注定失败的请求
            alive = live
        }
        if (alive.isEmpty()) return null

        // ② 粘性：开关开着且之前那个号还在、熔断放行就用它
        val stickyStore = sticky
        if (sessionKey.isNotEmpty() && stickyStore != null && stickyEnabled()) {
            val prev = stickyStore.get(sessionKey)
            if (prev != null) {
                val hit = alive.firstOrNull { keyOf(it) == prev }
                if (hit != null &&
                    breakers.breakerFor(hit.provider, hit.uid).allowRequest()
                ) {
                    return hit
                }
                // 原号不可用或熔断中：按策略重选。**不在这里清映射**——
                // 映射的写入与回滚统一由调用方在请求成功/失败时处理，
                // 这里动它会让调用方的回滚 CAS 对不上，会话永久丢失粘性。
            }
        }

        // ③ 按策略排序，取第一个熔断放行的
        val ordered = orderBy(alive, strategy, groupKey, group)
        val picked = ordered.firstOrNull {
            breakers.breakerFor(it.provider, it.uid).allowRequest()
        }

        // 不在这里写粘性：请求还没发出去，写了就会让调用方的回滚失效（一旦这次
        // 尝试失败，会话会粘在一个从没成功过的号上）。粘性由调用方在成功时写。
        return picked
    }

    /** 读当前会话的粘性映射。null = 无映射或未启用粘性。 */
    fun stickyOf(sessionKey: String): String? =
        if (sessionKey.isEmpty() || !stickyEnabled()) null else sticky?.get(sessionKey)

    /** 写回粘性映射：传 null 清除。失败回滚与换号纠正用。 */
    fun writeSticky(sessionKey: String, accountKey: String?) {
        if (sessionKey.isEmpty() || sticky == null) return
        if (accountKey == null) sticky.remove(sessionKey)
        else if (stickyEnabled()) sticky.put(sessionKey, accountKey)
    }

    /** 该账号本次请求要用的上游 model：组命中时取对应成员的 model，否则用解析结果。 */
    fun modelFor(account: Account, resolution: Resolution): String {
        // 非组：同样优先取该账号自己缓存里的真实写法。裸模型名跨渠道命中时，
        // resolution.model 只是第一个候选账号的写法，其它渠道大小写/完整 id 可能不同。
        val group = resolution.group ?: return cachedModel(account, resolution.model) ?: resolution.model
        val now = com.ribbon.gateway.core.TimeSource.millis()
        // 该账号在组内可用的成员：同渠道、未处于模型冷却中；均衡策略排除 weight=0。
        // 不要求「knownModels 记录过这个模型名」——那只是拉没拉过模型表，
        // 不是能不能用。旧写法让 knownModels 为空的账号一个成员都不合格，
        // 直接退回 resolution.model（可能与选中成员不符）。
        fun eligible(m: com.ribbon.gateway.store.GroupMember): Boolean =
            m.provider == account.provider &&
                (group.strategy != com.ribbon.gateway.store.RoutingGroup.Strategy.BALANCED || m.weight > 0)
        val usable = group.members.filter { m ->
            eligible(m) && !account.modelCooling(
                cachedModel(account, m.model) ?: routedModel(m.provider, m.model), now)
        }
        // 全部成员都在冷却时退回优先级最小者，让上游返回真实错误而不是本地空转
        val member = usable.minByOrNull { it.priority }
            ?: group.members.filter { eligible(it) }.minByOrNull { it.priority }
        // 模型名优先用账号缓存里的真实写法（大小写/完整 id），
        // 没记录过就用 routedModel 兜底——不能为 null 时直接退回 resolution.model，
        // 那是另一个成员的模型名，发出去会对不上。
        return member?.let { selected ->
            cachedModel(account, selected.model) ?: routedModel(selected.provider, selected.model)
        } ?: resolution.model
    }

    /** 账号的唯一键。与 [com.ribbon.gateway.store.StickySessionStore] 的存储格式一致。 */
    private fun keyOf(acc: Account): String = acc.provider + "/" + acc.uid

    /**
     * 按策略给候选排序。
     * FAILOVER/null：组内按成员优先级（数字小者优先），无组按额度降序+账号优先级；
     * ROUND_ROBIN：计数器轮转；BALANCED：组内按成员权重加权随机，无组随机打乱；
     * COST_FIRST：额度降序（免费额度优先用完）。
     */
    private fun orderBy(
        list: List<Account>,
        strategy: com.ribbon.gateway.store.RoutingGroup.Strategy?,
        groupKey: String,
        group: com.ribbon.gateway.store.RoutingGroup? = null,
    ): List<Account> {
        if (list.size <= 1) return list
        // 账号在组内的最优成员（priority 最小）；无组返回 null
        // 与 resolve 的候选过滤同口径：不要求 knownModels 记录过该模型名。
        // 旧写法下 knownModels 为空的账号 memberOf 恒为 null：
        // FAILOVER 全部排到最后（Int.MAX_VALUE），BALANCED 的 weighted 直接为空 →
        // orderBy 返回**空候选列表**，整个路由组无号可用。
        fun memberOf(acc: Account): com.ribbon.gateway.store.GroupMember? =
            group?.members?.filter { m ->
                m.provider == acc.provider &&
                    (strategy != com.ribbon.gateway.store.RoutingGroup.Strategy.BALANCED || m.weight > 0)
            }?.minByOrNull { it.priority }
        return when (strategy) {
            com.ribbon.gateway.store.RoutingGroup.Strategy.ROUND_ROBIN -> {
                // 无组共用一个全局计数器，候选集变化不分裂计数
                val key = groupKey.ifEmpty { "global" }
                val counter = roundRobinCounters.computeIfAbsent(key) {
                    java.util.concurrent.atomic.AtomicLong(0)
                }
                val n = counter.getAndIncrement()
                // 从第 n 个开始，环形遍历
                val start = ((n % list.size).toInt() + list.size) % list.size
                list.drop(start) + list.take(start)
            }

            com.ribbon.gateway.store.RoutingGroup.Strategy.BALANCED ->
                if (group != null) {
                    // 只用 weight>0 的成员加权洗牌；全为 0 时没有可用候选
                    val weighted = list.mapNotNull { acc ->
                        memberOf(acc)?.takeIf { it.weight > 0 }?.let { acc to it }
                    }
                    if (weighted.isEmpty()) return emptyList()
                    var remaining = weighted.sumOf { it.second.weight }
                    val pool = weighted.toMutableList()
                    val out = ArrayList<Account>(weighted.size)
                    while (pool.isNotEmpty()) {
                        var pickIdx = 0
                        var roll = kotlin.random.Random.nextInt(remaining)
                        for (i in pool.indices) {
                            roll -= pool[i].second.weight
                            if (roll < 0) { pickIdx = i; break }
                        }
                        val chosen = pool.removeAt(pickIdx)
                        remaining -= chosen.second.weight
                        out.add(chosen.first)
                    }
                    out
                } else {
                    list.shuffled()
                }

            com.ribbon.gateway.store.RoutingGroup.Strategy.COST_FIRST ->
                // 额度高的优先（免费额度通常也高），同额度按账号优先级
                list.sortedWith(
                    compareByDescending<Account> { creditsRankOf(it) }
                        .thenBy { it.priority }
                )

            // FAILOVER 与 null 同义：组内按成员优先级；无组按额度降序+账号优先级
            else -> if (group != null) {
                list.sortedWith(
                    compareBy<Account> { memberOf(it)?.priority ?: Int.MAX_VALUE }
                        .thenByDescending { creditsRankOf(it) }
                        .thenBy { it.priority }
                )
            } else {
                list.sortedWith(
                    compareByDescending<Account> { creditsRankOf(it) }
                        .thenBy { it.priority }
                )
            }
        }
    }

    companion object {
        /** 额度数据的有效期。 */
        private const val CREDITS_FRESH_MS = 6 * 3600_000L

        /**
         * 选号用的额度权重。AccountStore.creditsRank 转发到这里。
         *
         * 额度数据超过 6 小时视为过期，排在有效数据之后。
         */
        fun creditsRankOf(acc: Account): Double {
            val fresh = acc.creditsCheckedAtMs > 0L &&
                com.ribbon.gateway.core.TimeSource.millis() - acc.creditsCheckedAtMs <
                CREDITS_FRESH_MS
            if (!fresh) return -0.5
            return when {
                acc.credits > 0 -> acc.credits
                acc.credits == 0.0 -> -1.0
                else -> -0.5
            }
        }
    }

    /** 记录一次请求结果，驱动熔断状态机。 */
    fun reportResult(account: Account, success: Boolean) {
        breakers.breakerFor(account.provider, account.uid).let {
            if (success) it.onSuccess() else it.onFailure()
        }
    }
}
