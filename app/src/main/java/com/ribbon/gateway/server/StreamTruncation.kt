package com.ribbon.gateway.server

import org.json.JSONObject

/**
 * 上游流截断时给客户端的错误帧。
 *
 * 函数内触发条件：响应头已写给客户端、doneSeen=false、客户端还在。
 * 调用方应先结合 [StreamEnding] 判出异常结束（有终止性 finish_reason 的不算截断），
 * 再调 [shouldWriteErrorFrame]——参数 doneSeen 本身不包含 finish_reason 信息。
 * 这时客户端收到的正文是半截的，没有错误帧它无法区分「正常结束」和「被截断」。
 *
 * 注意：**不能带 [DONE]**——那是正常结束的标志，加了客户端会以为完整。
 */
object StreamTruncation {

    fun shouldWriteErrorFrame(headWritten: Boolean, doneSeen: Boolean, clientGone: Boolean): Boolean =
        headWritten && !doneSeen && !clientGone

    /** SSE 错误事件（data: {...}\n\n），形状与 OpenAI 的流式错误一致。 */
    fun errorFrame(reason: String): String {
        val payload = JSONObject()
            .put("error", JSONObject()
                .put("message", reason)
                .put("type", "upstream_error")
                .put("code", "stream_truncated"))
        return "data: " + payload.toString() + "\n\n"
    }
}
