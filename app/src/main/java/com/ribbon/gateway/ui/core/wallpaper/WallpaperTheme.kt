package com.ribbon.gateway.ui.core.wallpaper

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import com.ribbon.gateway.ui.core.WbColors

internal fun wallpaperColors(
    base: WbColors,
    tone: WallpaperTone,
    appearance: WallpaperAppearance,
): WbColors {
    if (!appearance.followColors) return base.copy(
        card = base.card.copy(alpha = appearance.surfaceAlpha),
        cardTranslucent = base.cardTranslucent.copy(alpha = appearance.surfaceAlpha),
        translucentSurface = base.translucentSurface.copy(alpha = appearance.surfaceAlpha),
        surface = base.surface.copy(alpha = appearance.surfaceAlpha),
    )
    val dark = base.isDark
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(tone.accent, hsv)
    hsv[1] = hsv[1].coerceIn(0.24f, 0.68f)
    hsv[2] = if (dark) 0.90f else 0.62f
    val accent = Color(android.graphics.Color.HSVToColor(hsv))
    val solid = Color(android.graphics.Color.HSVToColor(floatArrayOf(hsv[0], hsv[1], if (dark) 0.66f else 0.72f)))
    val tint = accent.copy(alpha = 0.08f)
    return base.copy(
        accent = accent,
        accentSolid = solid,
        accentBorder = accent.copy(alpha = 0.42f),
        accentSoft = accent.copy(alpha = 0.18f),
        accentBadgeFg = accent,
        onAccent = if (solid.luminance() > 0.46f) Color(0xFF101418) else Color.White,
        ripple = accent.copy(alpha = 0.14f),
        card = lerp(base.card, tint, 0.12f).copy(alpha = appearance.surfaceAlpha),
        cardTranslucent = lerp(base.cardTranslucent, tint, 0.12f).copy(alpha = appearance.surfaceAlpha),
        translucentSurface = lerp(base.translucentSurface, tint, 0.12f).copy(alpha = appearance.surfaceAlpha),
        surface = lerp(base.surface, tint, 0.10f).copy(alpha = appearance.surfaceAlpha),
        surfaceHigh = lerp(base.surfaceHigh, tint, 0.10f).copy(alpha = appearance.surfaceAlpha),
    )
}
