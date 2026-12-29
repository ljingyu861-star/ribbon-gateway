package com.ribbon.gateway.server

/**
 * 流是否算「正常结束」的判定。纯逻辑，可单独检查。
 *
 * 背景：流式路径原来只认 `data: [DONE]`，不看 `finish_reason`；而聚合路径
 * （非流式）已经正确地检查了 `finishReason` —— 两条口径不一致。
 * 千问办公的上游发完 `finish_reason` 就直接关流、从不发 `[DONE]`，
 * 于是每次请求都被判成「上游流截断（未收到 [DONE]）」，客户端收到的是
 * 内容完整却带一个错误帧的响应。
 *
 * 上游给了 `finish_reason` 就说明它认为这次回答已经结束：按正常结束处理，
 * 由网关补发 `[DONE]`。没给 `finish_reason` 也没有 `[DONE]` 才是真截断。
 */
object StreamEnding {

    /** 一帧 chunk 里的 finish_reason（空串 / "null" / 非字符串都算没有）。 */
    fun finishReasonOf(frame: org.json.JSONObject): String {
        val choices = frame.optJSONArray("choices") ?: return ""
        for (i in 0 until choices.length()) {
            val ch = choices.optJSONObject(i) ?: continue
            val fr = ch.opt("finish_reason")
            if (fr is String && fr.isNotEmpty() && fr != "null") return fr
        }
        return ""
    }

    /**
     * 流到 EOF 时该怎么收口。
     *
     * @param doneSeen 是否收到过 [DONE]
     * @param finishReason 上游给过的结束原因（空 = 没给）
     * @param interrupted 读流出错 / 被看门狗关流
     * @param clientGone 客户端已断开
     */
    enum class End { NORMAL, TRUNCATED, INTERRUPTED, CLIENT_GONE }

    fun of(doneSeen: Boolean, finishReason: String, interrupted: Boolean, clientGone: Boolean): End = when {
        clientGone -> End.CLIENT_GONE
        doneSeen -> End.NORMAL
        interrupted -> End.INTERRUPTED
        // 上游给了结束原因就是正常结束，只是没发 [DONE]
        finishReason.isNotEmpty() -> End.NORMAL
        else -> End.TRUNCATED
    }
}
