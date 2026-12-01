package com.ribbon.gateway.ui.core.wallpaper

import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.AnimatedImageDrawable
import android.media.MediaPlayer
import android.os.Build
import android.view.Surface
import android.view.TextureView
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun WallpaperMedia(
    selection: WallpaperSelection,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
) {
    val context = LocalContext.current
    val file = selection.file
    Box(modifier) {
        if (!selection.isCustom || file == null) {
            DefaultWallpaperImage(Modifier.fillMaxSize())
        } else when (selection.kind) {
            WallpaperKind.VIDEO -> {
                DefaultWallpaperImage(Modifier.fillMaxSize())
                key(file.absolutePath, file.lastModified(), file.length(), animate) {
                    VideoWallpaper(file, animate, Modifier.fillMaxSize())
                }
            }
            WallpaperKind.GIF -> {
                DefaultWallpaperImage(Modifier.fillMaxSize())
                key(file.absolutePath, file.lastModified(), file.length(), animate) {
                    GifWallpaper(file, animate, Modifier.fillMaxSize())
                }
            }
            WallpaperKind.IMAGE -> StaticWallpaper(file, Modifier.fillMaxSize())
            WallpaperKind.NONE -> DefaultWallpaperImage(Modifier.fillMaxSize())
        }
    }
}

@Composable
internal fun DefaultWallpaperImage(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val window = LocalWindowInfo.current
    val width = window.containerSize.width
    val height = window.containerSize.height
    val bitmap by produceState<ImageBitmap?>(null, context, width, height) {
        value = withContext(Dispatchers.IO) {
            WallpaperStore.preview(
                context,
                WallpaperSelection(WallpaperKind.NONE),
                maxSize = maxOf(width, height).coerceAtLeast(720),
            )?.asImageBitmap()
        }
    }
    bitmap?.let {
        Image(
            bitmap = it,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    }
}

@Composable
private fun StaticWallpaper(file: java.io.File, modifier: Modifier) {
    val context = LocalContext.current
    val window = LocalWindowInfo.current
    val width = window.containerSize.width
    val height = window.containerSize.height
    val requestKey = file.absolutePath + "@" + file.lastModified()
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var bitmapKey by remember { mutableStateOf<String?>(null) }
    var loading by remember(requestKey) { mutableStateOf(true) }
    LaunchedEffect(file.absolutePath, file.lastModified(), file.length(), width, height) {
        if (bitmapKey != requestKey) {
            bitmap = null
            bitmapKey = requestKey
        }
        loading = true
        val decoded = runCatching {
            withContext(Dispatchers.IO) {
                WallpaperStore.preview(
                    context,
                    WallpaperSelection(WallpaperKind.IMAGE, file),
                    maxSize = maxOf(width, height).coerceAtLeast(720),
                )?.asImageBitmap()
            }
        }.getOrNull()
        bitmap = decoded
        bitmapKey = requestKey
        loading = false
    }
    val current = bitmap.takeIf { bitmapKey == requestKey }
    when {
        current != null -> Image(
            bitmap = current,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
        loading -> Box(modifier.background(com.ribbon.gateway.ui.core.WbTheme.colors.bg))
        else -> DefaultWallpaperImage(modifier)
    }
}

@Composable
private fun GifWallpaper(file: java.io.File, animate: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val imageView = remember { mutableStateOf<ImageView?>(null) }
    fun updatePlayback() {
        val drawable = imageView.value?.drawable as? AnimatedImageDrawable ?: return
        if (animate && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            drawable.start()
        } else {
            drawable.stop()
        }
    }
    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            ImageView(viewContext).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                imageView.value = this
            }
        },
        update = {
            imageView.value = it
            updatePlayback()
        },
    )
    LaunchedEffect(file.absolutePath, file.lastModified(), file.length(), animate) {
        imageView.value?.setImageDrawable(null)
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    fun decode(allocator: Int) = ImageDecoder.decodeDrawable(
                        ImageDecoder.createSource(file),
                    ) { decoder, info, _ ->
                        decoder.allocator = allocator
                        val largest = maxOf(info.size.width, info.size.height)
                        if (largest > 1280) {
                            val ratio = 1280f / largest
                            decoder.setTargetSize(
                                (info.size.width * ratio).toInt().coerceAtLeast(1),
                                (info.size.height * ratio).toInt().coerceAtLeast(1),
                            )
                        }
                    }
                    runCatching { decode(ImageDecoder.ALLOCATOR_HARDWARE) }
                        .getOrElse { decode(ImageDecoder.ALLOCATOR_SOFTWARE) }
                } else {
                    WallpaperStore.preview(context, WallpaperSelection(WallpaperKind.GIF, file))
                        ?.let { android.graphics.drawable.BitmapDrawable(context.resources, it) }
                }
            }.getOrNull()
        }
        if (decoded is AnimatedImageDrawable) decoded.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
        imageView.value?.setImageDrawable(decoded)
        updatePlayback()
    }
    DisposableEffect(lifecycleOwner, file, animate) {
        val observer = LifecycleEventObserver { _, _ -> updatePlayback() }
        lifecycleOwner.lifecycle.addObserver(observer)
        updatePlayback()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            (imageView.value?.drawable as? AnimatedImageDrawable)?.stop()
            imageView.value?.setImageDrawable(null)
            imageView.value = null
        }
    }
}

@Composable
private fun VideoWallpaper(file: java.io.File, animate: Boolean, modifier: Modifier) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var player: MediaPlayer? = null
    var surface: Surface? = null
    var textureView: TextureView? = null
    var videoWidth = 0
    var videoHeight = 0
    var started = false
    fun updatePlayback() {
        val media = player ?: return
        runCatching {
            if (started && animate && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                if (!media.isPlaying) media.start()
            } else if (media.isPlaying) {
                media.pause()
            }
        }
    }
    fun updateCrop(view: TextureView) {
        if (videoWidth <= 0 || videoHeight <= 0 || view.width <= 0 || view.height <= 0) return
        val scale = maxOf(
            view.width.toFloat() / videoWidth,
            view.height.toFloat() / videoHeight,
        )
        val matrix = Matrix()
        matrix.setScale(scale, scale, view.width / 2f, view.height / 2f)
        view.setTransform(matrix)
    }
    fun releasePlayer() {
        runCatching { player?.release() }
        runCatching { surface?.release() }
        player = null
        surface = null
        started = false
    }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            TextureView(context).apply {
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                        releasePlayer()
                        runCatching {
                            val media = MediaPlayer()
                            val output = Surface(texture)
                            surface = output
                            player = media
                            media.setSurface(output)
                            media.setDataSource(file.absolutePath)
                            media.isLooping = true
                            media.setVolume(0f, 0f)
                            media.setOnVideoSizeChangedListener { _, w, h ->
                                videoWidth = w
                                videoHeight = h
                                updateCrop(this@apply)
                            }
                            media.setOnPreparedListener {
                                started = true
                                updatePlayback()
                            }
                            media.setOnErrorListener { _, _, _ ->
                                started = false
                                true
                            }
                            media.prepareAsync()
                        }.onFailure { releasePlayer() }
                    }

                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                        updateCrop(this@apply)
                    }

                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        releasePlayer()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                }
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateCrop(this) }
                textureView = this
            }
        },
        update = {
            textureView = it
            updatePlayback()
        },
    )
    DisposableEffect(lifecycleOwner, file, animate) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) releasePlayer() else updatePlayback()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        updatePlayback()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            releasePlayer()
            textureView?.surfaceTextureListener = null
            textureView = null
        }
    }
}
