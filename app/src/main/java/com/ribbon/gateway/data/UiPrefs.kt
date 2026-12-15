package com.ribbon.gateway.data

import android.content.Context
import android.content.SharedPreferences

/** UI 偏好（日志页 tab、筛选、搜索、统计范围）。 */
object UiPrefs {
    private const val FILE = "ui"

    const val KEY_LOG_RAW_TAB = "log_raw_tab"
    /** 日志筛选档位（Int：0=全部 1=成功 2=失败）。 */
    const val KEY_LOG_FILTER = "log_filter_level"
    /** 日志搜索文本（String）。 */
    const val KEY_LOG_SEARCH = "log_search_text"
    const val KEY_LOG_STATS_RANGE = "log_stats_range"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ── 通用存取：按 key 直接读写，类型由调用方保证 ──────────────────

    fun getBool(ctx: Context, key: String, def: Boolean = false): Boolean =
        sp(ctx).getBoolean(key, def)

    fun setBool(ctx: Context, key: String, value: Boolean) {
        sp(ctx).edit().putBoolean(key, value).apply()
    }

    fun getInt(ctx: Context, key: String, def: Int = 0): Int =
        sp(ctx).getInt(key, def)

    fun setInt(ctx: Context, key: String, value: Int) {
        sp(ctx).edit().putInt(key, value).apply()
    }

    fun getString(ctx: Context, key: String, def: String = ""): String =
        sp(ctx).getString(key, def) ?: def

    fun setString(ctx: Context, key: String, value: String) {
        sp(ctx).edit().putString(key, value).apply()
    }

    fun logRawTab(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_LOG_RAW_TAB, false)

    fun setLogRawTab(ctx: Context, raw: Boolean) {
        sp(ctx).edit().putBoolean(KEY_LOG_RAW_TAB, raw).apply()
    }

    /** 日志搜索文本。 */
    fun logSearch(ctx: Context): String = sp(ctx).getString(KEY_LOG_SEARCH, "") ?: ""

    fun setLogSearch(ctx: Context, text: String) {
        sp(ctx).edit().putString(KEY_LOG_SEARCH, text).apply()
    }

    fun logStatsRange(ctx: Context): Int = sp(ctx).getInt(KEY_LOG_STATS_RANGE, 1)

    fun setLogStatsRange(ctx: Context, range: Int) {
        sp(ctx).edit().putInt(KEY_LOG_STATS_RANGE, range).apply()
    }
}

/** 模型偏好（可见性、下线标记、免费额度标记）。 */
object ModelPrefs {
    /** 免费额度的缓存有效期（毫秒）。过期后重新确认。 */
    const val FREE_TTL_MS = 6 * 60 * 60 * 1000L

    private const val FILE = "model_prefs"
    private const val K_VISIBLE = "visible"
    private const val K_GONE = "gone"
    private const val K_FREE_QUOTA = "free_quota"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isVisible(ctx: Context, modelKey: String): Boolean =
        sp(ctx).getBoolean("$K_VISIBLE/$modelKey", true)

    fun setVisible(ctx: Context, modelKey: String, visible: Boolean) {
        sp(ctx).edit().putBoolean("$K_VISIBLE/$modelKey", visible).apply()
    }

    fun isModelGone(ctx: Context, modelKey: String): Boolean =
        sp(ctx).getBoolean("$K_GONE/$modelKey", false)

    fun isFreeQuota(ctx: Context, modelKey: String): Boolean =
        sp(ctx).getBoolean("$K_FREE_QUOTA/$modelKey", false)

    /** 模型页与路由组共用的倍率文案：有上游倍率显示倍率，否则免费时显示「免费」，都没有返回空串。 */
    fun rateLabel(credits: String, isFree: Boolean, quotaFree: Boolean): String =
        when {
            credits.isNotBlank() -> credits
            isFree || quotaFree -> "免费"
            else -> ""
        }

    fun unmarkFreeQuota(ctx: Context, modelKey: String) {
        sp(ctx).edit().remove("$K_FREE_QUOTA/$modelKey").apply()
    }

    // ---- 深度校验结果：0 未校验 / 1 可用 / 2 不可用 ----
    private const val K_PROBE = "probe_state"
    private const val K_PROBE_NOTE = "probe_note"

    fun probeState(ctx: Context, modelKey: String): Int =
        sp(ctx).getInt("$K_PROBE/$modelKey", 0)

    /** 深度校验给出的判定原因，界面按模型展示。 */
    fun probeNote(ctx: Context, modelKey: String): String =
        sp(ctx).getString("$K_PROBE_NOTE/$modelKey", "") ?: ""

    fun setProbeState(ctx: Context, modelKey: String, state: Int) {
        sp(ctx).edit().putInt("$K_PROBE/$modelKey", state).apply()
    }

    /** 一次校验写入结果与原因；不可用时同时关闭该模型开关。 */
    fun applyProbeResult(ctx: Context, modelKey: String, ok: Boolean, note: String = "") {
        sp(ctx).edit()
            .putInt("$K_PROBE/$modelKey", if (ok) 1 else 2)
            .putString("$K_PROBE_NOTE/$modelKey", note)
            .apply {
                if (!ok) putBoolean("$K_VISIBLE/$modelKey", false)
            }
            .apply()
    }
}
