package com.ribbon.gateway.data

import com.ribbon.gateway.store.RoutingGroupStore

/**
 * 路由组（UI 兼容层）。
 *
 * 新项目的路由组存储在 [RoutingGroupStore]，这里提供一个
 * `RoutingGroups.all()` 的静态入口，供 UI 直接调用。
 */
object RoutingGroups {

    private var store: RoutingGroupStore? = null

    fun attach(s: RoutingGroupStore) {
        store = s
    }

    fun all(): List<com.ribbon.gateway.store.RoutingGroup> =
        store?.all() ?: emptyList()

    /**
     * 按 id 或名字查找（含已停用的组，编辑界面用）。
     */
    fun findAny(idOrName: String): com.ribbon.gateway.store.RoutingGroup? =
        all().firstOrNull { it.id == idOrName || it.name == idOrName }

    /**
     * 新建或更新。返回是否落盘成功；失败时 store 已回滚内存，缓存不失效。
     */
    fun upsert(ctx: android.content.Context, group: com.ribbon.gateway.store.RoutingGroup): Boolean {
        val s = store ?: return false
        val ok = s.put(group)
        if (ok) afterChange(ctx)
        return ok
    }

    /** 删除。返回是否落盘成功。 */
    fun remove(ctx: android.content.Context, id: String): Boolean {
        val s = store ?: return false
        val ok = s.remove(id)
        if (ok) afterChange(ctx)
        return ok
    }

    /** 启用/停用。返回是否落盘成功。 */
    fun setEnabled(ctx: android.content.Context, id: String, enabled: Boolean): Boolean {
        val s = store ?: return false
        val cur = s.all().firstOrNull { it.id == id } ?: return false
        val ok = s.put(cur.copy(enabled = enabled))
        if (ok) afterChange(ctx)
        return ok
    }

    /**
     * 可选的路由策略：(id, 名称, 说明)。
     *
     * id 与 [com.ribbon.gateway.store.RoutingGroup.Strategy] 的枚举名小写对应。
     */
    val STRATEGIES: List<Triple<String, String, String>> = listOf(
        Triple(
            "failover", "故障转移",
            "按优先级依次尝试，第一个成功的就用。优先级数字小的先试。",
        ),
        Triple(
            "round_robin", "轮询",
            "每次请求换下一个成员，均匀分摊。适合多个等价账号。",
        ),
        Triple(
            "balanced", "均衡",
            "按成员权重加权随机分配，权重高的被选中概率大。权重 0 的成员不参与。",
        ),
        Triple(
            "cost_first", "成本优先",
            // 实际实现按账号额度余额降序（Router.orderBy 的 creditsRankOf）：余额多的先发。
            // 原写「优先用免费额度」与实现不符，用户会以为免费/付费是两档被显式区分。
            "额度余额多的账号先用；余额为 0 的排最后，余额过期或未知的次之。",
        ),
    )

    /** 策略 id → 中文名。未知 id 原样返回。 */
    fun strategyName(id: String): String =
        STRATEGIES.firstOrNull { it.first == id }?.second ?: id


    /**
     * 设策略。
     *
     * @return 是否落盘成功
     */
    fun setStrategy(ctx: android.content.Context, groupId: String, strategyId: String): Boolean {
        val cur = findAny(groupId) ?: return false
        val st = com.ribbon.gateway.store.RoutingGroup.Strategy.entries
            .firstOrNull { it.name.equals(strategyId, ignoreCase = true) }
            ?: return false
        return upsert(ctx, cur.copy(strategy = st))
    }

    /** 显式保存（store 内部每次 put 已落盘，这里给 UI 一个语义明确的方法）。 */
    fun save(): Boolean = store != null

    /**
     * 预览该组的路由顺序。
     *
     * 按策略算出「如果现在发一个请求，会依次试哪些成员」。
     * 只做展示用，不参与真实选号 —— 真实选号在 Router 里，
     * 还要考虑熔断、限流、可用性。
     */
    fun previewOrder(group: com.ribbon.gateway.store.RoutingGroup): List<String> {
        val members = group.members
        if (members.isEmpty()) return emptyList()
        return when (group.strategy) {
            com.ribbon.gateway.store.RoutingGroup.Strategy.FAILOVER ->
                members.sortedBy { it.priority }.map { it.key }
            com.ribbon.gateway.store.RoutingGroup.Strategy.ROUND_ROBIN ->
                // 轮询的「顺序」是循环的，预览按 priority 排（下一个取决于计数器）
                members.sortedBy { it.priority }.map { it.key }
            com.ribbon.gateway.store.RoutingGroup.Strategy.BALANCED ->
                // 加权随机没有固定顺序：编辑列表按权重降序展示（权重高的更容易被选中）
                members.sortedByDescending { it.weight }.map { it.key }
            com.ribbon.gateway.store.RoutingGroup.Strategy.COST_FIRST ->
                // 真实选号按账号额度余额降序；预览没有账号额度上下文，
                // 只能按 priority 展示（用户可把余额多的成员 priority 设小）。
                members.sortedBy { it.priority }.map { it.key }
        }
    }

    /**
     * 变更后钩子：清模型缓存（组成员变了，可用模型集合跟着变）。
     */
    private fun afterChange(ctx: android.content.Context) {
        runCatching {
            com.ribbon.gateway.server.GatewayServer.invalidateModelsCache()
        }
    }
}
