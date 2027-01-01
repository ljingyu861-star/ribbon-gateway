package com.ribbon.gateway.channel

/**
 * 续期响应「票是否已作废」的判定。纯逻辑，可单独检查。
 *
 * 背景（实测）：MiniMax 的 `/oauth2/token` 对无效 refresh_token 回
 * **HTTP 400 + `{"error":"invalid_grant"}`**，不是 401/403。
 * 而原实现把 401/403 判成 TokenExpired（一次性票渠道会把账号标死）、
 * 把 400 判成 Other（慢速重试）——两个方向都错：
 * 403 多半是接入层限流/拦截（同一渠道的 chat 路径就把 403 判成限流），
 * 把好账号标死；而真正作废的 400 反而永远不标死，一直慢速重试。
 */
object RefreshVerdict {

    /** OAuth 标准的「票已作废」错误码。 */
    private const val INVALID_GRANT = "invalid_grant"

    /** 明确表示票作废的业务码（各渠道实测到的）。 */
    private val EXPIRED_BIZ = setOf("100002", "200003")

    enum class Verdict {
        /** 票确实作废了：标死，不再重试。 */
        EXPIRED,

        /** 临时故障（限流/5xx/接入层拦截）：不标死，交调度器重试。 */
        TRANSIENT,
    }

    /**
     * @param httpCode 上游 HTTP 状态码
     * @param body 响应体原文（用于找 OAuth 错误码与业务码）
     */
    fun of(httpCode: Int, body: String): Verdict {
        // 401 本身就是「凭据无效」：不看响应体（可能是 HTML/空体），直接判作废。
        // 续期端点只带 refresh 票，401 不可能是接入层对好账号的拦截——
        // 这与 chat 路径上「裸 401 不标死」不冲突：chat 401 可能是 CDN 拦截，
        // 而 refresh 401 实测（TRAE 20101）就是票作废。
        if (httpCode == 401) return Verdict.EXPIRED
        // 403 在多数上游是接入层限流/拦截，不是票作废：
        // 只有响应体里明确带作废语义才认，否则按临时故障重试。
        if (httpCode == 403) return if (mentionsExpired(body)) Verdict.EXPIRED else Verdict.TRANSIENT
        // 400/422：OAuth 用 400 + invalid_grant 表达「票不能再用」
        if (httpCode == 400 || httpCode == 422) {
            return if (mentionsExpired(body)) Verdict.EXPIRED else Verdict.TRANSIENT
        }
        if (httpCode in 500..599) return Verdict.TRANSIENT
        return Verdict.TRANSIENT
    }

    /** 响应体里有没有「票已作废」的明确语义。 */
    private fun mentionsExpired(body: String): Boolean {
        val t = body.lowercase()
        if (INVALID_GRANT in t) return true
        if ("refresh token can no longer be used" in t) return true
        if ("token expired" in t || "token_expired" in t) return true
        if ("invalid_refresh_token" in t) return true
        // 业务码：形如 "code":100002 / "code": 200003
        // 右侧加数字边界：1000021 这类更长业务码不能命中 100002。
        for (biz in EXPIRED_BIZ) {
            if (Regex("\"(?:code|status|err_code)\"\\s*:\\s*\"?$biz(?![0-9])").containsMatchIn(t)) return true
        }
        return false
    }
}
