package com.ribbon.gateway.ui.core.wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.ribbon.gateway.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import kotlin.math.max
import kotlin.math.min

internal enum class WallpaperKind(val persisted: String) {
    NONE("none"), IMAGE("image"), GIF("gif"), VIDEO("video");

    companion object {
        fun from(value: String?): WallpaperKind = entries.firstOrNull {
            it.persisted == value
        } ?: NONE
    }
}

internal data class WallpaperSelection(
    val kind: WallpaperKind,
    val file: File? = null,
) {
    val isCustom: Boolean get() = kind != WallpaperKind.NONE && file != null
}

internal data class WallpaperTone(
    val accent: Int = 0xFF477A9F.toInt(),
    val luminance: Float = 0.35f,
) {
    val dark: Boolean get() = luminance < 0.52f
}

internal data class WallpaperAppearance(
    val followColors: Boolean = true,
    val lightScrim: Float = 0.10f,
    val darkScrim: Float = 0.24f,
)

internal object WallpaperStore {
    private const val PreferencesName = "ribbon_wallpaper"
    private const val KeyKind = "kind"
    private const val KeyFile = "file"
    private const val KeyAccent = "accent"
    private const val KeyLuminance = "luminance"
    private const val KeySavedKind = "saved_kind"
    private const val KeySavedFile = "saved_file"
    private const val KeySavedAccent = "saved_accent"
    private const val KeySavedLuminance = "saved_luminance"
    private const val MaxImportBytes = 80L * 1024L * 1024L
    private val revisions = MutableStateFlow(0)

    val revision: StateFlow<Int> = revisions

    fun current(context: Context): WallpaperSelection {
        val preferences = preferences(context)
        val kind = WallpaperKind.from(preferences.getString(KeyKind, null))
        val name = preferences.getString(KeyFile, null)
        val file = name?.let { File(context.filesDir, "wallpaper/$it") }
        return if (kind != WallpaperKind.NONE && file?.isFile == true && file.length() > 0L) {
            WallpaperSelection(kind, file)
        } else {
            WallpaperSelection(WallpaperKind.NONE)
        }
    }

    fun tone(context: Context): WallpaperTone {
        val preferences = preferences(context)
        return WallpaperTone(
            accent = preferences.getInt(KeyAccent, 0xFF477A9F.toInt()),
            luminance = preferences.getFloat(KeyLuminance, 0.35f),
        )
    }

    @Volatile
    private var defaultTone: WallpaperTone? = null

    /** 默认壁纸也取真实图片颜色；调用方在 IO 线程执行并缓存结果。 */
    fun resolvedTone(context: Context): WallpaperTone {
        if (current(context).isCustom) return tone(context)
        defaultTone?.let { return it }
        val sample = preview(context, WallpaperSelection(WallpaperKind.NONE), 96)
            ?: return tone(context)
        val extracted = extractTone(sample)
        sample.recycle()
        defaultTone = extracted
        return extracted
    }

