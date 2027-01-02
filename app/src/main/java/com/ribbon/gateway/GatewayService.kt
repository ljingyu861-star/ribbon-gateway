package com.ribbon.gateway

import android.content.Context
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.server.GatewayRuntime
import com.ribbon.gateway.server.RequestRecord
import com.ribbon.gateway.core.TimeSource

/**
 * 网关门面：状态与统计只读转发 [GatewayRuntime]，启停走 GatewayServer，
 * 日志统一走 [RLog]。
 */
object GatewayService {

    /** 运行时状态。App 启动时由 [RibbonApp] 注入。 */
    lateinit var runtime: GatewayRuntime
        private set

    /** 网关实例引用（启停用）。 */
    private var gateway: com.ribbon.gateway.server.GatewayServer? = null

    /** 会话粘性存储引用（停止时 flush 用），App 启动时注入。 */
    private lateinit var stickyStore: com.ribbon.gateway.store.StickySessionStore

    /** 注入粘性存储引用。 */
    fun attachSticky(store: com.ribbon.gateway.store.StickySessionStore) {
        stickyStore = store
    }

    /** 状态变化监听器，UI 在 DisposableEffect 里 add/remove。 */
    val stateListeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    /** 最近一次 start 的应用上下文，供状态收口时停前台服务。 */
    @Volatile private var appCtx: Context? = null

    /** 通知所有监听器状态变了；网关已不在运行/启动中时同步收掉前台服务。 */
    fun notifyStateChanged() {
        stateListeners.forEach { runCatching { it() } }
        val ctx = appCtx ?: return
        val stopped = runCatching { !isRunning && !isStarting }.getOrDefault(false)
        if (stopped) GatewayFgsService.stop(ctx)
    }

    fun attach(runtime: GatewayRuntime, gateway: com.ribbon.gateway.server.GatewayServer) {
        this.runtime = runtime
        this.gateway = gateway
    }

    // ── 状态（只读转发） ────────────────────────────────────────────

    val isRunning: Boolean get() = runtime.isRunning
    val isStarting: Boolean get() = runtime.isStarting
    val isStopping: Boolean get() = runtime.isStopping
    val port: Int get() = runtime.port
    val startedAt: Long get() = runtime.startedAt
    val lastError: String get() = runtime.lastError

    val totalRequests: Int get() = runtime.totalRequests
    val successRequests: Int get() = runtime.successRequests
    val failedRequests: Int get() = runtime.failedRequests
    val totalTokens: Long get() = runtime.totalTokens
    val inTokens: Long get() = runtime.inTokens
    val outTokens: Long get() = runtime.outTokens
    val cachedTokens: Long get() = runtime.cachedTokens
    val todayTokens: Long get() = runtime.todayTokens
    val todayRequests: Int get() = runtime.todayRequests
    val accountHits: Map<String, Int> get() = runtime.accountHits

    val records: Collection<RequestRecord> get() = runtime.records
    val failedRecords: Collection<RequestRecord> get() = runtime.failedRecords
    /** 原始日志。直接读 RLog 内存，与文件同源。 */
    val logs: Collection<String>
        get() = com.ribbon.gateway.core.RLog.snapshot().map { it.text }

    /** 在途请求快照（含刚结束仍在停留期内的）。 */
    fun inFlightSnapshot(): List<com.ribbon.gateway.server.InFlight> =
        runtime.inFlightSnapshot()

    /** token 采样：最近 60 条记录的 totalTokens，供趋势图。 */
    val tokenSamples: List<Long>
        get() = runtime.records.take(60).map { it.totalTokens }.reversed()

    /** 缓存命中采样。 */
    val cachedSamples: List<Long>
        get() = runtime.records.take(60).map { it.cachedTokens }.reversed()

    // ── 动作 ────────────────────────────────────────────────────────

    fun start(context: Context, manual: Boolean = true) {
        val ctx = context.applicationContext
        if (manual) {
            com.ribbon.gateway.data.NetworkPrefs.setUserStopped(ctx, false)
        } else if (com.ribbon.gateway.data.NetworkPrefs.isUserStopped(ctx)) {
            return
        }
        appCtx = ctx
        gateway?.start()
        // 网关运行期间的前台服务保护，与悬浮保活开关无关
        GatewayFgsService.start(context)
        // 按偏好获取保活锁（端口/绑定地址也在 start 时读最新偏好）
        applyKeepAliveLocks(context)
        notifyStateChanged()
    }

