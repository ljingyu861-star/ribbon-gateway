package com.ribbon.gateway.ui.screen.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.store.GroupMember
import com.ribbon.gateway.data.ModelCatalog
import com.ribbon.gateway.store.RoutingGroup
import com.ribbon.gateway.data.RoutingGroups
import com.ribbon.gateway.ui.core.WbGlassScrollEffects
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class RoutingGroupsPage : WbPage {

    override val title: String get() = "路由组"

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val store = remember { AccountStore.get(context) }
        var openGroupId by remember { mutableStateOf<String?>(null) }
        var revision by remember { mutableIntStateOf(0) }

        val groups = remember(revision) { RoutingGroups.all() }

        val current = openGroupId?.let { id -> groups.firstOrNull { it.id == id } }
        androidx.activity.compose.BackHandler(enabled = current != null) {
            openGroupId = null
        }
        if (current != null) {
            GroupDetailScreen(
                store = store,
                group = current,
                onBack = { openGroupId = null },
                onChanged = { revision++ },
            )
        } else {
            GroupListScreen(
                groups = groups,
                onOpen = { openGroupId = it },
                onChanged = { revision++ },
            )
        }
    }
}

@Composable
private fun GroupListScreen(
    groups: List<RoutingGroup>,
    onOpen: (String) -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    var creating by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    WbGlassScrollEffects(scrolling = listState.isScrollInProgress) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = WbTheme.dimens.pageMargin,
            end = WbTheme.dimens.pageMargin,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "head") {
            Column {
                Spacer(Modifier.height(ChSpace.topInset))
                ChText(
                    text = "路由组",
                    style = WbTheme.type.title,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                ChText(
                    text = "多个渠道的模型编成一组，自动切换",
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.lg))
            }
        }

        item(key = "title") {
            ChText(
                text = "已有路由组 " + groups.size,
                style = WbTheme.type.label,
                color = WbTheme.colors.textTertiary,
                weight = FontWeight.Medium,
                maxLines = 1,
            )
        }

        if (groups.isEmpty()) {
            item(key = "empty") {
                ChCard {
                    ChText(
                        text = "还没有路由组",
                        style = WbTheme.type.body,
                        weight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    ChText(
                        text = "路由组让客户端只写一个模型名，组内多个渠道自动故障转移。" +
                                "点下方「新建路由组」开始。",
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                        maxLines = 4,
                    )
                }
            }
        } else {
            items(count = groups.size, key = { groups[it].id }) { index ->
                GroupRow(
                    group = groups[index],
                    onOpen = { onOpen(groups[index].id) },
                    onToggle = { checked ->
                        val ok = RoutingGroups.setEnabled(context, groups[index].id, checked)
                        if (!ok) {
                            // 写盘失败：内存未改（RoutingGroups.save 已保证写成功才改 cached），
                            // 所以这里既不能记「已启用」也不能刷 UI，只报错。
                            chToast(context, "保存失败，本次" + (if (checked) "启用" else "停用") + "未生效")
                        } else {
                            com.ribbon.gateway.GatewayService.log(
                                "路由组「" + groups[index].displayName + "」已" +
                                        (if (checked) "启用" else "停用")
                            )
                            onChanged()
                        }
                    },
                )
            }
        }

        item(key = "create") {
            Column {
                Spacer(Modifier.height(WbTheme.dimens.md))
                ChPrimaryButton(text = "新建路由组", onClick = {
                    newName = ""
                    creating = true
                })
                Spacer(Modifier.height(WbTheme.dimens.md))
                ChText(
                    text = "模型名填 group/组名；停用的组不出现在 /v1/models。",
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 3,
                )
            }
        }
    }
    }

    if (creating) {
        ChDialog(
            title = "新建路由组",
            message = "组名就是客户端要填的模型名，会加上 group/ 前缀。",
            confirmText = "创建",
            onConfirm = {
                val name = newName.trim()
                when {
                    name.isEmpty() -> chToast(context, "组名不能为空")
                    name.contains('/') -> chToast(context, "组名不能包含斜杠")
                    name.contains(' ') -> chToast(context, "组名不能包含空格")
                    RoutingGroups.findAny(name) != null -> chToast(context, "已经有同名组了")
                    else -> {
                        val ok = RoutingGroups.upsert(context, RoutingGroup(id = name, name = name))
                        if (!ok) {
                            // 落盘失败：提示失败并保留弹窗，避免用户误以为已创建。
                            chToast(context, "创建失败：配置没能写入磁盘，请检查存储空间后重试")
                        } else {
                            chToast(context, "已创建路由组：group/" + name)
                            creating = false
                            onChanged()
                        }
                    }
                }
            },
            onDismiss = { creating = false },
        ) {
            ChTextField(
                value = newName,
                onValueChange = { newName = it },
                hint = "组名，客户端填 group/这里",
            )
        }
    }
}

