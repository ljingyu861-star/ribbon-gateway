package com.ribbon.gateway.ui.core

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.hypot

@Composable
fun WbBootSplash(
    reduceMotion: Boolean,
    showIntro: Boolean,
    content: @Composable () -> Unit,
) {
    var visible by rememberSaveable { mutableStateOf(true) }
    val progress = remember { Animatable(0f) }
    val exit = remember { Animatable(0f) }
    LaunchedEffect(showIntro, reduceMotion) {
        if (!showIntro || reduceMotion) {
            visible = false
        } else if (visible) {
            progress.animateTo(
                1f,
                animationSpec = tween(durationMillis = 1300, easing = FastOutSlowInEasing),
            )
            delay(1300)
            exit.animateTo(1f, animationSpec = tween(durationMillis = 300))
            visible = false
        }
    }
    Box(Modifier.fillMaxSize()) {
        content()
        if (visible && showIntro) {
            SplashForeground(
                progress = progress.value,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 1f - exit.value },
            )
        }
    }
}

@Composable
private fun SplashForeground(progress: Float, modifier: Modifier) {
    val context = LocalContext.current
    val version = remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
    }
    val reveal = (progress / 0.44f).coerceIn(0f, 1f)
    val title = ((progress - 0.46f) / 0.26f).coerceIn(0f, 1f)
    Box(modifier.background(Color(0xFF071019))) {
        Box(
            Modifier.fillMaxSize()
                .clip(IrisRevealShape(reveal))
                .graphicsLayer {
                    alpha = reveal
                    scaleX = 1.08f - reveal * 0.08f
                    scaleY = scaleX
                },
        ) {
            WbDefaultWallpaper()
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0.58f to Color.Transparent,
                    1f to Color.Black.copy(alpha = 0.58f),
                ),
            ),
        )
        Column(
            Modifier.align(Alignment.BottomStart)
                .navigationBarsPadding()
                .padding(start = 28.dp, bottom = 38.dp)
                .graphicsLayer {
                    alpha = title
                    translationY = (1f - title) * 18.dp.toPx()
                },
        ) {
            Text(
                "RIBBON GATEWAY",
                style = WbTheme.type.heading,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(12.dp))
            Box(Modifier.width(42.dp).height(1.dp).background(Color.White.copy(alpha = 0.70f)))
            Spacer(Modifier.height(12.dp))
            Text("多账号统一网关", style = WbTheme.type.body, color = Color.White.copy(alpha = 0.82f))
            if (version.isNotEmpty()) {
                Spacer(Modifier.height(5.dp))
                Text("v$version", style = WbTheme.type.caption, color = Color.White.copy(alpha = 0.58f))
            }
        }
    }
}

private class IrisRevealShape(private val fraction: Float) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        if (fraction <= 0f) return Outline.Rectangle(Rect.Zero)
        if (fraction >= 1f) return Outline.Rectangle(Rect(Offset.Zero, size))
        val center = Offset(size.width * 0.5f, size.height * 0.46f)
        val radius = hypot(size.width.toDouble(), size.height.toDouble()).toFloat() * 0.5f * fraction
        return Outline.Generic(
            Path().apply {
                addOval(Rect(center, radius.coerceAtLeast(0.01f)))
            },
        )
    }
}
