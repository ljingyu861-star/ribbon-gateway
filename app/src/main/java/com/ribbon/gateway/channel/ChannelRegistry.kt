package com.ribbon.gateway.channel

/**
 * 渠道注册表。**所有已知渠道在这里登记**。
 *
 * 按 id 查找，不支持模糊匹配 —— 渠道 id 是稳定标识，改名等于换一个渠道。
 *
 * ## 加渠道的顺序
 * 1. 在 `channel/impl/` 下写 `XxxChannel.kt`，实现 [Channel]（需要对话就再实现 [ChatChannel]）
 * 2. 在下方 `init` 块里加一行 `register(XxxChannel)`（`register` 是私有方法，只能在这里调）
 * 3. 界面会自动出现该渠道的登录入口（[all] 返回按 id 排序后的列表）
 *
 * 只需要这一处登记，别处不用改。
 */
object ChannelRegistry {

    private val map = mutableMapOf<String, Channel>()

    init {
        // 内部按 id 存 map，注册顺序不影响查询；[all] 会统一按 id 排序输出。
        // 下面按类名字母序顺排，方便人工浏览；新增时放哪一行都能工作。
        register(com.ribbon.gateway.channel.impl.AutoClawCNChannel)
        register(com.ribbon.gateway.channel.impl.DumateChannel)
        register(com.ribbon.gateway.channel.impl.LoomyChannel)
        register(com.ribbon.gateway.channel.impl.MiniMaxChannel)
        register(com.ribbon.gateway.channel.impl.QoderCNChannel)
        register(com.ribbon.gateway.channel.impl.QwenOfficeChannel)
        register(com.ribbon.gateway.channel.impl.RaccoonChannel)
        register(com.ribbon.gateway.channel.impl.TraeChannel)
        register(com.ribbon.gateway.channel.impl.WorkBuddyChannel)
        register(com.ribbon.gateway.channel.impl.WorkBuddyIntlChannel)
        // 加一个渠道 = 在 impl/ 下写 XxxChannel.kt + 在 init 里加一行 register(...)，不需要改别处。
    }

    private fun register(channel: Channel) {
        map[channel.id] = channel
    }

    /** 按 id 查找。找不到返回 null。 */
    fun byId(id: String): Channel? = map[id]

    /**
     * 按账号查渠道。与 [byId] 的区别只是入参形态，语义一致。
     */
    fun of(account: com.ribbon.gateway.store.Account): Channel? = map[account.provider]

    /**
     * 按渠道对象查渠道（归一化）。
     *
     * 有些调用点手里已经有 Channel 了（如从 `byProvider` 拿的），
     * 但可能是旧实例。这里按 id 重新查一次，保证拿到的是注册表里的那个。
     */
    fun of(channel: Channel): Channel? = map[channel.id]

    /** 列出所有已注册渠道。 */
    fun all(): List<Channel> = map.values.sortedBy { it.id }

    /**
     * 渠道的界面显示名。找不到渠道时返回 id 本身。
     *
     * 同名渠道（同产品多区服，如国内版与国际版）补 vendor 的区服段，
     * 否则两者在界面上无法区分。区服段取 `vendor` 里 `· ` 之后的部分。
     */
    fun labelOf(id: String): String {
        val ch = byId(id) ?: return id
        if (map.values.count { it.displayName == ch.displayName } <= 1) return ch.displayName
        if (ch.vendor.isBlank()) return ch.displayName
        val region = ch.vendor.substringAfter("· ").trim()
        return if (region.isEmpty() || region == ch.vendor) {
            ch.displayName
        } else {
            ch.displayName + " · " + region
        }
    }

}
