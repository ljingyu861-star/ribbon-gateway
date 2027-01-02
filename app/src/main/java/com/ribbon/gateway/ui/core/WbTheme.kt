package com.ribbon.gateway.ui.core

import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import android.view.View
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
class WbColors(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val surfaceHighest: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val accentSolid: Color,
    val accentBorder: Color,
    val accentSoft: Color,
    val onAccent: Color,
    val ok: Color,
    val warn: Color,
    val bad: Color,
    val badSolid: Color,
    val okBg: Color,
    val neutralBg: Color,
    val okBadgeFg: Color,
    val warnBadgeFg: Color,
    val accentBadgeFg: Color,
    val cardTranslucent: Color,
    val card: Color,
    val cardAlt: Color,
    val cardAltBottom: Color,
    val cardBorder: Color,
    val cardGloss: Color,
    val cardSpecular: Color,
    val ripple: Color,
    val textShadow: Color,
    val iconTint2: Color,
    val iconTint3: Color,
    val iconTint4: Color,
    val iconTint5: Color,
    val navGlassFill: Color,
    val navGlassBorder: Color,
    val navGlassSpecular: Color,
    val dialogSpecular: Color,
    val translucentSurface: Color,
) {
    fun copy(
        isDark: Boolean = this.isDark,
        bg: Color = this.bg,
        surface: Color = this.surface,
        surfaceHigh: Color = this.surfaceHigh,
        surfaceHighest: Color = this.surfaceHighest,
        divider: Color = this.divider,
        textPrimary: Color = this.textPrimary,
        textSecondary: Color = this.textSecondary,
        textTertiary: Color = this.textTertiary,
        accent: Color = this.accent,
        accentSolid: Color = this.accentSolid,
        accentBorder: Color = this.accentBorder,
        accentSoft: Color = this.accentSoft,
        onAccent: Color = this.onAccent,
        ok: Color = this.ok,
        warn: Color = this.warn,
        bad: Color = this.bad,
        badSolid: Color = this.badSolid,
        okBg: Color = this.okBg,
        neutralBg: Color = this.neutralBg,
        okBadgeFg: Color = this.okBadgeFg,
        warnBadgeFg: Color = this.warnBadgeFg,
        accentBadgeFg: Color = this.accentBadgeFg,
        cardTranslucent: Color = this.cardTranslucent,
        card: Color = this.card,
        cardAlt: Color = this.cardAlt,
        cardAltBottom: Color = this.cardAltBottom,
        cardBorder: Color = this.cardBorder,
        cardGloss: Color = this.cardGloss,
        cardSpecular: Color = this.cardSpecular,
        ripple: Color = this.ripple,
        textShadow: Color = this.textShadow,
        iconTint2: Color = this.iconTint2,
        iconTint3: Color = this.iconTint3,
        iconTint4: Color = this.iconTint4,
        iconTint5: Color = this.iconTint5,
        navGlassFill: Color = this.navGlassFill,
        navGlassBorder: Color = this.navGlassBorder,
        navGlassSpecular: Color = this.navGlassSpecular,
        dialogSpecular: Color = this.dialogSpecular,
        translucentSurface: Color = this.translucentSurface,
    ): WbColors = WbColors(
        isDark, bg, surface, surfaceHigh, surfaceHighest, divider,
        textPrimary, textSecondary, textTertiary, accent, accentSolid,
        accentBorder, accentSoft, onAccent, ok, warn, bad, badSolid, okBg,
        neutralBg, okBadgeFg, warnBadgeFg, accentBadgeFg, cardTranslucent,
        card, cardAlt, cardAltBottom, cardBorder, cardGloss, cardSpecular,
        ripple, textShadow, iconTint2, iconTint3, iconTint4, iconTint5,
        navGlassFill, navGlassBorder, navGlassSpecular, dialogSpecular,
        translucentSurface,
    )
}

