package com.ribbon.gateway.channel.impl

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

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
 * 声明在渠道对象里、依赖 Android / okhttp，本机编不了整个 app，所以这里直接核对源码。
 * 标准 JUnit 用例：CI 的 `./gradlew testDebugUnitTest` 会直接执行。
 * 本机没有 JDK / Android SDK、跑不了 gradle 时，也可以脱离 gradle 单独编译运行：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/AutoClawCapabilityTest.kt \
 *   -no-stdlib -cp <stdlib>:<junit>:<hamcrest> -d /tmp/out
 * java -cp /tmp/out:<stdlib>:<junit>:<hamcrest> \
 *   org.junit.runner.JUnitCore com.ribbon.gateway.channel.impl.AutoClawCapabilityTest
 * ```
 *
 * 源码路径按「仓库根」和「app/」两种工作目录都能定位（Gradle 的 testDebugUnitTest
 * 工作目录是 `app/`，本机 kotlinc 常在仓库根跑），需要时可用
 * `-Dribbon.test.channelSource=<绝对路径>` 指定。
 *
 * 任何一条断言不成立，JUnit 即判该用例失败（CI 随之变红）。
 */
class AutoClawCapabilityTest {

    @Test
    fun `签到能力声明已关闭且签到代码保留`() {
        val path = locateChannelSource()
        val src = path.readText()
        assertTrue("读到了渠道源码 — ${path.path}", src.isNotEmpty())

        // 能力声明：capabilities 块里 checkin 必须是 null，且不再构造 CheckinCapability。
        // 注释行（// 开头）不算声明，剔除后再判。
        val caps = src.substringAfter("override val capabilities = ChannelCapabilities(")
            .substringBefore("\n    )")
            .lines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
        assertTrue(
            "capabilities 块里 checkin = null — 实际：${caps.lines().firstOrNull { it.contains("checkin") }?.trim()}",
            caps.contains("checkin = null"),
        )
        assertTrue("capabilities 块里没有再声明 CheckinCapability", !caps.contains("CheckinCapability("))

        // 签到代码必须保留：上游恢复后要能直接再开。
        assertTrue("保留 checkin 实现", src.contains("override suspend fun checkin(account: Account)"))
        assertTrue("保留 checkinStatus 实现",
            src.contains("override suspend fun checkinStatus(account: Account)"))
        assertTrue("保留任务列表端点",
            src.contains("EP_TASKS = \"/autoclaw-proxy/proxy/autoclaw-task-list\""))
        assertTrue("保留完成任务端点",
            src.contains("EP_TASK_COMPLETE = \"/autoclaw-proxy/proxy/autoclaw-task-complete\""))
    }

    /**
     * 在「仓库根」与「app/」两种工作目录下都能找到渠道源码：
     * 先试 `app/src/...`（仓库根），再试 `src/...`（app/），并各向上退一级兜底。
     */
    private fun locateChannelSource(): File {
        val override = System.getProperty("ribbon.test.channelSource")
        if (!override.isNullOrBlank()) return File(override)
        val relative = "src/main/java/com/ribbon/gateway/channel/impl/AutoClawCNChannel.kt"
        val candidates = listOf(File("."), File(".."), File("../.."))
            .flatMap { base -> listOf(File(base, "app/$relative"), File(base, relative)) }
        return candidates.firstOrNull { it.isFile } ?: run {
            fail(
                "找不到渠道源码（当前工作目录 ${File(".").absolutePath}），试过：" +
                    candidates.joinToString(", ") { it.path },
            )
            throw IllegalStateException("unreachable")
        }
    }
}
