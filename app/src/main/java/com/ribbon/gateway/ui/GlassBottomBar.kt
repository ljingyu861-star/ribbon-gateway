package com.ribbon.gateway.ui.compose

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.snapshotFlow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.roundToInt
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedCornerStyle
import com.ribbon.gateway.ui.core.WbTheme
import kotlin.math.abs
import kotlin.math.roundToInt

private val BarHeight = 62.dp
private val BarInnerPad = 5.dp
private val IndicatorHeight = 52.dp

private const val LensStiffTap = 380f
private const val LensDampTap = 26f
private const val LensStiffDrag = 760f
private const val LensDampDrag = 49f
private const val LensStiffLift = 410f
private const val LensDampLift = 28f
private const val LensTapTravelRate = 0.8f
private const val LensRiseCeiling = 1f
private const val LensLowerThreshold = 0.92f
private const val LensGrowWidthRatio = 0.15f
private const val LensConvergeValue = 0.003f
private const val LensConvergeSpeed = 0.025f

private val LensGrowWidthFixed = 4.dp
private val LensGrowWidthStretch = 4.dp
private val LensGrowHeight = 4.dp
private val LensShrinkHeightStretch = 2.dp
private val LensHeightCeilingInset = 6.dp
private val LensEdgePad = 1.dp
private val LensStretchSpeed = 600.dp
private val LensArriveDistance = 4.dp
private val LensArriveSpeed = 60.dp
private val LensDragSlop = 7.dp

private data class NavMotorInput(
    val pageOffset: Float,
    val pressedIndex: Int?,
    val dragPosition: Float?,
    val live: Boolean,
    val pressing: Boolean,
)

private class NavLensMotor {
    var posValue by mutableFloatStateOf(0f)
    var posSpeed by mutableFloatStateOf(0f)
    var liftValue by mutableFloatStateOf(0f)
    var liftSpeed by mutableFloatStateOf(0f)

    var lensWidth by mutableFloatStateOf(0f)
    var lensHeight by mutableFloatStateOf(0f)
    var lensLeft by mutableFloatStateOf(0f)

    var posTarget = 0f
    var liftTarget = 0f
    var lowerOnArrival = false
    var tapTravel = false

    var restWidthPx = 0f
    /** 底栏可视内宽：透镜的最大宽度按它夹（透镜不该比底栏宽）。 */
    var dockWidthPx = 0f
    /**
     * 全部 tab 的总宽。底栏可横向滚动时内容比可视区宽，透镜的左边缘上限按内容总宽夹——
     * 按可视宽夹会把选中项超出可视区的光圈卡在可视区最右（表现为光圈停错 tab）。
     */
    var contentWidthPx = 0f
    var baseHeightPx = 0f
    var heightCeilingPx = 0f
    var edgePadPx = 0f
    var growFixedPx = 0f
    var growStretchPx = 0f
    var growHeightPx = 0f
    var shrinkStretchPx = 0f
    var stretchDenominatorPx = 1f
    var arriveDistancePx = 1f
    var arriveSpeedPx = 1f

    val wake = Channel<Unit>(Channel.CONFLATED)

    fun settle(centerPx: Float) {
        posValue = centerPx
        posSpeed = 0f
        posTarget = centerPx
        liftValue = 0f
        liftSpeed = 0f
        liftTarget = 0f
        lowerOnArrival = false
        paint()
    }

    private fun slideStep(dt: Float, stiffness: Float, damping: Float): Boolean {
        posSpeed += ((posTarget - posValue) * stiffness - posSpeed * damping) * dt
        posValue += posSpeed * dt
        if (abs(posTarget - posValue) > LensConvergeValue || abs(posSpeed) > LensConvergeSpeed) return true
        posValue = posTarget
        posSpeed = 0f
        return false
    }