val WbColorsLight: WbColors = WbColors(
    isDark = false,
    bg = Color(0xFFEAF3F6),
    surface = Color(0x8FFFFFFF),
    surfaceHigh = Color(0x66F8FCFF),
    surfaceHighest = Color(0x52DCEAF2),
    divider = Color(0x2E637887),
    textPrimary = Color(0xFF12242D),
    textSecondary = Color(0xFF39515E),
    textTertiary = Color(0xFF536C79),
    accent = Color(0xFF176C78),
    accentSolid = Color(0xCC247F89),
    accentBorder = Color(0x40247F89),
    accentSoft = Color(0x24247F89),
    onAccent = Color(0xFFFFFFFF),
    ok = Color(0xFF147A5B),
    warn = Color(0xFF956311),
    bad = Color(0xFFB3474F),
    badSolid = Color(0xCCB3474F),
    okBg = Color(0x2429A87D),
    neutralBg = Color(0x1A617785),
    okBadgeFg = Color(0xFF0D6449),
    warnBadgeFg = Color(0xFF79500B),
    accentBadgeFg = Color(0xFF155F69),
    cardTranslucent = Color(0x66EAF7FA),
    card = Color(0x80F4FBFD),
    cardAlt = Color(0x70DDEFF2),
    cardAltBottom = Color(0x52C9E0E6),
    cardBorder = Color(0x52FFFFFF),
    cardGloss = Color(0x38FFFFFF),
    cardSpecular = Color(0x80FFFFFF),
    ripple = Color(0x1F175968),
    textShadow = Color(0x24FFFFFF),
    iconTint2 = Color(0x66D5E9EF),
    iconTint3 = Color(0x66DFEEF2),
    iconTint4 = Color(0x66E8F3F5),
    iconTint5 = Color(0x66F0F7F8),
    navGlassFill = Color(0xA6FFFFFF),
    navGlassBorder = Color(0x73FFFFFF),
    navGlassSpecular = Color(0xE6FFFFFF),
    dialogSpecular = Color(0x66FFFFFF),
    translucentSurface = Color(0x66EAF7FA),
)

val WbColorsDark: WbColors = WbColors(
    isDark = true,
    bg = Color(0xFF10242B),
    surface = Color(0x66283E46),
    surfaceHigh = Color(0x52364E57),
    surfaceHighest = Color(0x474B626A),
    divider = Color(0x35A7C0C9),
    textPrimary = Color(0xFFF2F8F8),
    textSecondary = Color(0xFFD2E2E4),
    textTertiary = Color(0xFFB4C9CD),
    accent = Color(0xFF83D6D2),
    accentSolid = Color(0xCC347F83),
    accentBorder = Color(0x4083D6D2),
    accentSoft = Color(0x2964BDB9),
    onAccent = Color(0xFFFFFFFF),
    ok = Color(0xFF67D5A5),
    warn = Color(0xFFE7B967),
    bad = Color(0xFFF09298),
    badSolid = Color(0xCCB9535C),
    okBg = Color(0x2957C997),
    neutralBg = Color(0x24A5BDC3),
    okBadgeFg = Color(0xFF8BE2BB),
    warnBadgeFg = Color(0xFFF0CD8F),
    accentBadgeFg = Color(0xFFA0E4E0),
    cardTranslucent = Color(0x3D35545C),
    card = Color(0x473A555D),
    cardAlt = Color(0x40475F66),
    cardAltBottom = Color(0x382F484F),
    cardBorder = Color(0x2ED9F1F2),
    cardGloss = Color(0x1AE8FAFA),
    cardSpecular = Color(0x52E8FAFA),
    ripple = Color(0x24D7F4F2),
    textShadow = Color(0x38000000),
    iconTint2 = Color(0x47384F58),
    iconTint3 = Color(0x403D555D),
    iconTint4 = Color(0x3D435C63),
    iconTint5 = Color(0x38496060),
    navGlassFill = Color(0x2EFFFFFF),
    navGlassBorder = Color(0x1FFFFFFF),
    navGlassSpecular = Color(0xA6FFFFFF),
    dialogSpecular = Color(0x24E8FAFA),
    translucentSurface = Color(0x3D35545C),
)

@Immutable
class WbTypography(
    val display: TextStyle,
    val title: TextStyle,
    val stat: TextStyle,
    val heading: TextStyle,
    val body: TextStyle,
    val label: TextStyle,
    val caption: TextStyle,
    val micro: TextStyle,
    val mono: TextStyle,
)

private val WbBaseText = TextStyle(fontFamily = FontFamily.Default)

