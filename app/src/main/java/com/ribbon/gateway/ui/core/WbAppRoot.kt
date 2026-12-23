package com.ribbon.gateway.ui.core

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.WindowInsetsController
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.ribbon.gateway.ui.compose.GlassBottomBar
import com.ribbon.gateway.ui.core.wallpaper.WallpaperMedia
import com.ribbon.gateway.ui.core.wallpaper.WallpaperPreferences
import com.ribbon.gateway.ui.core.wallpaper.WallpaperStore
import com.ribbon.gateway.ui.core.wallpaper.wallpaperColors
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 卡片等玻璃材质采样独立的壁纸层。 */
val LocalGlassBackdrop = androidx.compose.runtime.staticCompositionLocalOf<Backdrop?> { null }
val LocalGlassEffectsEnabled = androidx.compose.runtime.compositionLocalOf { true }

/** 列表滚动期间沿用父级开关，并临时停用液态玻璃重采样。 */
@Composable
fun WbGlassScrollEffects(scrolling: Boolean, content: @Composable () -> Unit) {
    content()
}

class WbTabItem(
    val icon: ImageVector,
    val label: String,
    val page: WbPage,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WbAppRoot(
    tabs: List<WbTabItem>,
    darkTheme: Boolean = androidx.compose.foundation.isSystemInDarkTheme(),
    pagerState: PagerState = rememberPagerState(pageCount = { tabs.size }),
    wallpaper: (@Composable BoxScope.() -> Unit)? = null,
) {
    WbTheme(darkTheme = darkTheme) {
        val context = LocalContext.current
        val storeRevision by WallpaperStore.revision.collectAsState()
        val preferenceRevision by WallpaperPreferences.revision.collectAsState()
        val selection = remember(context, storeRevision) { WallpaperStore.current(context) }
        val tone by produceState(WallpaperStore.tone(context), context, storeRevision) {
            value = withContext(Dispatchers.IO) { WallpaperStore.resolvedTone(context) }
        }
        val appearance = remember(context, preferenceRevision) { WallpaperPreferences.read(context) }
        val base = WbTheme.colors
        val colors = remember(base, selection, tone, appearance) {
            if (appearance.followColors) wallpaperColors(base, tone, appearance) else base
        }
        val view = LocalView.current
        DisposableEffect(view, colors.isDark) {
            runCatching {
                val window = (view.context as? Activity)?.window
                val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    window?.insetsController?.setSystemBarsAppearance(if (colors.isDark) 0 else mask, mask)
                } else {
                    @Suppress("DEPRECATION")
                    val flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                    @Suppress("DEPRECATION")
                    window?.decorView?.systemUiVisibility = if (colors.isDark) {
                        view.systemUiVisibility and flags.inv()
                    } else {
                        view.systemUiVisibility or flags
                    }
                }
            }
            onDispose { }
        }
        CompositionLocalProvider(LocalWbColors provides colors) {
            WbAppScaffold(tabs, pagerState, wallpaper)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WbAppScaffold(
    tabs: List<WbTabItem>,
    pagerState: PagerState,
    wallpaper: (@Composable BoxScope.() -> Unit)?,
) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    val reduceMotion = WbTheme.reduceMotion
    val wallpaperBackdrop = rememberLayerBackdrop()
    // 整页层仅供底栏采样，保证内容可从底栏下方透出
    val pageBackdrop = rememberLayerBackdrop()
    val scope = rememberCoroutineScope()
    val pageSpec: AnimationSpec<Float> = if (reduceMotion) {
        snap()
    } else {
        spring(dampingRatio = PageSpringDamping, stiffness = PageSpringStiffness)
    }

    fun goTo(index: Int) {
        scope.launch {
            if (reduceMotion || kotlin.math.abs(index - pagerState.currentPage) > 1) {
                pagerState.scrollToPage(index)
            } else pagerState.animateScrollToPage(index, animationSpec = pageSpec)
        }
    }

    BackHandler(enabled = pagerState.currentPage != 0) { goTo(0) }
    val pageOffset = { pagerState.currentPage + pagerState.currentPageOffsetFraction }
    val scrolling = pagerState.isScrollInProgress
    val dragPress by animateFloatAsState(
        targetValue = if (scrolling) 1f else 0f,
        animationSpec = if (scrolling || reduceMotion) snap() else spring(
            dampingRatio = BarPressDamping,
            stiffness = BarPressStiffness,
        ),
        label = "wbBarPress",
    )

    WbToastHost {
        Box(Modifier.fillMaxSize()) {
            Box(
                Modifier.fillMaxSize().layerBackdrop(wallpaperBackdrop).background(colors.bg),
            ) {
                wallpaper?.invoke(this)
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .layerBackdrop(pageBackdrop)
                    .windowInsetsPadding(WindowInsets.statusBars),
            ) {
                CompositionLocalProvider(
                    LocalGlassBackdrop provides wallpaperBackdrop,
                    LocalGlassEffectsEnabled provides true,
                ) {
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                        beyondViewportPageCount = 0,
                    ) { index ->
                        val tab = tabs.getOrNull(index) ?: return@HorizontalPager
                        Box(Modifier.fillMaxSize()) {
                            // 滑动过程中不切换 active，避免把页面重活塞进动画帧
                            WbPageHost(
                                tab.page,
                                active = pagerState.currentPage == index && !scrolling,
                            )
                        }
                    }
                }
            }
            GlassBottomBar(
                pageBackdrop = pageBackdrop,
                items = tabs.map { it.icon to it.label },
                selectedIndex = pagerState.currentPage,
                pageOffset = pageOffset,
                press = { dragPress },
                onTap = { idx -> goTo(idx) },
                live = { scrolling },
                isDark = colors.isDark,
                accent = colors.accent,
                inactiveTint = colors.textTertiary,
                // 底栏固定 5 槽；页面多于 5 个时窗口随当前页后移，最后一页靠滑动到达
                windowStart = com.ribbon.gateway.ui.BottomBarWindow.startOf(
                    pagerState.currentPage, tabs.size,
                ),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = dimens.navFloatInset)
                    .padding(bottom = dimens.navFloatInset),
            )
        }
    }
}

@Composable
fun WbDefaultWallpaper(modifier: Modifier = Modifier, light: Boolean = false) {
    val context = LocalContext.current
    val storeRevision by WallpaperStore.revision.collectAsState()
    val preferenceRevision by WallpaperPreferences.revision.collectAsState()
    val selection = remember(context, storeRevision) { WallpaperStore.current(context) }
    val appearance = remember(context, preferenceRevision) { WallpaperPreferences.read(context) }
    Box(modifier.fillMaxSize()) {
        WallpaperMedia(
            selection = selection,
            modifier = Modifier.fillMaxSize(),
            animate = !WbTheme.reduceMotion,
        )
        if (selection.isCustom) {
            val scrim = if (WbTheme.colors.isDark) appearance.darkScrim else appearance.lightScrim
            if (scrim > 0f) {
                Box(
                    Modifier.fillMaxSize().background(
                        (if (WbTheme.colors.isDark) Color.Black else Color.White).copy(alpha = scrim),
                    ),
                )
            }
        } else if (light) {
            Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.12f)))
        }
    }
}

private const val PageSpringDamping = 0.86f
private const val PageSpringStiffness = Spring.StiffnessMediumLow
private const val BarPressDamping = 0.9f
private const val BarPressStiffness = 3000f
