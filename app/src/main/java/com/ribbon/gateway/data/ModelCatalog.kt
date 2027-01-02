package com.ribbon.gateway.data

import kotlinx.coroutines.ThreadContextElement
import org.json.JSONObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 模型目录缓存：列出模型 key、查展示信息、登记异步拉取结果。
 * 数据源是各渠道的 knownModels，缓存避免每次 UI 刷新重新拼。
 */
object ModelCatalog {

    data class Entry(
        val name: String,
        /** 上游标的额度提示（如「免费」「10 次/天」）。空串 = 未标注。 */
        val credits: String = "",
        /** 是否免费额度。false = 未知或收费。 */
        val isFree: Boolean = false,
        val maxInputTokens: Int = 0,
        val maxOutputTokens: Int = 0,
        val supportsReasoning: Boolean = false,
        val supportsTools: Boolean = false,
        val supportsImages: Boolean = false,
    )

    data class FetchTicket(
        val provider: String,
        val generation: Long,
        internal val accountUid: String? = null,
    )

    private data class FetchAccount(val provider: String, val uid: String)

    /** 渠道 fetchModels 签名固定，账号身份随协程调度传递，供 beginFetch 绑定贡献者。 */
    private val fetchAccount = ThreadLocal<FetchAccount?>()

    private class AccountFetchContext(
        private val account: FetchAccount,
    ) : ThreadContextElement<FetchAccount?>,
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<AccountFetchContext>

        override fun updateThreadContext(context: CoroutineContext): FetchAccount? {
            val previous = fetchAccount.get()
            fetchAccount.set(account)
            return previous
        }

