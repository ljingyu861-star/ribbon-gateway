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

    /** 终止性的 finish_reason：上游用它表示「这次回答到这里结束」。 */
    private val TERMINAL = setOf("stop", "length", "tool_calls", "function_call", "content_filter")

    fun of(doneSeen: Boolean, finishReason: String, interrupted: Boolean, clientGone: Boolean): End = when {
        clientGone -> End.CLIENT_GONE
        doneSeen -> End.NORMAL
        // 上游给了终止性的 finish_reason 就说明它认为回答已结束——**优先于 interrupted**：
        // 千问办公这类渠道发完 finish_reason 就关流，连接不一定干净关闭
        // （chunked 缺终止块 / RST / 被 idle 看门狗关），此时读会抛 IOException。
        // 若让 interrupted 优先，这类完整回答仍会被判成中断，修复等于不生效。
        finishReason in TERMINAL -> End.NORMAL
        interrupted -> End.INTERRUPTED
        // 非终止性的 finish_reason（理论上不会出现）保守按正常结束处理
        finishReason.isNotEmpty() -> End.NORMAL
        else -> End.TRUNCATED
    }
}