@Composable
private fun GroupRow(
    group: RoutingGroup,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    ChCard(onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                ChText(
                    text = group.displayName,
                    style = WbTheme.type.body,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                ChText(
                    text = group.exposedId + " · " + group.members.size + " 个成员 · " +
                            RoutingGroups.strategyName(group.routeStrategy) +
                            if (group.enabled) "" else " · 已停用",
                    style = WbTheme.type.micro,
                    color = if (group.enabled) WbTheme.colors.textTertiary else WbTheme.colors.warn,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(WbTheme.dimens.sm))
            ChSwitch(checked = group.enabled, label = group.displayName + " 启用", onCheckedChange = onToggle)
            Spacer(Modifier.width(WbTheme.dimens.sm))
            ChChevron()
        }
    }
}

@Composable
private fun GroupDetailScreen(
    store: AccountStore,
    group: RoutingGroup,
    onBack: () -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    var strategyExpanded by remember { mutableStateOf(false) }
    var expandedMember by remember { mutableStateOf<String?>(null) }
    var capPicker by remember { mutableStateOf<CapPicker?>(null) }
    var addingMembers by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }

    val orderKey = remember(group.id, group.routeStrategy, group.members) {
        group.members.joinToString("\u0001") {
            it.key + "\u0000" + it.priority + "\u0000" + it.weight
        }
    }
    val previewed = remember(group.id, group.routeStrategy, orderKey) {
        RoutingGroups.previewOrder(group)
    }
    val currentMembers = group.members.associateBy { it.key }
    // previewed 是模型 key 字符串列表，直接当 map 键
    val ordered = previewed.mapNotNull { currentMembers[it] }
    val listState = rememberLazyListState()

    WbGlassScrollEffects(scrolling = listState.isScrollInProgress) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = WbTheme.dimens.pageMargin,
            end = WbTheme.dimens.pageMargin,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "head") {
            Column {
                Spacer(Modifier.height(ChSpace.topInset))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChIconButton(
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        onClick = onBack,
                    )
                    ChText(
                        text = "返回",
                        style = WbTheme.type.label,
                        color = WbTheme.colors.textSecondary,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(WbTheme.dimens.xs))
                ChText(
                    text = group.displayName,
                    style = WbTheme.type.title,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                ChText(
                    text = "对外模型名：" + group.exposedId,
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.md))
            }
        }

        item(key = "strategy") {
            ChCard {
                if (!strategyExpanded) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            // 热区≥44dp：heightIn 在 clickable 之前。
                            .heightIn(min = WbTheme.dimens.touchMin)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { strategyExpanded = true },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            ChText(
                                text = "路由策略：" + RoutingGroups.strategyName(group.routeStrategy),
                                style = WbTheme.type.body,
                                color = WbTheme.colors.accent,
                                maxLines = 1,
                            )
                            RoutingGroups.STRATEGIES
                                .firstOrNull { it.first == group.routeStrategy }
                                ?.let { s ->
                                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                                    ChText(
                                        text = s.third,
                                        style = WbTheme.type.micro,
                                        color = WbTheme.colors.textTertiary,
                                        maxLines = 3,
                                    )
                                }
                        }
                        ChChevron()
                    }
                } else {
                    ChText(
                        text = "路由策略 · 选一个",
                        style = WbTheme.type.micro,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 1,
                    )
                    for (item in RoutingGroups.STRATEGIES) {
                        val id = item.first
                        val name = item.second
                        val hint = item.third
                        val selected = id == group.routeStrategy
                        StrategyOption(
                            name = name,
                            hint = hint,
                            selected = selected,
                            onClick = {
                                if (!selected) {
                                    val ok = RoutingGroups.setStrategy(context, group.id, id)
                                    if (!ok) {
                                        // 未落盘就不能说「已切换」。原地刷新会让界面立刻显示新策略，
                                        // 但磁盘还是旧的 —— 重启后回退，用户会以为改成功了。
                                        chToast(context, "切换失败：配置没能写入磁盘，请检查存储空间后重试")
                                    } else {
                                        com.ribbon.gateway.GatewayService.log(
                                            "路由组「" + group.displayName + "」策略改为「" + name + "」"
                                        )
                                        chToast(context, "已切换到「" + name + "」")
                                        // onChanged 只在真正切换成功的分支调：
                                        // 没变更或切换失败时刷 UI 会产生「弹回旧值」的无意义闪动。
                                        // 模型缓存失效由 RoutingGroups 内部的 afterChange() 处理。
                                        onChanged()
                                    }
                                }
                                // 关闭面板与是否保存成功无关：用户点了就该收起，
                                // 失败提示已由上面的 toast 给出。这一行保持无条件。
                                strategyExpanded = false
                            },
                        )
                    }
                }
            }
        }

        if (group.members.isEmpty()) {
            item(key = "members-empty") {
                ChCard {
                    ChText(
                        text = "还没有成员",
                        style = WbTheme.type.body,
                        weight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    ChText(
                        text = "点下方「添加成员」，从「有账号的渠道 × 它们真实拥有的模型」里挑。",
                        style = WbTheme.type.micro,
                        color = WbTheme.colors.warn,
                        maxLines = 3,
                    )
                }
            }
        } else {
            items(count = ordered.size, key = { index -> ordered[index].key }) { index ->
                val m = ordered[index]
                MemberCard(
                    group = group,
                    member = m,
                    index = index,
                    expanded = expandedMember == m.key,
                    onToggleExpand = {
                        expandedMember = if (expandedMember == m.key) null else m.key
                    },
                    onMove = { delta ->
                        val next = m.copy(priority = (m.priority + delta).coerceIn(0, 999))
                        val ok = saveMembers(
                            context, group,
                            group.members.map { if (it.key == m.key) next else it },
                        )
                        // 只在保存成功时刷 UI；模型缓存失效由 upsert/remove 内部处理
                        if (!ok) chToast(context, "保存失败：优先级改动未生效") else onChanged()
                    },
                    onRemove = {
                        val ok = saveMembers(context, group, group.members.filterNot { it.key == m.key })
                        // 只在删除成功时刷 UI
                        if (!ok) chToast(context, "保存失败：成员未删除") else onChanged()
                    },
                    onPickContext = { capPicker = CapPicker(isContext = true, member = m) },
                    onPickOutput = { capPicker = CapPicker(isContext = false, member = m) },
                    onWeightChange = { w ->
                        val next = m.copy(weight = w.coerceIn(0, 100))
                        val ok = saveMembers(
                            context, group,
                            group.members.map { if (it.key == m.key) next else it },
                        )
                        if (!ok) chToast(context, "保存失败：权重改动未生效") else onChanged()
                    },
                )
            }
        }

        item(key = "ops") {
            Column {
                Spacer(Modifier.height(WbTheme.dimens.sm))
                ChCard {
                    ChRow(
                        title = "添加成员",
                        subtitle = "从有账号的渠道里挑真实可用的模型",
                        value = "＋",
                        onClick = { addingMembers = true },
                    )
                    ChDivider()
                    ChRow(
                        title = "删除这个组",
                        subtitle = "客户端再请求 " + group.exposedId + " 会变成未知模型",
                        danger = true,
                        onClick = { deleting = true },
                    )
                }
                Spacer(Modifier.height(WbTheme.dimens.md))
                ChText(
                    text = "数字小的先试（P 值越小越优先）；均衡策略按权重分配。",
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 2,
                )
            }
        }
    }
    }

    capPicker?.let { picker ->
        val member = group.members.firstOrNull { it.key == picker.member.key }
        val options = if (picker.isContext) CAP_CONTEXT else CAP_OUTPUT
        val current = when {
            member == null -> 0
            picker.isContext -> member.contextTokens
            else -> member.maxOutputTokens
        }
        ChDialog(
            title = if (picker.isContext) "上下文" else "最大输出",
            confirmText = null,
            discardText = "取消",
            onDismiss = { capPicker = null },
        ) {
            for (opt in options) {
                val value = opt.first
                val text = opt.second
                val selected = value == current
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = WbTheme.dimens.xxs)
                        .clip(RoundedCornerShape(WbTheme.dimens.radiusCard))
                        .background(if (selected) softAccent(0.12f) else Color.Transparent)
                        // 热区≥44dp：heightIn 在 clickable 之前。
                        .heightIn(min = WbTheme.dimens.touchMin)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            val target = member
                            // 三条路径要分开，原写法把 onChanged 放在 if 之外，
                            // 导致 target == null（根本没保存）与保存失败都刷 UI：
                            //
                            //   target == null → 没调 saveMembers，什么都没变，不该刷
                            //   saveMembers 失败 → 磁盘与 cached 都是旧值，刷了会「弹回旧值」闪动
                            //   保存成功       → 该刷
                            //
                            // capPicker = null 保持在最外层：关弹窗与是否保存成功无关，
                            // 用户已确认输入，失败提示由 toast 给出。
                            if (target != null) {
                                val changed = group.members.map {
                                    if (it.key != target.key) {
                                        it
                                    } else if (picker.isContext) {
                                        it.copy(contextTokens = value)
                                    } else {
                                        it.copy(maxOutputTokens = value)
                                    }
                                }
                                if (saveMembers(context, group, changed)) {
                                    onChanged()
                                } else {
                                    chToast(context, "保存失败：本次上限改动未生效")
                                }
                            }
                            capPicker = null
                        }
                        .padding(
                            horizontal = WbTheme.dimens.md,
                            vertical = WbTheme.dimens.sm,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChText(
                        text = text,
                        modifier = Modifier.weight(1f),
                        style = WbTheme.type.body,
                        color = if (selected) WbTheme.colors.accent else WbTheme.colors.textPrimary,
                        maxLines = 1,
                    )
                    if (selected) {
                        ChText(
                            text = "已选",
                            style = WbTheme.type.micro,
                            color = WbTheme.colors.accent,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }

    if (addingMembers) {
        AddMembersDialog(
            store = store,
            group = group,
            onDismiss = { addingMembers = false },
            onDone = {
                addingMembers = false
                onChanged()
            },
        )
    }

    if (deleting) {
        ChDialog(
            title = "删除路由组",
            message = "删掉「" + group.displayName + "」？客户端再请求 " +
                    group.exposedId + " 会变成未知模型。",
            confirmText = "删除",
            onConfirm = {
                val ok = RoutingGroups.remove(context, group.id)
                if (!ok) {
                    // 没删成就不能 onBack：返回上一页会让用户以为删掉了，
                    // 而列表里那条还在（cached 未变），下次进来会疑惑「怎么还在」。
                    chToast(context, "删除失败：配置没能写入磁盘，请检查存储空间后重试")
                } else {
                    deleting = false
                    onChanged()
                    onBack()
                }
            },
            onDismiss = { deleting = false },
        )
    }
}

private data class CapPicker(val isContext: Boolean, val member: GroupMember)

@Composable
private fun StrategyOption(
    name: String,
    hint: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = WbTheme.dimens.xxs)
            .clip(RoundedCornerShape(WbTheme.dimens.radiusCard))
            .background(if (selected) softAccent(0.12f) else Color.Transparent)
            // 热区≥44dp：heightIn 在 clickable 之前。
            .heightIn(min = WbTheme.dimens.touchMin)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() }
            .padding(horizontal = WbTheme.dimens.sm, vertical = WbTheme.dimens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(ChDim.dotOuter)
                .clip(CircleShape)
                .background(if (selected) WbTheme.colors.accent else WbTheme.colors.divider),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    Modifier
                        .size(ChDim.dotInner)
                        .clip(CircleShape)
                        .background(Color.White)
                )
            }
        }
        Spacer(Modifier.width(WbTheme.dimens.md))
        Column(Modifier.weight(1f)) {
            ChText(
                text = name,
                style = WbTheme.type.body,
                color = if (selected) WbTheme.colors.accent else WbTheme.colors.textPrimary,
                maxLines = 1,
            )
            Spacer(Modifier.height(WbTheme.dimens.xxs))
            ChText(
                text = hint,
                style = WbTheme.type.micro,
                color = WbTheme.colors.textTertiary,
                maxLines = 3,
            )
        }
    }
}

