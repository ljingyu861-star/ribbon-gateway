package com.ribbon.gateway.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

object AutoTaskPrefs {
    private const val FILE = "auto_tasks"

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

    const val KEY_LAST_TICK_AT = "last_tick_at"

    fun markTick(ctx: Context) {
        sp(ctx).edit { putLong(KEY_LAST_TICK_AT, System.currentTimeMillis()) }
    }

    fun lastTickAt(ctx: Context): Long = sp(ctx).getLong(KEY_LAST_TICK_AT, 0L)

    private fun renewLogKey(provider: String?): String =
        if (provider == null) "renew_log" else "renew_log_$provider"

    fun lastRenewAt(ctx: Context, provider: String?): Long =
        sp(ctx).getLong("last_renew_at_$provider", 0L)

    fun recordRenew(ctx: Context, lines: List<String>, provider: String?) {
        if (lines.isEmpty()) return
        synchronized(this) {
            val now = System.currentTimeMillis()
            // 用 apply 而非 commit：commit 同步刷盘会卡调用线程（UI 手动续期在主线程回调这里）；
            // apply 同步更新内存、后台异步写盘，展示日志读内存即可。
            sp(ctx).edit {
                appendLog(ctx, this, renewLogKey(provider), stamp(lines, now))
                putLong("last_renew_at_$provider", now)
            }
        }
    }

    fun renewLog(ctx: Context, provider: String? = null): String =
        sp(ctx).getString(renewLogKey(provider), "") ?: ""

    fun clearRenewLog(ctx: Context, provider: String?) {
        synchronized(this) {
            sp(ctx).edit {
                remove(renewLogKey(provider))
                remove("last_renew_at_$provider")
            }
        }
    }

    private fun stamp(lines: List<String>, atMs: Long): List<String> {
        val stamp = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
            .format(java.util.Date(atMs))
        return lines.map { "$stamp  $it" }
    }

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

    const val LOG_KEEP = 60
}
