package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import org.json.JSONObject

/**
 * 小浣熊上游错误分类（纯逻辑，不依赖 Android / okhttp，可单独编译做检查）。
 *
 * 业务码可能出现在两个位置：顶层 `code`（签到/积分类接口）或 `error.code`（对话接口）。
 * 两处都要认。
 */
internal object RaccoonErrorKind {

    /** 积分余额不足。上游塞在 HTTP 400 + `invalid_request_error` 里。 */
    private const val BIZ_NO_CREDIT = 1000007

    /**
     * 分类一个失败响应。
     *
     * **1000007 必须判 Quota**：上游把「积分余额不足，请充值后重试」放在
     * HTTP 400 + `type=invalid_request_error` 里，不认这个业务码就会落到通用分类器的
     * HTTP 400 → ParamError，而 `route()` 见到 ParamError 直接 break 不换号——
     * 用户挂 100 多个号，一个号没额度就把整个请求打断了。
     */
    /**
     * 响应体是否有明确的风控语义。只有业务码 200109 或带 risk / block / 风控 / 封禁
     * 这类词才算；空体和通用拒绝不算。
     */
    fun looksLikeRiskControl(text: String): Boolean {
        val t = text.lowercase()
        if (t.isBlank()) return false
        if ("200109" in t) return true
        return listOf("risk", "block", "风控", "封禁", "ban").any { it in t }
    }

    fun classify(httpCode: Int, text: String): ErrorKind {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val biz = when (val c = o?.opt("code")) {
            is Number -> c.toInt()
            is String -> c.trim().toIntOrNull() ?: -1
            else -> o?.optJSONObject("error")?.optInt("code", -1) ?: -1
        }
        // 上游明确说「请求校验不通过」时以它为准（ErrorClassifier → Unknown），HTTP 码短路不得绕过。
        val t = text.lowercase()
        if (t.contains("request_validation")) return ErrorKind.Unknown
        return when {
            httpCode == 402 || biz == 402 -> ErrorKind.Quota
            // 积分余额不足：是账号级额度问题，换一个号就能继续，必须判额度
            biz == BIZ_NO_CREDIT -> ErrorKind.Quota
            biz == 200003 -> ErrorKind.AuthInvalid
            // 200114：「当前请求无权访问模型服务」——该账号没这个模型的权限。
            // 属于模型级不可用，只冷却/剔除该模型，不要误标风控
            biz == 200114 -> ErrorKind.ModelGone
            // 200108 与 200103 都是限流；200103 是实测拿到的 limiter_request_error
            biz == 200108 || biz == 200103 -> ErrorKind.RateLimited
            // 200109 风控封禁（非官方客户端/异常调用），不是普通限流
            biz == 200109 -> ErrorKind.PolicyBlocked
            httpCode == 401 -> ErrorKind.AuthInvalid
            // 裸 403（空体 / 无业务码）是接入层限流，不是风控——小浣熊的限流有时候
            // 回 403 空体，一律判风控会把限流的号标成「风控中」进问题账号页。
            // 只有响应体里带明确风控语义时才算 PolicyBlocked。
            httpCode == 403 -> if (looksLikeRiskControl(text)) ErrorKind.PolicyBlocked
            else ErrorKind.RateLimited
            httpCode == 429 -> ErrorKind.RateLimited
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }
}