@Composable
private fun MemberCard(
    group: RoutingGroup,
    member: GroupMember,
    index: Int,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onMove: (Int) -> Unit,
    onRemove: () -> Unit,
    onPickContext: () -> Unit,
    onPickOutput: () -> Unit,
    onWeightChange: (Int) -> Unit,
) {
    val chName = ChannelRegistry.byId(member.provider)?.displayName ?: member.provider
    val entry = ModelCatalog.entryOf(member.provider, member.model)
    val displayName = entry?.name?.takeIf { it.isNotBlank() } ?: member.model
    val modelCtx = entry?.maxInputTokens ?: 0
    val modelOut = entry?.maxOutputTokens ?: 0
    var weightDialog by remember { mutableStateOf(false) }

    ChCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChText(
                text = (index + 1).toString(),
                modifier = Modifier.width(WbTheme.dimens.lg),
                style = WbTheme.type.label,
                color = WbTheme.colors.accent,
                weight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Column(
                Modifier
                    .weight(1f)
                    // 热区≥44dp：heightIn 在 clickable 之前。
                    .heightIn(min = WbTheme.dimens.touchMin)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { onToggleExpand() },
            ) {
                // 模型名允许折行：maxLines=2，窄屏放不下时折行；超长再 Ellipsis
                ChText(
                    text = displayName,
                    style = WbTheme.type.body,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                // 副标题只放渠道 · 优先级(P) · 权重；权重 0 显式标注不参与
                ChText(
                    text = buildString {
                        append(chName)
                        append(" · P")
                        append(member.priority)
                        if (member.weight == 0) {
                            append(" · 均衡策略中不参与")
                        } else {
                            append(" · 权重 ")
                            append(member.weight)
                        }
                    },
                    style = WbTheme.type.micro,
                    color = if (member.weight == 0) WbTheme.colors.warn
                    else WbTheme.colors.textTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ChIconButton(
                icon = Icons.Filled.KeyboardArrowUp,
                contentDescription = "提高优先级",
                onClick = { onMove(-10) },
            )
            ChIconButton(
                icon = Icons.Filled.KeyboardArrowDown,
                contentDescription = "降低优先级",
                onClick = { onMove(10) },
            )
            ChIconButton(
                icon = Icons.Filled.Close,
                contentDescription = "移除成员",
                onClick = onRemove,
                tint = WbTheme.colors.bad,
            )
        }

        if (expanded) {
            Spacer(Modifier.height(WbTheme.dimens.xs))
            ChDivider()
            ChRow(
                title = "上下文",
                subtitle = if (member.contextTokens == 0) {
                    if (modelCtx > 0) "跟随模型 · 上游值 " + chCapacity(modelCtx) else "跟随模型 · 上游未给"
                } else {
                    // 上下文值只用于对外 /v1/models 声明与缓存指纹，不裁剪 messages；
                    // 超限由上游返回 context_length_exceeded
                    "用户指定 · 仅对外声明，不裁剪实际发送内容"
                },
                value = if (member.contextTokens == 0) {
                    if (modelCtx > 0) chCapacity(modelCtx) else "—"
                } else {
                    chCapacity(member.contextTokens)
                },
                onClick = onPickContext,
            )
            ChRow(
                title = "最大输出",
                // 上游目录报的输出上限可能不准，不用它钳用户输入：
                // 用户指定多少就发多少；真超限由上游报错，好过本地静默改小。
                subtitle = if (member.maxOutputTokens == 0) {
                    if (modelOut > 0) "跟随模型 · 上游值 " + chCapacity(modelOut) else "跟随模型 · 上游未给"
                } else {
                    "用户指定 · 按指定发送"
                },
                value = if (member.maxOutputTokens == 0) {
                    if (modelOut > 0) chCapacity(modelOut) else "—"
                } else {
                    chCapacity(member.maxOutputTokens)
                },
                onClick = onPickOutput,
            )
            ChRow(
                title = "权重",
                subtitle = if (member.weight == 0) "0 = 不参与均衡分配"
                else "均衡策略按权重加权随机，越大被选中概率越高",
                value = member.weight.toString(),
                onClick = { weightDialog = true },
            )
            // 展开区不显示「上游模型 id · 倍率」行：
            // 排障要看真实 id 去日志页的请求详情（那里有完整请求体），不在配置页堆技术细节。
        }
    }

    if (weightDialog) {
        var w by remember(member.key) {
            androidx.compose.runtime.mutableIntStateOf(member.weight)
        }
        ChDialog(
            title = "成员权重",
            message = "均衡策略按权重加权随机分配。0 表示这个成员不参与分配。",
            onDismiss = { weightDialog = false },
            confirmText = "保存",
            onConfirm = {
                weightDialog = false
                onWeightChange(w)
            },
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChTextButton(text = "-10", onClick = { w = (w - 10).coerceAtLeast(0) })
                ChTextButton(text = "-1", onClick = { w = (w - 1).coerceAtLeast(0) })
                ChText(
                    text = w.toString(),
                    style = WbTheme.type.title,
                    weight = FontWeight.Medium,
                )
                ChTextButton(text = "+1", onClick = { w = (w + 1).coerceAtMost(100) })
                ChTextButton(text = "+10", onClick = { w = (w + 10).coerceAtMost(100) })
            }
        }
    }
}

@Composable
private fun AddMembersDialog(
    store: AccountStore,
    group: RoutingGroup,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var channels by remember {
        mutableStateOf<List<Pair<String, LinkedHashMap<String, ModelCatalog.Entry>>>>(emptyList())
    }
    var failures by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var pending by remember { mutableStateOf<List<GroupMember>>(emptyList()) }
    var expandedChannel by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(group.id) {
        val accounts = store.snapshot().filter { it.enabled }
        if (accounts.isEmpty()) {
            loadError = "先去「渠道」页登录至少一个账号，才能添加成员。"
            loading = false
            return@LaunchedEffect
        }
        val result = withContext(Dispatchers.IO) {
            val out = mutableListOf<Pair<String, LinkedHashMap<String, ModelCatalog.Entry>>>()
            val bad = mutableListOf<Pair<String, String>>()
            runCatching {
                // 并发拉取：串行时只要有一两个渠道响应慢（读超时最长 300s），
                // 整个弹窗就卡在那两个上，其余渠道回来了也只能排队等。
                //
                // 耗时全在网络等待、不在 CPU，所以并发是正解：总耗时从 Σ 变成 max。
                // 用 map + awaitAll 而不是边发边按序 await：后者虽然也是并发发出，
                // 但只要第一个慢，后面的结果就取不出来。
                //
                // 并发度 6：不是无限。同一上游的多台号同时打太多会触发风控，
                // 反而更慢甚至封号；6 足够让常见十余个渠道在一轮内完成。
                val groups = accounts.groupBy { it.provider }.entries.toList()
                val sem = Semaphore(6)
                val results = coroutineScope {
                    groups.map { entry ->
                        async(Dispatchers.IO) {
                            sem.withPermit { loadOneChannel(entry.key, entry.value, store) }
                        }
                    }.awaitAll()
                }
                for (r in results) {
                    if (r.first != null) {
                        // Quad.first 自带类型 Pair<String, LinkedHashMap<...>>?，
                        // 直接加进 out；再 `to` 一次会拼成嵌套 Pair 而类型不匹配。
                        out.add(r.first!!)
                    } else {
                        bad.add(r.third!! to r.fourth!!)
                    }
                }
            }.onFailure { e ->
                loadError = "读取模型表时发生未知错误 " +
                        (e.message ?: e.javaClass.simpleName) + "）"
            }
            out to bad
        }
        channels = result.first
        failures = result.second
        loading = false
    }

    ChDialog(
        title = "添加成员",
        message = "点渠道名展开模型列表，点模型行可多选，最后点「添加」。" +
                "行尾是上游倍率，免费显示为「免费」，上游没给就不显示。",
        confirmText = if (pending.isEmpty()) "添加" else "添加 " + pending.size + " 个",
        discardText = "关闭",
        onConfirm = {
            if (pending.isEmpty()) {
                chToast(context, "先选至少一个模型")
            } else {
                val cur = RoutingGroups.findAny(group.id)
                if (cur != null) {
                    val merged = cur.members + pending.filter { m ->
                        cur.members.none { it.key == m.key }
                    }
                    val ok = RoutingGroups.upsert(context, cur.copy(members = merged))
                    if (!ok) {
                        // 没落盘就不 onDone（不关弹窗）：关掉会让用户以为成员加上了。
                        chToast(context, "添加失败：配置没能写入磁盘，请检查存储空间后重试")
                    } else {
                        com.ribbon.gateway.GatewayService.log(
                            "路由组「" + cur.displayName + "」新增 " + pending.size + " 个成员：" +
                                    pending.joinToString("、") { it.provider + "/" + it.model }
                        )
                        onDone()
                    }
                } else {
                    onDone()
                }
            }
        },
        onDismiss = onDismiss,
    ) {
        if (loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.CircularProgressIndicator(
                    modifier = Modifier.size(ChDim.spinnerLg),
                    strokeWidth = ChDim.spinnerStroke,
                    color = WbTheme.colors.textSecondary,
                )
                Spacer(Modifier.width(WbTheme.dimens.sm))
                ChText(
                    text = "正在读取各渠道的模型表…",
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                    maxLines = 1,
                )
            }
            return@ChDialog
        }
        val err = loadError
        if (err != null) {
            ChText(
                text = err,
                style = WbTheme.type.label,
                color = WbTheme.colors.warn,
                maxLines = 5,
            )
            return@ChDialog
        }
        if (channels.isEmpty()) {
            ChText(
                text = "没能读到任何渠道的模型表。\n\n" +
                        "· 去「渠道」页确认账号还在、没被全部停用；\n" +
                        "· 打开网关后重试 —— 模型表要真的连上上游才能拉到。",
                style = WbTheme.type.label,
                color = WbTheme.colors.warn,
                maxLines = 6,
            )
            return@ChDialog
        }

        val selectedKeys = remember(group.members) {
            group.members.mapTo(hashSetOf()) { it.key }
        }
        val chosenKeys = remember(pending) {
            pending.mapTo(hashSetOf()) { it.key }
        }
        val pickerState = rememberLazyListState()
        WbGlassScrollEffects(scrolling = pickerState.isScrollInProgress) {
        LazyColumn(Modifier.fillMaxWidth().height(360.dp), state = pickerState) {
            channels.forEach { entryOfChannel ->
                val chName = entryOfChannel.first
                val models = entryOfChannel.second
                val provider = providerOf(chName)
                val isOpen = expandedChannel == chName
                item(key = "channel:$provider") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = WbTheme.dimens.touchMin)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { expandedChannel = if (isOpen) null else chName }
                            .padding(vertical = WbTheme.dimens.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ChChevron(modifier = Modifier.width(WbTheme.dimens.lg), down = isOpen)
                        ChText(
                            text = chName + " · " + models.size + " 个模型",
                            modifier = Modifier.weight(1f),
                            style = WbTheme.type.caption,
                            color = WbTheme.colors.textSecondary,
                            maxLines = 1,
                        )
                    }
                }
                if (isOpen) {
                    val entries = models.entries.toList()
                    items(count = entries.size, key = { "model:$provider/${entries[it].key}" }) { index ->
                        val (model, entry) = entries[index]
                        val key = "$provider/$model"
                        val already = key in selectedKeys
                        val chosen = key in chosenKeys
                        ModelPickRow(
                            displayName = entry.name,
                            rawId = model,
                            rate = rateText(entry),
                            already = already,
                            chosen = chosen,
                            onClick = {
                                if (!already) {
                                    val member = GroupMember(provider, model, priority = 100, weight = 1)
                                    pending = if (chosen) {
                                        pending.filterNot { it.key == key }
                                    } else {
                                        pending + member
                                    }
                                }
                            },
                        )
                    }
                }
            }
            if (failures.isNotEmpty()) {
                item(key = "failures") {
                    Column {
                        Spacer(Modifier.height(WbTheme.dimens.md))
                        ChText(
                            text = "以下渠道没读到模型：" +
                                    failures.joinToString("；") { it.first + " " + it.second } +
                                    "\n\n可先在「渠道」页点「刷新」确认账号可用，再回来重试；" +
                                    "凭据失效的号需要重新登录。",
                            style = WbTheme.type.micro,
                            color = WbTheme.colors.warn,
                            maxLines = 8,
                        )
                    }
                }
            }
        }
        }
    }
}

