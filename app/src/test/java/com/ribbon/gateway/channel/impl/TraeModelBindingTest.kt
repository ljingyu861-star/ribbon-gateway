package com.ribbon.gateway.channel.impl

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TRAE 模型绑定解析的检查用例。
 *
 * 不依赖 Android / 网络，是标准 JUnit 用例：CI 的 `./gradlew testDebugUnitTest` 会直接执行。
 * 本机没有 JDK / Android SDK、跑不了 gradle 时，也可以脱离 gradle 单独编译运行：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/channel/impl/TraeModelBinding.kt \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/TraeModelBindingTest.kt \
 *   -no-stdlib -cp <stdlib>:<junit>:<hamcrest> -d /tmp/out
 * java -cp /tmp/out:<stdlib>:<junit>:<hamcrest> \
 *   org.junit.runner.JUnitCore com.ribbon.gateway.channel.impl.TraeModelBindingTest
 * ```
 *
 * 任何一条断言不成立，JUnit 即判该用例失败（CI 随之变红）。
 */
class TraeModelBindingTest {

    /**
     * 上游真实情况：同一个 config 在不同分组下的真名不同，且不是每个分组都有这个模型。
     *
     * 第 1～4 组原本共用同一份预置数据；拆成独立 @Test 后每个用例自己重放这份预置，
     * 这样用例之间不再依赖执行顺序（断言本身一条没动）。
     */
    private fun seed() {
        TraeModelBinding.clear()
        TraeModelBinding.record("u1", "solo_coder", "Doubao-Seed-Code", "Doubao-Seed-Code__max")
        TraeModelBinding.record("u1", "solo_coder", "glm-5.1", "glm-5.1__dev")
        TraeModelBinding.record("u1", "chat_v3", "glm-5.2", "glm-5.2__dev")
        // 该分组下没有真名，不应被采用
        TraeModelBinding.record("u1", "solo_coder", "glm-5.2", null)
    }

    @Test
    fun `默认分组里有的模型直接用它的真名`() {
        seed()
        val a = TraeModelBinding.resolve("u1", "Doubao-Seed-Code", null)
        assertTrue("分组=solo_coder — 实际 ${a.function}", a.function == "solo_coder")
        assertTrue("真名带 __max — 实际 ${a.modelName}", a.modelName == "Doubao-Seed-Code__max")
    }

    @Test
    fun `默认分组里没有的模型换一个真的有它的分组`() {
        seed()
        val b = TraeModelBinding.resolve("u1", "glm-5.2", null)
        assertTrue("分组换成 chat_v3 — 实际 ${b.function}", b.function == "chat_v3")
        assertTrue("真名取该分组的 — 实际 ${b.modelName}", b.modelName == "glm-5.2__dev")
    }

    @Test
    fun `客户端显式指定分组时优先用它`() {
        seed()
        val c = TraeModelBinding.resolve("u1", "glm-5.2", "chat_v3")
        assertTrue("显式分组生效 — 实际 ${c.function}", c.function == "chat_v3")
        assertTrue("真名正确 — 实际 ${c.modelName}", c.modelName == "glm-5.2__dev")
    }

    @Test
    fun `显式指定的分组里没有这个模型时仍然要换一个有的`() {
        seed()
        val d = TraeModelBinding.resolve("u1", "glm-5.2", "solo_coder")
        assertTrue("不能停在没有真名的分组 — 实际 ${d.function}", d.function != "solo_coder")
        assertTrue("真名存在 — 实际「${d.modelName}」", d.modelName.isNotBlank())
    }

    @Test
    fun `缓存完全没有时退回兜底`() {
        TraeModelBinding.clear()
        val e = TraeModelBinding.resolve("u1", "unknown-model", null)
        assertTrue("退回默认分组 — 实际 ${e.function}", e.function == TraeModelBinding.DEFAULT_FUNCTION)
        assertTrue("退回 __dev — 实际 ${e.modelName}", e.modelName == "unknown-model__dev")
    }

    @Test
    fun `同一账号不同模型互不串`() {
        TraeModelBinding.clear()
        TraeModelBinding.record("u1", "solo_coder", "m1", "m1__max")
        TraeModelBinding.record("u1", "chat_v3", "m2", "m2__dev")
        assertTrue(
            "m1 取自己的",
            TraeModelBinding.resolve("u1", "m1", null).modelName == "m1__max",
        )
        assertTrue(
            "m2 取自己的",
            TraeModelBinding.resolve("u1", "m2", null).modelName == "m2__dev",
        )
    }

    /**
     * 模型名大小写不敏感。
     *
     * 客户端常写 `MiniMax-M4`（大写 M），上游模型列表里是 `minimax-m4`（小写）。
     * 区分大小写时匹配不上，会落到默认分组 + `MiniMax-M4__dev`，上游回 4001 param is invalid。
     */
    @Test
    fun `模型名大小写不敏感`() {
        TraeModelBinding.clear()
        TraeModelBinding.record("u1", "chat_v3", "minimax-m4", "minimax-m4__dev")
        TraeModelBinding.record("u1", "chat_v3", "minimax-m4-highspeed", "minimax-m4-highspeed__dev")

        val upper = TraeModelBinding.resolve("u1", "MiniMax-M4", null)
        assertTrue("大写请求要能匹配到小写条目 — 实际 ${upper.function}", upper.function == "chat_v3")
        assertTrue("真名取上游的 — 实际 ${upper.modelName}", upper.modelName == "minimax-m4__dev")
        assertTrue(
            "config_name 用上游的写法 — 实际 ${upper.configName}",
            upper.configName == "minimax-m4",
        )

        val mixed = TraeModelBinding.resolve("u1", "MiniMax-M4-Highspeed", null)
        assertTrue("混合大小写也要能匹配 — 实际 ${mixed.function}", mixed.function == "chat_v3")
        assertTrue(
            "真名正确 — 实际 ${mixed.modelName}",
            mixed.modelName == "minimax-m4-highspeed__dev",
        )
    }

    /**
     * 别的账号拉过模型表后，冷启动的账号也要能解析。
     *
     * 模型表按账号缓存，但 TRAE 的表对所有账号基本是同一份。新账号冷启动时
     * 后台拉表要几秒、请求最多等 3 秒，等不到就退回默认分组——而像
     * `deepseek-v4.1-flash-1214` 这种只在 chat_v3 里的模型就会回 4001。
     */
    @Test
    fun `冷启动账号借用其它账号拉过的模型表`() {
        TraeModelBinding.clear()
        // 账号 A 已经拉过表
        TraeModelBinding.record("accA", "chat_v3", "deepseek-v4.1-flash-1214", "deepseek-v4.1-flash-1214__dev")
        // 账号 B 从没拉过，客户端用显示名大小写请求
        val b = TraeModelBinding.resolve("accB", "DeepSeek-V4.1-Flash-1214", null)
        assertTrue("要借到 A 的分组 — 实际 ${b.function}", b.function == "chat_v3")
        assertTrue("真名要用上游的 — 实际 ${b.modelName}", b.modelName == "deepseek-v4.1-flash-1214__dev")
        assertTrue("config_name 要用上游写法 — 实际 ${b.configName}", b.configName == "deepseek-v4.1-flash-1214")
    }

    @Test
    fun `账号自己的表优先于全局表`() {
        TraeModelBinding.clear()
        TraeModelBinding.record("accA", "chat_v3", "m-x", "m-x__dev")
        TraeModelBinding.record("accB", "solo_coder", "m-x", "m-x__max")
        val a = TraeModelBinding.resolve("accA", "m-x", null)
        val b = TraeModelBinding.resolve("accB", "m-x", null)
        assertTrue("A 用自己的", a.function == "chat_v3" && a.modelName == "m-x__dev")
        assertTrue("B 用自己的", b.function == "solo_coder" && b.modelName == "m-x__max")
    }
}
