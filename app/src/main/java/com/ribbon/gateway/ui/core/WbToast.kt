package com.ribbon.gateway.ui.core

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

internal data class ToastRequest(val message: String, val id: Long)

internal class ToastSink {
    var current by mutableStateOf<ToastRequest?>(null)
        private set
    private var seq = 0L

    fun show(message: String) {
        seq += 1
        current = ToastRequest(message, seq)
    }

    fun clear(id: Long) {
        if (current?.id == id) current = null
    }
}

internal val LocalWbToast = staticCompositionLocalOf<ToastSink?> { null }

object WbToastBridge {
    @Volatile
    var sink: ((String) -> Unit)? = null

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    fun tryShow(message: String): Boolean {
        val s = sink ?: return false
        mainHandler.post { runCatching { s(message) } }
        return true
    }

    fun showSystemToast(context: Context, message: String, duration: Int) {
        mainHandler.post {
            runCatching {
                android.widget.Toast.makeText(
                    context.applicationContext, message, duration).show()
            }
        }
    }
}

@Composable
fun WbToastHost(content: @Composable () -> Unit) {
    val sink = remember { ToastSink() }
    androidx.compose.runtime.DisposableEffect(sink) {
        val installed: (String) -> Unit = { msg -> sink.show(msg) }
        WbToastBridge.sink = installed
        onDispose {
            if (WbToastBridge.sink === installed) WbToastBridge.sink = null
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalWbToast provides sink) {
        Box(Modifier.fillMaxSize()) {
            content()
            WbToastOverlay(sink)
        }
    }
}

@Composable
private fun BoxScope.WbToastOverlay(sink: ToastSink) {
    val colors = WbTheme.colors
    val dimens = WbTheme.dimens
    val req = sink.current

    LaunchedEffect(req?.id) {
        val id = req?.id ?: return@LaunchedEffect
        delay(2200)
        sink.clear(id)
    }

    AnimatedVisibility(
        visible = req != null,
        enter = if (WbTheme.reduceMotion) fadeIn(animationSpec = androidx.compose.animation.core.snap())
        else fadeIn() + slideInVertically { it / 3 },
        exit = if (WbTheme.reduceMotion) fadeOut(animationSpec = androidx.compose.animation.core.snap())
        else fadeOut() + slideOutVertically { it / 3 },
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = dimens.navFloatSpace + dimens.md)
            .padding(horizontal = dimens.pageMargin),
    ) {
        com.ribbon.gateway.ui.core.components.GlassSurface(
            backdrop = LocalGlassBackdrop.current,
            shape = WbShapes.pill(),
            tint = colors.card,
            modifier = Modifier.widthIn(max = 420.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = dimens.lg, vertical = dimens.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = req?.message.orEmpty(),
                    color = colors.textPrimary,
                    style = WbTheme.type.label,
                    textAlign = TextAlign.Center,
                    maxLines = 4,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
    }
}
