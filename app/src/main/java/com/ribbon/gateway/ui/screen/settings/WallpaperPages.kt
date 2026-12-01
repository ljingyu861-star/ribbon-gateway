package com.ribbon.gateway.ui.screen.settings

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.wallpaper.WallpaperKind
import com.ribbon.gateway.ui.core.wallpaper.WallpaperPreferences
import com.ribbon.gateway.ui.core.wallpaper.WallpaperSelection
import com.ribbon.gateway.ui.core.wallpaper.WallpaperStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun WallpaperLibPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val revision by WallpaperStore.revision.collectAsState()
    val current = remember(context, revision) { WallpaperStore.current(context) }
    val items = remember(current) {
        buildList {
            add(WallpaperSelection(WallpaperKind.NONE))
            if (current.isCustom) add(current)
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = WbTheme.dimens.pageMargin)) {
        WallpaperPageHeader("壁纸库", onBack)
        Text("点按即可应用", style = WbTheme.type.caption, color = WbTheme.colors.textTertiary)
        Spacer(Modifier.height(WbTheme.dimens.lg))
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.md),
            verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.md),
        ) {
            items(items, key = { it.file?.absolutePath ?: "default" }) { selection ->
                WallpaperPreviewCard(
                    selection = selection,
                    selected = current.kind == selection.kind && current.file == selection.file,
                    onClick = {
                        if (selection.kind == WallpaperKind.NONE) WallpaperStore.restoreDefault(context)
                    },
                )
            }
        }
        Spacer(Modifier.height(WbTheme.dimens.sm))
        StButton(
            text = "恢复默认壁纸",
            onClick = { WallpaperStore.restoreDefault(context) },
            enabled = current.isCustom,
        )
        Spacer(Modifier.height(StSpace.bottomInset))
    }
}

@Composable
internal fun CustomWallpaperPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by WallpaperStore.revision.collectAsState()
    val current = remember(context, revision) { WallpaperStore.current(context) }
    var importing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { WallpaperStore.importWallpaper(context, uri) }
            importing = false
            result.onFailure { error = it.message ?: "导入失败" }
        }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = WbTheme.dimens.pageMargin),
    ) {
        WallpaperPageHeader("自定义壁纸", onBack)
        WallpaperPreviewCard(current, selected = false, onClick = {})
        Spacer(Modifier.height(WbTheme.dimens.lg))
        StButton(
            text = if (importing) "正在导入" else "选择图片、GIF 或视频",
            onClick = { launcher.launch(arrayOf("image/*", "video/*")) },
            enabled = !importing,
        )
        StNote(
            when {
                error != null -> error.orEmpty()
                importing -> "正在复制到应用私有目录"
                current.isCustom -> when (current.kind) {
                    WallpaperKind.GIF -> "GIF 将循环播放"
                    WallpaperKind.VIDEO -> "视频将静音循环播放"
                    else -> "图片已保存到应用私有目录"
                }
                else -> "导入后会自动应用；源文件移动或删除不影响壁纸"
            },
            tone = if (error != null) StTone.BAD else StTone.NEUTRAL,
        )
        Spacer(Modifier.height(StSpace.bottomInset))
    }
}

@Composable
internal fun WallpaperAppearancePage(onBack: () -> Unit) {
    val context = LocalContext.current
    val revision by WallpaperPreferences.revision.collectAsState()
    val appearance = remember(context, revision) { WallpaperPreferences.read(context) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = WbTheme.dimens.pageMargin),
    ) {
        WallpaperPageHeader("外观与配色", onBack)
        StSection("配色") {
            StSwitchRow(
                title = "跟随壁纸取色",
                hint = "自动提取强调色，并根据壁纸亮度调整明暗材质",
                checked = appearance.followColors,
                onCheckedChange = { value ->
                    WallpaperPreferences.update(context) { it.copy(followColors = value) }
                },
            )
        }
        StSection("材质") {
            WallpaperSlider(
                title = "表面不透明度",
                value = appearance.surfaceAlpha,
                range = 0.25f..1f,
                onChange = { value ->
                    WallpaperPreferences.update(context) { it.copy(surfaceAlpha = value) }
                },
            )
        }
        StSection("明暗遮罩") {
            WallpaperSlider(
                title = "浅色界面",
                value = appearance.lightScrim,
                range = 0f..0.70f,
                onChange = { value ->
                    WallpaperPreferences.update(context) { it.copy(lightScrim = value) }
                },
            )
            StRowGap()
            WallpaperSlider(
                title = "深色界面",
                value = appearance.darkScrim,
                range = 0f..0.80f,
                onChange = { value ->
                    WallpaperPreferences.update(context) { it.copy(darkScrim = value) }
                },
            )
        }
        StNote("调整立即应用到全局。")
        Spacer(Modifier.height(StSpace.bottomInset))
    }
}

@Composable
private fun WallpaperPageHeader(title: String, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = StSpace.xs, bottom = StSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(WbTheme.dimens.touchMin)) {
            Icon(Icons.Filled.ArrowBack, contentDescription = "返回", tint = WbTheme.colors.textPrimary)
        }
        Spacer(Modifier.width(StSpace.xs))
        Text(title, style = WbTheme.type.title, color = WbTheme.colors.textPrimary, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun WallpaperPreviewCard(
    selection: WallpaperSelection,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, selection.file?.absolutePath, selection.file?.lastModified()) {
        value = withContext(Dispatchers.IO) { WallpaperStore.preview(context, selection, 640) }
    }
    val shape = RoundedCornerShape(WbTheme.dimens.radiusCard)
    Column(
        Modifier.fillMaxWidth().clip(shape)
            .background(WbTheme.colors.card)
            .border(
                if (selected) 2.dp else WbTheme.dimens.hairline,
                if (selected) WbTheme.colors.accent else WbTheme.colors.cardBorder,
                shape,
            )
            .clickable(onClick = onClick),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(0.86f).background(Color(0xFF152027))) {
            bitmap?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
            if (selected) {
                Icon(
                    Icons.Filled.Check,
                    contentDescription = "当前壁纸",
                    tint = Color.White,
                    modifier = Modifier.align(Alignment.TopEnd).padding(StSpace.sm)
                        .background(WbTheme.colors.accent, RoundedCornerShape(50)).padding(StSpace.xs),
                )
            }
        }
        Text(
            when (selection.kind) {
                WallpaperKind.NONE -> "默认"
                WallpaperKind.IMAGE -> "图片"
                WallpaperKind.GIF -> "GIF"
                WallpaperKind.VIDEO -> "视频"
            },
            modifier = Modifier.padding(WbTheme.dimens.md),
            style = WbTheme.type.label,
            color = WbTheme.colors.textPrimary,
        )
    }
}

@Composable
private fun WallpaperSlider(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = WbTheme.dimens.lg, vertical = WbTheme.dimens.sm)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = WbTheme.type.body, color = WbTheme.colors.textPrimary, modifier = Modifier.weight(1f))
            Text("${(value * 100).toInt()}%", style = WbTheme.type.caption, color = WbTheme.colors.textSecondary)
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = WbTheme.colors.accent,
                activeTrackColor = WbTheme.colors.accent,
                inactiveTrackColor = WbTheme.colors.accentSoft,
            ),
        )
    }
}
