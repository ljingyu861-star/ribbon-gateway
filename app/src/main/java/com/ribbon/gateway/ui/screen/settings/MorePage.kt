package com.ribbon.gateway.ui.screen.settings

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.ribbon.gateway.GatewayService
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.data.NetworkPrefs
import com.ribbon.gateway.data.StrategyPrefs
import com.ribbon.gateway.server.GatewayServer
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.wallpaper.WallpaperStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MorePage : WbPage {

    override val title: String get() = "设置"

    @Composable
    override fun Content() {
        var sub by remember { mutableStateOf<SettingsSub?>(null) }
        val current = sub
        if (current == null) {
            SettingsHome(onOpen = { sub = it })
        } else {
            val back: () -> Unit = { sub = null }
            BackHandler(enabled = true) { back() }
            when (current) {
                SettingsSub.Strategy -> StrategyPage(onBack = back)
                SettingsSub.Resilience -> ResiliencePage(onBack = back)
                SettingsSub.Access -> AccessPage(onBack = back)
                SettingsSub.KeepAlive -> KeepAliveScreen(onBack = back)
                SettingsSub.DailyLog -> DailyLogPage(onBack = back)
                SettingsSub.WallpaperLib -> WallpaperLibPage(onBack = back)
                SettingsSub.CustomWallpaper -> CustomWallpaperPage(onBack = back)
                SettingsSub.WallpaperAppearance -> WallpaperAppearancePage(onBack = back)
            }
        }
    }
}

internal enum class SettingsSub {
    Strategy, Resilience, Access, KeepAlive, DailyLog,
    WallpaperLib, CustomWallpaper, WallpaperAppearance,
}

@Composable
internal fun SettingsHome(onOpen: (SettingsSub) -> Unit) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    var networkOpen by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<StDialogSpec?>(null) }
    val refresh = version
    val dayRequests = remember(refresh) {
        runCatching { com.ribbon.gateway.data.DailyLogStore.rangeStats(1).requests }
            .getOrDefault(0)
    }
    androidx.compose.runtime.DisposableEffect(context) {
        val listener: () -> Unit = { version++ }
        GatewayService.stateListeners.add(listener)
        onDispose { GatewayService.stateListeners.remove(listener) }
    }

    val running = remember(refresh) { GatewayService.isRunning }
    val port = remember(refresh) { NetworkPrefs.port(context) }
    val actualPort = remember(refresh) {
        if (running && GatewayService.port > 0) GatewayService.port else port
    }
    val lan = remember(refresh) { NetworkPrefs.allowLan(context) }
    val strategyId = remember(refresh) {
        AccountStore.normalizeStrategyId(StrategyPrefs.strategyId)
    }
    val sticky = remember(refresh) { StrategyPrefs.stickyEnabled }
    val maxAttempts = remember(refresh) { GatewayServer.maxAttempts }
    val floatingIntent = remember(refresh) {
        com.ribbon.gateway.data.KeepAlivePrefs
            .getBool(context, com.ribbon.gateway.data.KeepAlivePrefs.KEY_FLOATING, false)
    }
    val batteryOk = remember(refresh) { ignoringBatteryOptimizations(context) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = WbTheme.dimens.pageMargin),
    ) {
        Spacer(Modifier.height(StSpace.pageTop))
        Text(
            text = "设置",
            style = WbTheme.type.title,
            color = WbTheme.colors.textPrimary,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(StSpace.xxs))
        Text(
            text = "运行配置与选号策略",
            style = WbTheme.type.caption,
            color = WbTheme.colors.textTertiary,
        )

        StSection(title = "运行配置") {
            StRow(
                title = "局域网端口",
                hint = "监听端口 + 是否允许局域网访问",
                value = (if (lan) "局域网可访问" else "仅本机访问") + " · 端口 " + port +
                    if (running && actualPort != port) " · 实际 " + actualPort else "",
                onClick = { networkOpen = true },
            )
            StRowGap()
            StRow(
                title = "后台保活",
                hint = "隐形保活、唤醒锁、电池优化",
                value = (if (floatingIntent) "保活已开" else "保活未开") + " · " +
                    (if (batteryOk) "电池已放行" else "电池未放行"),
                onClick = { onOpen(SettingsSub.KeepAlive) },
            )
            StRowGap()
            StRow(
                title = "每日日志",
                hint = "明细每天清空，统计永久保留",
                value = "今天 " + dayRequests + " 次",
                onClick = { onOpen(SettingsSub.DailyLog) },
            )
        }

        StSection(title = "策略与接入") {
            StRow(
                title = "选号策略",
                value = AccountStore.strategyLabel(strategyId) + " · 换号 " +
                    maxAttempts + " 个" +
                    if (sticky && strategyId == AccountStore.STRATEGY_STICKY_UNTIL_UNAVAILABLE)
                        " · 粘性开" else "",
                hint = "请求交给哪个账号、一次请求试几个号",
                onClick = { onOpen(SettingsSub.Strategy) },
            )
            StRowGap()
            StRow(
                title = "接入设置",
                hint = "接入地址、端口、API Key",
                value = "",
                onClick = { onOpen(SettingsSub.Access) },
            )
            StRowGap()
            StRow(
                title = "并发与容错",
                hint = "并发闸门、熔断器、冷却时长",
                value = "",
                onClick = { onOpen(SettingsSub.Resilience) },
            )

        }

        StSection(title = "外观") {
            StRow(
                title = "壁纸库",
                hint = "选择已导入的壁纸",
                value = if (WallpaperStore.current(context).isCustom) "自定义" else "默认",
                onClick = { onOpen(SettingsSub.WallpaperLib) },
            )
            StRowGap()
            StRow(
                title = "自定义壁纸",
                hint = "导入图片、GIF 或视频",
                onClick = { onOpen(SettingsSub.CustomWallpaper) },
            )
            StRowGap()
            StRow(
                title = "外观与配色",
                hint = "壁纸取色、表面和明暗遮罩",
                onClick = { onOpen(SettingsSub.WallpaperAppearance) },
            )
        }

        StNote("设置改动立即生效；端口与局域网开关需要重启网关。")
        Spacer(Modifier.height(StSpace.bottomInset))
    }

    StDialogHost(spec = dialog, onDismiss = { dialog = null })
    if (networkOpen) {
        StNetworkDialog(
            onDismiss = { networkOpen = false },
            onChanged = {
                networkOpen = false
                version++
            },
            onRestartNeeded = {
                dialog = StDialogSpec.confirm(
                    title = "需要重启网关",
                    message = "网络设置已改，重启后生效。现在重启？",
                    confirmText = "立即重启",
                ) {
                    GatewayService.restart(context)
                    stToast(context, "正在重启网关…")
                }
            },
        )
    }
}

private fun ignoringBatteryOptimizations(context: Context): Boolean = try {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    pm.isIgnoringBatteryOptimizations(context.packageName)
} catch (e: Exception) {
    false
}

private fun copyUrlToClipboard(context: Context, url: String) {
    runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("下载地址", url))
    }
    val msg = "没有可用浏览器，下载地址已复制"
    if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow(msg)) {
        com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(
            context, msg, android.widget.Toast.LENGTH_LONG)
    }
}