    fun importWallpaper(context: Context, uri: Uri): Result<WallpaperSelection> = runCatching {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri).orEmpty().lowercase()
        val kind = when {
            mime.startsWith("video/") || listOf(".mp4", ".webm", ".mkv", ".mov").any {
                uri.toString().contains(it, ignoreCase = true)
            } -> WallpaperKind.VIDEO
            mime == "image/gif" || uri.toString().contains(".gif", ignoreCase = true) -> WallpaperKind.GIF
            mime.startsWith("image/") -> WallpaperKind.IMAGE
            else -> throw IllegalArgumentException("请选择图片、GIF 或视频")
        }
        val extension = when (kind) {
            WallpaperKind.VIDEO -> "video"
            WallpaperKind.GIF -> "gif"
            else -> "image"
        }
        val directory = File(context.filesDir, "wallpaper").apply { mkdirs() }
        val temporary = File(directory, "importing.$extension")
        val destination = File(directory, "current.$extension")
        resolver.openInputStream(uri)?.use { input ->
            temporary.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= MaxImportBytes) { "文件超过 80 MB" }
                    output.write(buffer, 0, count)
                }
            }
        } ?: throw IllegalArgumentException("读取文件失败")
        require(temporary.length() > 0L) { "文件内容为空" }
        val sample = preview(temporary, kind)
            ?: throw IllegalArgumentException("无法识别媒体内容")
        val extracted = extractTone(sample)
        sample.recycle()
        if (destination.exists() && !destination.delete()) {
            temporary.delete()
            throw IllegalStateException("替换旧壁纸失败")
        }
        if (!temporary.renameTo(destination)) {
            temporary.copyTo(destination, overwrite = true)
            temporary.delete()
        }
        directory.listFiles()?.forEach { file ->
            if (file != destination && (file.name.startsWith("current.") || file.name.startsWith("importing."))) {
                file.delete()
            }
        }
        preferences(context).edit()
            .putString(KeyKind, kind.persisted)
            .putString(KeyFile, destination.name)
            .putInt(KeyAccent, extracted.accent)
            .putFloat(KeyLuminance, extracted.luminance)
            .putString(KeySavedKind, kind.persisted)
            .putString(KeySavedFile, destination.name)
            .putInt(KeySavedAccent, extracted.accent)
            .putFloat(KeySavedLuminance, extracted.luminance)
            .apply()
        revisions.value++
        WallpaperSelection(kind, destination)
    }.onFailure {
        File(context.filesDir, "wallpaper").listFiles()
            ?.filter { it.name.startsWith("importing.") }
            ?.forEach { it.delete() }
    }

    fun savedCustom(context: Context): WallpaperSelection {
        val preferences = preferences(context)
        val kind = WallpaperKind.from(preferences.getString(KeySavedKind, null))
        val name = preferences.getString(KeySavedFile, null)
        val file = name?.let { File(context.filesDir, "wallpaper/$it") }
        return if (kind != WallpaperKind.NONE && file?.isFile == true && file.length() > 0L) {
            WallpaperSelection(kind, file)
        } else if (kind == WallpaperKind.NONE) {
            // 兼容仅保存当前项的数据。
            val active = current(context)
            if (active.isCustom) active else WallpaperSelection(WallpaperKind.NONE)
        } else {
            WallpaperSelection(WallpaperKind.NONE)
        }
    }

    fun savedTone(context: Context): WallpaperTone {
        val preferences = preferences(context)
        val savedAccent = preferences.getInt(KeySavedAccent, Int.MIN_VALUE)
        if (savedAccent != Int.MIN_VALUE) {
            return WallpaperTone(
                accent = savedAccent,
                luminance = preferences.getFloat(KeySavedLuminance, 0.35f),
            )
        }
        return tone(context)
    }

    fun libraryItems(context: Context): List<WallpaperSelection> = buildList {
        add(WallpaperSelection(WallpaperKind.NONE))
        savedCustom(context).takeIf { it.isCustom }?.let(::add)
    }

    fun applySaved(context: Context) {
        val selection = savedCustom(context)
        if (!selection.isCustom) return
        val tone = savedTone(context)
        preferences(context).edit()
            .putString(KeyKind, selection.kind.persisted)
            .putString(KeyFile, selection.file?.name)
            .putInt(KeyAccent, tone.accent)
            .putFloat(KeyLuminance, tone.luminance)
            .apply()
        revisions.value++
    }

    fun restoreDefault(context: Context) {
        preferences(context).edit()
            .putString(KeyKind, WallpaperKind.NONE.persisted)
            .apply()
        revisions.value++
    }

    fun preview(context: Context, selection: WallpaperSelection, maxSize: Int = 720): Bitmap? {
        if (selection.kind == WallpaperKind.NONE) {
            return decodeResource(context, maxSize)
        }
        val file = selection.file ?: return null
        return preview(file, selection.kind, maxSize)
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences(PreferencesName, Context.MODE_PRIVATE)

    private fun preview(file: File, kind: WallpaperKind, maxSize: Int = 720): Bitmap? = runCatching {
        when (kind) {
            WallpaperKind.VIDEO -> {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    (retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC))
                        ?.let { scaleToFit(it, maxSize) }
                } finally {
                    retriever.release()
                }
            }
            WallpaperKind.IMAGE, WallpaperKind.GIF -> decodeFile(file, maxSize)
            WallpaperKind.NONE -> null
        }
    }.getOrNull()

    private fun decodeFile(file: File, maxSize: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxSize)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
    }

    private fun decodeResource(context: Context, maxSize: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(context.resources, R.drawable.bg_hero, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxSize)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeResource(context.resources, R.drawable.bg_hero, options)
    }

    private fun scaleToFit(bitmap: Bitmap, maxSize: Int): Bitmap {
        val largest = max(bitmap.width, bitmap.height)
        if (largest <= maxSize) return bitmap
        val scale = maxSize.toFloat() / largest
        return Bitmap.createScaledBitmap(
            bitmap,
            max(1, (bitmap.width * scale).toInt()),
            max(1, (bitmap.height * scale).toInt()),
            true,
        ).also { if (it != bitmap) bitmap.recycle() }
    }

    private fun sampleSize(width: Int, height: Int, maxSize: Int): Int {
        var sample = 1
        while (sample < 4096 && max(width, height) / (sample * 2) >= maxSize) sample *= 2
        return sample
    }

    private fun extractTone(source: Bitmap): WallpaperTone {
        val bitmap = scaleToFit(source, 64)
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        var luminance = 0.0
        var red = 0.0
        var green = 0.0
        var blue = 0.0
        var colorWeight = 0.0
        val hsv = FloatArray(3)
        pixels.forEach { color ->
            val alpha = Color.alpha(color) / 255.0
            val r = Color.red(color) / 255.0
            val g = Color.green(color) / 255.0
            val b = Color.blue(color) / 255.0
            luminance += (0.2126 * r + 0.7152 * g + 0.0722 * b) * alpha
            Color.RGBToHSV(Color.red(color), Color.green(color), Color.blue(color), hsv)
            val weight = hsv[1] * alpha * (1.0 - min(0.75, kotlin.math.abs(hsv[2] - 0.5)))
            if (hsv[1] > 0.14 && weight > 0.025) {
                red += Color.red(color) * weight
                green += Color.green(color) * weight
                blue += Color.blue(color) * weight
                colorWeight += weight
            }
        }
        val accent = if (colorWeight > 0.0) {
            Color.rgb(
                (red / colorWeight).toInt().coerceIn(0, 255),
                (green / colorWeight).toInt().coerceIn(0, 255),
                (blue / colorWeight).toInt().coerceIn(0, 255),
            )
        } else {
            val count = pixels.size.coerceAtLeast(1)
            Color.rgb(
                pixels.sumOf { Color.red(it).toLong() }.div(count).toInt(),
                pixels.sumOf { Color.green(it).toLong() }.div(count).toInt(),
                pixels.sumOf { Color.blue(it).toLong() }.div(count).toInt(),
            )
        }
        if (bitmap != source) bitmap.recycle()
        return WallpaperTone(accent, (luminance / pixels.size).toFloat().coerceIn(0f, 1f))
    }
}