    private fun liftStep(dt: Float): Boolean {
        liftSpeed += ((liftTarget - liftValue) * LensStiffLift - liftSpeed * LensDampLift) * dt
        liftValue += liftSpeed * dt
        if (abs(liftTarget - liftValue) > LensConvergeValue || abs(liftSpeed) > LensConvergeSpeed) return true
        liftValue = liftTarget
        liftSpeed = 0f
        return false
    }

    fun advance(dt: Float, targetPx: Float, fingerDown: Boolean, snapNow: Boolean): Boolean {
        if (snapNow) {
            val changed = posValue != targetPx || liftValue != 0f || liftSpeed != 0f ||
                posSpeed != 0f || posTarget != targetPx
            posTarget = targetPx
            posValue = targetPx
            posSpeed = 0f
            liftTarget = 0f
            liftValue = 0f
            liftSpeed = 0f
            lowerOnArrival = false
            if (!changed) return false
            paint()
            return true
        }

        posTarget = targetPx
        if (fingerDown) {
            lowerOnArrival = false
            liftTarget = 1f
        } else if (!lowerOnArrival) {
            liftTarget = 0f
        }

        val stiffness = if (fingerDown) LensStiffDrag else LensStiffTap
        val damping = if (fingerDown) LensDampDrag else LensDampTap
        val travelStep = dt / 3f * if (!fingerDown && tapTravel) LensTapTravelRate else 1f
        val growStep = dt / 3f

        var moving = false
        repeat(3) {
            val slide = slideStep(travelStep, stiffness, damping)
            val grow = liftStep(growStep)
            moving = slide || grow
        }

        if (!fingerDown && lowerOnArrival && liftValue >= LensLowerThreshold &&
            abs(posTarget - posValue) <= arriveDistancePx &&
            abs(posSpeed) <= arriveSpeedPx
        ) {
            lowerOnArrival = false
            liftTarget = 0f
            moving = true
        }

        paint()
        return moving
    }

    fun paint() {
        val rise = liftValue.coerceIn(0f, LensRiseCeiling)
        val stretch = (abs(posSpeed) / stretchDenominatorPx).coerceIn(0f, 1f)
        val widthCeiling = (dockWidthPx - edgePadPx * 2f).coerceAtLeast(restWidthPx)
        val width = (restWidthPx + rise * (restWidthPx * LensGrowWidthRatio + growFixedPx + stretch * growStretchPx))
            .coerceAtMost(widthCeiling)
        val height = (baseHeightPx + rise * (growHeightPx - stretch * shrinkStretchPx))
            .coerceAtMost(heightCeilingPx)
        val maxLeft = (contentWidthPx - width - edgePadPx).coerceAtLeast(edgePadPx)
        val left = (posValue - width / 2f).coerceIn(edgePadPx, maxLeft)
        lensWidth = width
        lensHeight = height
        lensLeft = left
    }
}