private fun providerOf(displayName: String): String =
    ChannelRegistry.all().firstOrNull { it.displayName == displayName }?.id ?: displayName

@Composable
private fun ModelPickRow(
    displayName: String,
    rawId: String,
    rate: String?,
    already: Boolean,
    chosen: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = WbTheme.dimens.xxs)
            .clip(RoundedCornerShape(WbTheme.dimens.radiusCard))
            .background(if (chosen) softAccent(0.12f) else Color.Transparent)
            // 热区≥44dp：heightIn 在 clickable 之前。
            .heightIn(min = WbTheme.dimens.touchMin)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() }
            .padding(horizontal = WbTheme.dimens.xs, vertical = WbTheme.dimens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            ChText(
                text = displayName + if (already) " · 已添加" else "",
                style = WbTheme.type.label,
                color = if (already) WbTheme.colors.textTertiary else WbTheme.colors.textPrimary,
                maxLines = 1,
            )
            Spacer(Modifier.height(WbTheme.dimens.xxs))
            ChText(
                text = rawId,
                style = WbTheme.type.micro,
                color = WbTheme.colors.textTertiary,
                maxLines = 1,
            )
        }
        if (rate != null) {
            Spacer(Modifier.width(WbTheme.dimens.sm))
            ChText(
                text = rate,
                style = WbTheme.type.micro,
                color = if (rate.startsWith("免费")) {
                    WbTheme.colors.ok
                } else {
                    WbTheme.colors.textTertiary
                },
                maxLines = 1,
            )
        }
        if (chosen) {
            Spacer(Modifier.width(WbTheme.dimens.sm))
            ChText(
                text = "已选",
                style = WbTheme.type.micro,
                color = WbTheme.colors.accent,
                maxLines = 1,
            )
        }
    }
}

