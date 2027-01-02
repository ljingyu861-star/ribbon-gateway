package com.ribbon.gateway.channel

/**
 * 上游错误 → [ErrorKind] 的统一分类入口。
 * 判定顺序：结构化字段（error.code / error.type / 业务码）→ HTTP 状态码 →
 * 通用英文关键词兜底；不匹配中文文案。
 */
object ErrorClassifier {

    /**
     * 分类一个失败响应。
     *
     * @param code HTTP 状态码。-1 表示没走到网络层（DNS、连接失败）。
     * @param body 响应体原文（可能为空、可能非 JSON）。
     * @return 结构化分类，界面按它决定颜色与文案。
     */
    fun classify(code: Int, body: String): ErrorKind {
        // ① 没走到网络层
        if (code < 0) return ErrorKind.Unknown

        // ② 结构化字段优先
        val parsed = parseJson(body)
        if (parsed != null) {
            val kind = fromStructured(parsed)
            if (kind != null) return kind
        }

        // ②b 401 非结构化响应（nginx 返回 HTML 页、或空体）：
        //     是上游接入层拒绝，不是账号凭据失效——实测好账号回 HTML 401 被误标死
        if (code == 401 && parsed == null) return ErrorKind.Unknown

        // ③ 模型级 403（无该模型权限）不按账号级拦截处理
        if (code == 403 && "model" in body.lowercase()) return ErrorKind.ModelGone

        // ④ HTTP 状态码
        val byHttp = fromHttp(code)
        if (byHttp != null) return byHttp

        // ④ 通用英文关键词（不依赖具体文案）
        // 关键词宁窄勿宽：把限流误判成「额度用尽」会写入长冷却，把普通 403 文案
        // 误判成风控会污染问题账号页。宁可落到 Unknown 交给上层重试/换号。
        val text = body.lowercase()
        return when {
            "rate limit" in text || "too many requests" in text || "throttl" in text ->
                ErrorKind.RateLimited
            // 并发/限速类 exceeded 是限流，不是额度用尽
            "concurrency" in text && ("exceeded" in text || "limit" in text) ->
                ErrorKind.ModelRateLimited
            "rate" in text && "exceeded" in text -> ErrorKind.RateLimited
            "quota" in text || "insufficient balance" in text ||
                "insufficient credit" in text || "insufficient funds" in text ->
                ErrorKind.Quota
            "unauthorized" in text || "invalid token" in text || "invalid api key" in text ->
                ErrorKind.AuthInvalid
            "forbidden" in text || "access denied" in text ||
                "content policy" in text || "policy violation" in text ->
                ErrorKind.PolicyBlocked
            "model not found" in text || "model does not exist" in text -> ErrorKind.ModelGone
            else -> ErrorKind.Unknown
        }
    }

    /** 从结构化字段判定，覆盖 OpenAI / Anthropic / 华为云格式；渠道业务码由渠道自行扩展。 */
    private fun fromStructured(o: org.json.JSONObject): ErrorKind? {
        // OpenAI: {"error": {"type": "...", "code": "..."}}
        val err = o.optJSONObject("error")
        if (err != null) {
            val type = err.optString("type").lowercase()
            val code = err.optString("code").lowercase()
            when {
                // 上游明确说「请求校验不通过」：以它为准，不看文案关键词。
                // TRAE 的 4011 文案写 rate limit，实为校验不通过；按限流处理会给账号
                // 写冷却，让整个渠道的号陆续进冷却、后续请求全部 503。
                type.contains("request_validation") -> return ErrorKind.Unknown
                type.contains("insufficient_quota") || code.contains("quota") ->
                    return ErrorKind.Quota
                type.contains("rate_limit") || code.contains("rate_limit") ->
                    return ErrorKind.RateLimited
                type.contains("authentication") || code.contains("invalid_api_key") ->
                    return ErrorKind.AuthInvalid
                type.contains("permission") || code.contains("forbidden") ->
                    return ErrorKind.PolicyBlocked
                type.contains("not_found") || code.contains("model_not_found") ->
                    return ErrorKind.ModelGone
            }
        }

        // Anthropic: {"type": "error", "error": {"type": "..."}}
        val type = o.optString("type").lowercase()
        if (type == "error") {
            val nested = o.optJSONObject("error")?.optString("type")?.lowercase()
            when {
                nested?.contains("rate_limit") == true -> return ErrorKind.RateLimited
                nested?.contains("invalid_request") == true -> return ErrorKind.ParamError
                nested?.contains("authentication") == true -> return ErrorKind.AuthInvalid
                nested?.contains("permission") == true -> return ErrorKind.PolicyBlocked
            }
        }

        // error 字段是字符串（OAuth 标准：{"error":"invalid_token"}）时按类型词判
        val errStr = (o.opt("error") as? String).orEmpty().lowercase().trim()
        if (errStr.isNotEmpty()) {
            when {
                errStr.contains("invalid_token") || errStr.contains("invalid_grant") ||
                    errStr == "unauthorized_client" -> return ErrorKind.AuthInvalid
                errStr.contains("rate_limit") || errStr.contains("too_many") -> return ErrorKind.RateLimited
                errStr.contains("quota") -> return ErrorKind.Quota
                errStr.contains("access_denied") || errStr.contains("forbidden") ||
                    errStr.contains("permission") -> return ErrorKind.PolicyBlocked
            }
        }

        // 华为云: {"error_code": "APIG.0301", "error_msg": "..."}
        // 关键词收紧：不能裸匹配 "token"（"token_limit_exceeded" 会被误当凭据失效把号标死），
        // 也不能裸匹配 "0403"/"0429"（"10403" 会误中）——纯数字段只认精确值或点后缀。
        val errorCode = o.optString("error_code").lowercase().trim()
        when {
            errorCode == "0301" || errorCode.endsWith(".0301") ||
                errorCode.contains("authentication") ||
                errorCode.contains("invalid_token") || errorCode.contains("token_expired") ||
                errorCode.contains("token_invalid") || errorCode.contains("unauthorized") ||
                errorCode == "0602" || errorCode.endsWith(".0602") ->
                return ErrorKind.AuthInvalid
            errorCode == "0403" || errorCode.endsWith(".0403") || errorCode.contains("forbidden") ->
                return ErrorKind.PolicyBlocked
            errorCode == "0429" || errorCode.endsWith(".0429") || errorCode.contains("throttled") ->
                return ErrorKind.RateLimited
        }

        // 通用顶层字段
        val code = o.optInt("code", -1)
        when (code) {
            401 -> return ErrorKind.AuthInvalid
            403 -> return ErrorKind.PolicyBlocked
            429 -> return ErrorKind.RateLimited
            404 -> return ErrorKind.ModelGone
        }

        return null
    }