val WbTypographyDefault: WbTypography = WbTypography(
    display = WbBaseText.copy(
        fontSize = 52.sp,
        lineHeight = 58.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = (-1.4).sp,
    ),
    title = WbBaseText.copy(
        fontSize = 28.sp,
        lineHeight = 35.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.4).sp,
    ),
    stat = WbBaseText.copy(
        fontSize = 24.sp,
        lineHeight = 29.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = (-0.2).sp,
    ),
    heading = WbBaseText.copy(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.1).sp,
    ),
    body = WbBaseText.copy(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
    ),
    label = WbBaseText.copy(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium,
    ),
    caption = WbBaseText.copy(
        fontSize = 11.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Normal,
    ),
    micro = WbBaseText.copy(
        fontSize = 9.sp,
        lineHeight = 12.sp,
        fontWeight = FontWeight.Medium,
    ),
    mono = WbBaseText.copy(
        fontFamily = FontFamily.Monospace,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Normal,
    ),
)

@Immutable
class WbDimens(
    val none: Dp,
    val xxs: Dp,
    val xs: Dp,
    val sm: Dp,
    val md: Dp,
    val lg: Dp,
    val xl: Dp,
    val pageMargin: Dp,
    val cardPadding: Dp,
    val cardGap: Dp,
    val pageTopSpace: Dp,
    val iconBox: Dp,
    val iconNav: Dp,
    val iconList: Dp,
    val iconAvatar: Dp,
    val dotSm: Dp,
    val dotMd: Dp,
    val navFloatInset: Dp,
    val navFloatSpace: Dp,
    val touchMin: Dp,
    val touchButton: Dp,
    val touchRow: Dp,
    val listItemGap: Dp,
    val logWindowMaxHeight: Dp,
    val radiusCard: Dp,
    val radiusInput: Dp,
    val radiusButton: Dp,
    val radiusPill: Dp,
    val hairline: Dp,
) {
}

val WbDimensDefault: WbDimens = WbDimens(
    none = 0.dp,
    xxs = 2.dp,
    xs = 6.dp,
    sm = 8.dp,
    md = 12.dp,
    lg = 16.dp,
    xl = 24.dp,
    pageMargin = 16.dp,
    cardPadding = 16.dp,
    cardGap = 10.dp,
    pageTopSpace = 16.dp,
    iconBox = 44.dp,
    iconNav = 25.dp,
    iconList = 20.dp,
    iconAvatar = 40.dp,
    dotSm = 6.dp,
    dotMd = 8.dp,
    navFloatInset = 20.dp,
    navFloatSpace = 82.dp,
    touchMin = 44.dp,
    touchButton = 48.dp,
    touchRow = 52.dp,
    listItemGap = 12.dp,
    logWindowMaxHeight = 320.dp,
    radiusCard = 16.dp,
    radiusInput = 8.dp,
    radiusButton = 12.dp,
    radiusPill = 999.dp,
    hairline = 1.dp,
)

// 间距统一走 WbTheme.dimens.xxx，只有一套来源。

// WbRadius 委托 WbDimens，圆角唯一来源是 WbDimens.radiusCard/radiusInput/radiusButton。
@Immutable
class WbRadius(private val d: WbDimens) {
    val card: Dp get() = d.radiusCard
    val input: Dp get() = d.radiusInput
    val button: Dp get() = d.radiusButton
}

val WbRadiusDefault = WbRadius(WbDimensDefault)

val LocalWbColors = staticCompositionLocalOf<WbColors> { WbColorsLight }
val LocalWbDimens = staticCompositionLocalOf<WbDimens> { WbDimensDefault }
val LocalWbType = staticCompositionLocalOf<WbTypography> { WbTypographyDefault }
val LocalWbRadius = staticCompositionLocalOf<WbRadius> { WbRadiusDefault }
val LocalWbReduceMotion = compositionLocalOf<Boolean> { false }

object WbTheme {

    val colors: WbColors
        @Composable @ReadOnlyComposable get() = LocalWbColors.current

    val type: WbTypography
        @Composable @ReadOnlyComposable get() = LocalWbType.current

    val dimens: WbDimens
        @Composable @ReadOnlyComposable get() = LocalWbDimens.current

    val radius: WbRadius
        @Composable @ReadOnlyComposable get() = LocalWbRadius.current

    val reduceMotion: Boolean
        @Composable @ReadOnlyComposable get() = LocalWbReduceMotion.current

