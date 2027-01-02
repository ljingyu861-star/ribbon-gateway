package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import org.json.JSONObject

/**
 * TRAE 上游错误分类（纯逻辑，不依赖 Android / okhttp，可单独编译做检查）。
 *
 * 业务码可能出现在顶层 `code` 或 `error.code`，两处都要认。
 */
internal object TraeErrorKind {

    /**
     * 分类一个失败响应。
     *
     * - **1005 判 ModelGone**：实测同一个账号 `minimax-m4` 能正常出字、
     *   `minimax-m4-highspeed` 回 1005（空消息），说明是**这个模型在 TRAE 上游不可用**，
     *   不是账号额度。判成 Quota 会让网关以为换号能好，白试几个号。
     * - **4001 判 ParamError**：模型名/分组不对时上游回它；配合 [TraeModelBinding] 的
     *   大小写不敏感匹配与分组兜底，正常不该再出现。
     * - **4023 判 ModelGone**：`the model is unknown`。
     */
    fun classify(httpCode: Int, text: String): ErrorKind {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val biz = o?.let {
            when (val c = it.opt("code")) {
                is Number -> c.toInt()
                is String -> c.trim().toIntOrNull() ?: -1
                else -> it.optJSONObject("error")?.optInt("code", -1) ?: -1
            }
        } ?: -1
        return when (biz) {
            // 实测：同账号别的模型能用、这个模型回 1005 → 模型在该渠道不可用
            1005 -> ErrorKind.ModelGone
            4008 -> ErrorKind.Quota
            4001 -> ErrorKind.ParamError
            4023 -> ErrorKind.ModelGone
            1001 -> ErrorKind.AuthInvalid
            // 4011 access_rejected [U002]：上游网关校验未通过（协议/请求构造问题），
            // **不是账号风控**。归 Unknown：只记录错误、不写冷却也不标风控——
            // 归 PolicyBlocked 会给账号写 5 分钟冷却，协议修好后这些号仍被排除出选号。
            4011 -> ErrorKind.Unknown
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }

    /**
     * 给客户端看的错误文案。
     *
     * 1005 / 4023 是「这个模型在 TRAE 上游不可用」，上游 Often 不给文案（只有一句
     * trae error），直接甩错误码用户看不懂；这里换成能读懂的话，同时保留原始码方便排查。
     * 其它错误码保留上游文案。
     */
    fun errorText(biz: Int, upstreamMessage: String): String {
        val raw = upstreamMessage.trim()
        val tail = if (raw.isEmpty() || raw.equals("trae error", ignoreCase = true)) "" else " $raw"
        return when (biz) {
            1005 -> "该模型在 TRAE 上游暂不可用(code=1005)$tail".trim()
            4023 -> "该模型在 TRAE 上游不存在(code=4023)$tail".trim()
            // biz<=0 = 没解析到业务码：直接给上游文案，不拼 code=-1 的噪音
            else -> if (biz <= 0) raw.ifEmpty { "trae error" }
                else "TRAE code=$biz${if (tail.isEmpty()) " trae error" else tail}"
        }
    }
}
