package com.ribbon.gateway.data

import android.content.Context
import android.content.SharedPreferences
import com.ribbon.gateway.core.TimeSource

/**
 * 路由与容错策略偏好。
 *
 * getter 是无参属性（内部读缓存的 SharedPreferences），setter 带 Context。
 * 这样 UI 的 `StrategyPrefs.maxGlobal` 不用每次传 ctx。
 */
object StrategyPrefs {
    private const val FILE = "strategy_prefs"
    private const val K_STRATEGY = "strategy_id"
    private const val K_STICKY = "sticky_enabled"
    private const val K_MODEL_COOLDOWN_S = "model_cooldown_s"
    private const val K_MODEL_COOLDOWN_CAP_S = "model_cooldown_cap_s"
    private const val K_ACCOUNT_COOLDOWN_CAP_S = "account_cooldown_cap_s"
    private const val K_RATE_LIMIT_COOLDOWN_S = "rate_limit_cooldown_s"
    private const val K_BREAKER_THRESHOLD = "breaker_threshold"
    private const val K_BREAKER_OPEN_S = "breaker_open_s"
    private const val K_BREAKER_HALF_OPEN = "breaker_half_open"
    private const val K_MAX_PER_ACCOUNT = "max_per_account"
    private const val K_MIN_INTERVAL_MS = "min_interval_ms"
    private const val K_MAX_GLOBAL = "max_global"
    private const val K_QUEUE_TIMEOUT_S = "queue_timeout_s"
    private const val K_QUEUE_RESERVE_S = "queue_reserve_s"
    private const val K_MAX_ATTEMPTS = "max_attempts"
    private const val K_REQUEST_TIMEOUT_S = "request_timeout_s"
    private const val K_STREAM_IDLE_S = "stream_idle_s"
    private const val K_RETRY_WAIT_S = "retry_wait_s"
    private const val K_ATTEMPT_FIRST_FRAME_S = "attempt_first_frame_s"
    private const val K_HEDGE_DELAY_MS = "hedge_delay_ms"
    private const val K_BATCH_GAP_DEFAULT_MS = "batch_gap_default_ms"

    @Volatile private var cached: SharedPreferences? = null

