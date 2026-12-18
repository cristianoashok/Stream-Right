package com.victor.stream.ui

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// ==========================================
// TV REMOTE (D-PAD) FOCUS HELPERS
// Liquid Glass spring focus highlight with glossy diagonal light-sweep shimmer.
// ==========================================

/** Colour of the focus ring drawn around whatever the remote is currently on. */
val TvFocusColor = Color.White

/** True when the app is running on an Android TV / Google TV device. */
fun isTvDevice(context: Context): Boolean {
    val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    return uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
}

@Composable
fun rememberIsTv(): Boolean {
    val context = LocalContext.current
    return remember(context) { isTvDevice(context) }
}

/**
 * Draws a glowing specular glass ring, runs a glossy diagonal shimmer sweep,
 * and smoothly scales with spring physics while focused on TV.
 */
fun Modifier.tvFocusHighlight(
    shape: Shape = RoundedCornerShape(18.dp),
    focusedScale: Float = 1.08f,
    borderWidth: Dp = 2.dp
): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (focused) focusedScale else 1f,
        animationSpec = LiquidSpringFloat,
        label = "tvFocusScale"
    )
    val sweepProgress = remember { Animatable(-0.6f) }
    LaunchedEffect(focused) {
        if (focused) {
            sweepProgress.snapTo(-0.6f)
            sweepProgress.animateTo(
                targetValue = 1.6f,
                animationSpec = tween(durationMillis = 720, easing = FastOutSlowInEasing)
            )
        } else {
            sweepProgress.snapTo(-0.6f)
        }
    }

    this
        .onFocusChanged { focused = it.hasFocus }
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .then(
            if (focused) {
                Modifier
                    .shadow(
                        elevation = 16.dp,
                        shape = shape,
                        ambientColor = Color(0x66FF2438),
                        spotColor = Color(0x88FFFFFF)
                    )
                    .clip(shape)
                    .drawWithContent {
                        drawContent()
                        val p = sweepProgress.value
                        if (p > -0.55f && p < 1.55f) {
                            val startX = size.width * p
                            drawRect(
                                brush = Brush.linearGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        Color(0x4DFFFFFF),
                                        Color(0x14FFFFFF),
                                        Color.Transparent
                                    ),
                                    start = Offset(startX - size.width * 0.35f, 0f),
                                    end = Offset(startX + size.width * 0.35f, size.height)
                                )
                            )
                        }
                    }
                    .border(
                        width = borderWidth,
                        brush = Brush.linearGradient(
                            colors = listOf(Color(0xF2FFFFFF), Color(0x99FFFFFF), Color(0xD9FF2438))
                        ),
                        shape = shape
                    )
            } else {
                Modifier
            }
        )
}

/**
 * Remembers which poster on the home screen should receive focus next
 * (the first poster on launch, or the poster you opened when you come back).
 */
class TvFocusMemory {
    /** Key of the poster that should grab focus as soon as it appears. */
    var pendingKey by mutableStateOf<String?>(FIRST_ITEM)

    /** Key of the poster that most recently had focus. */
    var lastFocusedKey: String? = null

    /** True while the Home screen is resumed (not navigating away or covered). */
    var isResumed by mutableStateOf(true)

    /** Incremented on Home ON_RESUME so remembered TV focus re-applies cleanly after Back. */
    var resumeTick by mutableIntStateOf(0)

    companion object {
        const val FIRST_ITEM = "__first_item__"
    }
}

/**
 * Lets the player screen see remote-control key presses before anything else does.
 * MainActivity.dispatchKeyEvent() forwards every key here first.
 */
object RemoteKeyRouter {
    @Volatile
    var playerHandler: ((android.view.KeyEvent) -> Boolean)? = null
}
