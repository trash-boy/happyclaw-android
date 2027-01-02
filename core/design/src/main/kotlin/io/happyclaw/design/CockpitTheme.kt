package io.happyclaw.design

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Scoped to cockpit content so the appearance picker and other routes keep the selected palette. */
object CockpitTokens {
    val borderWidth = 1.dp
    val accent = Color(0xFF18D2C4)
    val drivingOnAccent = Color(0xFF041514)
    val drivingKeyHeight = 88.dp
    // The mockup's foreground measures 9.85:1. A slightly deeper tint clears 10:1 on cyan.
    val onAccent = Color(0xFF041211)
    val warningBackground = Color(0xFF2B1912)
    val warningBorder = Color(0xFF8C4623)

    val obsidian = HappyClawColorTokens(
        canvas = Color(0xFF080B10),
        surface = Color(0xFF101620),
        elevated = Color(0xFF161E2C),
        codeBackground = Color(0xFF080B10),
        userBubble = Color(0xFF132A34),
        accent = accent,
        accentSoft = accent.copy(alpha = .14f),
        textPrimary = Color(0xFFF3F6FA),
        textSecondary = Color(0xFFB8C4D6),
        textMuted = Color(0xFF8A9AB2),
        border = Color(0xFF263346),
        success = Color(0xFF4ADE80),
        warning = Color(0xFFFFB088),
        danger = Color(0xFFF87171),
        isDark = true,
    )

    fun resolve(theme: HappyClawColorTokens, carMode: Boolean): HappyClawColorTokens =
        if (carMode && theme.isDark) obsidian else theme
}

val LocalCockpitColors = staticCompositionLocalOf { CockpitTokens.obsidian }

/** SP keeps Android font scaling in addition to the user's in-app size preference. */
@Immutable
class CockpitTypography(font: FontFamily = FontFamily.Default, scale: Float = 1f) {
    val readingBody = TextStyle(fontFamily = font, fontSize = 18.sp * scale, lineHeight = 28.sp * scale)
    val cardTitle = TextStyle(
        fontFamily = font, fontSize = 20.sp * scale, lineHeight = 28.sp * scale, fontWeight = FontWeight.Bold,
    )
    val briefingPoint = TextStyle(fontFamily = font, fontSize = 20.sp * scale, lineHeight = 31.sp * scale)
    val drivingConclusion = TextStyle(
        fontFamily = font, fontSize = 24.sp * scale, lineHeight = 36.sp * scale, fontWeight = FontWeight.Bold,
    )
    val instrumentNumber = TextStyle(
        fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum", fontWeight = FontWeight.ExtraBold,
        fontSize = 28.sp * scale, lineHeight = 34.sp * scale,
    )
}

val LocalCockpitTypography = staticCompositionLocalOf { CockpitTypography() }
