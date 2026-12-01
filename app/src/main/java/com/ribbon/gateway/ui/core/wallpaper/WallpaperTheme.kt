package com.ribbon.gateway.ui.core.wallpaper

import androidx.compose.ui.graphics.Color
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
    return base.copy(
        accent = accent,
        accentSolid = solid,
        accentBorder = accent.copy(alpha = 0.42f),
        accentSoft = accent.copy(alpha = 0.18f),
        accentBadgeFg = accent,
        onAccent = if (solid.luminance() > 0.46f) Color(0xFF101418) else Color.White,
        ripple = accent.copy(alpha = 0.14f),
    )
}
