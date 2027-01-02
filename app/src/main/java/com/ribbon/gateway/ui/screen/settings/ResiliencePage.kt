package com.ribbon.gateway.ui.screen.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ribbon.gateway.GatewayService
import com.ribbon.gateway.data.BreakerState
import com.ribbon.gateway.data.Breakers
import com.ribbon.gateway.data.Gate
import com.ribbon.gateway.data.StrategyPrefs
import com.ribbon.gateway.server.GatewayServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
internal fun ResiliencePage(onBack: () -> Unit) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf<StDialogSpec?>(null) }
    val refresh = version

    LaunchedEffect(Unit) {
        while (isActive) {
            delay(1_000L)
            version++
        }
    }

    val maxPerAccount = remember(refresh) { StrategyPrefs.maxPerAccount }
    val maxGlobal = remember(refresh) { StrategyPrefs.maxGlobal }
    val queueTimeoutMs = remember(refresh) { StrategyPrefs.queueTimeoutMs }
    val minIntervalMs = remember(refresh) { StrategyPrefs.minRequestIntervalMs }
    val requestTimeoutMs = remember(refresh) { GatewayServer.requestTimeoutMs }
    val queueReserveMs = remember(refresh) { StrategyPrefs.queueReserveMs }
    val breakerThreshold = remember(refresh) { StrategyPrefs.breakerFailureThreshold }
    val breakerOpenMs = remember(refresh) { StrategyPrefs.breakerOpenMs }
    val breakerHalfOpen = remember(refresh) { StrategyPrefs.breakerHalfOpenSuccess }
    val rateLimitCooldownMs = remember(refresh) { StrategyPrefs.rateLimitCooldownMs }
    val accountCapMs = remember(refresh) { StrategyPrefs.accountCooldownCapMs }
    val modelCooldownMs = remember(refresh) { StrategyPrefs.modelCooldownMs }
    val modelCapMs = remember(refresh) { StrategyPrefs.modelCooldownCapMs }

    val reserveMaxSec = if (requestTimeoutMs > 0L) {
        (requestTimeoutMs / 2000L).toInt().coerceIn(1, 60)
    } else {
        60
    }

    StSubScaffold(
        title = "并发与容错",
        onBack = onBack,
    ) {
        StSection(title = "并发闸门") {
            StNumRow(
                title = "单账号在途上限",
                hint = "同一账号最多同时几个请求；0 = 不限",
                value = StFormat.countOrUnlimited(maxPerAccount),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "单账号在途上限",
                        desc = "同一账号同时最多几个请求，0 = 不限。",
                        current = maxPerAccount,
                        min = 0,
                        max = 20,
                        allowZeroUnlimited = true,
                    ) { v ->
                        StrategyPrefs.setMaxPerAccount(context, v)
                        version++
                        stToast(context, "已保存：" + if (v == 0) "不限" else v.toString() + " 个");
                    }
                },
            )
            StRowGap()
            StNumRow(
                title = "同账号最小请求间隔",
                hint = "两次请求之间至少隔几秒；0 = 不限",
                value = if (minIntervalMs <= 0L) "不限"
                    else (minIntervalMs / 1000).toString() + " 秒",
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "同账号最小请求间隔",
                        desc = "同一账号两次上游请求之间至少隔多少秒，0 = 不限。\n\n" +
                                "「单账号在途上限」管的是同时挂几个请求，这一项管的是多久打一次 —— " +
                                "两者缺一不可。只限并发时，客户端连着提问会把同一个号打成" +
                                "「每秒一次」的稳定流水，这个形态本身就是脚本特征；真人是要读完回复再敲下一条的。\n\n" +
                                "开启后请求会变慢 · 尤其只有一个账号时。账号池大建议开 1~3 秒。",
                        current = (minIntervalMs / 1000).toInt(),
                        min = 0,
                        max = 60,
                        allowZeroUnlimited = true,
                    ) { v ->
                        StrategyPrefs.setMinRequestIntervalMs(context, v * 1000L)
                        version++
                        stToast(context, "已保存：" + if (v == 0) "不限" else v.toString() + " 秒")
                    }
                },
            )
            StRowGap()
            StNumRow(
                title = "全局在途上限",
                hint = "整个网关最多同时几个请求；0 = 不限",
                value = StFormat.countOrUnlimited(maxGlobal),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "全局在途上限",
                        desc = "所有账号合计同时在途上限，0 = 不限。",
                        current = maxGlobal,
                        min = 0,
                        max = 100,
                        allowZeroUnlimited = true,
                    ) { v ->
                        StrategyPrefs.setMaxGlobal(context, v)
                        version++
                        stToast(context, "已保存：" + if (v == 0) "不限" else v.toString() + " 个");
                    }
                },
            )
            StRowGap()
            StNumRow(
                title = "排队超时",
                hint = "满了之后最多等多久才拒绝；0 = 立刻拒绝",
                value = StFormat.msToSec(queueTimeoutMs),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "排队超时 · 秒",
                        desc = "许可占满时最多排多久，0 = 立即拒绝。\n\n串行上游的排队锁同规则：0 也不排队，直接换号或拒绝。",
                        current = (queueTimeoutMs / 1000L).toInt(),
                        min = 0,
                        max = 120,
                        allowZeroUnlimited = true,
                        zeroLabel = "立即拒绝",
                    ) { v ->
                        StrategyPrefs.setQueueTimeoutSec(context, v.toLong())
                        version++
                        stToast(context, "已保存：排队最多等 " + v + " 秒");
                    }
                },
            )
            StRowGap()
            StNumRow(
                title = "单请求总时限",
                hint = "非流式请求从进来到返回的总上限，排队也吃这个预算；流式不限总时长(靠静默超时兜底)。0 = 非流式不限",
                value = StFormat.secOrUnlimited(requestTimeoutMs / 1000L),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "单请求总时限 · 秒",
                        desc = "包含排队、换号、上游返回的全部时间。排队超时必须小于它，否则排队等不到上限就被它截断。",
                        current = (requestTimeoutMs / 1000L).toInt(),
                        min = 0,
                        max = 600,
                        allowZeroUnlimited = true,
                        zeroLabel = "非流式不限",
                    ) { v ->
                        GatewayServer.saveRequestTimeout(context, v.toLong() * 1000L)
                        version++
                        stToast(context, "已保存：总时限 " + if (v == 0) "不限" else v.toString() + " 秒");
                    }
                },
            )
            StRowGap()
            StNumRow(
                title = "排队预留",
                hint = "总时限里留给真正发请求的时间；排队只能用剩下的部分",
                value = StFormat.msToSec(queueReserveMs),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "排队预留 · 秒",
                        desc = "排队最多用到「总时限减去这个值」，最多可填总时限的一半。",
                        current = (queueReserveMs / 1000L).toInt(),
                        min = 0,
                        max = reserveMaxSec,
                        allowZeroUnlimited = false,
                    ) { v ->
                        StrategyPrefs.setQueueReserveSec(context, v.toLong())
                        version++
                        stToast(context, "已保存：预留 " + v + " 秒");
                    }
                },
            )
        }

        if (requestTimeoutMs > 0L && queueTimeoutMs > 0L) {
            val effectiveQueue = (requestTimeoutMs - queueReserveMs).coerceAtLeast(0L)
            if (queueTimeoutMs > effectiveQueue) {
                StNote(
                    "排队实际最多等 " + (effectiveQueue / 1000L) + " 秒：总时限 " +
                        (requestTimeoutMs / 1000L) + " 秒里要给上游留 " +
                        (queueReserveMs / 1000L) + " 秒。想让排队真的等 " +
                        (queueTimeoutMs / 1000L) + " 秒，把总时限设到 " +
                        ((queueTimeoutMs + queueReserveMs) / 1000L) + " 秒以上。",
                    StTone.WARN,
                )
            }
        }

        StSection(title = "熔断器(按账号)") {
            StNumRow(
                title = "连续失败阈值",
                hint = "同一账号连续失败几次就熔断(不是所有渠道共用一个计数)",
                value = StFormat.times(breakerThreshold),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "连续失败阈值",
                        desc = "连续失败达到这个次数就熔断该渠道。",
                        current = breakerThreshold,
                        min = 1,
                        max = 100,
                    ) { v ->
                        StrategyPrefs.setBreakerThreshold(context, v)
                        version++
                        stToast(context, "已保存：连续失败 " + v + " 次熔断");
                    }
                },
            )
            StRowGap()
            StNumRow(
                title = "熔断静默时长",
                hint = "熔断后多久不再尝试",
                value = StFormat.msToSec(breakerOpenMs),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "熔断静默时长 · 秒",
                        desc = "熔断后静默多少秒。",
                        current = (breakerOpenMs / 1000L).toInt(),
                        min = 1,
                        max = 3600,
                    ) { v ->
                        StrategyPrefs.setBreakerOpenSec(context, v.toLong())
                        version++
                        stToast(context, "已保存：静默 " + v + " 秒");
                    }
                },
            )
            StRowGap()
            StNumRow(
                title = "半开恢复成功数",
                hint = "半开期连续成功几次才完全恢复",
                value = StFormat.times(breakerHalfOpen),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "半开恢复成功数",
                        desc = "半开期探针连续成功这么多次才算恢复。",
                        current = breakerHalfOpen,
                        min = 1,
                        max = 20,
                    ) { v ->
                        StrategyPrefs.setBreakerHalfOpen(context, v)
                        version++
                        stToast(context, "已保存：连续成功 " + v + " 次恢复");
                    }
                },
            )
        }


        StSection(title = "账号冷却") {
            StNumRow(
                title = "账号级限流冷却",
                hint = "整账号被限流时歇多久",
                value = StFormat.msToSec(rateLimitCooldownMs),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "账号级限流冷却 · 秒",
                        desc = "账号级限流时整个账号歇多久。",
                        current = (rateLimitCooldownMs / 1000L).toInt(),
                        min = 1,
                        max = 3600,
                    ) { v ->
                        StrategyPrefs.setRateLimitCooldownSec(context, v.toLong())
                        version++
                        stToast(context, "已保存：账号冷却 " + v + " 秒");
                    }
                },
            )
            StRowGap()
            StNumRow(
                title = "账号冷却上限",
                hint = "账号冷却最多不超过这个时长",
                value = StFormat.msToSec(accountCapMs),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "账号冷却上限 · 秒",
                        desc = "账号冷却的时长上限。",
                        current = (accountCapMs / 1000L).toInt(),
                        min = 1,
                        max = 7200,
                    ) { v ->
                        StrategyPrefs.setAccountCooldownCapSec(context, v.toLong())
                        version++
                        stToast(context, "已保存：账号冷却上限 " + v + " 秒");
                    }
                },
            )
        }

        StSection(title = "模型级冷却") {
            StNumRow(
                title = "冷却时长",
                hint = "某账号某模型被上游限流后冷却多久",
                value = StFormat.msToSec(modelCooldownMs),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "冷却时长 · 秒",
                        desc = "模型被上游限流后不再挑它多久。只冷却这一个模型(额度用尽会走整账号冷却)。",
                        current = (modelCooldownMs / 1000L).toInt(),
                        min = 1,
                        max = 7200,
                    ) { v ->
                        StrategyPrefs.setModelCooldownSec(context, v.toLong())
                        version++
                        stToast(context, "已保存：模型冷却 " + v + " 秒");
                    }
                },
            )
            StRowGap()
            StNumRow(
                title = "冷却上限",
                hint = "不管怎么判都不会超过这个时长",
                value = StFormat.msToSec(modelCapMs),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "冷却上限 · 秒",
                        desc = "模型冷却的时长上限。",
                        current = (modelCapMs / 1000L).toInt(),
                        min = 1,
                        max = 7200,
                    ) { v ->
                        StrategyPrefs.setModelCooldownCapSec(context, v.toLong())
                        version++
                        stToast(context, "已保存：模型冷却上限 " + v + " 秒");
                    }
                },
            )
        }
        StNote("所有参数改完立即生效，不会打断已经在途的请求。");
    }

    StDialogHost(spec = dialog, onDismiss = { dialog = null })
}

@Composable
private fun StNumRow(
    title: String,
    hint: String,
    value: String,
    onClick: () -> Unit,
) {
    StRow(title = title, hint = hint, value = value, onClick = onClick)
}