@Composable
fun GlassBottomBar(
    pageBackdrop: Backdrop,
    items: List<Pair<ImageVector, String>>,
    selectedIndex: Int,
    pageOffset: () -> Float,
    press: () -> Float,
    onTap: (Int) -> Unit,
    live: () -> Boolean,
    isDark: Boolean,
    accent: Color,
    inactiveTint: Color,
    modifier: Modifier = Modifier,
) {
    // 底栏整体可横向拖动（像渠道栏）：tab 总宽超出底栏时，后面的靠拖动露出。
    // 滑块与按压定位都用「页面下标 × 单 tab 宽 − 滚动偏移」，不再做窗口裁剪。
    val winItems = items
    val winSelected = selectedIndex
    val winOffset = { pageOffset() }
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    val glassColor = remember(isDark) {
        if (isDark) Color(0xFF121212).copy(alpha = 0.42f)
        else Color(0xFFE9E9ED).copy(alpha = 0.55f)
    }
    val indicatorTint = remember(isDark) {
        if (isDark) Color.White.copy(alpha = 0.10f)
        else Color.White.copy(alpha = 0.55f)
    }
    val edgeTop = if (isDark) Color.White.copy(alpha = 0.34f) else Color.Black.copy(alpha = 0.16f)
    val edgeSoft = if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.05f)
    val edgeBrush = remember(isDark) {
        Brush.verticalGradient(0f to edgeTop, 0.55f to edgeSoft, 1f to Color.Transparent)
    }

    val barShape = remember { Capsule(RoundedCornerStyle.Continuous) }
    val indicatorShape = remember { Capsule(RoundedCornerStyle.Continuous) }
    val n = winItems.size.coerceAtLeast(1)
    // 每个 tab 的宽度按「底栏能放下 5 个」算：tab 多于 5 个时总宽超出底栏，靠拖动露出

    val pressedIdx = remember { mutableStateOf<Int?>(null) }
    val pressing = remember { mutableStateOf(false) }
    val dragPos = remember { mutableStateOf<Float?>(null) }
    val motor = remember { NavLensMotor() }

    LaunchedEffect(pressing.value, pressedIdx.value) {
        if (pressing.value) return@LaunchedEffect
        val p = pressedIdx.value ?: return@LaunchedEffect
        withTimeoutOrNull(700) {
            snapshotFlow { winOffset() }.first { abs(it - p) < 0.02f }
        }
        if (pressedIdx.value == p) pressedIdx.value = null
    }

    val reduceMotion = WbTheme.reduceMotion
    val liveNow = live()
    val pressedNow = pressedIdx.value
    val pressValue by animateFloatAsState(
        targetValue = if (pressedNow != null && !liveNow) 1f else press(),
        animationSpec = if (liveNow) snap() else tween(durationMillis = 110),
        label = "glassTabPress",
    )

    BoxWithConstraints(modifier.fillMaxWidth().height(BarHeight)) {
        val tabWidth = (maxWidth - BarInnerPad * 2) / com.ribbon.gateway.ui.BottomBarWindow.SLOTS
        val density = LocalDensity.current
        val tabWidthPx = with(density) { tabWidth.toPx() }
        // 切页后让当前 tab 滚进可视区：目标 = 当前 tab 中心 − 底栏内宽的一半
        // maxValue 必须进 key：首次组合时内容还没测量，maxValue = 0，
        // coerceIn(0, 0) 会把目标夹成 0（底栏不动，停在「设置」）。
        // maxValue 就绪后 key 变化，这里重跑才滚得动。
        androidx.compose.runtime.LaunchedEffect(selectedIndex, tabWidthPx, scroll.maxValue) {
            if (tabWidthPx <= 0f || scroll.maxValue <= 0) return@LaunchedEffect
            val inner = with(density) { (maxWidth - BarInnerPad * 2).toPx() }
            val target = (selectedIndex * tabWidthPx + tabWidthPx / 2 - inner / 2)
                .roundToInt().coerceIn(0, scroll.maxValue)
            // 用 snap 而不是 animateScrollTo：光圈本身有弹簧动画，滚动再加一层缓动
            // 的话，渲染时 lensLeft − scroll.value 是两条不同曲线相减，光圈会抖。
            // 滚动瞬间到位，只留 motor 一个动画系统驱动光圈。
            if (target != scroll.value) scroll.scrollTo(target)
        }
        val dockWidthPx = with(density) { (maxWidth - BarInnerPad * 2).toPx() }
        val blurPx = with(density) { 8.dp.toPx() }
        val lensHeightPx = with(density) { 18.dp.toPx() }
        val lensAmountPx = with(density) { 18.dp.toPx() }

        LaunchedEffect(motor, n, tabWidthPx, dockWidthPx) {
            with(density) {
                motor.restWidthPx = tabWidthPx
                motor.baseHeightPx = IndicatorHeight.toPx()
                motor.heightCeilingPx = (BarHeight - LensHeightCeilingInset).toPx()
                motor.edgePadPx = LensEdgePad.toPx()
                motor.growFixedPx = LensGrowWidthFixed.toPx()
                motor.growStretchPx = LensGrowWidthStretch.toPx()
                motor.growHeightPx = LensGrowHeight.toPx()
                motor.shrinkStretchPx = LensShrinkHeightStretch.toPx()
                motor.stretchDenominatorPx = LensStretchSpeed.toPx()
                motor.arriveDistancePx = LensArriveDistance.toPx()
                motor.arriveSpeedPx = LensArriveSpeed.toPx()
            }
            motor.dockWidthPx = dockWidthPx
            motor.contentWidthPx = n * tabWidthPx
            motor.settle((winOffset() + 0.5f) * tabWidthPx)

            launch {
                snapshotFlow {
                    NavMotorInput(
                        pageOffset = winOffset(),
                        pressedIndex = pressedIdx.value,
                        dragPosition = dragPos.value,
                        live = live(),
                        pressing = pressing.value,
                    )
                }.distinctUntilChanged().collect { motor.wake.trySend(Unit) }
            }

            var last = 0L
            while (true) {
                var moving = true
                while (moving) {
                    withFrameNanos { now ->
                        val dt = if (last == 0L) 0.001f
                        else ((now - last) / 1_000_000_000f).coerceIn(0.001f, 0.032f)
                        last = now
                        val drag = dragPos.value
                        val pressed = pressedIdx.value
                        val targetPx = when {
                            drag != null -> drag
                            pressed != null -> (pressed + 0.5f) * tabWidthPx
                            else -> (winOffset() + 0.5f) * tabWidthPx
                        }
                        val snapNow = reduceMotion || (live() && drag == null && pressed == null)
                        moving = motor.advance(dt, targetPx, pressing.value && !reduceMotion, snapNow)
                    }
                }
                motor.wake.receive()
                last = 0L
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .drawBackdrop(
                    backdrop = pageBackdrop,
                    shape = { barShape },
                    // 滑动中降低折射成本，静止后恢复完整观感
                    effects = {
                        vibrancy()
                        blur(blurPx)
                        if (!live()) runCatching { lens(lensHeightPx, lensAmountPx) }
                    },
                    highlight = { Highlight(alpha = if (isDark) 1f else 1f) },
                    shadow = { if (isDark) Shadow() else Shadow(alpha = 0.20f) },
                    layerBlock = {
                        val s = lerp(1f, 1.06f, pressValue)
                        scaleX = s; scaleY = s
                    },
                    onDrawSurface = { drawRect(glassColor) },
                )
                .border(width = 0.8.dp, brush = edgeBrush, shape = barShape),
        )

        val indicatorBasePx = with(density) { IndicatorHeight.toPx() }

        Box(Modifier.fillMaxSize().padding(horizontal = BarInnerPad)) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .offset { IntOffset((motor.lensLeft - scroll.value).roundToInt(), 0) }
                    .layout { measurable, _ ->
                        val w = (if (motor.lensWidth > 0f) motor.lensWidth else tabWidthPx).roundToInt().coerceAtLeast(1)
                        val h = (if (motor.lensHeight > 0f) motor.lensHeight else indicatorBasePx).roundToInt().coerceAtLeast(1)
                        val placeable = measurable.measure(Constraints.fixed(w, h))
                        layout(w, h) { placeable.place(0, 0) }
                    }
                    .drawBackdrop(
                        backdrop = pageBackdrop,
                        shape = { indicatorShape },
                        // 指示器尺寸每帧变化，无法复用上一帧采样；滑动中只保留单次模糊。
                        effects = {
                            val rise = motor.liftValue.coerceIn(0f, LensRiseCeiling)
                            vibrancy()
                            blur(8.dp.toPx() * 1.35f)
                            if (!live()) runCatching {
                                lens(lensHeightPx * 0.67f, lensAmountPx * 0.5f * (1f + rise))
                            }
                        },
                        highlight = {
                            val rise = motor.liftValue.coerceIn(0f, LensRiseCeiling)
                            Highlight(
                                alpha = if (isDark) 0.35f + 0.55f * rise
                                else 0.40f + 0.30f * rise
                            )
                        },
                        shadow = {
                            val rise = motor.liftValue.coerceIn(0f, LensRiseCeiling)
                            if (isDark) Shadow(alpha = rise)
                            else Shadow(alpha = 0.12f + 0.35f * rise)
                        },
                        onDrawSurface = { drawRect(indicatorTint) },
                    )
                    .border(width = 0.8.dp, brush = edgeBrush, shape = indicatorShape),
            )

            Row(
                Modifier
                    .fillMaxSize()
                    .horizontalScroll(scroll, enabled = true)
                    .pointerInput(n, tabWidthPx) {
                        awaitEachGesture {
                            var dragging = false
                            try {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                // 不 consume down：底栏拖动交给 horizontalScroll（像渠道栏），
                                // 点击仍由各 tab 的 selectable 处理

                                fun idxAt(x: Float): Int =
                                    if (tabWidthPx <= 0f) 0 else (x / tabWidthPx).toInt().coerceIn(0, n - 1)
                                fun centerAt(x: Float): Float =
                                    if (tabWidthPx <= 0f) 0f
                                    else x.coerceIn(tabWidthPx * 0.5f, tabWidthPx * (n - 0.5f))

                                val slop = with(density) { LensDragSlop.toPx() }
                                var targetIdx = idxAt(down.position.x + scroll.value)

                                motor.tapTravel = false
                                motor.lowerOnArrival = false
                                motor.liftTarget = 1f
                                pressing.value = true
                                pressedIdx.value = targetIdx
                                dragPos.value = null

                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) break
                                    if (!dragging) {
                                        val dx = abs(change.position.x - down.position.x)
                                        val dy = abs(change.position.y - down.position.y)
                                        if (dx < slop || dx <= dy) continue
                                        dragging = true
                                    }
                                    // 拖动 = 滚动底栏内容（像渠道栏），不是「拖到哪切到哪」。
                                    // 拖动期间不更新光圈位置：否则光圈跟着手指走、松手又弹回
                                    // 原选中 tab，看着像 bug。光圈留在选中 tab 上跟着内容滚。
                                    if (!dragging) {
                                        dragPos.value = centerAt(change.position.x + scroll.value)
                                        val i = idxAt(change.position.x + scroll.value)
                                        if (i != targetIdx) {
                                            targetIdx = i
                                            pressedIdx.value = i
                                        }
                                    }
                                }
                                // 点击已由各个 tab 的 selectable onClick 触发，这里只处理拖动。
                                // 拖到最右槽位且后面还有页面：切到下一页（底栏窗口会跟着后移），
                                // 这样第 6 个页面不用去页面上滑，直接在底栏上拖就能到。
                                // 点击已由各 tab 的 selectable 处理；底栏拖动交给 horizontalScroll，
                                // 这里不再做「拖到哪切到哪」

                            } finally {
                                pressing.value = false
                                dragPos.value = null
                                motor.lowerOnArrival = true
                                motor.tapTravel = !dragging
                                motor.wake.trySend(Unit)
                            }
                        }
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                winItems.forEachIndexed { i, (icon, label) ->
                    val selected = i == (pressedNow ?: winSelected)
                    val tint by animateColorAsState(
                        targetValue = if (selected) com.ribbon.gateway.ui.core.WbTheme.colors.textPrimary
                        else inactiveTint,
                        animationSpec = tween(200), label = "tint$i",
                    )
                    val scale by animateFloatAsState(
                        targetValue = if (selected) 1f else 0.94f,
                        animationSpec = spring(dampingRatio = 0.5f, stiffness = 400f),
                        label = "scale$i",
                    )
                    Column(
                        Modifier
                            .width(tabWidth)
                            .fillMaxHeight()
                            .selectable(
                                selected = winSelected == i,
                                onClick = { onTap(i) },
                                role = androidx.compose.ui.semantics.Role.Tab,
                            ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(Modifier.graphicsLayer { scaleX = scale; scaleY = scale }) {
                            Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            label,
                            fontSize = 11.sp,
                            color = tint,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
            }
        }
    }
}
