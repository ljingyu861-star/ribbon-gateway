package com.ribbon.gateway.channel.impl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Qoder 活动解析的检查用例。
 *
 * 不依赖 Android / 网络，是标准 JUnit 用例：CI 的 `./gradlew testDebugUnitTest` 会直接执行。
 * 本机没有 JDK / Android SDK、跑不了 gradle 时，也可以脱离 gradle 单独编译运行：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/channel/impl/QoderCampaign.kt \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/QoderCampaignTest.kt \
 *   -no-stdlib -cp <stdlib>:<org.json jar>:<junit>:<hamcrest> -d /tmp/out
 * java -cp /tmp/out:<stdlib>:<org.json jar>:<junit>:<hamcrest> \
 *   org.junit.runner.JUnitCore com.ribbon.gateway.channel.impl.QoderCampaignTest
 * ```
 *
 * 任何一条断言不成立，JUnit 即判该用例失败（CI 随之变红）。
 *
 * 用例里的活动结构取自 2026-12-22 对上游 `GET /sash/api/v1/me/campaigns` 的实测
 * （126 个账号全量采样），只保留结构与状态，不含任何令牌。
 */
class QoderCampaignTest {

    private val now = 1_797_950_000L // 2026-12-22 前后，取一个落在活动窗口内的秒时间戳
    private val past = now - 86_400L
    private val future = now + 86_400L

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

    @Test
    fun `顶层 claimable 为 true 但活动全是展示位`() {
        val onlyViews = root(
            viewDetails("v1", "CLAIMABLE", past, future),
            viewDetails("v2", "CLAIMED", past, future),
        )
        assertTrue("选不出可领活动", QoderCampaign.claimableCredits(onlyViews, now).isEmpty())
        assertTrue("没有积分活动", !QoderCampaign.hasCreditsCampaign(onlyViews, now))
        assertTrue("不算今日已签", !QoderCampaign.claimedCredits(onlyViews, now))
    }

    @Test
    fun `兑换码活动即使 CLAIMABLE 也不能当积分领`() {
        val codeClaimable = root(redemption("r1", "CLAIMABLE", past, future))
        assertTrue("兑换码不被选中", QoderCampaign.claimableCredits(codeClaimable, now).isEmpty())
        assertTrue("兑换码不算积分活动", !QoderCampaign.hasCreditsCampaign(codeClaimable, now))
    }

    @Test
    fun `兑换码已领且积分活动未下发时不能算今日已签`() {
        val codeClaimedOnly = root(
            redemption("r1", "CLAIMED", past, future),
            viewDetails("v1", "CLAIMABLE", past, future),
        )
        assertTrue("不算今日已签", !QoderCampaign.claimedCredits(codeClaimedOnly, now))
    }

    @Test
    fun `窗口内的积分活动可领且排在兑换码前面也能被选中`() {
        val both = root(
            redemption("r1", "CLAIMABLE", past, future),
            credits("c1", "CLAIMABLE", past, future),
        )
        val picked = QoderCampaign.claimableCredits(both, now)
        assertTrue("只选出积分活动 — 实际 ${picked.size}", picked.size == 1)
        assertTrue(
            "选中的正是积分活动 — 实际 ${picked.first().optString("campaignId")}",
            picked.first().optString("campaignId") == "c1",
        )
        assertTrue("有积分活动", QoderCampaign.hasCreditsCampaign(both, now))
    }

    @Test
    fun `未开始与已结束的活动不领`() {
        val notStarted = root(credits("c1", "CLAIMABLE", future, future + 86_400L))
        assertTrue("未开始不领", QoderCampaign.claimableCredits(notStarted, now).isEmpty())
        val ended = root(credits("c1", "CLAIMABLE", past - 86_400L, past))
        assertTrue("已结束不领", QoderCampaign.claimableCredits(ended, now).isEmpty())
        assertTrue("已结束不算今日已签", !QoderCampaign.claimedCredits(ended, now))
    }

    @Test
    fun `窗口内积分活动已领即今日已签`() {
        val claimed = root(credits("c1", "CLAIMED", past, future))
        assertTrue("算今日已签", QoderCampaign.claimedCredits(claimed, now))
        assertTrue("没有可领的了", QoderCampaign.claimableCredits(claimed, now).isEmpty())
        assertTrue("仍是有效活动", QoderCampaign.hasCreditsCampaign(claimed, now))
    }

    @Test
    fun `同人已领算已签且拒绝原因可读出`() {
        val blocked = root(credits("c1", "BLOCKED", past, future)
            .put("failureCode", "SAME_PERSON_ALREADY_CLAIMED"))
        assertTrue("算今日已签", QoderCampaign.claimedCredits(blocked, now))
        val blockedOther = root(credits("c1", "BLOCKED", past, future).put("failureCode", "NOT_ELIGIBLE"))
        assertTrue("其它拒绝原因不算已签", !QoderCampaign.claimedCredits(blockedOther, now))
        assertTrue(
            "拒绝原因可读出 — 实际 ${QoderCampaign.blockedReason(blockedOther, now)}",
            QoderCampaign.blockedReason(blockedOther, now) == "NOT_ELIGIBLE",
        )
    }

    @Test
    fun `领取响应只有 CREDITS 权益才给积分数`() {
        val okClaim = JSONObject()
            .put("status", "CLAIMED")
            .put("replayed", false)
            .put("benefit", JSONObject().put("kind", "CREDITS").put("amount", 100))
        assertTrue("读到 100 积分 — 实际 ${QoderCampaign.rewardOf(okClaim)}",
            QoderCampaign.rewardOf(okClaim) == 100.0)
        val viewClaim = JSONObject().put("status", "CLAIMED").put("replayed", false)
        assertTrue("展示位领取不给数 — 实际 ${QoderCampaign.rewardOf(viewClaim)}",
            QoderCampaign.rewardOf(viewClaim) == null)
        val codeClaim = JSONObject()
            .put("status", "CLAIMED")
            .put("benefit", JSONObject().put("kind", "REDEMPTION_CODE").put("amount", 1))
        assertTrue("兑换码领取不给数 — 实际 ${QoderCampaign.rewardOf(codeClaim)}",
            QoderCampaign.rewardOf(codeClaim) == null)
        val fakeFields = JSONObject().put("status", "CLAIMED").put("credit", 0).put("rewardCredits", 0)
        assertTrue("不再从 credit / rewardCredits 兜底 — 实际 ${QoderCampaign.rewardOf(fakeFields)}",
            QoderCampaign.rewardOf(fakeFields) == null)
    }

    @Test
    fun `活动数组的三种包裹形态`() {
        val arr = JSONArray().put(credits("c1", "CLAIMABLE", past, future))
        assertTrue("根节点 campaigns", QoderCampaign.arrayOf(JSONObject().put("campaigns", arr)) != null)
        assertTrue("根节点 data 数组", QoderCampaign.arrayOf(JSONObject().put("data", arr)) != null)
        assertTrue("data.campaigns", QoderCampaign.arrayOf(
            JSONObject().put("data", JSONObject().put("campaigns", arr))) != null)
        assertTrue("没有数组时返回 null", QoderCampaign.arrayOf(JSONObject()) == null)
    }
}
