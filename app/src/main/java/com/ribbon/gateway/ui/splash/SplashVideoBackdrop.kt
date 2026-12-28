package com.ribbon.gateway.ui.splash

import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView

/**
 * 开屏用的视频背景：无声、循环、铺满屏幕（按比例裁切，不变形）。
 *
 * 视频放在 `res/raw/splash_video.mp4`；没有这个资源时返回 false，调用方退回静态图。
 * 之所以用 VideoView 而不是引入播放库：开屏只需要「循环播一段本地短片」，
 * 系统自带的够用，不必为此多背一个依赖。
 *
 * @return 是否找到了视频资源并开始播放
 */
@Composable
fun splashVideoBackdrop(): Boolean {
    val context = LocalContext.current
    val resId = remember(context) {
        context.resources.getIdentifier("splash_video", "raw", context.packageName)
    }
    if (resId == 0) return false

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()
        // VideoView 默认按比例「完整显示」在给定区域里（会留黑边），
        // 这里按「铺满」算一个放大倍数，把黑边裁到屏幕外。
        var coverScale by remember { mutableFloatStateOf(1f) }
        // prepared 之前不显示：第一帧先按 scale=1 显示、回调到了再突然放大 →
        // 开屏背景会「抖一下」。改成准备好时同一帧设好 scale 并显示。
        var ready by remember { mutableStateOf(false) }
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = coverScale
                    scaleY = coverScale
                    alpha = if (ready) 1f else 0f
                },
            factory = { ctx ->
                VideoView(ctx).apply {
                    setVideoURI(
                        Uri.parse("android.resource://${ctx.packageName}/$resId"),
                    )
                    setOnPreparedListener { mp ->
                        mp.isLooping = true
                        mp.setVolume(0f, 0f)
                        val vw = mp.videoWidth.toFloat().coerceAtLeast(1f)
                        val vh = mp.videoHeight.toFloat().coerceAtLeast(1f)
                        // 视频在盒子里实际显示的尺寸（等比完整显示）
                        val fit = minOf(boxW / vw, boxH / vh)
                        val fitW = vw * fit
                        val fitH = vh * fit
                        coverScale = maxOf(boxW / fitW, boxH / fitH)
                        start()
                        ready = true
                    }
                }
            },
        )
    }
    return true
}
