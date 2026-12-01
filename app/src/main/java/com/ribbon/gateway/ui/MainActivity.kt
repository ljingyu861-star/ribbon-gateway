package com.ribbon.gateway.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.WbAppRoot
import com.ribbon.gateway.ui.core.WbTabItem
import com.ribbon.gateway.ui.screen.channels.ChannelsPage
import com.ribbon.gateway.ui.screen.console.ConsolePage
import com.ribbon.gateway.ui.screen.console.ModelsPage
import com.ribbon.gateway.ui.screen.logs.LogsPage
import com.ribbon.gateway.ui.screen.settings.MorePage
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    // 跨页瞬时信号：控制台「余额未获取」弹窗点某账号时写入 uid，ChannelsPage 消费后清空。
    private var pendingAccount by mutableStateOf<String?>(null)

    override fun onResume() {
        super.onResume()
        // 进前台补拉一次：网关在跑但后台 FGS 启动曾被系统拒绝的，这时能拉起来了
        com.ribbon.gateway.GatewayFgsService.retryIfDegraded(applicationContext)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 只有桌面入口恢复网关；开机恢复由 BootReceiver 按开关处理。
        com.ribbon.gateway.GatewayService.start(applicationContext, manual = false)
        setContent {
            RibbonTheme {
                val scope = rememberCoroutineScope()
                val pagerState = rememberPagerState(pageCount = { 5 })
                // 关闭动效时直接跳页，不跑滚动动画；rememberUpdatedState 避免闭包捕获旧值
                val reduceNow by androidx.compose.runtime.rememberUpdatedState(
                    com.ribbon.gateway.ui.core.rememberReduceMotion()
                )
                fun goChannels() {
                    scope.launch {
                        if (reduceNow) pagerState.scrollToPage(1)
                        else pagerState.animateScrollToPage(1)
                    }
                }
                val pages = remember {
                    listOf(
                        WbTabItem(Icons.Filled.Home, "控制台", ConsolePage(
                            onOpenChannels = { goChannels() },
                            onOpenAccount = { key ->
                                pendingAccount = key
                                goChannels()
                            },
                        )),
                        WbTabItem(Icons.Filled.Person, "渠道", ChannelsPage(
                            pendingAccountProvider = { pendingAccount },
                            onAccountConsumed = { pendingAccount = null },
                        )),
                        WbTabItem(Icons.Filled.List, "模型", ModelsPage()),
                        WbTabItem(Icons.Filled.Info, "日志", LogsPage()),
                        WbTabItem(Icons.Filled.Settings, "设置", MorePage()),
                    )
                }
                RibbonLaunchTransition(
                    reduceMotion = reduceNow,
                    showIntro = savedInstanceState == null,
                ) {
                    WbAppRoot(
                        tabs = pages,
                        pagerState = pagerState,
                        wallpaper = {
                            // 浅色主题用提亮版壁纸；该 lambda 在 WbTheme 内执行，能读到当前 isDark
                            com.ribbon.gateway.ui.core.WbDefaultWallpaper(
                                light = !com.ribbon.gateway.ui.core.WbTheme.colors.isDark,
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun RibbonLaunchTransition(
    reduceMotion: Boolean,
    showIntro: Boolean,
    content: @Composable () -> Unit,
) {
    var visible by rememberSaveable { mutableStateOf(true) }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(reduceMotion) {
        if (!showIntro || reduceMotion) {
            visible = false
        } else if (visible) {
            delay(1300)
            progress.animateTo(1f, animationSpec = tween(durationMillis = 300))
            visible = false
        }
    }
    Box(Modifier.fillMaxSize()) {
        content()
        if (visible && showIntro) {
            val colors = WbTheme.colors
            val alpha = 1f - progress.value
            Box(
                Modifier.fillMaxSize().background(colors.bg.copy(alpha = alpha)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.graphicsLayer {
                        this.alpha = alpha
                        scaleX = 0.94f + progress.value * 0.06f
                        scaleY = scaleX
                    },
                ) {
                    Canvas(Modifier.size(88.dp).graphicsLayer {
                        scaleX = 0.82f + progress.value * 0.30f
                        scaleY = scaleX
                    }) {
                        drawCircle(color = colors.accent, style = Stroke(width = 2.dp.toPx()))
                        drawCircle(color = colors.accent.copy(alpha = 0.20f), radius = size.minDimension * 0.31f)
                    }
                    Spacer(Modifier.height(18.dp))
                    Text(
                        "RIBBON GATEWAY",
                        style = WbTheme.type.label,
                        color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}
