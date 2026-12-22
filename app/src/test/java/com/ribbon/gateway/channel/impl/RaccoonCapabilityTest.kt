package com.ribbon.gateway.channel.impl

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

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
 * 声明与端点常量在渠道对象里、依赖 Android / okhttp，本机编不了整个 app，所以这里直接核对源码。
 * 标准 JUnit 用例：CI 的 `./gradlew testDebugUnitTest` 会直接执行。
 * 本机没有 JDK / Android SDK、跑不了 gradle 时，也可以脱离 gradle 单独编译运行：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/RaccoonCapabilityTest.kt \
 *   -no-stdlib -cp <stdlib>:<junit>:<hamcrest> -d /tmp/out
 * java -cp /tmp/out:<stdlib>:<junit>:<hamcrest> \
 *   org.junit.runner.JUnitCore com.ribbon.gateway.channel.impl.RaccoonCapabilityTest
 * ```
 *
 * 源码路径按「仓库根」和「app/」两种工作目录都能定位（Gradle 的 testDebugUnitTest
 * 工作目录是 `app/`，本机 kotlinc 常在仓库根跑），需要时可用
 * `-Dribbon.test.channelSource=<绝对路径>` 指定。
 *
 * 任何一条断言不成立，JUnit 即判该用例失败（CI 随之变红）。
 */
class RaccoonCapabilityTest {

    @Test
    fun `签到能力声明已关闭且积分走 v2 端点`() {
        val path = locateChannelSource()
        val src = path.readText()
        assertTrue("读到了渠道源码 — ${path.path}", src.isNotEmpty())

        // 能力声明：checkin 置 null（注释行不算声明）。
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

        // 签到代码必须保留：上游恢复（或拿到验证码方案）后要能直接再开。
        assertTrue("保留 checkin 实现", src.contains("override suspend fun checkin(account: Account)"))
        assertTrue("保留 checkinStatus 实现",
            src.contains("override suspend fun checkinStatus(account: Account)"))

        // 积分端点：v2 可用，v3 全量 403。
        assertTrue("声明了 v2 端点",
            src.contains("EP_SETTING_INFO_V2 = \"/api/web/office/v2/setting_info\""))
        assertTrue("声明了余额兜底端点",
            src.contains("EP_BALANCE = \"/api/web/points/v1/balance\""))
        val creditsBody = src.substringAfter("override suspend fun credits(account: Account)")
            .substringBefore("private fun warnCredits")
        assertTrue("credits 走 v2", creditsBody.contains("EP_SETTING_INFO_V2"))
        assertTrue("credits 不再走 v3 — credits 里仍直接用 v3 常量",
            !creditsBody.contains("EP_SETTING_INFO)"))
    }

    /**
     * 在「仓库根」与「app/」两种工作目录下都能找到渠道源码：
     * 先试 `app/src/...`（仓库根），再试 `src/...`（app/），并各向上退一级兜底。
     */
    private fun locateChannelSource(): File {
        val override = System.getProperty("ribbon.test.channelSource")
        if (!override.isNullOrBlank()) return File(override)
        val relative = "src/main/java/com/ribbon/gateway/channel/impl/RaccoonChannel.kt"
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
