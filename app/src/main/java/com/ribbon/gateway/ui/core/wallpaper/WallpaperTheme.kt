package com.ribbon.gateway.ui.core.wallpaper

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import com.ribbon.gateway.ui.core.WbColors

internal fun wallpaperColors(
    base: WbColors,
    tone: WallpaperTone,
    appearance: WallpaperAppearance,
): WbColors {
    if (!appearance.followColors) return base
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(tone.accent, hsv)
    hsv[1] = hsv[1].coerceIn(0.24f, 0.68f)
    hsv[2] = if (base.isDark) 0.90f else 0.62f
    val accent = Color(android.graphics.Color.HSVToColor(hsv))
    val solid = Color(
        android.graphics.Color.HSVToColor(
            floatArrayOf(hsv[0], hsv[1], if (base.isDark) 0.66f else 0.72f),
        ),
    )
    // 主按钮实际以约 0.82 透明度叠在背景上，按最终可见亮度选对比色，避免文字被同色吞掉。
    val visibleSolid = solid.copy(alpha = 0.82f).compositeOver(
        if (base.isDark) Color(0xFF101418) else Color(0xFFF2F4F6),
    )
    val onSolid = if (visibleSolid.luminance() > 0.55f) Color(0xFF0B1014) else Color.White
    return base.copy(
        accent = accent,
        accentSolid = solid,
        accentBorder = accent.copy(alpha = 0.42f),
        accentSoft = accent.copy(alpha = 0.18f),
        accentBadgeFg = accent,
        onAccent = onSolid,
        ripple = accent.copy(alpha = 0.14f),
    )
}
