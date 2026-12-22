package com.ribbon.gateway.channel.impl

import org.json.JSONArray
import org.json.JSONObject

/**
 * Qoder 活动解析的检查用例。
 *
 * 不依赖 Android / 网络，用 `fun main()` 直接跑（CI 只跑 assembleDebug，不跑单测，
 * 所以本地用 kotlinc 编译这两个文件执行）：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/channel/impl/QoderCampaign.kt \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/QoderCampaignTest.kt \
 *   -no-stdlib -cp <stdlib>:<org.json jar> -d /tmp/out
 * java -cp /tmp/out:<stdlib>:<org.json jar> com.ribbon.gateway.channel.impl.QoderCampaignTestKt
 * ```
 *
 * 任何一条断言不成立就抛异常，进程非 0 退出。
 *
 * 用例里的活动结构取自 2026-12-22 对上游 `GET /sash/api/v1/me/campaigns` 的实测
 * （126 个账号全量采样），只保留结构与状态，不含任何令牌。
 */
private var checks = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    checks++
    if (!cond) throw AssertionError("FAIL: $name ${if (detail.isEmpty()) "" else "— $detail"}")
    println("  ok  $name")
}

/** 实测：纯展示位活动（无 benefit），claimStatus 可为 CLAIMABLE。 */
private fun viewDetails(id: String, status: String, startAt: Long, endAt: Long) = JSONObject()
    .put("campaignId", id)
    .put("campaignKey", "act-view-$id")
    .put("actionType", "VIEW_DETAILS")
    .put("claimStatus", status)
    .put("startAt", startAt)
    .put("endAt", endAt)
    .put("placements", JSONArray())

/** 实测：兑换码活动（benefit.kind = REDEMPTION_CODE）。 */
private fun redemption(id: String, status: String, startAt: Long, endAt: Long) = JSONObject()
    .put("campaignId", id)
    .put("campaignKey", "act-code-$id")
    .put("actionType", "CLAIM_BENEFIT")
    .put("claimStatus", status)
    .put("startAt", startAt)
    .put("endAt", endAt)
    .put("benefit", JSONObject()
        .put("kind", "REDEMPTION_CODE")
        .put("amount", 1)
        .put("validity", JSONObject().put("mode", "RELATIVE_DAYS").put("days", 30)))

/** 实测：积分活动（benefit.kind = CREDITS）。 */
private fun credits(id: String, status: String, startAt: Long, endAt: Long, amount: Int = 100) =
    JSONObject()
        .put("campaignId", id)
        .put("campaignKey", "act-credits-$id")
        .put("actionType", "CLAIM_BENEFIT")
        .put("claimStatus", status)
        .put("startAt", startAt)
        .put("endAt", endAt)
        .put("benefit", JSONObject().put("kind", "CREDITS").put("amount", amount))

private fun root(vararg campaigns: JSONObject) = JSONObject()
    .put("claimable", true)
    .put("campaigns", JSONArray().apply { campaigns.forEach { put(it) } })

