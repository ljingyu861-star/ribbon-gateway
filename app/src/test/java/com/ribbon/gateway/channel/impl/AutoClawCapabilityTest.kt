package com.ribbon.gateway.channel.impl

import java.io.File

/**
 * 渠道签到能力声明的检查用例（AutoClaw）。
 *
 * AutoClaw 的签到依赖的两个上游端点已 404 下线：
 * - GET  /autoclaw-proxy/proxy/autoclaw-task-list
 * - POST /autoclaw-proxy/proxy/autoclaw-task-complete
 * （2026-12-22 实测：同 token 打 autoclaw-model-config 与 agent-assetmgr wallets 均 200，鉴权正常）
 *
 * 所以能力声明要关掉（界面上不该留一个必然失败的签到按钮），但**签到代码必须留着**，
 * 上游恢复后把 `checkin = null` 改回 `CheckinCapability(...)` 就能重新开。
 *
 * 声明在渠道对象里、依赖 Android / okhttp，本机编不了整个 app，所以这里直接核对源码：
 * 不依赖 Android / 网络，用 `fun main()` 跑（CI 只跑 assembleDebug，不跑单测）。
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/AutoClawCapabilityTest.kt \
 *   -no-stdlib -cp <stdlib> -d /tmp/out
 * java -cp /tmp/out:<stdlib> com.ribbon.gateway.channel.impl.AutoClawCapabilityTestKt \
 *   app/src/main/java/com/ribbon/gateway/channel/impl/AutoClawCNChannel.kt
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
        ?: "app/src/main/java/com/ribbon/gateway/channel/impl/AutoClawCNChannel.kt"
    val src = File(path).readText()
    check("读到了渠道源码", src.isNotEmpty(), path)

    // 能力声明：capabilities 块里 checkin 必须是 null，且不再构造 CheckinCapability。
    // 注释行（// 开头）不算声明，剔除后再判。
    val caps = src.substringAfter("override val capabilities = ChannelCapabilities(")
        .substringBefore("\n    )")
        .lines()
        .filterNot { it.trimStart().startsWith("//") }
        .joinToString("\n")
    check("capabilities 块里 checkin = null", caps.contains("checkin = null"),
        "实际：${caps.lines().firstOrNull { it.contains("checkin") }?.trim()}")
    check("capabilities 块里没有再声明 CheckinCapability", !caps.contains("CheckinCapability("))

    // 签到代码必须保留：上游恢复后要能直接再开。
    check("保留 checkin 实现", src.contains("override suspend fun checkin(account: Account)"))
    check("保留 checkinStatus 实现",
        src.contains("override suspend fun checkinStatus(account: Account)"))
    check("保留任务列表端点", src.contains("EP_TASKS = \"/autoclaw-proxy/proxy/autoclaw-task-list\""))
    check("保留完成任务端点",
        src.contains("EP_TASK_COMPLETE = \"/autoclaw-proxy/proxy/autoclaw-task-complete\""))

    println("全部通过：$checks 项断言")
}