private val CAP_CONTEXT = listOf(
    0 to "跟随模型 · 上游值", 32000 to "32K", 64000 to "64K", 128000 to "128K",
    200000 to "200K", 256000 to "256K", 400000 to "400K", 1000000 to "1M",
)

private val CAP_OUTPUT = listOf(
    0 to "跟随模型 · 上游值", 8000 to "8K", 16000 to "16K", 32000 to "32K",
    64000 to "64K", 128000 to "128K", 256000 to "256K",
)

private fun rateText(entry: ModelCatalog.Entry?): String? {
    if (entry == null) return null
    if (entry.isFree) return "免费"
    val c = entry.credits
    if (c.isEmpty()) return null
    return if (c == "x0" || c == "x0.0" || c == "x0.00") "免费" else c
}

/**
 * 成员级编辑的统一出口，返回是否落盘成功；组不存在或写盘失败返回 false，
 * 调用方据此提示。
 */
private fun saveMembers(
    context: android.content.Context,
    group: RoutingGroup,
    members: List<GroupMember>,
): Boolean {
    val cur = RoutingGroups.findAny(group.id) ?: return false
    return RoutingGroups.upsert(context, cur.copy(members = members))
}

/**
 * 读取单个渠道的模型表（「添加成员」弹窗并发加载的独立单元）。
 *
 * 行为：缓存判断、跳过不可用凭据、逐账号试到成功。
 *
 * @return (成功: (渠道名, 模型表)?, 失败: (渠道名, 原因)?) —— 二者必有一个非 null
 */
