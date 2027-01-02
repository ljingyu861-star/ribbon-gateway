package com.ribbon.gateway.ui.screen.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.data.StickySession
import com.ribbon.gateway.data.StrategyPrefs
import com.ribbon.gateway.server.GatewayServer

@Composable
internal fun StrategyPage(onBack: () -> Unit) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf<StDialogSpec?>(null) }
    val refresh = version;

    val currentId = remember(refresh) { AccountStore.normalizeStrategyId(StrategyPrefs.strategyId) }
    val maxAttempts = remember(refresh) { GatewayServer.maxAttempts }
    val sticky = remember(refresh) { StrategyPrefs.stickyEnabled }

    StSubScaffold(
        title = "选号策略",
        onBack = onBack,
    ) {
        StSection(title = "策略") {
            AccountStore.STRATEGIES.forEachIndexed { index, id ->
                if (index > 0) StRowGap()
                StRadioRow(
                    title = AccountStore.strategyLabel(id),
                    hint = AccountStore.strategyHint(id),
                    selected = currentId == id,
                    onClick = {
                        val changed = currentId != id
                        StrategyPrefs.setStrategy(context, id)
                        version++
                        if (changed) stToast(context, "已切换到「" + AccountStore.strategyLabel(id) + "」")
                    },
                )
            }
        }

        StSection(title = "换号") {
            StRow(
                // maxAttempts 是「尝试的账号总数」：2 = 第一个失败后再换 1 个
                title = "单请求最多尝试几个号",
                hint = "1 = 只试一个，不换号；2 = 失败后换 1 个",
                value = StFormat.countOrUnlimited(maxAttempts),
                onClick = {
                    dialog = StDialogSpec.number(
                        title = "单请求最多尝试几个号",
                        desc = "1 - " + GatewayServer.MAX_ATTEMPTS_LIMIT +
                            "。表示一个请求最多用几个账号去试：1 表示不换号，2 表示失败后再换 1 个。" +
                            "最坏耗时由单请求总时限兜住。",
                        current = maxAttempts,
                        min = 1,
                        max = GatewayServer.MAX_ATTEMPTS_LIMIT,
                    ) { v ->
                        GatewayServer.saveMaxAttempts(context, v)
                        version++
                        stToast(context, "已保存：单请求最多尝试 " + v + " 个号")
                    }
                },
            )
        }

        StSection(title = "会话粘性") {
            StSwitchRow(
                title = "粘性会话",
                hint = "开关开启时，「稳定优先」或路由组内会粘住会话用的号",
                checked = sticky,
                onCheckedChange = { on ->
                    StrategyPrefs.setStickyEnabled(context, on)
                    if (!on) StickySession.clearAll()
                    version++
                    stToast(
                        context,
                        if (on) "已开启粘性会话 · 24 小时" else "已关闭粘性会话",
                    )
                },
            )
        }
        StNote("策略改动立即生效。粘性生效条件：上面的开关开着，且当前是「稳定优先」或命中路由组。全局「额度优先/轮询」但不走组时按策略不粘号。换号上限约束所有策略，路由组换成员同样计入。")
    }

    StDialogHost(spec = dialog, onDismiss = { dialog = null })
}