    fun attach(ctx: Context) {
        cached = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    private fun sp(ctx: Context?): SharedPreferences? =
        cached ?: ctx?.applicationContext?.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ── 读（无参属性） ──────────────────────────────────────────────

    val strategyId: String get() = sp(null)?.getString(K_STRATEGY, "failover") ?: "failover"
    val stickyEnabled: Boolean get() = sp(null)?.getBoolean(K_STICKY, true) ?: true
    val modelCooldownMs: Long get() = (sp(null)?.getLong(K_MODEL_COOLDOWN_S, 600L) ?: 600L) * 1000
    val modelCooldownCapMs: Long get() = (sp(null)?.getLong(K_MODEL_COOLDOWN_CAP_S, 7200L) ?: 7200L) * 1000
    val accountCooldownCapMs: Long get() = (sp(null)?.getLong(K_ACCOUNT_COOLDOWN_CAP_S, 7200L) ?: 7200L) * 1000
    val rateLimitCooldownMs: Long get() = (sp(null)?.getLong(K_RATE_LIMIT_COOLDOWN_S, 360L) ?: 360L) * 1000
    val breakerFailureThreshold: Int get() = sp(null)?.getInt(K_BREAKER_THRESHOLD, 3) ?: 3
    val breakerOpenMs: Long get() = (sp(null)?.getLong(K_BREAKER_OPEN_S, 360L) ?: 360L) * 1000
    val breakerHalfOpenSuccess: Int get() = sp(null)?.getInt(K_BREAKER_HALF_OPEN, 2) ?: 2
    val maxPerAccount: Int get() = sp(null)?.getInt(K_MAX_PER_ACCOUNT, 0) ?: 0
    val minRequestIntervalMs: Long get() = sp(null)?.getLong(K_MIN_INTERVAL_MS, 0L) ?: 0L
    val maxGlobal: Int get() = sp(null)?.getInt(K_MAX_GLOBAL, 0) ?: 0
    val queueTimeoutMs: Long get() = (sp(null)?.getLong(K_QUEUE_TIMEOUT_S, 60L) ?: 60L) * 1000
    val queueReserveMs: Long get() = (sp(null)?.getLong(K_QUEUE_RESERVE_S, 5L) ?: 5L) * 1000

    /**
     * 单请求最多换几个号（故障转移重试次数）。
     *
     * **与 [breakerFailureThreshold] 是两回事**：
     * - 这个管「一次请求内换几个号重试」
     * - breakerFailureThreshold 管「连续失败几次触发熔断」
     * 旧实现把两者混成一个，导致改一个另一个跟着变。
     */
    val maxAttempts: Int get() = sp(null)?.getInt(K_MAX_ATTEMPTS, 3) ?: 3

    /** 单次上游请求的超时（毫秒）。与 [queueTimeoutMs]（排队超时）独立。 */
    val requestTimeoutMs: Long get() = (sp(null)?.getLong(K_REQUEST_TIMEOUT_S, 120L) ?: 120L) * 1000

    /**
     * 上游静默超时（毫秒）：连续这么久没有任何字节就判死。
     *
     * 与 [requestTimeoutMs] 解耦，且**不会被 0 关掉**——总时限设成不限时的时候，
     * 上游接受连接后不回数据会永久占住 worker，客户端什么都收不到。
     */
    val streamIdleTimeoutMs: Long
        get() = (sp(null)?.getLong(K_STREAM_IDLE_S, 120L) ?: 120L)
            .coerceAtLeast(10L) * 1000

    /**
     * 单次尝试的上游首帧上限（毫秒）：这一次尝试里上游最多多久必须回响应头/首帧。
     *
     * 与 [requestTimeoutMs]（整个请求的总时限）解耦：总时限是「所有尝试加起来」的预算，
     * 这个是「单个号」的预算。原来单次尝试直接吃满整段剩余总时限，一个静默的号就能把
     * 故障转移的预算全部耗光，客户端等满总时限也换不到号。设成 0 表示沿用总时限
     * （老行为），不建议。
     */
    val attemptFirstFrameMs: Long
        get() = (sp(null)?.getLong(K_ATTEMPT_FIRST_FRAME_S, 25L) ?: 25L)
            .coerceAtLeast(1L) * 1000

    /**
     * 单请求的「空等」预算（毫秒）：排队等槽位、等冷却到期、等串行锁的累计上限。
     *
     * 没有立即可用的号时，宁可立刻 503 告诉客户端最近何时可用，也不要把整个
     * 总时限睡完——那会让一个本该秒回的请求占住 worker 120 秒。
     */
    val retryWaitBudgetMs: Long
        get() = (sp(null)?.getLong(K_RETRY_WAIT_S, 5L) ?: 5L).coerceAtLeast(0L) * 1000

    /**
     * 对冲请求的触发延迟（毫秒）：主路发出后首帧这么久还没回，就并发再发一个号。
     *
     * 默认 5000ms（与 [com.ribbon.gateway.server.HedgePolicy.DEFAULT_DELAY_MS] 一致）。
     * 0 = 关闭对冲，退回单路串行故障转移。实际生效值还会被
     * [com.ribbon.gateway.server.HedgePolicy.effectiveDelayMs] 按单次首帧上限收窄——
     * 触发太晚的话对冲路还没发出去主路就被判死了。
     */
    val hedgeDelayMs: Long get() = sp(null)?.getLong(K_HEDGE_DELAY_MS, 5_000L) ?: 5_000L

    // ── 批量任务节流（按渠道的最小请求间隔） ──────────────────────────

    /** 批量任务（签到 / 额度）同渠道相邻两次请求的默认最小间隔。 */
    const val BATCH_GAP_DEFAULT_MS = 300L

    /** 小浣熊上游限流严：批量任务默认放到 1500ms 一次。 */
    const val BATCH_GAP_RACCOON_MS = 1500L

    /** 间隔上限，防止误配把整批拖死。 */
    const val BATCH_GAP_MAX_MS = 60_000L

    private fun batchGapKey(provider: String) = "batch_gap_ms/$provider"

    private fun builtinBatchGapMs(provider: String): Long =
        if (provider == "raccoon") BATCH_GAP_RACCOON_MS else BATCH_GAP_DEFAULT_MS

    /**
     * 该渠道批量任务的最小请求间隔（毫秒）。
     * 优先级：单渠道覆盖 > 全局默认覆盖 > 内置默认（raccoon 1500ms，其它 300ms）。
     */
    fun batchGapMs(provider: String): Long {
        val prefs = sp(null) ?: return builtinBatchGapMs(provider)
        val fallback = prefs.getLong(K_BATCH_GAP_DEFAULT_MS, builtinBatchGapMs(provider))
        return prefs.getLong(batchGapKey(provider), fallback).coerceIn(0L, BATCH_GAP_MAX_MS)
    }

    /** 设置单渠道的批量最小间隔；0 = 不额外等待。 */
    fun setBatchGapMs(ctx: Context, provider: String, ms: Long) {
        sp(ctx)?.edit()?.putLong(batchGapKey(provider), ms.coerceIn(0L, BATCH_GAP_MAX_MS))?.apply()
    }

    /** 设置所有渠道（未单独覆盖的）的批量最小间隔。 */
    fun setBatchGapDefaultMs(ctx: Context, ms: Long) {
        sp(ctx)?.edit()?.putLong(K_BATCH_GAP_DEFAULT_MS, ms.coerceIn(0L, BATCH_GAP_MAX_MS))?.apply()
    }

    /** 清掉单渠道覆盖，回到默认。 */
    fun clearBatchGapMs(ctx: Context, provider: String) {
        sp(ctx)?.edit()?.remove(batchGapKey(provider))?.apply()
    }

    // ── 写（带 ctx） ────────────────────────────────────────────────

    fun setStrategy(ctx: Context, id: String) {
        sp(ctx)?.edit()?.putString(K_STRATEGY, id)?.apply()
    }

    fun setStickyEnabled(ctx: Context, on: Boolean) {
        sp(ctx)?.edit()?.putBoolean(K_STICKY, on)?.apply()
    }

    fun setModelCooldownSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_MODEL_COOLDOWN_S, seconds)?.apply()
    }

    fun setModelCooldownCapSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_MODEL_COOLDOWN_CAP_S, seconds)?.apply()
    }

    fun setAccountCooldownCapSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_ACCOUNT_COOLDOWN_CAP_S, seconds)?.apply()
    }

    fun setRateLimitCooldownSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_RATE_LIMIT_COOLDOWN_S, seconds)?.apply()
    }

    fun setBreakerThreshold(ctx: Context, v: Int) {
        sp(ctx)?.edit()?.putInt(K_BREAKER_THRESHOLD, v)?.apply()
    }

    fun setBreakerOpenSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_BREAKER_OPEN_S, seconds)?.apply()
    }

    fun setBreakerHalfOpen(ctx: Context, v: Int) {
        sp(ctx)?.edit()?.putInt(K_BREAKER_HALF_OPEN, v)?.apply()
    }

    fun setMaxPerAccount(ctx: Context, v: Int) {
        sp(ctx)?.edit()?.putInt(K_MAX_PER_ACCOUNT, v)?.apply()
    }

    fun setMinRequestIntervalMs(ctx: Context, v: Long) {
        sp(ctx)?.edit()?.putLong(K_MIN_INTERVAL_MS, v)?.apply()
    }

    fun setMaxGlobal(ctx: Context, v: Int) {
        sp(ctx)?.edit()?.putInt(K_MAX_GLOBAL, v)?.apply()
    }

    fun setQueueTimeoutSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_QUEUE_TIMEOUT_S, seconds)?.apply()
    }

    fun setQueueReserveSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_QUEUE_RESERVE_S, seconds)?.apply()
    }

    fun setMaxAttempts(ctx: Context, v: Int) {
        sp(ctx)?.edit()?.putInt(K_MAX_ATTEMPTS, v)?.apply()
    }

    fun setRequestTimeoutSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_REQUEST_TIMEOUT_S, seconds)?.apply()
    }

    /** 设置对冲触发延迟（毫秒）；0 = 关闭对冲。 */
    fun setHedgeDelayMs(ctx: Context, ms: Long) {
        sp(ctx)?.edit()?.putLong(K_HEDGE_DELAY_MS, ms.coerceAtLeast(0L))?.apply()
    }
}

