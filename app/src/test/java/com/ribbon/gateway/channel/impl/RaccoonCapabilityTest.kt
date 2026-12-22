package com.ribbon.gateway.channel.impl

import java.io.File

/**
 * 小浣熊签到能力声明与积分端点的检查用例。
 *
 * 2026-12-22 实测（25 个有效账号）：
 * - `/api/web/office/v3/setting_info` 对全部账号 403 空体（网页头、桌面头、无鉴权裸请求都试过），
 *   旧代码拿它当积分余额与每日积分的来源，于是积分恒为 null、签到恒失败；
 * - `/api/web/office/v2/setting_info` 200，`data` 里有 `available_points` 与
 *   `daily_point_claim{enabled,status,points,business_date_timestamp}`；
 * - `/api/web/points/v1/balance` 200（旧注释说它被接入层 403 拦截，已过时）。
 *
 * 每日积分的领取已改成 `POST /api/web/points/v2/daily-claim/prepare` 拿 claim_token
 * → `POST /api/web/points/v2/daily-claim {claim_token, captcha_param}`，无有效阿里云滑块结果时
 * 400 POINTS_DAILY_CLAIM_CAPTCHA_INVALID，GET setting_info 不再触发发放 —— 自动化做不了，
 * 所以签到能力声明关掉，签到代码保留。
 *
 * 声明与端点常量在渠道对象里、依赖 Android / okhttp，本机编不了整个 app，所以这里直接核对源码：
 * 不依赖 Android / 网络，用 `fun main()` 跑（CI 只跑 assembleDebug，不跑单测）。
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/RaccoonCapabilityTest.kt \
 *   -no-stdlib -cp <stdlib> -d /tmp/out
 * java -cp /tmp/out:<stdlib> com.ribbon.gateway.channel.impl.RaccoonCapabilityTestKt \
 *   app/src/main/java/com/ribbon/gateway/channel/impl/RaccoonChannel.kt
 * ```
 *
 * 任何一条断言不成立就抛异常，进程非 0 退出。
 */
private var checks = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    checks++
    if (!cond) throw AssertionError("FAIL: $name ${if (detail.isEmpty()) "" else "— $detail"}")
    println("  ok  $name")
}

fun main(args: Array<String>) {
    val path = args.firstOrNull()
        ?: "app/src/main/java/com/ribbon/gateway/channel/impl/RaccoonChannel.kt"
    val src = File(path).readText()
    check("读到了渠道源码", src.isNotEmpty(), path)

    // 能力声明：checkin 置 null（注释行不算声明）。
    val caps = src.substringAfter("override val capabilities = ChannelCapabilities(")
        .substringBefore("\n    )")
        .lines()
        .filterNot { it.trimStart().startsWith("//") }
        .joinToString("\n")
    check("capabilities 块里 checkin = null", caps.contains("checkin = null"),
        "实际：${caps.lines().firstOrNull { it.contains("checkin") }?.trim()}")
    check("capabilities 块里没有再声明 CheckinCapability", !caps.contains("CheckinCapability("))

    // 签到代码必须保留：上游恢复（或拿到验证码方案）后要能直接再开。
    check("保留 checkin 实现", src.contains("override suspend fun checkin(account: Account)"))
    check("保留 checkinStatus 实现",
        src.contains("override suspend fun checkinStatus(account: Account)"))

    // 积分端点：v2 可用，v3 全量 403。
    check("声明了 v2 端点",
        src.contains("EP_SETTING_INFO_V2 = \"/api/web/office/v2/setting_info\""))
    check("声明了余额兜底端点",
        src.contains("EP_BALANCE = \"/api/web/points/v1/balance\""))
    val creditsBody = src.substringAfter("override suspend fun credits(account: Account)")
        .substringBefore("private fun warnCredits")
    check("credits 走 v2", creditsBody.contains("EP_SETTING_INFO_V2"))
    check("credits 不再走 v3", !creditsBody.contains("EP_SETTING_INFO)"),
        "credits 里仍直接用 v3 常量")

    println("全部通过：$checks 项断言")
}
