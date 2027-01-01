package com.ribbon.gateway.channel

import java.util.concurrent.ConcurrentHashMap
import com.ribbon.gateway.core.TimeSource

/**
 * 渠道错误最新快照：每个 (provider, uid, 分类) 只保留最后一条，供卡片显示当前状态；
 * 时间序列全量日志在 RLog。
 */
object ChannelErrors {

    /** 「模型」分类。 */
    const val MODELS = "模型"

    /** 「额度」分类。 */
    const val CREDITS = "额度"

    /** 「对话」分类。 */
    const val CHAT = "对话"

    /** 「签到」分类。 */
    const val CHECKIN = "签到"

    /** 「续期」分类。 */
    const val REFRESH = "续期"

    /** 一条错误记录。 */
    data class Snapshot(
        val message: String,
        val raw: String = "",
        val atMs: Long,
    )

    // key = "provider/uid|分类"
    private val latest = ConcurrentHashMap<String, Snapshot>()

    /**
     * 拼 key。
     *
     * 空 uid 用 `*` 兜 —— 渠道级错误（不分账号）用这个。
     * 公开出来是为了让调用方能自己判断「我查的到底是账号级还是渠道级」。
     */
    fun key(provider: String, uid: String, category: String): String =
        "$provider/${uid.ifEmpty { "*" }}|$category"

    /** 记录一条错误。 */
    fun reportFor(provider: String, uid: String, category: String, message: String, raw: String = "") {
        latest[key(provider, uid, category)] = Snapshot(
            message = message,
            // 上游原文（脱敏后）跟着一起存：message 是人话文案，排障要看原文
            raw = raw.redactForDisplay().take(600),
            atMs = com.ribbon.gateway.core.TimeSource.millis(),
        )
    }

    /**
     * 读最近一条错误的**文本**。
     *
     * 返回 String 而非 [Snapshot]：调用方（`failureReason`）只需要文案，
     * 不需要时间戳。要时间戳用 [snapshotFor]。
     *
     * @return null 表示没有错误记录（不代表成功，只是没记录）
     */
    fun lastFor(provider: String, uid: String, category: String): String? =
        latest[key(provider, uid, category)]?.message

    /** 读最近一条错误的完整快照（含时间戳）。 */
    fun snapshotFor(provider: String, uid: String, category: String): Snapshot? =
        latest[key(provider, uid, category)]

    /** 清除某账号某分类的错误。 */
    fun clearFor(provider: String, uid: String, category: String) {
        latest.remove(key(provider, uid, category))
    }

    /** 清除某账号的所有错误。 */
    fun clearAccount(provider: String, uid: String) {
        val prefix = "$provider/${uid.ifEmpty { "*" }}|"
        latest.keys.filter { it.startsWith(prefix) }.forEach { latest.remove(it) }
    }

    /**
     * 读最近一条（任意分类）。
     *
     * 界面显示「这个账号最近出了什么错」时用，不关心是哪个分类。
     * 多个分类都有记录时取时间最新的那条。
     */
    fun last(provider: String, uid: String): String? {
        val prefix = "$provider/${uid.ifEmpty { "*" }}|"
        return latest.entries
            .filter { it.key.startsWith(prefix) }
            .maxByOrNull { it.value.atMs }
            ?.value?.message
    }

    /** 清空全部（测试与「重置」用）。 */
    fun clearAll() {
        latest.clear()
    }
}
