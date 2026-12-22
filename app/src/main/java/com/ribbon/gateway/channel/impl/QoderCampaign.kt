package com.ribbon.gateway.channel.impl

import org.json.JSONArray
import org.json.JSONObject

/**
 * Qoder 活动（campaign）解析的纯逻辑，不依赖 Android / 网络，可单独编译做检查。
 *
 * 上游现状（2026-12-22 对 `GET /sash/api/v1/me/campaigns` 全量实测，126 个账号全部 200）：
 *
 * - 顶层 `claimable` 只表示「有没有待处理的活动」，**不是**「有积分可领」：118/126 个账号
 *   `claimable=true`，但活动全是展示位。
 * - 活动有两种 `actionType`：
 *   - `VIEW_DETAILS`：纯展示位，**没有 `benefit` 字段**，领取后上游什么都不发；
 *   - `CLAIM_BENEFIT`：带 `benefit`，`benefit.kind` 至少有两种：
 *     `CREDITS`（积分）与 `REDEMPTION_CODE`（兑换码，如天猫超市卡）。
 * - `claimStatus` 有 `CLAIMABLE` / `CLAIMED` / `BLOCKED`（带 `failureCode`）。
 *
 * 网关的签到只该领**积分**：把兑换码或展示位领走，上游不会发积分，界面却会报「领到 0 积分」。
 * 所以这里的判定一律以「窗口内 + `benefit.kind == CREDITS`」为准。
 */
object QoderCampaign {

    /** 网关唯一认的权益类型：积分。 */
    const val KIND_CREDITS = "CREDITS"

    /** 同一个人已在别处领走。 */
    const val FAILURE_SAME_PERSON = "SAME_PERSON_ALREADY_CLAIMED"

    private const val STATUS_CLAIMABLE = "CLAIMABLE"
    private const val STATUS_CLAIMED = "CLAIMED"
    private const val STATUS_BLOCKED = "BLOCKED"

    /** 活动数组：根节点 `campaigns` → 根节点 `data` 数组 → `data.campaigns`。 */
    fun arrayOf(root: JSONObject?): JSONArray? {
        if (root == null) return null
        root.optJSONArray("campaigns")?.let { return it }
        root.optJSONArray("data")?.let { return it }
        return root.optJSONObject("data")?.optJSONArray("campaigns")
    }

    /** 活动是否发积分（只认显式 `benefit.kind == CREDITS`）。 */
    fun isCredits(campaign: JSONObject): Boolean =
        campaign.optJSONObject("benefit")?.optString("kind") == KIND_CREDITS

    /**
     * 活动是否处在有效窗口内。
     *
     * `startAt` / `endAt` 是秒级时间戳，缺字段视为不限；未开始就去领上游会回 409。
     */
    fun inWindow(campaign: JSONObject, nowSec: Long): Boolean {
        val startAt = campaign.optLong("startAt", 0L)
        val endAt = campaign.optLong("endAt", 0L)
        if (startAt > 0L && startAt > nowSec) return false
        if (endAt > 0L && endAt <= nowSec) return false
        return true
    }

    /** 现在可以领取的积分活动，按上游数组顺序。 */
    fun claimableCredits(root: JSONObject?, nowSec: Long): List<JSONObject> {
        val arr = arrayOf(root) ?: return emptyList()
        val out = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (!isCredits(c) || !inWindow(c, nowSec)) continue
            if (c.optString("claimStatus") != STATUS_CLAIMABLE) continue
            out.add(c)
        }
        return out
    }

    /** 窗口内是否下发了积分活动（不管领没领）。 */
    fun hasCreditsCampaign(root: JSONObject?, nowSec: Long): Boolean {
        val arr = arrayOf(root) ?: return false
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (isCredits(c) && inWindow(c, nowSec)) return true
        }
        return false
    }

    /**
     * 窗口内的积分活动是否已经领过（含「同一个人在别处领走」）。
     *
     * 只认积分活动：兑换码/展示位已领不算「今日已签」，否则批量签到会把还没领积分的账号跳过。
     */
    fun claimedCredits(root: JSONObject?, nowSec: Long): Boolean {
        val arr = arrayOf(root) ?: return false
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (!isCredits(c) || !inWindow(c, nowSec)) continue
            when (c.optString("claimStatus")) {
                STATUS_CLAIMED -> return true
                STATUS_BLOCKED -> if (c.optString("failureCode") == FAILURE_SAME_PERSON) return true
            }
        }
        return false
    }

    /** 窗口内被上游拒绝领取的积分活动的 `failureCode`，没有则空串。 */
    fun blockedReason(root: JSONObject?, nowSec: Long): String {
        val arr = arrayOf(root) ?: return ""
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (!isCredits(c) || !inWindow(c, nowSec)) continue
            if (c.optString("claimStatus") != STATUS_BLOCKED) continue
            val reason = c.optString("failureCode")
            if (reason.isNotEmpty() && reason != FAILURE_SAME_PERSON) return reason
        }
        return ""
    }

    /**
     * 领取响应里的积分数。
     *
     * 只有 `benefit.kind == CREDITS` 才算数；展示位/兑换码的领取响应里没有积分，
     * 返回 null —— 调用方不得用 `credit` / `rewardCredits` 之类不存在的字段兜底出一个「0 积分」。
     */
    fun rewardOf(claimResponse: JSONObject): Double? {
        val benefit = claimResponse.optJSONObject("benefit") ?: return null
        if (benefit.optString("kind") != KIND_CREDITS) return null
        return looseAmount(benefit.opt("amount"))
    }

    private fun looseAmount(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> v.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }
}
