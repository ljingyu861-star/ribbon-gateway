package com.ribbon.gateway.ui.screen.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.ribbon.gateway.GatewayService
import com.ribbon.gateway.data.ApiKeyStore
import com.ribbon.gateway.data.LanAddress
import com.ribbon.gateway.data.NetworkPrefs
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.wbJellyClickable

@Composable
internal fun AccessPage(onBack: () -> Unit) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf<StDialogSpec?>(null) }
    val refresh = version

    val running = remember(refresh) { GatewayService.isRunning }
    val port = remember(refresh) {
        if (running) GatewayService.port else NetworkPrefs.port(context)
    }
    val allowLan = remember(refresh) { NetworkPrefs.allowLan(context) }
    val key = remember(refresh) { ApiKeyStore.get(context) }
    val noKey = remember(refresh) { ApiKeyStore.isNoKey(context) }
    val debugApi = remember(refresh) { NetworkPrefs.debugApi(context) }

    DisposableEffect(context) {
        val listener: () -> Unit = { version++ }
        GatewayService.stateListeners.add(listener)
        onDispose { GatewayService.stateListeners.remove(listener) }
    }

    StSubScaffold(
        title = "接入设置",
        onBack = onBack,
    ) {
        StSection(title = "接入地址") {
            StEndpointRow(
                title = "本机地址",
                hint = "只在这台手机上用，填这个",
                url = "http://127.0.0.1:" + port + "/v1",
                onCopy = { copyToClipboard(context, it) },
            )
            val lanIp = remember(refresh) { LanAddress.realIp() }
            if (lanIp.isNotEmpty()) {
                StRowGap()
                StEndpointRow(
                    title = "局域网地址",
                    hint = if (allowLan) "同网络的其他设备用这个"
                    else "局域网访问已关闭，需先在「局域网端口」里打开",
                    url = "http://" + lanIp + ":" + port + "/v1",
                    onCopy = { copyToClipboard(context, it) },
                )
            }
            StRowGap()
            StRow(
                title = "运行状态",
                hint = "网关当前是否在监听",
                value = if (running) "运行中，端口 " + port else "未启动",
            )
            StRowGap()
            StSwitchRow(
                title = "调试接口",
                hint = "开启后本机可访问 /v1/debug/* 查看网关内部状态并做运维操作；" +
                    "仍需要 API Key，且只接受本机回环地址，局域网一律 404",
                checked = debugApi,
                onCheckedChange = {
                    NetworkPrefs.setDebugApi(context, it)
                    version++
                },
            )
        }

        StSection(title = "API Key") {
            if (noKey) {
                StRow(
                    title = "鉴权",
                    hint = "网关当前不校验 Key，客户端里随便填或不填都能连",
                    value = "已关闭",
                )
            } else {
                StEndpointRow(
                    title = "API Key",
                    hint = "点击复制完整 Key",
                    url = key.ifEmpty { "未设置" },
                    monospace = true,
                    onCopy = {
                        if (key.isNotEmpty()) copyToClipboard(context, key)
                        else stToast(context, "当前没有可复制的 Key")
                    },
                )
            }
            StRowGap()
            StSwitchRow(
                title = "无 Key 调用",
                hint = "开启后任何携带方都能直接调用，不校验 Key",
                checked = noKey,
                onCheckedChange = { on ->
                    if (on) {
                        dialog = StDialogSpec.confirm(
                            title = "开启无 Key 调用",
                            message = if (allowLan) {
                                "已开启局域网访问：同网络内的任何设备都能直接调用网关，" +
                                    "不再校验 Key，用你的账号额度。确定开启？"
                            } else {
                                "开启后任何拿到地址的调用方都能直接使用网关，不再校验 Key。确定开启？"
                            },
                            confirmText = "开启",
                            danger = true,
                        ) {
                            ApiKeyStore.setNoKey(context, true)
                            GatewayService.log("已开启「无 Key 调用」")
                            version++
                            stToast(context, "已开启，不再校验 Key")
                        }
                    } else {
                        ApiKeyStore.setNoKey(context, false)
                        GatewayService.log("已关闭「无 Key 调用」")
                        version++
                        stToast(context, "已关闭，恢复校验 Key")
                    }
                },
            )
        }

        Spacer(Modifier.height(StSpace.sm))
        // 空 Key 时没有「旧 Key」可失效：按钮叫「生成 Key」，直接生成，不弹失效确认
        if (key.isEmpty()) {
            StButton(text = "生成 Key", onClick = {
                val k = ApiKeyStore.regenerate(context)
                GatewayService.log("已生成 API Key")
                version++
                dialog = StDialogSpec.alert("新 Key", k)
            })
        } else StButton(text = "重新生成 Key", onClick = {
            dialog = StDialogSpec.confirm(
                title = "重新生成 Key",
                message = "生成一个新的随机 Key，旧的立即失效。已配置旧 Key 的客户端需要重新填写。",
                confirmText = "生成",
                danger = true,
            ) {
                val k = ApiKeyStore.regenerate(context)
                GatewayService.log("已重新生成 API Key")
                version++
                dialog = StDialogSpec.alert("新 Key", k)
            }
        })
        StNote("同一台手机上其它 App 也能连回环端口，建议保留 Key。")
    }

    StDialogHost(
        spec = dialog,
        onDismiss = { dialog = null },
        onDismissIfCurrent = { current ->
            if (dialog === current) dialog = null
        },
    )
}

@Composable
internal fun StEndpointRow(
    title: String,
    hint: String,
    url: String,
    monospace: Boolean = false,
    onCopy: (String) -> Unit,
) {
    val shape = RoundedCornerShape(StSpace.cardRadius)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .wbJellyClickable { onCopy(url) }
            .padding(horizontal = StSpace.lg, vertical = StSpace.md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                modifier = Modifier.weight(1f),
                style = WbTheme.type.body,
                color = WbTheme.colors.textPrimary,
            )
            Text(
                text = "复制",
                style = WbTheme.type.caption,
                color = WbTheme.colors.textPrimary,
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (hint.isNotEmpty()) {
            Text(
                text = hint,
                modifier = Modifier.padding(top = StSpace.xxs),
                style = WbTheme.type.caption,
                color = WbTheme.colors.textTertiary,
            )
        }
        Spacer(Modifier.height(StSpace.xs))
        Text(
            text = url,
            style = WbTheme.type.label,
            color = WbTheme.colors.textSecondary,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
        )
    }
}

internal fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("AP无限聚合", text))
    stToast(context, "已复制")
}