/**
 * 每日日志清理偏好。
 */
object DailyLogPrefs {
    private const val FILE = "daily_log"
    private const val KEY_AUTO_CLEAN = "auto_clean"
    private const val KEY_CLEAN_HOUR = "clean_hour"
    private const val KEY_LAST_CLEAN_DAY = "last_clean_day"
    const val HOUR_DEFAULT = 0

    @Volatile private var cached: SharedPreferences? = null

    fun attach(ctx: Context) {
        cached = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    private fun sp(ctx: Context?): SharedPreferences? =
        cached ?: ctx?.applicationContext?.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun autoCleanOn(ctx: Context? = null): Boolean =
        sp(ctx)?.getBoolean(KEY_AUTO_CLEAN, true) ?: true

    fun cleanHour(ctx: Context? = null): Int =
        sp(ctx)?.getInt(KEY_CLEAN_HOUR, HOUR_DEFAULT) ?: HOUR_DEFAULT

    fun cleanHourLabel(ctx: Context? = null): String =
        String.format(java.util.Locale.US, "%02d:00", cleanHour(ctx))

    fun lastCleanDay(ctx: Context? = null): String =
        sp(ctx)?.getString(KEY_LAST_CLEAN_DAY, "") ?: ""

    fun setAutoClean(ctx: Context, on: Boolean) {
        sp(ctx)?.edit()?.putBoolean(KEY_AUTO_CLEAN, on)?.apply()
    }

    fun setCleanHour(ctx: Context, hour: Int) {
        sp(ctx)?.edit()?.putInt(KEY_CLEAN_HOUR, hour.coerceIn(0, 23))?.apply()
    }

    fun setLastCleanDay(ctx: Context, day: String) {
        sp(ctx)?.edit()?.putString(KEY_LAST_CLEAN_DAY, day)?.apply()
    }
}

/**
 * 保活偏好。
 */
object KeepAlivePrefs {
    private const val FILE = "keepalive"
    const val KEY_FLOATING = "floating_enabled"
    const val KEY_WAKELOCK = "wakelock_enabled"
    const val KEY_WIFI_LOCK = "wifi_lock_enabled"
    const val KEY_ALARM_TASK = "alarm_task_enabled"
    const val KEY_BOOT_START = "boot_start_enabled"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun getBool(ctx: Context, key: String, def: Boolean = false): Boolean =
        sp(ctx).getBoolean(key, def)

