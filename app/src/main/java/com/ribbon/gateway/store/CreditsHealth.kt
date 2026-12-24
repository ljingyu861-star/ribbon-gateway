package com.ribbon.gateway.store

import com.ribbon.gateway.channel.CreditsResult

/**
 * 额度查询结果 → 账号状态怎么变（纯逻辑，可单独检查）。
 *
 * **结论：永远不改账号健康状态。**
 *
 * 实测（2026-12-24，TRAE + Dumate）：45 个被「额度查询 401」标成凭据失效的账号，
 * 对话测试全部成功（最快 170ms）。额度接口与对话接口不是一套鉴权：
 * 额度接口 401 只说明「查不到额度」，不说明「不能对话」。
 *
 * 而续期（renewOne）对一次性票渠道在上游 TokenExpired 时会标 authInvalid——
 * 额度查询触发的续期失败同样会把好账号误标死。
 *
 * 所以：额度查询失败只写 ChannelErrors（额度模块），账号健康只由对话路径判定。
 */
object CreditsHealth {

    /** 是否允许额度查询路径改动账号健康字段。恒为 false。 */
    fun affectsAccountHealth(result: CreditsResult): Boolean = false
}