    @Composable
    operator fun invoke(
        darkTheme: Boolean = isSystemInDarkTheme(),
        content: @Composable () -> Unit,
    ) {
        val colors = if (darkTheme) WbColorsDark else WbColorsLight
        val reduce = rememberReduceMotion()

        val view = LocalView.current
        DisposableEffect(view, darkTheme) {
            applySystemBarsAppearance(view, darkTheme)
            onDispose { }
        }
        CompositionLocalProvider(
            LocalWbColors provides colors,
            LocalWbDimens provides WbDimensDefault,
            LocalWbType provides WbTypographyDefault,
            LocalWbRadius provides WbRadiusDefault,
            LocalWbReduceMotion provides reduce,
        ) {
            MaterialTheme(
                colorScheme = if (darkTheme) WbDarkScheme else WbLightScheme,
                typography = WbMaterialTypography,
                content = content,
            )
        }
    }
}

private val WbLightScheme = lightColorScheme(
    primary = WbColorsLight.accent,
    onPrimary = WbColorsLight.onAccent,
    primaryContainer = WbColorsLight.accentSoft,
    onPrimaryContainer = WbColorsLight.accentBadgeFg,
    background = WbColorsLight.bg,
    onBackground = WbColorsLight.textPrimary,
    surface = WbColorsLight.surface,
    onSurface = WbColorsLight.textPrimary,
    surfaceVariant = WbColorsLight.surfaceHighest,
    onSurfaceVariant = WbColorsLight.textSecondary,
    outline = WbColorsLight.divider,
    error = WbColorsLight.bad,
    onError = WbColorsLight.onAccent,
)

private val WbDarkScheme = darkColorScheme(
    primary = WbColorsDark.accent,
    onPrimary = WbColorsDark.onAccent,
    primaryContainer = WbColorsDark.accentSoft,
    onPrimaryContainer = WbColorsDark.accentBadgeFg,
    background = WbColorsDark.bg,
    onBackground = WbColorsDark.textPrimary,
    surface = WbColorsDark.surface,
    onSurface = WbColorsDark.textPrimary,
    surfaceVariant = WbColorsDark.surfaceHighest,
    onSurfaceVariant = WbColorsDark.textSecondary,
    outline = WbColorsDark.divider,
    error = WbColorsDark.bad,
    onError = WbColorsDark.onAccent,
)

private val WbMaterialTypography = Typography(
    displayLarge = WbTypographyDefault.display,
    headlineMedium = WbTypographyDefault.title,
    titleMedium = WbTypographyDefault.heading,
    bodyLarge = WbTypographyDefault.body,
    bodyMedium = WbTypographyDefault.body,
    labelLarge = WbTypographyDefault.label,
    labelMedium = WbTypographyDefault.label,
    labelSmall = WbTypographyDefault.caption,
)

@Composable
fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    var reduce by remember {
        mutableStateOf(readAnimatorScale(context) < 0.01f)
    }
    DisposableEffect(context) {
        var observer: android.database.ContentObserver? = null
        try {
            // 显式绑主线程 Looper：ContentObserver 的 onChange 会在该 Handler 线程回调，
            // 与 Compose 状态写入保持同线程，避免依赖「注册时恰好在主线程」。
            observer = object : android.database.ContentObserver(
                android.os.Handler(android.os.Looper.getMainLooper())
            ) {
                override fun onChange(selfChange: Boolean) {
                    reduce = readAnimatorScale(context) < 0.01f
                }
            }
            context.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
                false,
                observer,
            )
        } catch (_: Throwable) {
        }
        onDispose {
            try {
                observer?.let { context.contentResolver.unregisterContentObserver(it) }
            } catch (_: Throwable) {
            }
        }
    }
    return reduce
}

private fun readAnimatorScale(context: android.content.Context): Float = try {
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )
} catch (_: Throwable) {
    1f
}

/**
 * 状态栏 / 导航栏图标颜色与主题对齐：浅色主题用深色图标，深色主题用浅色图标。
 * WbTheme 与 WbAppRoot 共用这一份；API<30 统一走 decorView.systemUiVisibility，
 * 避免两边对「改哪个 View 的 flags」各写一套。
 */
internal fun applySystemBarsAppearance(view: View, darkTheme: Boolean) {
    val window = (view.context as? android.app.Activity)?.window ?: return
    runCatching {
        val lightMask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.insetsController?.setSystemBarsAppearance(if (darkTheme) 0 else lightMask, lightMask)
        } else {
            @Suppress("DEPRECATION")
            val flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                if (darkTheme) window.decorView.systemUiVisibility and flags.inv()
                else window.decorView.systemUiVisibility or flags
        }
    }
}