private suspend fun loadOneChannel(
    provider: String,
    list: List<com.ribbon.gateway.store.Account>,
    store: com.ribbon.gateway.store.AccountStore,
): Quad<Pair<String, LinkedHashMap<String, ModelCatalog.Entry>>?, LinkedHashMap<String, ModelCatalog.Entry>?, String?, String?> {
    var okName: String? = null
    var okModels: LinkedHashMap<String, ModelCatalog.Entry>? = null
    var badName: String? = null
    var badReason: String? = null
    run {
            val chName = ChannelRegistry.byId(provider)?.displayName ?: provider
            val ch = ChannelRegistry.byId(provider)
            val models = LinkedHashMap<String, ModelCatalog.Entry>()
            var fail: String? = null
            if (ch == null) {
                fail = "未注册该渠道"
            } else {
                val fresh = ModelCatalog.isFresh(provider)
                val cached = if (fresh) ModelCatalog.entriesOf(provider) else emptyMap()
                if (cached.isNotEmpty()) {
                    models.putAll(cached)
                    
                } else {
                    var fetched: List<String> = emptyList()
                    var lastErr: String? = null
                    var anySucceeded = false
                    val catalogTicket = ModelCatalog.beginFetch(provider)
                    for (a in list) {
                        // 凭据不可用或已标失效的号在发请求前跳过，避免无关失败污染 lastErr
                        if (a.authInvalid || !store.isCredentialUsable(a)) continue
                        val r = runCatching {
                            store.fetchAndCacheModels(a, catalogTicket)
                        }
                        if (r.isSuccess) {
                            anySucceeded = true
                            val got = r.getOrNull().orEmpty()
                            if (got.isNotEmpty()) {
                                fetched = got
                                break
                            }
                        } else {
                            lastErr = r.exceptionOrNull()?.let {
                                it.message ?: it.javaClass.simpleName
                            }
                        }
                    }
                    if (fetched.isNotEmpty()) {
                        // 新接口 fetchModels 直接给模型 id 列表（元数据由 ModelCatalog 拉取时补），
                        // 这里只需把 id 铺进本地展示用的 models 表。
                        ModelCatalog.putIds(catalogTicket, fetched)
                        for (id in fetched) {
                            if (id.isNotEmpty()) {
                                // 优先用渠道同步回来的上游显示名，目录里没有才用 id 拼名
                                models[id] = ModelCatalog.entryOf(provider, id)
                                    ?: ModelCatalog.Entry(name = ModelCatalog.prettyName(id))
                            }
                        }
                        if (models.isNotEmpty()) {
                            
                        }
                    } else {
                        val stale = ModelCatalog.entriesOf(provider)
                        if (stale.isNotEmpty()) {
                            models.putAll(stale)
                        } else {
                            list.forEach { a ->
                                a.knownModels?.forEach { mid ->
                                    models.putIfAbsent(
                                        mid,
                                        ModelCatalog.Entry(mid, "", false),
                                    )
                                }
                            }
                        }
                        if (models.isEmpty()) {
                            fail = when {
                                lastErr != null -> lastErr
                                anySucceeded -> "上游没有返回任何模型"
                                else -> "所有账号都没拉到模型"
                            }
                        }
                    }
                }
            }
            // 与模型页保持同一份真源：把目录缓存与各账号 knownModels 并入，
            // 避免路由组少列上游实际存在的模型（如国际版/Dumate 的 GPT 系列）。
            ModelCatalog.entriesOf(provider).forEach { (id, e) -> models.putIfAbsent(id, e) }
            list.forEach { a ->
                a.knownModels.forEach { mid ->
                    if (mid.isNotEmpty()) {
                        models.putIfAbsent(
                            mid,
                            ModelCatalog.entryOf(provider, mid)
                                ?: ModelCatalog.Entry(ModelCatalog.prettyName(mid)),
                        )
                    }
                }
            }
            if (models.isNotEmpty()) { okName = chName; okModels = models }
            else { badName = chName; badReason = fail ?: "无可用模型" }
    }
    return Quad(
        if (okName != null && okModels != null) okName!! to okModels!! else null,
        okModels,
        badName,
        badReason,
    )
}

/** 四元组，避免为一个内部返回值新建 data class 污染公共命名空间。 */
private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
