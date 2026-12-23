package com.ribbon.gateway.channel.impl

/**
 * 小浣熊错误分类的检查用例。
 *
 * 不依赖 Android / 网络，用 `fun main()` 直接跑：
 * ```
 * java -cp <compiler>:<stdlib>:<json> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
 *   app/src/main/java/com/ribbon/gateway/channel/ErrorClassifier.kt \
 *   app/src/main/java/com/ribbon/gateway/channel/ErrorKind.kt \
 *   app/src/main/java/com/ribbon/gateway/channel/impl/RaccoonChannel.kt \
 *   app/src/test/java/com/ribbon/gateway/channel/impl/RaccoonClassifyTest.kt \
 *   -no-stdlib -cp <stdlib>:<json> -d /tmp/out
 * java -cp /tmp/out:<stdlib>:<json> com.ribbon.gateway.channel.impl.RaccoonClassifyTestKt
 * ```
 *
 * 背景：上游把「积分余额不足」塞进 HTTP 400 + `invalid_request_error`，
 * 通用分类器按 400 判成 ParamError，而 route() 见到 ParamError 直接 break 不换号——
 * 用户挂 100 多个号，一个号没额度就把整个请求打断了。
 */
private var checks = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    checks++
    if (!cond) throw AssertionError("FAIL: $name ${if (detail.isEmpty()) "" else "— $detail"}")
    println("  ok  $name")
}

fun main() {
    println("== 1. 积分余额不足（HTTP 400 + error.code 1000007）必须判额度 ==")
    val noCredit = """{"error":{"code":1000007,"message":"积分余额不足，请充值后重试","param":null,"type":"invalid_request_error"},"raccoon_request_id":"18f38e79"}"""
    val k1 = RaccoonErrorKind.classify(400, noCredit)
    check("判 Quota 而不是 ParamError", k1 == com.ribbon.gateway.channel.ErrorKind.Quota, "实际 $k1")

    println("== 2. 业务码是字符串形态时同样要认 ==")
    val asString = """{"error":{"code":"1000007","message":"积分余额不足，请充值后重试","type":"invalid_request_error"}}"""
    val k2 = RaccoonErrorKind.classify(400, asString)
    check("字符串码也判 Quota", k2 == com.ribbon.gateway.channel.ErrorKind.Quota, "实际 $k2")

    println("== 3. 顶层 code 形态（签到/积分接口那种）也要认 ==")
    val topLevel = """{"code":1000007,"message":"积分余额不足，请充值后重试"}"""
    val k3 = RaccoonErrorKind.classify(400, topLevel)
    check("顶层码也判 Quota", k3 == com.ribbon.gateway.channel.ErrorKind.Quota, "实际 $k3")

    println("== 4. 既有分类不能被改坏 ==")
    check(
        "402 仍是额度",
        RaccoonErrorKind.classify(402, "{}") == com.ribbon.gateway.channel.ErrorKind.Quota,
    )
    check(
        "200003 仍是凭据过期",
        RaccoonErrorKind.classify(401, """{"code":200003}""") ==
            com.ribbon.gateway.channel.ErrorKind.AuthInvalid,
    )
    check(
        "200108 仍是限流",
        RaccoonErrorKind.classify(429, """{"code":200108}""") ==
            com.ribbon.gateway.channel.ErrorKind.RateLimited,
    )
    check(
        "200103 仍是限流",
        RaccoonErrorKind.classify(400, """{"code":200103}""") ==
            com.ribbon.gateway.channel.ErrorKind.RateLimited,
    )
    check(
        "200109 仍是风控",
        RaccoonErrorKind.classify(403, """{"code":200109}""") ==
            com.ribbon.gateway.channel.ErrorKind.PolicyBlocked,
    )
    check(
        "401 仍是凭据失效",
        RaccoonErrorKind.classify(401, "{}") ==
            com.ribbon.gateway.channel.ErrorKind.AuthInvalid,
    )
    // 403 空体/无风控语义 = 接入层限流（见第 10 组）；风控 403 要带业务码或风控关键词
    check(
        "403 无业务码按限流",
        RaccoonErrorKind.classify(403, "{}") ==
            com.ribbon.gateway.channel.ErrorKind.RateLimited,
    )
    check(
        "429 仍是限流",
        RaccoonErrorKind.classify(429, "{}") ==
            com.ribbon.gateway.channel.ErrorKind.RateLimited,
    )

    println("== 5. 真参数错误仍要判 ParamError（别把兜底改坏）==")
    val realParam = """{"error":{"message":"model is invalid","type":"invalid_request_error"}}"""
    val k5 = RaccoonErrorKind.classify(400, realParam)
    check("无额度信号的 400 仍是 ParamError", k5 == com.ribbon.gateway.channel.ErrorKind.ParamError, "实际 $k5")

    println("== 10. 裸 403 是接入层限流，不是风控 ==")
    val k10 = RaccoonErrorKind.classify(403, "")
    check("403 空体判限流", k10 == com.ribbon.gateway.channel.ErrorKind.RateLimited, "实际 $k10")
    val k11 = RaccoonErrorKind.classify(403, """{"error":"forbidden"}""")
    check("403 通用拒绝判限流", k11 == com.ribbon.gateway.channel.ErrorKind.RateLimited, "实际 $k11")
    val k12 = RaccoonErrorKind.classify(403, """{"code":200109,"message":"risk blocked"}""")
    check("403 带风控业务码判风控", k12 == com.ribbon.gateway.channel.ErrorKind.PolicyBlocked, "实际 $k12")
    val k13 = RaccoonErrorKind.classify(200, """{"code":200109}""")
    check("200 + 200109 判风控", k13 == com.ribbon.gateway.channel.ErrorKind.PolicyBlocked, "实际 $k13")

    println()
    println("全部通过：$checks 项断言")
}
