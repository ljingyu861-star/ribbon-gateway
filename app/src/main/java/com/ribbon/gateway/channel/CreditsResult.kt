package com.ribbon.gateway.channel

/**
 * 额度查询结果。
 *
 * 原来 `credits()` 返回 `Credits?`，用 null 同时表示「凭据失效」「网络超时」「渠道不支持」
 * ——存储层分不出原因，账号会一直显示「正常」而上游早已 401。这里把原因明确出来。
 */
sealed interface CreditsResult {

    /** 查到了额度。 */
    data class Ok(val credits: Credits) : CreditsResult

    /**
     * 查询失败。[kind] 是结构化分类：
     * - [ErrorKind.AuthInvalid] = 凭据已失效，账号需要重新登录
     * - 其它（超时、5xx、限流、解析失败）= 账号可能没问题，**不能**当成凭据失效
     */
    data class Failed(val kind: ErrorKind, val message: String) : CreditsResult

    /** 这个渠道没有额度接口。 */
    data object NotSupported : CreditsResult

    /** 是否凭据已失效——**只有** [ErrorKind.AuthInvalid] 算。 */
    val isCredentialDead: Boolean get() = this is Failed && kind == ErrorKind.AuthInvalid

    /** 取到额度就返回，否则 null。 */
    fun creditsOrNull(): Credits? = (this as? Ok)?.credits
}