    fun stop(context: Context) {
        com.ribbon.gateway.data.NetworkPrefs.setUserStopped(context, true)
        gateway?.stop()
        runtime.markStopped()
        GatewayFgsService.stop(context)
        // 设置页承诺「关网关时保活一起关」：开关开着就把隐形保活一并停掉并回写开关，
        // 否则通知还在、用户以为保活仍然生效。
        runCatching {
            if (com.ribbon.gateway.data.KeepAlivePrefs.getBool(
                    context, com.ribbon.gateway.data.KeepAlivePrefs.KEY_FLOATING)
            ) {
                FloatingService.stop(context)
                com.ribbon.gateway.data.KeepAlivePrefs.setBool(
                    context, com.ribbon.gateway.data.KeepAlivePrefs.KEY_FLOATING, false)
            }
        }.onFailure { RLog.w("KeepAlive", "停保活失败：" + (it.message ?: "")) }
        releaseKeepAliveLocks()
        // 停止时把节流中的统计、会话映射与账号池落盘。
        // 这些写盘（账号多时序列化+写文件）不能放在调用方线程上——stop 通常由 UI 主线程触发。
        val appCtx = context.applicationContext
        Thread({
            runCatching { com.ribbon.gateway.data.DailyLogStore.flush() }
            runCatching {
                if (::stickyStore.isInitialized) stickyStore.flush()
            }
            runCatching { com.ribbon.gateway.store.AccountStore.get(appCtx).save() }
        }, "gateway-stop-persist").apply { isDaemon = true }.start()
        notifyStateChanged()
    }

    /** 重启网关（先停再起）。端口/局域网开关变更靠这里生效。 */
    fun restart(context: Context) {
        stop(context)
        start(context)
    }

    // ── 保活锁（CPU 唤醒锁 / 熄屏 WiFi 锁） ──────────────────────────

    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    /** 按 KeepAlivePrefs 当前开关应用两把锁。启动与设置变更时调用。 */
    fun applyKeepAliveLocks(context: Context) {
        val ctx = context.applicationContext
        applyWakeLockSetting(ctx, com.ribbon.gateway.data.KeepAlivePrefs.getBool(
            ctx, com.ribbon.gateway.data.KeepAlivePrefs.KEY_WAKELOCK, false))
        applyWifiLockSetting(ctx, com.ribbon.gateway.data.KeepAlivePrefs.getBool(
            ctx, com.ribbon.gateway.data.KeepAlivePrefs.KEY_WIFI_LOCK, false))
    }

    /** 写偏好并按运行态获取/释放 PARTIAL_WAKE_LOCK；网关未运行只存偏好，start 时再获取。 */
    @Synchronized
    fun applyWakeLockSetting(context: Context, enabled: Boolean) {
        val ctx = context.applicationContext
        com.ribbon.gateway.data.KeepAlivePrefs.setBool(
            ctx, com.ribbon.gateway.data.KeepAlivePrefs.KEY_WAKELOCK, enabled)
        val active = isRunning || isStarting
        if (enabled && active) {
            if (wakeLock == null) {
                runCatching {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                    wakeLock = pm.newWakeLock(
                        android.os.PowerManager.PARTIAL_WAKE_LOCK, "ribbon:gateway-cpu"
                    ).apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }.onFailure { RLog.e("KeepAlive", "获取唤醒锁失败", it) }
            }
        } else {
            runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            wakeLock = null
        }
    }

    /** 写偏好并按运行态获取/释放高性能 WiFi 锁；网关未运行只存偏好，start 时再获取。 */
    @Synchronized
    fun applyWifiLockSetting(context: Context, enabled: Boolean) {
        val ctx = context.applicationContext
        com.ribbon.gateway.data.KeepAlivePrefs.setBool(
            ctx, com.ribbon.gateway.data.KeepAlivePrefs.KEY_WIFI_LOCK, enabled)
        val active = isRunning || isStarting
        if (enabled && active) {
            if (wifiLock == null) {
                runCatching {
                    val wm = ctx.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
                    wifiLock = wm.createWifiLock(
                        android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ribbon:gateway-wifi"
                    ).apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }.onFailure { RLog.e("KeepAlive", "获取 WiFi 锁失败", it) }
            }
        } else {
            runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
            wifiLock = null
        }
    }

    /** 网关停止时释放两把锁（偏好保留，下次启动按偏好重新获取）。 */
    @Synchronized
    fun releaseKeepAliveLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    /** 清空详情视图缓存（账号详情页切换账号时调用）。 */
    fun clearDetailViews() {
        // 当前无缓存，空实现
    }

    fun clearLogs() {
        com.ribbon.gateway.core.RLog.clearMemory()
        runtime.clearLogs()
    }

    /** 格式化一条日志（委托给 RLog，保证与写入格式一致）。 */
    fun formatLog(level: Char, tag: String, body: String): String {
        val lv = when (level) {
            'E' -> RLog.Level.E
            'W' -> RLog.Level.W
            else -> RLog.Level.I
        }
        return RLog.format(com.ribbon.gateway.core.TimeSource.millis(), lv, tag, body)
    }

    // ── 日志（全部走 RLog，不直接调 android.util.Log） ──────────

    fun log(msg: String) = RLog.i("Gate", msg)

    /** 记录网关请求日志。 */
    fun addLog(msg: String) {
        runtime.addLog(msg)
        RLog.i("Gate", msg)
    }

    /** 记录/清空最近一次启动错误；传空串即清空。 */
    fun recordError(msg: String) = runtime.recordError(msg)
    fun logT(tag: String, body: String) = RLog.i(tag, body)
    fun logW(tag: String, body: String) = RLog.w(tag, body)
    fun logE(tag: String, body: String) = RLog.e(tag, body)
    fun logError(tag: String, body: String, t: Throwable?) = RLog.e(tag, body, t)
}
