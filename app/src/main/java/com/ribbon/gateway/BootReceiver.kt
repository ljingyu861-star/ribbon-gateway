package com.ribbon.gateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ribbon.gateway.core.RLog

/**
 * 开机自启接收器：重启后按开关恢复网关、悬浮保活与闹钟。
 * KEY_BOOT_START 总闸（未手动停过网关时，开机恢复网关）；KEY_FLOATING 控隐形保活；
 * KEY_ALARM_TASK 控定时唤醒闹钟。手动关过网关(isUserStopped)时不会拉起网关。
 * BOOT_COMPLETED 在部分 ROM 需「自启动管理」放行；强行停止后收不到广播。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            // 部分 ROM 用这个代替 BOOT_COMPLETED
            "android.intent.action.QUICKBOOT_POWERON",
            -> handleBoot(context)
        }
    }

    private fun handleBoot(context: Context) {
        val app = context.applicationContext
        val prefs = com.ribbon.gateway.data.KeepAlivePrefs

        val allowBoot = prefs.getBool(app, prefs.KEY_BOOT_START, true)
        if (!allowBoot) {
            RLog.i("BootReceiver", "用户关闭了开机自启，跳过")
            return
        }
        // 各开关独立恢复：只开闹钟不开悬浮时，闹钟也要排上
        val wantFloating = prefs.getBool(app, prefs.KEY_FLOATING, false)
        val wantAlarm = prefs.getBool(app, prefs.KEY_ALARM_TASK, false)
        // 渠道级「唤醒续期」只在总闸（KEY_ALARM_TASK）开着时才有意义，不能单独拉起进程
        val wantWakeRenew = wantAlarm && runCatching { prefs.anyChannelWakeRenewOn(app) }.getOrDefault(false)
        if (!wantFloating && !wantAlarm && !wantWakeRenew &&
            com.ribbon.gateway.data.NetworkPrefs.isUserStopped(app)
        ) {
            RLog.i("BootReceiver", "保活与定时任务都未开启且用户手动停过网关，跳过")
            return
        }

        RLog.i("BootReceiver", "开机自启：按开关恢复网关/保活/闹钟")
        // 手动停止标记优先于开机恢复；原开机自启总闸仍保留
        val userStopped = com.ribbon.gateway.data.NetworkPrefs.isUserStopped(app)
        if (!userStopped) {
            runCatching { GatewayService.start(app, manual = false) }
                .onFailure { RLog.e("BootReceiver", "恢复网关失败", it) }
            if (wantFloating) {
                runCatching { FloatingService.start(app) }
                    .onFailure { RLog.e("BootReceiver", "恢复悬浮保活失败", it) }
            }
        }
        if (wantAlarm) {
            runCatching { ReviveAlarm.restoreIfEnabled(app) }
                .onFailure { RLog.e("BootReceiver", "恢复闹钟失败", it) }
        }
    }
}
