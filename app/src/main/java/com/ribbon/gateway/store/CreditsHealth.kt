package com.ribbon.gateway.store

import com.ribbon.gateway.channel.CreditsResult
import com.ribbon.gateway.channel.ErrorKind

/**
 * 额度查询结果 → 账号状态怎么变（纯逻辑，可单独检查）。
 *
 * 背景：对话路径遇到 401 会先续期，续期成功就不标失效；额度路径原来直接标，
 * 一个只是 access_token 过期、refresh_token 还有效的账号刷新额度时就被误标
 * 「凭据失效」。两条路径必须用同一套规则。
 *
 * 规则：
 * - 只有 [ErrorKind.AuthInvalid]（401）才可能标失效；403 一律不标——5 个渠道的
 *   对话路径都把 403 当限流/策略拦截，WorkBuddy 的 403 甚至是缺请求头导致的
 * - 标失效前先看能不能续期：有 refresh_token 且未过期就先续期，续期成功不标
 */
object CreditsHealth {

    /** 查询额度后要对账号做的状态变更。 */
    sealed interface Decision {
        /** 不动账号状态。 */
        data object None : Decision

        /** 先续期，续期结果决定下一步（续期失败再标失效）。 */
        data object TryRenew : Decision

        /** 直接标凭据失效。[reason] 写进账号的错误文案。 */
        data class MarkDead(val reason: String) : Decision
    }

    /**
     * @param result 渠道返回的额度查询结果
     * @param canRenew 账号当前是否具备续期条件（有 refresh_token 且未过期）
     */
    fun decide(result: CreditsResult, canRenew: Boolean): Decision = when {
        // 403 等非 401 的鉴权类失败：不标失效，账号可能只是被限流或请求构造有问题
        !result.isCredentialDead -> Decision.None
        canRenew -> Decision.TryRenew
        else -> Decision.MarkDead(reasonOf(result))
    }

    /** 失效原因文案（写进账号卡）。 */
    fun reasonOf(result: CreditsResult): String {
        val msg = (result as? CreditsResult.Failed)?.message ?: ""
        return if (msg.isEmpty()) "额度查询返回凭据失效，请重新登录"
        else "额度查询 $msg，请重新登录"
    }
}