internal object WallpaperPreferences {
    private const val PreferencesName = "ribbon_wallpaper_appearance"
    private const val KeyFollow = "follow"
    private const val KeyLightScrim = "light_scrim"
    private const val KeyDarkScrim = "dark_scrim"
    private val revisions = MutableStateFlow(0)

    val revision: StateFlow<Int> = revisions

    fun read(context: Context): WallpaperAppearance {
        val preferences = context.getSharedPreferences(PreferencesName, Context.MODE_PRIVATE)
        return WallpaperAppearance(
            followColors = preferences.getBoolean(KeyFollow, true),
            lightScrim = preferences.getFloat(KeyLightScrim, 0.10f).coerceIn(0f, 0.70f),
            darkScrim = preferences.getFloat(KeyDarkScrim, 0.24f).coerceIn(0f, 0.80f),
        )
    }

    fun update(context: Context, transform: (WallpaperAppearance) -> WallpaperAppearance) {
        val value = transform(read(context))
        context.getSharedPreferences(PreferencesName, Context.MODE_PRIVATE).edit()
            .putBoolean(KeyFollow, value.followColors)
            .putFloat(KeyLightScrim, value.lightScrim.coerceIn(0f, 0.70f))
            .putFloat(KeyDarkScrim, value.darkScrim.coerceIn(0f, 0.80f))
            .apply()
        revisions.value++
    }
}
