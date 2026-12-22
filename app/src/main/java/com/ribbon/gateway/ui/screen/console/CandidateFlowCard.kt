package com.ribbon.gateway.ui.screen.console

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.data.BreakerState
import com.ribbon.gateway.data.Breakers
import com.ribbon.gateway.server.CandidateState
import com.ribbon.gateway.server.CandidateStates
import com.ribbon.gateway.server.CandidateStatus
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.ui.core.components.WbCard
import com.ribbon.gateway.ui.core.components.WbCardMaterial
import com.ribbon.gateway.ui.screen.logs.FlowRow
import com.ribbon.gateway.ui.screen.logs.InFlightFlowView

/** 候选链最多展示多少个：再多也看不过来，末尾用「还有 N 个」收口。 */
private const val MAX_CANDIDATE_ROWS = 12

/**
 * 请求流向卡片：一张卡片同时展示在用渠道与这次请求的候选账号链。
 *
 * 上半部分是流向图（端口 → 渠道 → 账号，带阶段与结局），下半部分是候选账号链——
 * 按 Router 排好的顺序列出每个候选，标出它现在的状态（在用 / 待命 / 已试过 /
 * 冷却 / 熔断 / 风控）。状态每次渲染都重新算，不存快照。
 *
 * 没有在途请求时卡片仍然显示，给一句空态提示，不隐藏。
 */
@Composable
internal fun CandidateFlowCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    rows: List<FlowRow>,
    flowExtra: Int,
    portLabel: String,
    active: Boolean,
    store: AccountStore,
    now: Long,
) {
    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        CcGroupTitle(tokens, "请求流向")

        if (rows.isEmpty()) {
            CcText(
                text = "等待请求 · 发一条对话后，这里实时显示候选账号与走向",
                style = tokens.caption,
                color = tokens.textTertiary,
            )
            return@WbCard
        }

        Spacer(Modifier.height(tokens.gapXs))
        InFlightFlowView(
            rows = rows,
            portLabel = portLabel,
            modifier = Modifier.fillMaxWidth(),
            extra = flowExtra,
            active = active,
        )

        // 候选链跟着「正在跑的那条」走；都在停留期就展示最近一条
        val focus = rows.firstOrNull { it.outcome == null } ?: rows.first()
        if (focus.candidateKeys.isEmpty()) return@WbCard

        val nodes = remember(focus.candidateKeys, focus.accountKey, now, store.pool.revision) {
            val byKey = store.snapshot().associateBy { it.provider + "/" + it.uid }
            val model = focus.model
            CandidateStates.compute(
                candidateKeys = focus.candidateKeys,
                activeKey = focus.accountKey.takeIf { it.isNotEmpty() }
                    ?.let { uid -> focus.candidateKeys.firstOrNull { it.endsWith("/$uid") } },
                lookup = { key ->
                    val acc = byKey[key]
                    if (acc == null) {
                        CandidateStatus(exists = false)
                    } else {
                        CandidateStatus(
                            exists = true,
                            cooling = model.isNotEmpty() && acc.modelCooling(model, now),
                            broken = Breakers.default.breakerFor(acc.provider, acc.uid).current !=
                                BreakerState.CLOSED,
                            risk = acc.riskActive(now),
                            available = acc.isAvailable,
                        )
                    }
                },
            )
        }

        CcDivider(tokens)
        Spacer(Modifier.height(tokens.gapXs))
        val channelName = ChannelRegistry.labelOf(focus.providerId)
        CcText(
            text = "候选账号 · " + (if (focus.model.isNotEmpty()) focus.model + " · " else "") +
                "在用 " + channelName + portLabel,
            style = tokens.caption,
            color = tokens.textSecondary,
        )
        Spacer(Modifier.height(tokens.gapXs))

        val shown = nodes.take(MAX_CANDIDATE_ROWS)
        for (node in shown) {
            CandidateRow(tokens, node.key, node.state, store)
            Spacer(Modifier.height(tokens.gapXxs))
        }
        val hidden = nodes.size - shown.size
        if (hidden > 0) {
            CcText(
                text = "还有 $hidden 个候选未展开",
                style = tokens.micro,
                color = tokens.textTertiary,
            )
        }
    }
}

/** 候选链里的一行：圆点 + 昵称（或 uid 末段）+ 渠道 + 状态。 */
@Composable
private fun CandidateRow(
    tokens: ConsoleTokens,
    key: String,
    state: CandidateState,
    store: AccountStore,
) {
    val provider = key.substringBefore('/')
    val uid = key.substringAfter('/', "")
    val nick = remember(key, store.pool.revision) {
        store.snapshot().firstOrNull { it.provider == provider && it.uid == uid }?.nickname.orEmpty()
    }
    val label = nick.ifEmpty { if (uid.length > 8) "…" + uid.takeLast(6) else uid.ifEmpty { key } }
    val (stateText, stateColor) = stateLabel(state, tokens)

    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(tokens.gapXs),
    ) {
        Box(
            Modifier
                .size(tokens.dotSm)
                .background(stateColor, CircleShape),
        )
        CcText(
            text = label,
            style = tokens.label,
            color = tokens.textPrimary,
            modifier = Modifier.weight(1f),
        )
        CcText(
            text = ChannelRegistry.labelOf(provider),
            style = tokens.caption,
            color = tokens.textTertiary,
        )
        CcText(text = stateText, style = tokens.caption, color = stateColor)
    }
}

/** 状态文案与颜色的唯一入口。在用 > 故障（风控/熔断）> 暂时（冷却/不可用）> 中性。 */
private fun stateLabel(state: CandidateState, tokens: ConsoleTokens): Pair<String, Color> = when (state) {
    CandidateState.ACTIVE -> "在用" to tokens.accent
    CandidateState.TRIED -> "已试过" to tokens.textTertiary
    CandidateState.GONE -> "已移除" to tokens.textTertiary
    CandidateState.RISK -> "风控中" to tokens.bad
    CandidateState.BROKEN -> "熔断中" to tokens.bad
    CandidateState.COOLING -> "冷却中" to tokens.warn
    CandidateState.UNAVAILABLE -> "不可用" to tokens.warn
    CandidateState.STANDBY -> "待命" to tokens.ok
}