fun main() {
    val now = 1_797_950_000L // 2026-12-22 前后，取一个落在活动窗口内的秒时间戳
    val past = now - 86_400L
    val future = now + 86_400L

    println("== 1. 顶层 claimable=true 但活动全是展示位：没有可领的积分 ==")
    val onlyViews = root(
        viewDetails("v1", "CLAIMABLE", past, future),
        viewDetails("v2", "CLAIMED", past, future),
    )
    check("选不出可领活动", QoderCampaign.claimableCredits(onlyViews, now).isEmpty())
    check("没有积分活动", !QoderCampaign.hasCreditsCampaign(onlyViews, now))
    check("不算今日已签", !QoderCampaign.claimedCredits(onlyViews, now))

    println("== 2. 兑换码活动即使 CLAIMABLE 也不能当积分领 ==")
    val codeClaimable = root(redemption("r1", "CLAIMABLE", past, future))
    check("兑换码不被选中", QoderCampaign.claimableCredits(codeClaimable, now).isEmpty())
    check("兑换码不算积分活动", !QoderCampaign.hasCreditsCampaign(codeClaimable, now))

    println("== 3. 兑换码已领 + 积分活动未下发：不能算今日已签 ==")
    val codeClaimedOnly = root(
        redemption("r1", "CLAIMED", past, future),
        viewDetails("v1", "CLAIMABLE", past, future),
    )
    check("不算今日已签", !QoderCampaign.claimedCredits(codeClaimedOnly, now))

    println("== 4. 窗口内的积分活动可领，且排在兑换码前面也能被选中 ==")
    val both = root(
        redemption("r1", "CLAIMABLE", past, future),
        credits("c1", "CLAIMABLE", past, future),
    )
    val picked = QoderCampaign.claimableCredits(both, now)
    check("只选出积分活动", picked.size == 1, "实际 ${picked.size}")
    check("选中的正是积分活动", picked.first().optString("campaignId") == "c1",
        "实际 ${picked.first().optString("campaignId")}")
    check("有积分活动", QoderCampaign.hasCreditsCampaign(both, now))

    println("== 5. 未开始 / 已结束的活动不领（否则上游 409） ==")
    val notStarted = root(credits("c1", "CLAIMABLE", future, future + 86_400L))
    check("未开始不领", QoderCampaign.claimableCredits(notStarted, now).isEmpty())
    val ended = root(credits("c1", "CLAIMABLE", past - 86_400L, past))
    check("已结束不领", QoderCampaign.claimableCredits(ended, now).isEmpty())
    check("已结束不算今日已签", !QoderCampaign.claimedCredits(ended, now))

    println("== 6. 窗口内积分活动已领 = 今 日已签 ==")
    val claimed = root(credits("c1", "CLAIMED", past, future))
    check("算今日已签", QoderCampaign.claimedCredits(claimed, now))
    check("没有可领的了", QoderCampaign.claimableCredits(claimed, now).isEmpty())
    check("仍是有效活动", QoderCampaign.hasCreditsCampaign(claimed, now))

    println("== 7. 同人已领（BLOCKED + SAME_PERSON_ALREADY_CLAIMED）算已签 ==")
    val blocked = root(credits("c1", "BLOCKED", past, future)
        .put("failureCode", "SAME_PERSON_ALREADY_CLAIMED"))
    check("算今日已签", QoderCampaign.claimedCredits(blocked, now))
    val blockedOther = root(credits("c1", "BLOCKED", past, future).put("failureCode", "NOT_ELIGIBLE"))
    check("其它拒绝原因不算已签", !QoderCampaign.claimedCredits(blockedOther, now))
    check("拒绝原因可读出", QoderCampaign.blockedReason(blockedOther, now) == "NOT_ELIGIBLE",
        "实际 ${QoderCampaign.blockedReason(blockedOther, now)}")

    println("== 8. 领取响应：只有 CREDITS 权益才给积分数 ==")
    val okClaim = JSONObject()
        .put("status", "CLAIMED")
        .put("replayed", false)
        .put("benefit", JSONObject().put("kind", "CREDITS").put("amount", 100))
    check("读到 100 积分", QoderCampaign.rewardOf(okClaim) == 100.0,
        "实际 ${QoderCampaign.rewardOf(okClaim)}")
    val viewClaim = JSONObject().put("status", "CLAIMED").put("replayed", false)
    check("展示位领取不给数", QoderCampaign.rewardOf(viewClaim) == null,
        "实际 ${QoderCampaign.rewardOf(viewClaim)}")
    val codeClaim = JSONObject()
        .put("status", "CLAIMED")
        .put("benefit", JSONObject().put("kind", "REDEMPTION_CODE").put("amount", 1))
    check("兑换码领取不给数", QoderCampaign.rewardOf(codeClaim) == null,
        "实际 ${QoderCampaign.rewardOf(codeClaim)}")
    val fakeFields = JSONObject().put("status", "CLAIMED").put("credit", 0).put("rewardCredits", 0)
    check("不再从 credit / rewardCredits 兜底", QoderCampaign.rewardOf(fakeFields) == null,
        "实际 ${QoderCampaign.rewardOf(fakeFields)}")

    println("== 9. 活动数组的三种包裹形态 ==")
    val arr = JSONArray().put(credits("c1", "CLAIMABLE", past, future))
    check("根节点 campaigns", QoderCampaign.arrayOf(JSONObject().put("campaigns", arr)) != null)
    check("根节点 data 数组", QoderCampaign.arrayOf(JSONObject().put("data", arr)) != null)
    check("data.campaigns", QoderCampaign.arrayOf(
        JSONObject().put("data", JSONObject().put("campaigns", arr))) != null)
    check("没有数组时返回 null", QoderCampaign.arrayOf(JSONObject()) == null)

    println("全部通过：$checks 项断言")
}
