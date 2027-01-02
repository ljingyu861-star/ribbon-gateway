package com.ribbon.gateway.store

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 路由组：多渠道模型串成一条链，对外暴露 group/<名> 模型名，按策略选成员。
 * 这里只存配置，解析与排序在 Router。
 */
data class RoutingGroup(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val members: List<GroupMember> = emptyList(),
    val strategy: Strategy = Strategy.FAILOVER,
    val maxOutputTokens: Int = 0,
) {
    /** 显示名（界面用；为空时回退到 [id]）。 */
    val displayName: String get() = name.ifEmpty { id }

    /** 路由策略 id（持久化与界面用字符串，避免枚举名改动破坏存储）。 */
    val routeStrategy: String get() = strategy.name.lowercase()

    enum class Strategy {
        /** 故障转移：按优先级依次试，失败才换下一个。 */
        FAILOVER,
        /** 轮询：每次换一个。 */
        ROUND_ROBIN,
        /** 均衡：按成员权重加权随机（权重越高越易被选中；权重 0 不参与，见 Router.orderBy）。 */
        BALANCED,
        /** 成本优先：按账号额度余额降序（余额多的先用；余额 0 排最后，过期/未知靠后）。 */
        COST_FIRST,
    }


    /** 对外暴露的模型名。 */
    val exposedId: String get() = "group/$id"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("enabled", enabled)
        put("strategy", strategy.name)
        put("max_output_tokens", maxOutputTokens)
        put("members", JSONArray().also { arr ->
            members.forEach { arr.put(it.toJson()) }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): RoutingGroup = RoutingGroup(
            id = o.optString("id"),
            name = o.optString("name"),
            enabled = o.optBoolean("enabled", true),
            // 策略名大小写不敏感：手改配置写成 failover/round_robin 时不能静默回退
            strategy = runCatching { Strategy.valueOf(o.optString("strategy").uppercase()) }
                .getOrDefault(Strategy.FAILOVER),
            maxOutputTokens = o.optInt("max_output_tokens", 0),
            members = o.optJSONArray("members")?.let { arr ->
                (0 until arr.length()).map { GroupMember.fromJson(arr.getJSONObject(it)) }
            } ?: emptyList(),
        )
    }
}

data class GroupMember(
    val provider: String,
    val model: String,
    val priority: Int = 100,
    val weight: Int = 1,
    val maxOutputTokens: Int = 0,
    /** 上下文窗口大小（tokens）。0 = 未知。 */
    val contextTokens: Int = 0,
) {
    val key: String get() = "$provider/$model"

    fun toJson(): JSONObject = JSONObject().apply {
        put("provider", provider)
        put("model", model)
        put("priority", priority)
        put("weight", weight)
        put("max_output_tokens", maxOutputTokens)
        put("context_tokens", contextTokens)
    }

    companion object {
        fun fromJson(o: JSONObject): GroupMember = GroupMember(
            provider = o.optString("provider"),
            model = o.optString("model"),
            priority = o.optInt("priority", 100),
            weight = o.optInt("weight", 1),
            maxOutputTokens = o.optInt("max_output_tokens", 0),
            contextTokens = o.optInt("context_tokens", 0),
        )
    }
}

/**
 * 路由组存储。原子写（tmp + rename）。
 */
class RoutingGroupStore(private val file: File) {
    private val groups = java.util.concurrent.ConcurrentHashMap<String, RoutingGroup>()
    private val writeLock = Any()

    @Volatile
    private var writeBlocked = false

    init { load() }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val g = RoutingGroup.fromJson(arr.getJSONObject(i))
                groups[g.id] = g
            }
        }.onFailure {
            groups.clear()
            val backup = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
            val backedUp = runCatching {
                if (!file.renameTo(backup)) file.copyTo(backup, overwrite = false)
                true
            }.getOrDefault(false)
            if (!backedUp) writeBlocked = true
            com.ribbon.gateway.core.RLog.w(
                "Groups", "路由组加载失败，损坏原件留档=$backedUp: ${it.message}")
        }
    }

    /** 原子写（tmp + rename）；rename 失败保留 tmp，不截断主文件。 */
    private fun save(): Boolean {
        if (writeBlocked) {
            com.ribbon.gateway.core.RLog.e("Groups", "损坏原件尚未留档，本次保存已跳过")
            return false
        }
        return runCatching {
            val arr = JSONArray()
            groups.values.forEach { arr.put(it.toJson()) }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                throw java.io.IOException("路由组文件重命名失败，临时文件已保留")
            }
            true
        }.onFailure {
            com.ribbon.gateway.core.RLog.e("Groups", "路由组保存失败: ${it.message}")
        }.getOrDefault(false)
    }

    /** 排好序的只读快照缓存：请求热路径（Router.resolve）每个请求都调 all()，不能每次排序。 */
    @Volatile
    private var sortedCache: List<RoutingGroup>? = null

    fun all(): List<RoutingGroup> = sortedCache ?: synchronized(writeLock) {
        sortedCache ?: groups.values.sortedBy { it.id }.also { sortedCache = it }
    }

    fun find(id: String): RoutingGroup? = groups[id]?.takeIf { it.enabled }

    /** 写成功返回 true；失败回滚内存并返回 false。 */
    fun put(group: RoutingGroup): Boolean = synchronized(writeLock) {
        val prev = groups.put(group.id, group)
        sortedCache = null
        if (save()) return@synchronized true
        if (prev == null) groups.remove(group.id) else groups[group.id] = prev
        false
    }

    /** 删除成功返回 true；写盘失败回滚内存。组不存在无需写盘，返回 true。 */
    fun remove(id: String): Boolean = synchronized(writeLock) {
        val prev = groups.remove(id) ?: return@synchronized true
        sortedCache = null
        if (save()) return@synchronized true
        groups[id] = prev
        false
    }

    companion object {
        fun create(dir: File): RoutingGroupStore = RoutingGroupStore(File(dir, "routing_groups.json"))
    }
}