    fun setBool(ctx: Context, key: String, value: Boolean) {
        sp(ctx).edit().putBoolean(key, value).apply()
    }

    // ── 按渠道的保活开关（各渠道续期成本不同，独立开关） ──────────────

    private fun channelKey(channelId: String, kind: String) = "ch/$channelId/$kind"

    /** 该渠道是否开启了「续期保活」。 */
    fun isChannelReviveOn(ctx: Context, channelId: String): Boolean =
        getBool(ctx, channelKey(channelId, "revive"), true)

    fun setChannelRevive(ctx: Context, channelId: String, on: Boolean) {
        setBool(ctx, channelKey(channelId, "revive"), on)
    }

    /** 该渠道是否开启「唤醒时续期」（打开 App / 亮屏时补一次；revive 是闹钟定时续）。 */
    fun channelWakeRenewOn(ctx: Context, channelId: String): Boolean =
        getBool(ctx, channelKey(channelId, "wake_renew"), true)

    fun setChannelWakeRenew(ctx: Context, channelId: String, on: Boolean) {
        setBool(ctx, channelKey(channelId, "wake_renew"), on)
    }

    /** 是否有任何渠道开着唤醒续期（避免每次唤醒都遍历全部 prefs）。 */
    /** 是否有渠道开着唤醒续期：默认开，只有显式关掉的才算关。 */
    fun anyChannelWakeRenewOn(ctx: Context): Boolean {
        val all = sp(ctx).all
        val explicitlyOff = all.filter { (k, v) ->
            k.startsWith("ch/") && k.endsWith("/wake_renew") && v == false
        }.keys
        val registered = com.ribbon.gateway.channel.ChannelRegistry.all().map { it.id }
        return registered.any { id ->
            channelKey(id, "wake_renew") !in explicitlyOff &&
                com.ribbon.gateway.channel.ChannelRegistry.byId(id)?.supportsRefresh == true
        }
    }

    /** 该渠道是否需要现在续期：开了续期保活且账号快过期。 */
    fun needsWakeRenew(ctx: Context, channelId: String, anyExpiringSoon: Boolean): Boolean =
        isChannelReviveOn(ctx, channelId) && anyExpiringSoon
}

/** 日期键（本地时区，与 UI 的「今天」一致）。 */
object DayKey {
    private val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)

    fun of(timeMs: Long): String = synchronized(fmt) { fmt.format(java.util.Date(timeMs)) }

    fun today(): String = of(com.ribbon.gateway.core.TimeSource.millis())
}
