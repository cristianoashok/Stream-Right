package com.victor.stream.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.victor.stream.ui.theme.AppTheme

// ==========================================
// LIQUID GLASS DESIGN TOKENS & SPRING PHYSICS
// Matches cubic-bezier(0.34, 1.56, 0.64, 1) tactile bounce in Compose.
// ==========================================

val LiquidSpringFloat = spring<Float>(
    dampingRatio = 0.62f,
    stiffness = 420f
)

val LiquidSpringDp = spring<Dp>(
    dampingRatio = 0.66f,
    stiffness = 400f
)

val LiquidSpringColor = spring<Color>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 380f
)

/** Specular 1px glass border brush (brighter at top edge, soft fade at bottom). */
fun liquidGlassBorderBrush(strong: Boolean = false): Brush = Brush.verticalGradient(
    colors = if (strong) {
        listOf(Color(0x52FFFFFF), Color(0x28FFFFFF), Color(0x16FFFFFF))
    } else {
        listOf(Color(0x3BFFFFFF), Color(0x1CFFFFFF), Color(0x10FFFFFF))
    }
)

/**
 * Translucent frosted glass surface with layered drop shadow, specular top
 * sheen, and crisp 1px inner highlight border.
 */
fun Modifier.liquidGlass(
    shape: Shape,
    elevated: Boolean = false,
    elevation: Dp = if (elevated) 18.dp else 10.dp,
    borderWidth: Dp = 1.dp
): Modifier = this
    .shadow(
        elevation = elevation,
        shape = shape,
        ambientColor = Color(0xAA000000),
        spotColor = Color(0xCC000000)
    )
    .clip(shape)
    .background(
        Brush.verticalGradient(
            colors = if (elevated) {
                listOf(Color(0xD9282832), Color(0xCC1B1B22))
            } else {
                listOf(Color(0xB8202028), Color(0xA614141A))
            }
        )
    )
    .drawBehind {
        // Subtle top-edge inner specular sheen
        drawRect(
            brush = Brush.verticalGradient(
                0f to Color(0x1FFFFFFF),
                0.28f to Color.Transparent
            )
        )
    }
    .border(borderWidth, liquidGlassBorderBrush(elevated), shape)

/** Glossy white capsule fill with crisp specular highlight and soft shadow. */
fun Modifier.whiteGlossPill(
    shape: Shape,
    elevation: Dp = 12.dp
): Modifier = this
    .shadow(
        elevation = elevation,
        shape = shape,
        ambientColor = Color(0x55FFFFFF),
        spotColor = Color(0xCC000000)
    )
    .clip(shape)
    .background(AppTheme.c.whiteGlossGradient)
    .border(1.dp, Color(0xE6FFFFFF), shape)

/** Vibrant crimson accent glass pill with soft accent glow. */
fun Modifier.accentGlassPill(
    shape: Shape,
    elevation: Dp = 12.dp
): Modifier = this
    .shadow(
        elevation = elevation,
        shape = shape,
        ambientColor = Color(0x73FF2438),
        spotColor = Color(0x99E50914)
    )
    .clip(shape)
    .background(AppTheme.c.accentGradient)
    .border(1.dp, Color(0x47FFFFFF), shape)

/**
 * Tactile press-and-release spring compression on phone touch/click.
 * Compresses to [pressedScale] on press and bounces back with [LiquidSpringFloat].
 */
fun Modifier.springPress(
    enabled: Boolean = true,
    pressedScale: Float = 0.93f,
    onClick: (() -> Unit)? = null
): Modifier = composed {
    val isTv = rememberIsTv()
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed && enabled && !isTv) pressedScale else 1f,
        animationSpec = LiquidSpringFloat,
        label = "springPressScale"
    )
    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .then(
            if (onClick != null) {
                Modifier.clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onClick = onClick
                )
            } else {
                Modifier
            }
        )
}

/**
 * Deep OLED backdrop with soft ambient color bleeds behind translucent glass
 * chrome (crimson top-left, midnight blue mid-right, subtle violet base).
 */
@Composable
fun AmbientBackdrop(
    primaryColor: Color = AppTheme.c.accent,
    secondaryColor: Color = Color(0xFF2563EB),
    modifier: Modifier = Modifier
) {
    val bg = AppTheme.c.background
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(bg)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(primaryColor.copy(alpha = 0.22f), Color.Transparent),
                    center = Offset(size.width * 0.14f, size.height * 0.08f),
                    radius = size.maxDimension * 0.55f
                ),
                center = Offset(size.width * 0.14f, size.height * 0.08f),
                radius = size.maxDimension * 0.55f
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(secondaryColor.copy(alpha = 0.14f), Color.Transparent),
                    center = Offset(size.width * 0.92f, size.height * 0.42f),
                    radius = size.maxDimension * 0.48f
                ),
                center = Offset(size.width * 0.92f, size.height * 0.42f),
                radius = size.maxDimension * 0.48f
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0xFF7C3AED).copy(alpha = 0.10f), Color.Transparent),
                    center = Offset(size.width * 0.25f, size.height * 0.95f),
                    radius = size.maxDimension * 0.46f
                ),
                center = Offset(size.width * 0.25f, size.height * 0.95f),
                radius = size.maxDimension * 0.46f
            )
        }
    }
}
