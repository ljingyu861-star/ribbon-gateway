package com.ribbon.gateway.channel.impl

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * TRAE 模型绑定解析（纯逻辑，不依赖 Android / 网络，可单独编译做检查）。
 *
 * 上游的对话请求要同时给出「分组 function」和「该分组下的真模型名 model_name」，
 * 两者是绑定的：同一个 config_name 在不同分组下真名不同（`solo_coder` 给
 * `Xxx__dev`，`chat` 给裸 `Xxx`），而且**不是每个分组都有这个模型**
 * （例如 `glm-5.2` 就不在默认分组 `solo_coder` 里）。
 *
 * 直接用 config_name 当 model_name 会回 `4023 the model is unknown`，
 * 用错分组会回 `4001 param is invalid`。
 */
object TraeModelBinding {

    /** 模型列表未拉取、也查不到任何分组时的兜底分组。 */
    const val DEFAULT_FUNCTION = "solo_coder"

    /** uid/function/config_name（小写） → 该分组下的真模型名。 */
    private val nameCache = ConcurrentHashMap<String, String>()

    /** uid/config_name（小写） → 拥有该模型的分组集合。 */
    private val configFunctions =
        ConcurrentHashMap<String, CopyOnWriteArraySet<String>>()

    /** uid/config_name（小写） → 模型列表里首次出现的分组（沿用「先到优先」语义）。 */
    private val primaryFunction = ConcurrentHashMap<String, String>()

    /** uid/config_name（小写） → 上游模型列表里的原始写法。发给上游的 config_name 必须用它。 */
    private val canonicalNames = ConcurrentHashMap<String, String>()

    /**
     * 全局兜底表（config_name 小写 → …）：由任意账号拉过的模型表汇总而来。
     *
     * 模型表按账号缓存，但 TRAE 的表对所有账号基本是同一份。新账号冷启动时后台拉表
     * 要几秒、请求最多等 3 秒，等不到就会退回默认分组——而像 `deepseek-v4.1-flash-1214`
     * 这种只在 chat_v3 里的模型就会回 4001。账号自己的表查不到时借这份全局表。
     */
    private val globalPrimaryFunction = ConcurrentHashMap<String, String>()
    private val globalConfigFunctions =
        ConcurrentHashMap<String, CopyOnWriteArraySet<String>>()
    private val globalNameCache = ConcurrentHashMap<String, String>()
    private val globalCanonicalNames = ConcurrentHashMap<String, String>()

    /** 一次对话请求的绑定结果。 */
    data class Binding(
        val configName: String, val function: String, val modelName: String,
        /** true = 没在模型表里查到真名，modelName 是 `config__dev` 兜底值。 */
        val isFallback: Boolean = false,
    )

    /**
     * 记录模型列表里的一条：某分组下某 config 的真名。
     *
     * [modelName] 为空表示该分组下这个 config 没有可用真名（不写进真名缓存）。
     *
     * 缓存键统一小写：客户端常写 `MiniMax-M4`，上游列表里是 `minimax-m4`，
     * 区分大小写就匹配不上，会落到默认分组 + `MiniMax-M4__dev`，上游回 4001。
     */
    fun record(uid: String, function: String, configName: String, modelName: String?) {
        if (function.isBlank() || configName.isBlank()) return
        val lower = configName.lowercase()
        val key = "$uid/$lower"
        primaryFunction.putIfAbsent(key, function)
        configFunctions.computeIfAbsent(key) { CopyOnWriteArraySet() }.add(function)
        canonicalNames.putIfAbsent(key, configName)
        if (!modelName.isNullOrBlank()) {
            nameCache.putIfAbsent("$uid/$function/$lower", modelName)
        }
        // 全局兜底表：任意账号拉过就记一份，供冷启动账号借用
        globalPrimaryFunction.putIfAbsent(lower, function)
        globalConfigFunctions.computeIfAbsent(lower) { CopyOnWriteArraySet() }.add(function)
        globalCanonicalNames.putIfAbsent(lower, configName)
        if (!modelName.isNullOrBlank()) {
            globalNameCache.putIfAbsent("$function/$lower", modelName)
        }
    }

    /** 模型列表里记录的分组（没有记录时返回 null）。 */
    fun primary(uid: String, configName: String): String? =
        primaryFunction["$uid/${configName.lowercase()}"]?.takeIf { it.isNotBlank() }

    /**
     * 解析这次请求该用哪个分组、哪个真名。
     *
     * 按顺序找「这个分组下真的有这个模型的真名」：
     * 客户端显式指定的分组 → 模型列表记录的分组 → 默认分组 → 其它有这个模型的分组。
     * 显式指定的分组里没有真名时**不能停在那里**——那样上游会回 `4001 param is invalid`，
     * 换成一个真的有它的分组才能发出去。
     *
     * 全部查不到才退回 `config_name + "__dev"` 兜底。
     *
     * 匹配大小写不敏感；返回的 [Binding.configName] 是**上游列表里的原始写法**
     * （客户端写 `MiniMax-M4`，上游是 `minimax-m4`，发给上游必须用后者）。
     */
    fun resolve(uid: String, configName: String, requestedFunction: String?): Binding {
        val lower = configName.lowercase()
        val key = "$uid/$lower"
        // 上游的原始写法：查得到就用它，查不到才沿用客户端的
        val canonical = canonicalNames[key] ?: configName
        val preferred = requestedFunction?.takeIf { it.isNotBlank() }
            ?: primary(uid, configName)
            ?: DEFAULT_FUNCTION
        val order = buildList {
            add(preferred)
            primary(uid, configName)?.let { add(it) }
            add(DEFAULT_FUNCTION)
            addAll(configFunctions[key].orEmpty())
        }
        for (fn in order.distinct()) {
            nameCache["$uid/$fn/$lower"]?.takeIf { it.isNotBlank() }
                ?.let { return Binding(canonical, fn, it) }
        }
        // 这个账号还没拉过表：借别的账号拉过的全局表，别退回默认分组
        if (primaryFunction.containsKey(key).not() && globalPrimaryFunction.containsKey(lower)) {
            val gPrimary = globalPrimaryFunction[lower] ?: DEFAULT_FUNCTION
            val gOrder = buildList {
                add(requestedFunction?.takeIf { it.isNotBlank() } ?: gPrimary)
                add(gPrimary)
                addAll(globalConfigFunctions[lower].orEmpty())
            }
            for (fn in gOrder.distinct()) {
                globalNameCache["$fn/$lower"]?.takeIf { it.isNotBlank() }
                    ?.let { return Binding(globalCanonicalNames[lower] ?: canonical, fn, it) }
            }
        }
        return Binding(canonical, preferred, "${canonical}__dev", isFallback = true)
    }

    /** 清空全部缓存（检查用例用）。 */
    fun clear() {
        nameCache.clear()
        canonicalNames.clear()
        globalPrimaryFunction.clear()
        globalConfigFunctions.clear()
        globalNameCache.clear()
        globalCanonicalNames.clear()
        configFunctions.clear()
        primaryFunction.clear()
    }
}
