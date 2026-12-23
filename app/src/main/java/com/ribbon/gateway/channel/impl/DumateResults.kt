package com.ribbon.gateway.channel.impl

import org.json.JSONObject

/**
 * 搭子网页接口 / 取 token 的结果类型。
 *
 * 原来用 object 级共享变量（lastCallError / lastCallHttpCode / lastTokenError）在
 * 函数之间传失败原因，多账号并发时 A 的结果会被 B 读到。改成返回值携带。
 */
/** 网页接口调用结果。 */
sealed interface DumateWeb {
    data class Ok(val json: JSONObject) : DumateWeb
    data class Failed(val httpCode: Int, val error: String) : DumateWeb {
        /** 401 = 凭据失效；403 是策略拦截（与对话路径口径一致）；0 = 网络/解析类。 */
        val isAuthInvalid: Boolean get() = httpCode == 401
        companion object { fun network(error: String) = Failed(0, error) }
    }

    fun failureOrNull(): Failed? = this as? Failed
}

/** 取 token 结果。 */
sealed interface DumateToken {
    data class Ok(val token: String, val expiresAtMs: Long) : DumateToken
    /** 上游明确拒绝：cookie 失效等。 */
    data class Rejected(val error: String) : DumateToken
    /** 网络/超时/非 JSON：cookie 可能是好的。 */
    data class Transient(val error: String) : DumateToken

    val isCredentialRejected: Boolean get() = this is Rejected
}
