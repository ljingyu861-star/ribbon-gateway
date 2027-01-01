package com.ribbon.gateway

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.data.AutoTaskPrefs
import com.ribbon.gateway.data.KeepAlivePrefs
import com.ribbon.gateway.store.AccountStore

/**
 * 保活闹钟 + 后台任务执行器：定时唤醒进程，按开关跑后台续期，顺带拉起网关。
 * 用 setExactAndAllowWhileIdle（穿透 Doze 且精确）；Android 12+ 未授「闹钟和提醒」
 * 权限时降级 setAndAllowWhileIdle。
 */
object ReviveAlarm {

    private const val REQUEST_CODE = 0x52495645  // "RIVE"
    private const val ACTION_REVIVE = "com.ribbon.gateway.action.REVIVE"

    /** 单轮任务最长运行时间；到点中断工作线程。 */
    private const val MAX_RUN_MS = 10 * 60 * 1000L

    /** 上一轮是否仍在执行。 */
    private val running = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 开启/关闭「定时唤醒后台续期」。
     * KEY_ALARM_TASK 是总闸：关了就直接取消闹钟，不看渠道级 wake_renew；
     * 渠道开关只在总闸开着时决定哪些渠道续期。
     *
     * @return 是否真的生效（权限不足时返回 false）
     */
    fun applySetting(ctx: Context, enabled: Boolean): Boolean {
        if (enabled) return ensureScheduled(ctx)
        return cancel(ctx)
    }

    /**
     * 按需排闹钟：总闸开且任一渠道唤醒续期开着才排，否则取消。
     * 间隔读 AutoTaskPrefs.intervalMinutes。已排过会重排（覆盖旧闹钟）。
     */
    fun ensureScheduled(ctx: Context): Boolean {
        if (!needAnything(ctx)) {
            cancel(ctx)
            RLog.i("ReviveAlarm", "后台续期总闸关闭或没有渠道需要唤醒续期，闹钟已取消")
            return true
        }
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (am == null) {
            RLog.w("ReviveAlarm", "取不到 AlarmManager")
            return false
        }
        val pi = pendingIntent(ctx)
        val intervalMs = runCatching { AutoTaskPrefs.intervalMinutes(ctx) }
            .getOrDefault(AutoTaskPrefs.INTERVAL_DEFAULT_MIN) * 60_000L
        val triggerAt = System.currentTimeMillis() + intervalMs

        return runCatching {
            if (canScheduleExact(am)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                // 没精确闹钟权限：降级。不精确但至少能穿透 Doze
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            AutoTaskPrefs.setNextWakeAt(ctx, triggerAt)
            RLog.i("ReviveAlarm", "保活闹钟已排：${intervalMs / 60000} 分钟后")
            true
        }.getOrElse { e ->
            RLog.e("ReviveAlarm", "排闹钟失败", e)
            false
        }
    }

    /** 启动/开机恢复：总闸开着才重排（是否真排由 ensureScheduled 再按渠道开关判）。 */
    fun restoreIfEnabled(ctx: Context) {
        val alarmOn = KeepAlivePrefs.getBool(ctx, KeepAlivePrefs.KEY_ALARM_TASK, false)
        // 总闸关着也 cancel 一次：上次关闭时若 AlarmManager 不可用，残留的闹钟在这里兜底清掉
        if (alarmOn) ensureScheduled(ctx) else cancel(ctx)
    }

    /** 取消保活闹钟。 */
    fun cancel(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        // nextWakeAt 只是界面提示用的记录，不是闹钟真相；取消失败也要清掉，
        // 否则 isScheduled() 会一直报 true（关闭开关后界面仍显示「已排程」）。
        if (am == null) { AutoTaskPrefs.clearNextWakeAt(ctx); return false }
        return runCatching {
            am.cancel(pendingIntent(ctx))
            AutoTaskPrefs.clearNextWakeAt(ctx)
            RLog.i("ReviveAlarm", "保活闹钟已取消")
            true
        }.getOrElse {
            AutoTaskPrefs.clearNextWakeAt(ctx)
            false
        }
    }

    /** 是否已排上（无法直接查，只能靠 SharedPreferences 记录）。 */
    fun isScheduled(ctx: Context): Boolean =
        AutoTaskPrefs.nextWakeAt(ctx) > System.currentTimeMillis()

    /** 总闸 KEY_ALARM_TASK && 任一渠道 wake_renew 开着；任一读失败按「不需要」处理，不误排闹钟。 */
    private fun needAnything(ctx: Context): Boolean = runCatching {
        KeepAlivePrefs.getBool(ctx, KeepAlivePrefs.KEY_ALARM_TASK, false) &&
            KeepAlivePrefs.anyChannelWakeRenewOn(ctx)
    }.getOrDefault(false)

    private fun pendingIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, ReviveReceiver::class.java).apply {
            action = ACTION_REVIVE
        }
        return PendingIntent.getBroadcast(
            ctx,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * 是否有精确闹钟权限。
     *
     * Android 12 (S) 起需要 `SCHEDULE_EXACT_ALARM`，用户可在设置里撤销。
     */
    /** 系统是否允许本应用排精确闹钟；界面据此如实提示。 */
    fun hasExactAlarmPermission(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return canScheduleExact(am)
    }

    private fun canScheduleExact(am: AlarmManager): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else {
            true
        }

    /**
     * 闹钟触发：拉起网关，然后在工作线程里按开关跑续期。
     * [pending] 是 goAsync 的凭据，任务收口时 finish。
     */
    fun onAlarmFired(ctx: Context, pending: android.content.BroadcastReceiver.PendingResult? = null) {
        val app = ctx.applicationContext
        runCatching { AutoTaskPrefs.markTick(app) }
        RLog.i("ReviveAlarm", "闹钟触发")

        // 只做后台续期。自动签到已按用户要求整条删除，签到只保留手动触发。
        // 与 needAnything 同一口径：总闸关了就算渠道开关还亮着，也不跑
        val needWakeRenew = needAnything(app)
        if (!needWakeRenew) {
            // 总闸关或渠道全关：停链，不再重排
            cancel(app)
            runCatching { pending?.finish() }
            return
        }
        // 先排下一次：工作线程执行期间进程被杀，闹钟链也不断
        runCatching { ensureScheduled(app) }

        // 先占 running，再拉起网关：start 失败/抛异常时本轮直接收口，
        // 不会出现「网关拉了、running 没占上、下一轮又并发跑一遍」
        if (!running.compareAndSet(false, true)) {
            RLog.w("ReviveAlarm", "上一轮仍在执行，本轮跳过")
            ensureScheduled(app)
            runCatching { pending?.finish() }
            return
        }

        // 拉起网关。lateinit 未注入时直接读会抛，闹钟可能在 App.onCreate 之前就响
        val gatewayRunning = runCatching {
            GatewayService.runtime.isRunning || GatewayService.runtime.isStarting
        }.getOrDefault(false)
        if (!gatewayRunning) {
            runCatching { GatewayService.start(app, manual = false) }
                .onFailure { RLog.e("ReviveAlarm", "拉活失败", it) }
        }

        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                runCatching { pending?.finish() }
            }
        }

