package com.ribbon.gateway.server

import org.json.JSONArray
import org.json.JSONObject

/**
 * 请求形态判定（纯逻辑）：这个请求体里有没有图片。
 *
 * 用途：带图片的请求跳过「已知处理不了图片」的渠道。OpenAI 格式是
 * `messages[].content[].type == "image_url"`，Anthropic 格式是 `type == "image"`。
 */
object RequestShape {

    fun hasImage(body: JSONObject?): Boolean {
        if (body == null) return false
        if (walk(body, 0)) return true
        return false
    }

    /** 深度遍历找图片部件；上限 12 层防止异常结构拖垮请求。 */
    private fun walk(v: Any?, depth: Int): Boolean {
        if (depth > 12) return false
        when (v) {
            is JSONObject -> {
                val t = v.optString("type")
                // OpenAI 用 image_url / input_image，Anthropic 用 image（内容放在 source 里）
                if (t == "image_url" || t == "input_image" || t == "image") return true
                for (key in v.keys()) if (walk(v.opt(key), depth + 1)) return true
            }
            is JSONArray -> for (i in 0 until v.length()) if (walk(v.opt(i), depth + 1)) return true
        }
        return false
    }
}

/**
 * 「某渠道处理不了带图片的请求」的学习缓存。
 *
 * 背景：路由层没有图片感知，只有 MiniMax 声明了支持图片；其它渠道没声明但大多能用。
 * 靠声明跳过会误伤，所以靠实测：渠道对带图请求回明确的图片错误就记住它，
 * 一段时间内带图请求不再选它；它哪天带图成功就立刻清除。
 */
class ImageUnsupportedCache(
    private val ttlMs: Long = TTL_MS,
) {
    private val until = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun mark(provider: String, nowMs: Long) { until[provider] = nowMs + ttlMs }

    fun isUnsupported(provider: String, nowMs: Long): Boolean {
        val t = until[provider] ?: return false
        if (nowMs >= t) { until.remove(provider); return false }
        return true
    }

    fun clear(provider: String) { until.remove(provider) }

    /**
     * 失败原因是否明确指向图片。只认带「image/图片」且带失败/不支持语义的文案；
     * 「All models failed」这类泛化错误不算，避免把只是临时故障的渠道误标成不支持图片。
     */
    fun looksLikeImageFailure(reason: String): Boolean {
        val r = reason.lowercase()
        val mentionsImage = "image" in r || "图片" in r || "图像" in r
        if (!mentionsImage) return false
        return listOf("fail", "error", "preprocess", "unsupport", "not support", "invalid", "失败", "不支持").any { it in r }
    }

    companion object { const val TTL_MS = 30 * 60_000L }
}
