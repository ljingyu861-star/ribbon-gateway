package com.ribbon.gateway.channel

/**
 * 额度查询结果。
 *
 * 原来 `credits()` 返回 `Credits?`，用 null 同时表示「凭据失效」「网络超时」「渠道不支持」。
 * 这里把失败原因分类出来，用于额度模块的错误展示与排障。
 *
 * 注意（现行口径，见 [com.ribbon.gateway.store.CreditsHealth]）：额度查询结果
 * **不改变**账号健康字段（不写 authInvalid）——额度接口 401 不代表对话接口不可用。
 */
sealed interface CreditsResult {

    /** 查到了额度。 */
    data class Ok(val credits: Credits) : CreditsResult

    /**
     * 查询失败。[kind] 是结构化分类：
     * - [ErrorKind.AuthInvalid] = 本次额度接口拒绝了凭据（**不代表对话也不可用**，不据此标账号失效）
     * - 其它（超时、5xx、限流、解析失败）= 网络或上游问题
     */
    data class Failed(val kind: ErrorKind, val message: String) : CreditsResult

    /** 这个渠道没有额度接口。 */
    data object NotSupported : CreditsResult

    /** 本次额度响应是否是 401 类鉴权拒绝——仅分类标记；调用方不要据此把账号标 `authInvalid`（见 [com.ribbon.gateway.store.CreditsHealth]）。 */
    val isCredentialDead: Boolean get() = this is Failed && kind == ErrorKind.AuthInvalid

    /** 取到额度就返回，否则 null。 */
    fun creditsOrNull(): Credits? = (this as? Ok)?.credits
}
