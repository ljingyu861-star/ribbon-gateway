package com.ribbon.gateway.channel.impl

/**
 * MiniMax 推理强度档位的检查用例。
 *
 * 不依赖 Android / 网络，用 `fun main()` 直接跑（CI 只跑 assembleDebug，不跑单测，
 * 所以本地用 kotlinc 编译这两个文件执行）：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/channel/impl/MiniMaxEffort.kt \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/MiniMaxEffortTest.kt \
 *   -no-stdlib -cp <stdlib> -d /tmp/out
 * java -cp /tmp/out:<stdlib> com.ribbon.gateway.channel.impl.MiniMaxEffortTestKt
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
 * 任何一条断言不成立就抛异常，进程非 0 退出。
 */
private var checks = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    checks++
    if (!cond) throw AssertionError("FAIL: $name ${if (detail.isEmpty()) "" else "— $detail"}")
    println("  ok  $name")
}

fun main() {
    println("== 1. 上游真实键名能查到档位（改键名前是查不到的） ==")
    check("MiniMax-M3.1-Flash 有档位", MiniMaxEffort.optionsOf("MiniMax-M3.1-Flash") != null)
    check("上游全部六个档位都在",
        MiniMaxEffort.optionsOf("MiniMax-M3.1-Flash") ==
            setOf("default", "low", "medium", "high", "xhigh", "max"),
        "实际 ${MiniMaxEffort.optionsOf("MiniMax-M3.1-Flash")}")
    check("旧键名 MiniMax-M3.1-Flash-Preview 上游不存在",
        MiniMaxEffort.optionsOf("MiniMax-M3.1-Flash-Preview") == null)
    check("旧键名下档位被丢弃",
        MiniMaxEffort.resolve("MiniMax-M3.1-Flash-Preview", "high") == null)

    println("== 2. 上游在售的另外两个模型同样不能被静默丢档 ==")
    check("MiniMax-M4 有档位",
        MiniMaxEffort.optionsOf("MiniMax-M4") ==
            setOf("low", "medium", "high", "xhigh", "max", "default"),
        "实际 ${MiniMaxEffort.optionsOf("MiniMax-M4")}")
    check("DeepSeek-Flash 有档位",
        MiniMaxEffort.optionsOf("DeepSeek-Flash") ==
            setOf("low", "medium", "high", "xhigh", "max", "default"),
        "实际 ${MiniMaxEffort.optionsOf("DeepSeek-Flash")}")

    println("== 3. 档位透传与不支持档位的处理 ==")
    check("M3.1-Flash 透传 high", MiniMaxEffort.resolve("MiniMax-M3.1-Flash", "high") == "high")
    check("M4 透传 xhigh", MiniMaxEffort.resolve("MiniMax-M4", "xhigh") == "xhigh")
    check("DeepSeek-Flash 透传 max", MiniMaxEffort.resolve("DeepSeek-Flash", "max") == "max")
    check("不支持的档位不乱发", MiniMaxEffort.resolve("MiniMax-M3.1-Flash", "none") == null)
    check("空档位不发", MiniMaxEffort.resolve("MiniMax-M3.1-Flash", "") == null)
    check("未知模型不发", MiniMaxEffort.resolve("MiniMax-M9", "high") == null)

    println("== 4. M3 走开关语义（上游无 effort_options） ==")
    check("M3 支持 on", MiniMaxEffort.resolve("MiniMax-M3", "on") == "on")
    check("M3 支持 none", MiniMaxEffort.resolve("MiniMax-M3", "none") == "none")
    check("M3 不认 high", MiniMaxEffort.resolve("MiniMax-M3", "high") == null)

    println("== 5. 强制开思考的前缀不变 ==")
    check("M3.1 前缀", "MiniMax-M3.1-Flash".startsWith(MiniMaxEffort.ADAPTIVE_ONLY_PREFIX))
    check("M3 不在该前缀下", !"MiniMax-M3".startsWith(MiniMaxEffort.ADAPTIVE_ONLY_PREFIX))

    println("全部通过：$checks 项断言")
}
