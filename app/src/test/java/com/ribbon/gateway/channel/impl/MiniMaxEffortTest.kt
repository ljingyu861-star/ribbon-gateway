package com.ribbon.gateway.channel.impl

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MiniMax 推理强度档位的检查用例。
 *
 * 不依赖 Android / 网络，是标准 JUnit 用例：CI 的 `./gradlew testDebugUnitTest` 会直接执行。
 * 本机没有 JDK / Android SDK、跑不了 gradle 时，也可以脱离 gradle 单独编译运行：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/channel/impl/MiniMaxEffort.kt \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/MiniMaxEffortTest.kt \
 *   -no-stdlib -cp <stdlib>:<junit>:<hamcrest> -d /tmp/out
 * java -cp /tmp/out:<stdlib>:<junit>:<hamcrest> \
 *   org.junit.runner.JUnitCore com.ribbon.gateway.channel.impl.MiniMaxEffortTest
 * ```
 *
 * 档位取自上游 `GET /mavis/api/v1/models?region=cn&buildEnv=prod`（该端点免鉴权可读）
 * 2026-12-22 实测的 `effort_options` / `thinking_config`：
 *
 * | 键 | effort_options | thinking_config.mode |
 * |---|---|---|
 * | MiniMax-M4 | low, medium, high, xhigh, max, default | forced_on |
 * | DeepSeek-Flash | low, medium, high, xhigh, max, default | forced_on |
 * | MiniMax-M3.1-Flash | default, low, medium, high, xhigh, max | forced_on |
 * | MiniMax-M3 | （无） | switchable |
 *
 * 任何一条断言不成立，JUnit 即判该用例失败（CI 随之变红）。
 */
class MiniMaxEffortTest {

    @Test
    fun `上游真实键名能查到档位`() {
        assertTrue(
            "MiniMax-M3.1-Flash 有档位",
            MiniMaxEffort.optionsOf("MiniMax-M3.1-Flash") != null,
        )
        assertTrue(
            "上游全部六个档位都在 — 实际 ${MiniMaxEffort.optionsOf("MiniMax-M3.1-Flash")}",
            MiniMaxEffort.optionsOf("MiniMax-M3.1-Flash") ==
                setOf("default", "low", "medium", "high", "xhigh", "max"),
        )
        assertTrue(
            "旧键名 MiniMax-M3.1-Flash-Preview 上游不存在",
            MiniMaxEffort.optionsOf("MiniMax-M3.1-Flash-Preview") == null,
        )
        assertTrue(
            "旧键名下档位被丢弃",
            MiniMaxEffort.resolve("MiniMax-M3.1-Flash-Preview", "high") == null,
        )
    }

    @Test
    fun `上游在售的另外两个模型同样不能被静默丢档`() {
        assertTrue(
            "MiniMax-M4 有档位 — 实际 ${MiniMaxEffort.optionsOf("MiniMax-M4")}",
            MiniMaxEffort.optionsOf("MiniMax-M4") ==
                setOf("low", "medium", "high", "xhigh", "max", "default"),
        )
        assertTrue(
            "DeepSeek-Flash 有档位 — 实际 ${MiniMaxEffort.optionsOf("DeepSeek-Flash")}",
            MiniMaxEffort.optionsOf("DeepSeek-Flash") ==
                setOf("low", "medium", "high", "xhigh", "max", "default"),
        )
    }

    @Test
    fun `档位透传与不支持档位的处理`() {
        assertTrue("M3.1-Flash 透传 high", MiniMaxEffort.resolve("MiniMax-M3.1-Flash", "high") == "high")
        assertTrue("M4 透传 xhigh", MiniMaxEffort.resolve("MiniMax-M4", "xhigh") == "xhigh")
        assertTrue("DeepSeek-Flash 透传 max", MiniMaxEffort.resolve("DeepSeek-Flash", "max") == "max")
        assertTrue("不支持的档位不乱发", MiniMaxEffort.resolve("MiniMax-M3.1-Flash", "none") == null)
        assertTrue("空档位不发", MiniMaxEffort.resolve("MiniMax-M3.1-Flash", "") == null)
        assertTrue("未知模型不发", MiniMaxEffort.resolve("MiniMax-M9", "high") == null)
    }

    @Test
    fun `M3 走开关语义`() {
        assertTrue("M3 支持 on", MiniMaxEffort.resolve("MiniMax-M3", "on") == "on")
        assertTrue("M3 支持 none", MiniMaxEffort.resolve("MiniMax-M3", "none") == "none")
        assertTrue("M3 不认 high", MiniMaxEffort.resolve("MiniMax-M3", "high") == null)
    }

    @Test
    fun `强制开思考的前缀不变`() {
        assertTrue(
            "M3.1 前缀",
            "MiniMax-M3.1-Flash".startsWith(MiniMaxEffort.ADAPTIVE_ONLY_PREFIX),
        )
        assertTrue(
            "M3 不在该前缀下",
            !"MiniMax-M3".startsWith(MiniMaxEffort.ADAPTIVE_ONLY_PREFIX),
        )
    }
}
