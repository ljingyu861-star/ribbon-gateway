package com.ribbon.gateway.channel.impl

/**
 * TRAE 模型绑定解析的检查用例。
 *
 * 不依赖 Android / 网络，用 `fun main()` 直接跑（CI 只跑 assembleDebug，不跑单测，
 * 所以本地用 kotlinc 编译这两个文件执行）：
 *
 * ```
 * java -cp <compiler>:<stdlib> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/channel/impl/TraeModelBinding.kt \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/TraeModelBindingTest.kt \
 *   -no-stdlib -cp <stdlib> -d /tmp/out
 * java -cp /tmp/out:<stdlib> com.ribbon.gateway.channel.impl.TraeModelBindingTestKt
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

fun main() {
    val uid = "u1"

    // 上游真实情况：同一个 config 在不同分组下的真名不同，且不是每个分组都有这个模型。
    TraeModelBinding.clear()
    TraeModelBinding.record(uid, "solo_coder", "Doubao-Seed-Code", "Doubao-Seed-Code__max")
    TraeModelBinding.record(uid, "solo_coder", "glm-5.1", "glm-5.1__dev")
    TraeModelBinding.record(uid, "chat_v3", "glm-5.2", "glm-5.2__dev")
    TraeModelBinding.record(uid, "solo_coder", "glm-5.2", null) // 该分组下没有真名，不应被采用

    println("== 1. 默认分组里有的模型，直接用它的真名 ==")
    val a = TraeModelBinding.resolve(uid, "Doubao-Seed-Code", null)
    check("分组=solo_coder", a.function == "solo_coder", "实际 ${a.function}")
    check("真名带 __max", a.modelName == "Doubao-Seed-Code__max", "实际 ${a.modelName}")

    println("== 2. 默认分组里没有的模型，换一个真的有它的分组 ==")
    val b = TraeModelBinding.resolve(uid, "glm-5.2", null)
    check("分组换成 chat_v3", b.function == "chat_v3", "实际 ${b.function}")
    check("真名取该分组的", b.modelName == "glm-5.2__dev", "实际 ${b.modelName}")

    println("== 3. 客户端显式指定分组时优先用它 ==")
    val c = TraeModelBinding.resolve(uid, "glm-5.2", "chat_v3")
    check("显式分组生效", c.function == "chat_v3", "实际 ${c.function}")
    check("真名正确", c.modelName == "glm-5.2__dev", "实际 ${c.modelName}")

    println("== 4. 显式指定的分组里没有这个模型时，仍然要换一个有的 ==")
    val d = TraeModelBinding.resolve(uid, "glm-5.2", "solo_coder")
    check("不能停在没有真名的分组", d.function != "solo_coder", "实际 ${d.function}")
    check("真名存在", d.modelName.isNotBlank(), "实际「${d.modelName}」")

    println("== 5. 缓存完全没有时退回兜底 ==")
    TraeModelBinding.clear()
    val e = TraeModelBinding.resolve(uid, "unknown-model", null)
    check("退回默认分组", e.function == TraeModelBinding.DEFAULT_FUNCTION, "实际 ${e.function}")
    check("退回 __dev", e.modelName == "unknown-model__dev", "实际 ${e.modelName}")

    println("== 6. 同一账号不同模型互不串 ==")
    TraeModelBinding.clear()
    TraeModelBinding.record(uid, "solo_coder", "m1", "m1__max")
    TraeModelBinding.record(uid, "chat_v3", "m2", "m2__dev")
    check("m1 取自己的", TraeModelBinding.resolve(uid, "m1", null).modelName == "m1__max")
    check("m2 取自己的", TraeModelBinding.resolve(uid, "m2", null).modelName == "m2__dev")

    println()
    println("全部通过：$checks 项断言")
}
