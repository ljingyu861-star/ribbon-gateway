package com.ribbon.gateway.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

object AutoTaskPrefs {
    private const val FILE = "auto_tasks"

    const val KEY_LAST_RUN_AT = "last_run_at"
    const val KEY_RUN_LOG = "run_log"
    private const val KEY_RUN_LOG_CLEARED = "run_log_cleared"

    fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    const val KEY_INTERVAL_MIN = "interval_min"

    val INTERVAL_CHOICES = intArrayOf(15, 30, 60, 120, 180, 360, 720)

    const val INTERVAL_DEFAULT_MIN = 15

    fun intervalMinutes(ctx: Context): Int {
        val v = sp(ctx).getInt(KEY_INTERVAL_MIN, INTERVAL_DEFAULT_MIN)
        return if (INTERVAL_CHOICES.any { it == v }) v else INTERVAL_DEFAULT_MIN
    }

    fun setIntervalMinutes(ctx: Context, minutes: Int) {
        val v = if (INTERVAL_CHOICES.any { it == minutes }) minutes else INTERVAL_DEFAULT_MIN
        sp(ctx).edit { putInt(KEY_INTERVAL_MIN, v) }
    }

    const val KEY_NEXT_WAKE_AT = "next_wake_at"

    fun nextWakeAt(ctx: Context): Long = sp(ctx).getLong(KEY_NEXT_WAKE_AT, 0L)

    fun setNextWakeAt(ctx: Context, atMs: Long) {
        sp(ctx).edit { putLong(KEY_NEXT_WAKE_AT, atMs) }
    }

    fun clearNextWakeAt(ctx: Context) {
        sp(ctx).edit { remove(KEY_NEXT_WAKE_AT) }
    }

    fun lastRunAt(ctx: Context, provider: String? = null): Long =
        sp(ctx).getLong(lastRunKey(provider), 0L)

    const val KEY_LAST_TICK_AT = "last_tick_at"

    fun markTick(ctx: Context) {
        sp(ctx).edit { putLong(KEY_LAST_TICK_AT, System.currentTimeMillis()) }
    }

    fun lastTickAt(ctx: Context): Long = sp(ctx).getLong(KEY_LAST_TICK_AT, 0L)

    private const val PROVIDER_ANY = "@all"

    private fun runLogKey(provider: String?): String =
        if (provider == null) KEY_RUN_LOG else KEY_RUN_LOG + "_" + provider

    private fun accountRunLogKey(provider: String?, uid: String?): String? {
        if (uid.isNullOrBlank()) return null
        return KEY_RUN_LOG + "_" + (provider ?: PROVIDER_ANY) + "_" + uid
    }

    private fun lastRunKey(provider: String?): String =
        if (provider == null) KEY_LAST_RUN_AT else KEY_LAST_RUN_AT + "_" + provider

    private fun clearedKey(provider: String?, uid: String?): String? {
        if (uid.isNullOrBlank()) return null
        return KEY_RUN_LOG_CLEARED + "_" + (provider ?: PROVIDER_ANY) + "_" + uid
    }

    fun recordRuns(
        ctx: Context,
        lines: List<String>,
        provider: String? = null,
        accountUid: String? = null,
        accountProvider: String? = provider,
    ) {
        if (lines.isEmpty()) return
        synchronized(this) {
            val now = System.currentTimeMillis()
            val fresh = stamp(lines, now)
            val accountKey = accountRunLogKey(accountProvider, accountUid)
            sp(ctx).edit(commit = true) {
                appendLog(ctx, this, runLogKey(provider), fresh)
                if (accountKey != null) appendLog(ctx, this, accountKey, fresh)
                putLong(lastRunKey(provider), now)
            }
        }
    }

    private fun renewLogKey(provider: String?): String =
        if (provider == null) "renew_log" else "renew_log_$provider"

    fun lastRenewAt(ctx: Context, provider: String?): Long =
        sp(ctx).getLong("last_renew_at_$provider", 0L)

