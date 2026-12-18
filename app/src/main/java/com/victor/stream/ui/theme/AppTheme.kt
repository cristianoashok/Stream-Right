package com.victor.stream.ui.theme

import android.content.Context
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/**
 * The app's fixed Liquid Glass cinema theme: deep OLED dark with subtle
 * ambient color bleeds, frosted translucent glass surfaces, specular 1px
 * highlights, and vibrant crimson accent.
 */
data class ThemeSpec(
    val id: String,
    val label: String,
    val accent: Color,
    val accentDeep: Color,
    val onAccent: Color,
    val background: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val glass: Color,
    val glassElevated: Color,
    val glassBorder: Color,
    val glassHighlight: Color,
    val textPrimary: Color = Color.White,
    val textSecondary: Color = Color(0xFFB8BCC8),
    val textFaint: Color = Color(0xFF828796)
) {
    /** Accent gradient for filled buttons / selected pills. */
    val accentGradient: Brush
        get() = Brush.linearGradient(colors = listOf(accent, Color(0xFFE50914), accentDeep))

    /** Glossy white gradient for primary Play / active pill indicators. */
    val whiteGlossGradient: Brush
        get() = Brush.verticalGradient(colors = listOf(Color.White, Color(0xFFEAECEF)))
}

object AppTheme {
    /** The single app-wide Liquid Glass theme. */
    val c: ThemeSpec = ThemeSpec(
        id = "stream",
        label = "Stream",
        accent = Color(0xFFFF2438),
        accentDeep = Color(0xFFB20710),
        onAccent = Color.White,
        background = Color(0xFF050508),
        surface = Color(0xB814141A),
        surfaceHigh = Color(0xCC1E1E26),
        glass = Color(0x9918181E),
        glassElevated = Color(0xCC22222A),
        glassBorder = Color(0x29FFFFFF),
        glassHighlight = Color(0x38FFFFFF)
    )

    /** Kept for call-site compatibility; the theme is fixed. */
    fun init(@Suppress("UNUSED_PARAMETER") context: Context) = Unit
}