        override fun restoreThreadContext(context: CoroutineContext, oldState: FetchAccount?) {
            if (oldState == null) fetchAccount.remove() else fetchAccount.set(oldState)
        }
    }

    fun accountContext(provider: String, uid: String): CoroutineContext =
        AccountFetchContext(FetchAccount(provider, uid))

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()

    /** provider/uid → 该账号最近一次真实上游集合；空 uid 是导入等非账号贡献。 */
    private val contributions = mutableMapOf<String, MutableMap<String, Entry>>()

    /** 各渠道最近一次拉取成功的时刻（毫秒）。用于 [isFresh] 判 TTL。 */
    private val fetchedAt = mutableMapOf<String, Long>()

    /** 拉取序号按 provider/uid 隔离；provider 级序号用于拒绝旧的无账号写回。 */
    private val fetchGenerations = mutableMapOf<String, Long>()

    /** 模型表缓存有效期；过期只标「可能已变」，旧列表仍可用。 */
    private val TTL_MS = 6 * 60 * 60 * 1000L

    /** 模型 key 格式：`provider/model`。 */
    fun allKeys(): List<String> = synchronized(lock) {
        entries.keys.toList().sorted()
    }

    fun entryOf(provider: String, model: String): Entry? = synchronized(lock) {
        entries["$provider/$model"]
    }

    /** 开始真实上游拉取；账号上下文存在时，本轮只替换该账号自己的贡献。 */
    fun beginFetch(provider: String): FetchTicket = synchronized(lock) {
        val account = fetchAccount.get()?.takeIf { it.provider == provider }
        val providerNext = (fetchGenerations[provider] ?: 0L) + 1L
        fetchGenerations[provider] = providerNext
        val key = if (account == null) provider else "${account.provider}/${account.uid}"
        val next = (fetchGenerations[key] ?: 0L) + 1L
        fetchGenerations[key] = next
        FetchTicket(provider, next, account?.uid)
    }

    /** 当前序号是否仍是同一贡献者最新拉取。 */
    fun isCurrent(ticket: FetchTicket): Boolean = synchronized(lock) {
        fetchGenerations[generationKey(ticket)] == ticket.generation
    }

    private fun generationKey(ticket: FetchTicket): String =
        ticket.accountUid?.let { "${ticket.provider}/$it" } ?: ticket.provider

    /** 真实上游结果：账号上下文内替换该账号 fresh 集合，再重建渠道并集。 */
    fun put(ticket: FetchTicket, models: List<JSONObject>, replace: Boolean = false): Boolean {
        synchronized(lock) {
            if (!isCurrent(ticket)) return false
            val fresh = LinkedHashMap<String, Entry>()
            for (m in models) {
                val id = m.optString("id")
                if (id.isEmpty()) continue
                val raw = m.optString("name", id)
                fresh[id] = Entry(
                    name = if (raw.isBlank() || raw == id || raw == id.substringAfterLast('/')) {
                        prettyName(id)
                    } else raw,
                    credits = m.optString("credits", ""),
                    isFree = m.optBoolean("free", false),
                    maxInputTokens = m.optInt("max_input_tokens", 0),
                    maxOutputTokens = m.optInt("max_output_tokens", 0),
                    supportsReasoning = m.optBoolean("supports_reasoning", false),
                    supportsTools = m.optBoolean("supports_tools", false),
                    supportsImages = m.optBoolean("supports_images", false),
                )
            }
            if (fresh.isEmpty()) return false
            syncLocked(ticket, fresh, replace = replace)
            return true
        }
    }

    /** 只登记模型 id；账号上下文内同样替换该账号 fresh 集合。 */
    fun putIds(ticket: FetchTicket, ids: List<String>, replace: Boolean = false): Boolean {
        synchronized(lock) {
            if (!isCurrent(ticket)) return false
            val fresh = LinkedHashMap<String, Entry>()
            for (id in ids) {
                if (id.isEmpty()) continue
                fresh[id] = entries["${ticket.provider}/$id"] ?: Entry(name = prettyName(id))
            }
            if (fresh.isEmpty()) return false
            syncLocked(ticket, fresh, replace = replace)
            return true
        }
    }

    /** 启动预热/导入用：只合并，不删除；启动时可带 uid 恢复该账号贡献。 */
    fun mergeIds(provider: String, ids: List<String>, accountUid: String? = null) {
        synchronized(lock) {
            val fresh = ids.filter { it.isNotBlank() }
                .associateWith { entries["$provider/$it"] ?: Entry(name = prettyName(it)) }
            if (fresh.isEmpty()) return@synchronized
            val key = "$provider/${accountUid.orEmpty()}"
            val target = contributions.getOrPut(key) { mutableMapOf() }
            fresh.forEach { (id, entry) ->
                val old = target[id]
                target[id] = richer(old, entry)
            }
            rebuildProviderLocked(provider)
        }
    }

    /** 删除账号时同时移除其目录贡献，其余账号模型不受影响。 */
    fun removeAccount(provider: String, uid: String) {
        synchronized(lock) {
            if (contributions.remove("$provider/$uid") != null) rebuildProviderLocked(provider)
        }
    }

    /** 元数据越完整越优先，避免后到的纯 id 列表覆盖上游名称、额度与能力。 */
    private fun completeness(e: Entry): Int {
        var score = if (e.name.isNotBlank()) 1 else 0
        if (e.credits.isNotBlank()) score += 4
        if (e.isFree) score += 1
        if (e.maxInputTokens > 0) score += 1
        if (e.maxOutputTokens > 0) score += 1
        if (e.supportsReasoning) score += 1
        if (e.supportsTools) score += 1
        if (e.supportsImages) score += 1
        return score
    }

    private fun richer(old: Entry?, fresh: Entry): Entry =
        if (old != null && completeness(old) > completeness(fresh)) old else fresh

    private fun syncLocked(ticket: FetchTicket, fresh: Map<String, Entry>, replace: Boolean) {
        val key = "${ticket.provider}/${ticket.accountUid.orEmpty()}"
        if (ticket.accountUid != null || replace) {
            contributions[key] = fresh.toMutableMap()
        } else {
            val target = contributions.getOrPut(key) { mutableMapOf() }
            fresh.forEach { (id, entry) -> target[id] = richer(target[id], entry) }
        }
        rebuildProviderLocked(ticket.provider)
        fetchedAt[ticket.provider] = com.ribbon.gateway.core.TimeSource.millis()
    }

    /** 由所有账号贡献重建渠道并集，不修改账号自己的 knownModels。 */
    private fun rebuildProviderLocked(provider: String) {
        entries.keys.removeAll { it.startsWith("$provider/") }
        val merged = mutableMapOf<String, Entry>()
        contributions.keys.filter { it.startsWith("$provider/") }.sorted().forEach { key ->
            contributions[key].orEmpty().forEach { (id, entry) ->
                merged[id] = richer(merged[id], entry)
            }
        }
        merged.forEach { (id, entry) -> entries["$provider/$id"] = entry }
    }

    /** 渠道给的 name 就是原始 id 时，换成可读显示名。 */
    fun prettyName(id: String): String {
        val raw = id.substringAfterLast('/')
        ALIAS[raw.lowercase()]?.let { return it }
        // 分段：连字符/下划线切词，每段按词典或首字母大写处理
        val parts = raw.split('-', '_').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return raw
        return parts.joinToString("-") { p -> WORD[p.lowercase()] ?: capWord(p) }
    }

    private fun capWord(s: String): String {
        // 纯数字或带点的版本号原样保留
        if (s.all { it.isDigit() || it == '.' }) return s
        // 形如 4o / 5.2 / v3 的短代号原样
        if (s.length <= 3 && s.any { it.isDigit() }) return s.lowercase()
        return s.replaceFirstChar { it.uppercaseChar() }
    }

    /** 整串别名：上游内部代号 → 对外产品名。 */
    private val ALIAS = mapOf(
        "auto" to "Auto(自动选择)",
        "default-model" to "Auto(自动选择)",
        "fast-model" to "Fast(快速)",
        "balanced-model" to "Balanced(均衡)",
        "primary-model" to "Primary(旗舰)",
        "auto-chat" to "Auto Chat",
    )

    /** 词段词典：小写词 → 展示写法。 */
    private val WORD = mapOf(
        "gpt" to "GPT", "glm" to "GLM", "qwen" to "Qwen", "qwq" to "QwQ",
        "deepseek" to "DeepSeek", "kimi" to "Kimi", "minimax" to "MiniMax",
        "mimo" to "MiMo", "hy" to "Hunyuan", "hunyuan" to "Hunyuan",
        "claude" to "Claude", "gemini" to "Gemini", "grok" to "Grok",
        "llama" to "Llama", "mistral" to "Mistral", "doubao" to "Doubao",
        "step" to "Step", "ernie" to "ERNIE", "spark" to "Spark",
        "max" to "Max", "pro" to "Pro", "plus" to "Plus", "flash" to "Flash",
        "lite" to "Lite", "turbo" to "Turbo", "preview" to "Preview",
        "latest" to "Latest", "thinking" to "Thinking", "chat" to "Chat",
        "instruct" to "Instruct", "vision" to "Vision", "coder" to "Coder",
        "air" to "Air", "mini" to "Mini", "nano" to "Nano", "std" to "Std",
        "space" to "Space", "bunny" to "Bunny", "sonnet" to "Sonnet",
        "opus" to "Opus", "haiku" to "Haiku", "o4" to "o4", "o3" to "o3",
    )

    fun removeAlias(provider: String, model: String) {
        synchronized(lock) {
            contributions.filterKeys { it.startsWith("$provider/") }
                .forEach { (_, models) -> models.remove(model) }
            rebuildProviderLocked(provider)
        }
    }

    /** 清空某渠道的缓存。 */
    fun clear(provider: String) {
        synchronized(lock) {
            contributions.keys.removeAll { it.startsWith("$provider/") }
            rebuildProviderLocked(provider)
        }
    }

    /** 全部渠道缓存标过期：旧条目仍可读，isFresh 变 false 触发重拉。 */
    fun invalidate() {
        synchronized(lock) {
            fetchedAt.clear()
        }
    }

    /** 某渠道已拉到的模型列表：model → Entry，按渠道分组供界面展开。 */
    fun entriesOf(provider: String): Map<String, Entry> = synchronized(lock) {
        entries.filterKeys { it.startsWith("$provider/") }
            .mapKeys { it.key.removePrefix("$provider/") }
    }

    /** 某渠道的模型列表是否在 TTL 内；过期仍可用，只标「可能已变」。 */
    fun isFresh(provider: String): Boolean = synchronized(lock) {
        val at = fetchedAt[provider] ?: return@synchronized false
        com.ribbon.gateway.core.TimeSource.millis() - at < TTL_MS
    }

}
