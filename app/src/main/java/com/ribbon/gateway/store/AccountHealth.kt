package com.ribbon.gateway.store

import com.ribbon.gateway.channel.ChannelErrorText

/**
 * 账号健康判定（纯读时判定，不新增持久字段）。
 *
 * 放在 store 包是因为 store 层（BatchJobs / AccountStore / AccountTransfer）
 * 和 UI 层都要用；原来定义在 ui 包，store 反向依赖 UI，分层是反的。
 * UI 侧的 ChannelCards.kt 保留同名转发，调用方不用改 import。
 */

/** 凭据已失效：authInvalid 标记或最近一次错误是鉴权失败。 */
fun isCredentialDead(acc: Account, now: Long): Boolean {
    if (acc.authInvalid) return true
    return acc.lastErrorKind == ChannelErrorText.KIND_AUTH_INVALID
}

/** 凭据已过期且无法续期（没有 refresh_token，或 refresh_token 也过期了）。 */
fun isCredentialExpired(acc: Account, now: Long): Boolean {
    if (acc.expiresAtMs <= 0 || now < acc.expiresAtMs) return false
    val canRefresh = acc.refreshToken.isNotEmpty() &&
        (acc.refreshExpiresAtMs <= 0 || now < acc.refreshExpiresAtMs)
    return !canRefresh
}

/**
 * 凭据已过期但**还能续期**（有 refresh_token 且它没过期）。
 *
 * 与 [isCredentialExpired] 的区别：这个号不需要重新登录，续期成功就能用。
 * 选号仍然排除它（票已过期，发出去必然 401），但界面上必须让它可见。
 */
fun isCredentialStale(acc: Account, now: Long): Boolean {
    if (acc.expiresAtMs <= 0 || now < acc.expiresAtMs) return false
    if (acc.authInvalid) return false
    return acc.refreshToken.isNotEmpty() &&
        (acc.refreshExpiresAtMs <= 0 || now < acc.refreshExpiresAtMs)
}

/**
 * 需要人工处理的问题账号——**全项目唯一的过滤入口**。
 *
 * 只有三类算：凭据失效、风控中、凭据已过期且无法续期。
 * 冷却、限流、无额度是暂时状态，不算问题账号，不移走。
 */
fun isProblemAccount(
    acc: Account,
    now: Long = com.ribbon.gateway.core.TimeSource.millis(),
): Boolean = isCredentialDead(acc, now) || acc.riskActive(now) || isCredentialExpired(acc, now)

/** 额度排序键：有额度按额度排，无额度排最后，未查询（-1）排在其前。 */
fun creditsSortKey(a: Account): Double = when {
    a.credits > 0 -> a.credits
    a.credits == 0.0 -> -1.0
    else -> -0.5
}
