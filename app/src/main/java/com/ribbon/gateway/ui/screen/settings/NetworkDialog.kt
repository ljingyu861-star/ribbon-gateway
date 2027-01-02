package com.ribbon.gateway.ui.screen.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import com.ribbon.gateway.GatewayService
import com.ribbon.gateway.data.NetworkPrefs
import com.ribbon.gateway.ui.core.WbTheme

@Composable
internal fun StNetworkDialog(
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
    onRestartNeeded: () -> Unit = {},
) {
    val context = LocalContext.current
    val oldPort = remember { NetworkPrefs.port(context) }
    val oldLan = remember { NetworkPrefs.allowLan(context) }
    var portText by remember { mutableStateOf(oldPort.toString()) }
    var lan by remember { mutableStateOf(oldLan) }

    val parsedPort = portText.trim().toIntOrNull()
    val portOk = parsedPort != null &&
        parsedPort >= NetworkPrefs.PORT_MIN && parsedPort <= NetworkPrefs.PORT_MAX
    val running = remember { GatewayService.isRunning }

    StDialogFrame(onDismiss = onDismiss, title = "局域网与端口") {
        StDialogMessage("端口被占用时启动会失败并提示；换一个端口再启动。")
        Spacer(Modifier.height(StSpace.md))
        Text(
            text = "监听端口",
            style = WbTheme.type.label,
            color = WbTheme.colors.textSecondary,
        )
        Spacer(Modifier.height(StSpace.xs))
        StTextField(
            value = portText,
            onValueChange = { v -> portText = v.filter { it.isDigit() }.take(5) },
            hint = NetworkPrefs.PORT_MIN.toString() + " - " + NetworkPrefs.PORT_MAX,
            numeric = true,
            autoFocus = true,
        )
        Text(
            text = "端口需为 " + NetworkPrefs.PORT_MIN + " - " + NetworkPrefs.PORT_MAX + " 之间的数字",
            modifier = Modifier.padding(top = StSpace.xs),
            style = WbTheme.type.caption,
            color = if (portOk) WbTheme.colors.textTertiary else WbTheme.colors.warn,
        )

        Spacer(Modifier.height(StSpace.md))
        StSwitchRow(
            title = "允许局域网访问",
            hint = "关闭时只绑 127.0.0.1",
            checked = lan,
            onCheckedChange = { lan = it },
        )
        if (lan) {
            // Key 为空在网关侧等同于不校验（历史安装可能停留在这个状态），一并按无保护提示
            val noKey = remember(context) {
                val store = com.ribbon.gateway.data.ApiKeyStore
                store.isNoKey(context) || store.get(context).isEmpty()
            }
            StNote(
                if (noKey) {
                    "当前未启用 Key 校验：同一 WiFi 下的任何设备都能直接调用网关，用你的账号额度"
                } else {
                    "同一 WiFi 下的其他设备将能访问网关，仍需 API Key"
                },
                StTone.WARN,
            )
        }

        Spacer(Modifier.height(StSpace.md))
        Text(
            text = if (running) {
                "当前生效：" + NetworkPrefs.displayHost(context) + "/v1\n如有改动需重启"
            } else {
                "网关未运行，下次启动时生效"
            },
            style = WbTheme.type.caption,
            color = WbTheme.colors.textTertiary,
            fontFamily = FontFamily.Monospace,
        )

        StDialogButtons(
            primaryText = "保存",
            enabled = portOk,
            onPrimary = {
                val p = parsedPort ?: return@StDialogButtons
                // 开局域网前确保持有 Key（除非用户显式开启「无 Key 调用」），
                // 否则"仍需 API Key"的提示与实际放行策略不一致
                if (lan) com.ribbon.gateway.data.ApiKeyStore.getOrCreate(context)
                NetworkPrefs.setPort(context, p)
                NetworkPrefs.setAllowLan(context, lan)
                val changed = p != oldPort || lan != oldLan
                onChanged()
                if (changed && running) onRestartNeeded()
            },
            onDiscard = onDismiss,
        )
    }

}
