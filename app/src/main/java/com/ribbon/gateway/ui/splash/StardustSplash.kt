package com.ribbon.gateway.ui.splash

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.ribbon.app.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 开屏：星尘汇聚。
 *
 * 盖在主界面之上的一层：近黑暗幕先盖住壁纸再淡出；星尘从四周向中心汇聚；
 * 图标带一点回弹落定，外圈蓝光呼吸一下；名字浮现。然后整层淡出露出主界面。
 *
 * - 节奏与每个元素的状态全在 [SplashTimeline]（纯函数，可单独检查），这里只按时间取值渲染
 * - 内容就绪即可退场，但不早于最短展示时间、不晚于最长；点一下屏幕立即跳到退场
 * - 用户关闭动效时不画星尘，图标和名字直接淡入、很快让路
 */
@Composable
fun StardustSplash(
    reduceMotion: Boolean,
    onDone: () -> Unit,
) {
    val timeline = remember(reduceMotion) {
        if (reduceMotion) SplashTimeline.forReduceMotion() else SplashTimeline.Default
    }
    var elapsedMs by remember { mutableLongStateOf(0L) }
    // 点一下跳过：记下当时的时刻，退场从那一刻开始
    var skipAtMs by remember { mutableLongStateOf(-1L) }

    LaunchedEffect(timeline) {
        val t0 = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val e = (now - t0) / 1_000_000L
            elapsedMs = e
            val exit = if (skipAtMs >= 0L) skipAtMs else timeline.exitStartMs(0L)
            if (timeline.finished(e, exit)) break
        }
        onDone()
    }

    val exitStartMs = if (skipAtMs >= 0L) skipAtMs else timeline.exitStartMs(0L)
    val overlay = timeline.overlayAlpha(elapsedMs, exitStartMs)
    val particles = remember(timeline) {
        if (timeline.particles > 0) (0 until timeline.particles).map { timeline.particle(it) }
        else emptyList()
    }

    Box(
        Modifier
            .fillMaxSize()
            .alpha(overlay)
            .pointerInput(Unit) {
                detectTapGestures { if (skipAtMs < 0L) skipAtMs = elapsedMs }
            },
    ) {
        // 背景：开屏层自己画，不靠下面主界面的壁纸透出来。
        // 主界面的壁纸是异步解码的，启动头一两秒还是空的，靠它就会看到黑底。
        // 先铺一张同步解码的内置图保证第一帧有画面，再叠同一套壁纸组件——
        // 用户自己的壁纸解码完成后自然替换，退场时上下一致不跳变。
        Box(Modifier.fillMaxSize()) {
            // 先铺一张同步解码的内置图：视频 prepared 前（ready=false）它兜住画面，
            // 不至于露出下面主界面的壁纸、视频出来后画面再切一下。
            Image(
                painter = painterResource(R.drawable.bg_hero),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
            // 优先用视频背景（res/raw/splash_video）；没有视频就退回静态图 + 默认壁纸
            val hasVideo = splashVideoBackdrop()
            if (!hasVideo) {
                com.ribbon.gateway.ui.core.WbDefaultWallpaper(Modifier.fillMaxSize())
            }
            // 轻微暗幕，让星尘和图标更清楚；随时间淡出
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = timeline.veilAlpha(elapsedMs))),
            )
        }

        // 星尘
        if (particles.isNotEmpty()) {
            Canvas(Modifier.fillMaxSize()) {
                val reach = max(size.width, size.height) * 0.55f
                val dot = 2.5f.dp.toPx()
                for (p in particles) {
                    val pr = timeline.dustProgress(elapsedMs, p)
                    if (pr <= 0.001f || pr >= 0.999f) continue
                    val r = p.radiusFrac * reach * (1f - pr)
                    val c = center + Offset(cos(p.angleRad) * r, sin(p.angleRad) * r)
                    // 出发时亮、到位前消散
                    val a = sin(PI.toFloat() * pr)
                    drawCircle(
                        color = Color(0xFF9FC2FF),
                        radius = dot * (1f - pr) + 1f.dp.toPx(),
                        center = c,
                        alpha = a,
                    )
                }
            }
        }

        // 图标外圈蓝光
        Box(
            Modifier
                .align(Alignment.Center)
                .size(160.dp)
                .graphicsLayer { alpha = timeline.glowAlpha(elapsedMs) }
                .background(
                    Brush.radialGradient(
                        listOf(Color(0x8C5B8CFF), Color(0x005B8CFF)),
                    ),
                ),
        )

        // 图标
        Image(
            painter = painterResource(R.mipmap.ic_launcher_round),
            contentDescription = null,
            modifier = Modifier
                .align(Alignment.Center)
                .size(88.dp)
                .graphicsLayer {
                    alpha = timeline.logoAlpha(elapsedMs)
                    val s = timeline.logoScale(elapsedMs)
                    scaleX = s
                    scaleY = s
                }
                .clip(RoundedCornerShape(24.dp)),
        )

        // 名字
        androidx.compose.material3.Text(
            text = "RIBBON GATEWAY",
            modifier = Modifier
                .align(Alignment.Center)
                .offset(y = 64.dp)
                .graphicsLayer { alpha = timeline.nameAlpha(elapsedMs) },
            style = TextStyle(
                color = Color.White,
                fontSize = 17.sp,
                letterSpacing = 0.22.em,
                fontWeight = FontWeight.Medium,
                shadow = Shadow(Color.Black.copy(alpha = 0.7f), blurRadius = 12f),
            ),
        )
        // 副标
        androidx.compose.material3.Text(
            text = "网关 · 本地 · 可控",
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .offset(y = (-36).dp)
                .graphicsLayer { alpha = timeline.nameAlpha(elapsedMs) * 0.55f },
            style = TextStyle(
                color = Color.White,
                fontSize = 11.sp,
                letterSpacing = 0.3.em,
            ),
        )
    }
}
