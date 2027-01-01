package com.ribbon.gateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.ribbon.gateway.core.RLog

/**
 * 隐形悬浮窗保活服务：1×1 像素、alpha=0、不可触摸的 overlay，
 * 让系统按「有可见窗口」提升进程优先级。需 SYSTEM_ALERT_WINDOW 权限
 * （国产 ROM 另有悬浮窗/自启动限制）；任一层缺失降级为纯前台服务。
 * overlay 仍可被无障碍与 dumpsys window 检测到，只保证肉眼与触摸不可感知。
 */
class FloatingService : Service() {

    companion object {
        private const val CHANNEL_ID = "ribbon_keepalive"
        private const val NOTIF_ID = 0x5247424E  // "RGBN"

        private const val ACTION_START = "com.ribbon.gateway.action.KEEPALIVE_START"
        private const val ACTION_STOP = "com.ribbon.gateway.action.KEEPALIVE_STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        /** 悬浮窗是否真的加上了（权限不足时为 false）。 */
        @Volatile
        var overlayAttached: Boolean = false
            private set

        /** 启动保活。 */
        fun start(ctx: Context) {
            val intent = Intent(ctx, FloatingService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            }.onFailure { RLog.e("KeepAlive", "启动失败", it) }
        }

        /** 停止保活。 */
        fun stop(ctx: Context) {
            val intent = Intent(ctx, FloatingService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { ctx.startService(intent) }
                .onFailure { RLog.e("KeepAlive", "停止失败", it) }
        }

        /** 是否有悬浮窗权限。 */
        fun canDrawOverlay(ctx: Context): Boolean = runCatching {
            android.provider.Settings.canDrawOverlays(ctx)
        }.getOrDefault(false)
    }

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                detachOverlay()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                isRunning = false
                return START_NOT_STICKY
            }
            else -> {
                createChannel()
                startForeground(NOTIF_ID, buildNotification())
                attachOverlay()
                isRunning = true
                // 保活承诺「隐形保活与网关联动」：STICKY 重建后通知在、网关端口却关着，
                // 这里把网关一起拉回来。用户手动关过网关（isUserStopped）时不拉。
                if (!GatewayService.isRunning && !GatewayService.isStarting &&
                    !com.ribbon.gateway.data.NetworkPrefs.isUserStopped(this)
                ) {
                    runCatching { GatewayService.start(this, manual = false) }
                        .onFailure { RLog.e("KeepAlive", "保活重建时拉起网关失败", it) }
                }
                RLog.i("KeepAlive", "保活已启动（悬浮窗=${overlayAttached}）")
            }
        }
        // 被杀后重建时也回到前台，这才是保活的意义
        return START_STICKY
    }

    override fun onDestroy() {
        detachOverlay()
        isRunning = false
        RLog.i("KeepAlive", "保活已停止")
        super.onDestroy()
    }

    // ── 隐形悬浮窗 ──────────────────────────────────────────────────

    /**
     * 挂上 1×1 透明悬浮窗。
     *
     * 失败不抛异常 —— 没有权限时降级为纯前台服务，网关照常运行，
     * 只是抗清理能力弱一档。保活失败不该让 App 崩。
     */
    private fun attachOverlay() {
        if (overlayView != null) return
        if (!canDrawOverlay(this)) {
            RLog.w("KeepAlive", "无悬浮窗权限，降级为纯前台服务")
            overlayAttached = false
            return
        }
        runCatching {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager = wm

            // 1×1 透明视图。不加载任何资源，避免额外内存
            val view = FrameLayout(this).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                // 不接收任何触摸事件
                isClickable = false
                isFocusable = false
            }

            val type = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                1,  // 宽 1px
                1,  // 高 1px
                type,
                // 不抢焦点、不拦触摸、不占屏幕空间
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                // 正常坐标 + 完全透明：
                // 用 alpha 而非负坐标 —— 负坐标在部分 ROM 上会被钳到 0，
                // 1×1 就落在左上角（几乎不可见但不是真不可见）。
                // alpha 是 WindowManager 层面的不透明度，0f 意味着完全不绘制，
                // 不依赖坐标、不会被钳、所有 ROM 行为一致。
                x = 0
                y = 0
                alpha = 0f
                // 不干预屏幕亮度（-1 = BRIGHTNESS_OVERRIDE_NONE）。
                // 写 0f 的语义是「最暗」，个别 ROM 可能当成「设屏幕亮度为 0」。
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }

            wm.addView(view, params)
            overlayView = view
            overlayAttached = true
            RLog.i("KeepAlive", "隐形悬浮窗已挂上 · 1×1 透明")
        }.onFailure { e ->
            overlayAttached = false
            RLog.e("KeepAlive", "挂悬浮窗失败，降级为纯前台服务", e)
        }
    }

    /** 摘掉悬浮窗。 */
    private fun detachOverlay() {
        val view = overlayView ?: return
        runCatching { windowManager?.removeView(view) }
            .onFailure { RLog.w("KeepAlive", "移除悬浮窗失败：${it.message}") }
        overlayView = null
        overlayAttached = false
    }

    // ── 通知 ────────────────────────────────────────────────────────

    private fun createChannel() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "后台保活",
                // MIN：不出现在锁屏、不弹横幅、不发声、不亮灯
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
        )
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, com.ribbon.gateway.ui.MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("Ribbon 网关")
            // 固定文案，不暴露端口和请求数 —— 通知可能在锁屏可见
            .setContentText("后台运行中")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(pi)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }
}