    fun recordRenew(ctx: Context, lines: List<String>, provider: String?) {
        if (lines.isEmpty()) return
        synchronized(this) {
            val now = System.currentTimeMillis()
            sp(ctx).edit(commit = true) {
                appendLog(ctx, this, renewLogKey(provider), stamp(lines, now))
                putLong("last_renew_at_$provider", now)
            }
        }
    }

    fun renewLog(ctx: Context, provider: String? = null): String =
        sp(ctx).getString(renewLogKey(provider), "") ?: ""

    fun clearRenewLog(ctx: Context, provider: String?) {
        synchronized(this) {
            sp(ctx).edit(commit = true) {
                remove(renewLogKey(provider))
                remove("last_renew_at_$provider")
            }
        }
    }

    fun recordAccountRuns(
        ctx: Context,
        provider: String?,
        uid: String?,
        lines: List<String>,
    ) {
        if (lines.isEmpty()) return
        val key = accountRunLogKey(provider, uid) ?: return
        val fresh = stamp(lines, System.currentTimeMillis())
        synchronized(this) {
            sp(ctx).edit(commit = true) {
                appendLog(ctx, this, key, fresh)
                clearedKey(provider, uid)?.let { remove(it) }
            }
        }
    }

    private fun stamp(lines: List<String>, atMs: Long): List<String> {
        val stamp = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
            .format(java.util.Date(atMs))
        return lines.map { "$stamp  $it" }
    }

    // mergeLogLines 已抽到 LogMerge.kt（顶层纯函数，可纯 JVM 单测）。

    private fun appendLog(
        ctx: Context,
        ed: SharedPreferences.Editor,
        key: String,
        fresh: List<String>,
    ) {
        val old = sp(ctx).getString(key, "").orEmpty()
        val oldLines = old.split('\n').filter { it.isNotBlank() }
        ed.putString(key, mergeLogLines(oldLines, fresh, LOG_KEEP).joinToString("\n"))
    }

    fun runLog(ctx: Context, provider: String? = null): String =
        sp(ctx).getString(runLogKey(provider), "") ?: ""

    fun runLogForAccount(ctx: Context, provider: String?, uid: String?): String {
        val accountKey = accountRunLogKey(provider, uid)
        if (accountKey != null) {
            val own = sp(ctx).getString(accountKey, "").orEmpty()
            if (own.isNotBlank()) return own
            if (wasCleared(ctx, provider, uid)) return ""
        }
        return runLog(ctx, provider)
    }

    private fun wasCleared(ctx: Context, provider: String?, uid: String?): Boolean {
        val key = clearedKey(provider, uid) ?: return false
        return sp(ctx).getBoolean(key, false)
    }

    fun runLogIsChannelFallback(ctx: Context, provider: String?, uid: String?): Boolean {
        val accountKey = accountRunLogKey(provider, uid)
        if (accountKey == null) return true
        val own = sp(ctx).getString(accountKey, "").orEmpty()
        return own.isBlank() && !wasCleared(ctx, provider, uid) &&
            runLog(ctx, provider).isNotBlank()
    }

    fun clearChannelLog(ctx: Context, provider: String? = null): Boolean = synchronized(this) {
        val had = runLog(ctx, provider).isNotBlank()
        sp(ctx).edit(commit = true) {
            remove(runLogKey(provider))
            remove(lastRunKey(provider))
        }
        had
    }

    fun clearAccountLog(ctx: Context, provider: String?, uid: String?): Boolean {
        val marker = clearedKey(provider, uid) ?: return false
        val accountKey = accountRunLogKey(provider, uid) ?: return false
        val hadOwn = sp(ctx).getString(accountKey, "").orEmpty().isNotBlank()
        val committed = sp(ctx).edit().apply {
            remove(accountKey)
            putBoolean(marker, true)
        }.commit()
        return committed && hadOwn
    }

    const val LOG_KEEP = 60
}
