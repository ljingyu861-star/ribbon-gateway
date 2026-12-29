package com.ribbon.gateway.store

/**
 * 策略下「成员列表的顺序」到底代表什么。纯逻辑，不依赖任何其它类，可单独检查。
 *
 * 背景：页面的成员列表按 `RoutingGroups.previewOrder` 排，真实选号在
 * `Router.orderBy`，两者不是同一套：
 * - 轮询是环形轮转、均衡是加权随机洗牌 —— **语义上就没有固定顺序**，
 *   强行让页面也调 orderBy 只会让列表每次刷新都跳变，比现在更糟；
 * - 成本优先在 Router 里按额度降序，页面拿不到额度、只能按 P 值排。
 * 所以正确的做法不是「假装同源」，而是把每个策略下列表顺序的含义说清楚，
 * 不让用户把「1、2、3」误读成转发优先级。
 *
 * 策略 id 用字符串而非 [RoutingGroup.Strategy] 枚举：枚举与它的宿主类在同一个
 * 文件里，那个文件依赖 RLog（android），会把这里的可测性一起拖掉。
 * id 口径与 `RoutingGroups.STRATEGIES` 一致，StrategyOrderMeaningTest 锁住这四个值。
 */
object RoutingStrategyMeaning {

    fun of(strategyId: String): String = when (strategyId.trim().lowercase()) {
        "round_robin" ->
            "各成员轮流接单，没有固定先后。列表按 P 值排，不代表转发顺序。"
        "balanced" ->
            "按权重随机分配，权重大的接单多。列表按权重排，不代表谁先谁后。"
        "cost_first" ->
            "额度高的先试。列表按 P 值排，实际顺序随额度变化。"
        else ->
            "按 P 值从小到大依次试；同 P 值时额度高的先。"
    }
}