        // goAsync 的广播窗口约 10 秒：到点先 finish，工作线程继续跑
        val watchdog = android.os.Handler(android.os.Looper.getMainLooper())
        watchdog.postDelayed({ finishOnce() }, 9_000L)

        val cpuLock = runCatching {
            (app.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ribbon:revive")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(MAX_RUN_MS + 60_000L)
                }
        }.onFailure {
            RLog.w("ReviveAlarm", "获取唤醒锁失败: ${it.message}")
        }.getOrNull()

        val worker = Thread {
            try {
                if (needWakeRenew) {
                    runCatching { AccountStore.get(app).renewWakeDueBlocking() }
                        .onFailure { RLog.e("ReviveAlarm", "后台续期失败", it) }
                }
            } finally {
                watchdog.removeCallbacksAndMessages(null)
                runCatching { cpuLock?.takeIf { it.isHeld }?.release() }
                // 本轮可能续期换了票/写了统计：立即落盘，进程随后被杀也不丢
                runCatching { AccountStore.get(app).save() }
                runCatching { com.ribbon.gateway.data.DailyLogStore.flush() }
                runCatching { com.ribbon.gateway.data.StickySession.flush() }
                finishOnce()
                running.set(false)
                // 重排下一次；开关全关时 ensureScheduled 内部会停链
                ensureScheduled(app)
            }
        }.apply { isDaemon = true; name = "ribbon-revive" }

        // 超长兜底：到点只 interrupt 提示收口；running 由 worker 的 finally 唯一释放，
        // 网络 IO 不吃 interrupt 时 worker 仍在跑，下一轮见 running=true 直接跳过，不双轮并发
        watchdog.postDelayed({
            if (running.get()) {
                worker.interrupt()
                RLog.w("ReviveAlarm", "本轮执行超时，已发中断提示，等其自然收口")
            }
        }, MAX_RUN_MS)

        try {
            worker.start()
        } catch (t: Throwable) {
            watchdog.removeCallbacksAndMessages(null)
            runCatching { cpuLock?.takeIf { it.isHeld }?.release() }
            finishOnce()
            running.set(false)
            ensureScheduled(app)
            RLog.e("ReviveAlarm", "工作线程启动失败", t)
        }
    }
}

/**
 * 闹钟接收器。
 *
 * 单独一个类而不是塞进 [ReviveAlarm]：BroadcastReceiver 必须注册在
 * AndroidManifest 里，用独立的类名更清晰。
 */
class ReviveReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.ribbon.gateway.action.REVIVE") return
        val pending = runCatching { goAsync() }.getOrNull()
        ReviveAlarm.onAlarmFired(context.applicationContext, pending)
    }
}