    /** 从 HTTP 状态码判定；403 默认 PolicyBlocked，渠道可在调用前覆盖。 */
    private fun fromHttp(code: Int): ErrorKind? = when (code) {
        401 -> ErrorKind.AuthInvalid
        403 -> ErrorKind.PolicyBlocked
        404 -> ErrorKind.ModelGone
        429 -> ErrorKind.RateLimited
        402 -> ErrorKind.Quota
        400 -> ErrorKind.ParamError
        else -> null
    }

    private fun parseJson(text: String): org.json.JSONObject? =
        runCatching { org.json.JSONObject(text) }.getOrNull()
}

/** ErrorKind → 界面文案；颜色与级别按同一 ErrorKind 派生。 */
fun ErrorKind.toDisplayText(): String = when (this) {
    ErrorKind.Quota -> "额度用尽"
    // 不用「账号被限制」：PolicyBlocked 可能是内容拦截，也可能是权限/账号受限，
    // 文案写「账号被限制」会让用户以为号被封了（且曾被误收进风控关键词）。
    ErrorKind.PolicyBlocked -> "访问被拒"
    ErrorKind.ClientFingerprint -> "客户端指纹被拒"
    ErrorKind.AuthInvalid -> "凭据失效"
    ErrorKind.RateLimited -> "请求过于频繁"
    ErrorKind.ModelRateLimited -> "该模型限流"
    ErrorKind.Queued -> "上游排队中"
    ErrorKind.ModelGone -> "模型不可用"
    ErrorKind.ParamError -> "参数错误"
    ErrorKind.Unknown -> "未知错误"
}

/** 可能携带凭据的字段名（展开到正则里）。 */
private const val SENSITIVE_KEYS =
    "token|secret|cookie|refresh_token|access_token|device_id|api_?key|x-api-key|password|passwd|authorization"

/** JSON/文本里带引号的敏感键值：`"access_token":"eyJ..."` → 打码。 */
private val SENSITIVE_KEY_VALUE = Regex(
    "\"?($SENSITIVE_KEYS)\"?\\s*[:=]\\s*\"[^\"]*\"",
    RegexOption.IGNORE_CASE,
)

/** 无引号形式（URL 查询串 / 表单 / 头文本）：`token=abc12345678` → 打码。只认 8 位以上 token 形状，避免误伤中文文案。 */
private val SENSITIVE_UNQUOTED = Regex(
    "\"?($SENSITIVE_KEYS)\"?\\s*[:=]\\s*([A-Za-z0-9._\\-+/%=]{8,})",
    RegexOption.IGNORE_CASE,
)

/** 裸 Bearer 头文本：`Bearer eyJ...` → `Bearer <redacted>`。 */
private val BEARER_TOKEN = Regex(
    "(Bearer)\\s+([A-Za-z0-9._\\-+/=]{8,})",
    RegexOption.IGNORE_CASE,
)

/**
 * 把上游响应里可能带凭据的键值打码（`access_token":"eyJ..."` → `access_token:<redacted>`），
 * 再用于用户可见的失败文案 / 错误快照。原文仍完整进 RLog.w，这里只影响展示层。
 *
 * 覆盖三类：带引号键值、无引号键值（URL 查询/表单/头文本）、裸 Bearer 令牌。
 * 顺序：先引号形式（值可能含空格），再 Bearer，最后无引号形式（前两步的红字 `<redacted>` 不会被它二次命中）。
 */
internal fun String.redactForDisplay(): String =
    replace(SENSITIVE_KEY_VALUE) { m -> m.groupValues[1] + ":<redacted>" }
        .replace(BEARER_TOKEN) { m -> m.groupValues[1] + " <redacted>" }
        .replace(SENSITIVE_UNQUOTED) { m -> m.groupValues[1] + ":<redacted>" }
