package io.happyclaw.design

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import io.happyclaw.domain.*

data class HappyClawColorTokens(
    val canvas: Color,
    val surface: Color,
    val elevated: Color,
    val codeBackground: Color,
    val userBubble: Color,
    val accent: Color,
    val accentSoft: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val border: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    val isDark: Boolean,
    val cardCornerRadius: Dp = 14.dp,
    val bubbleCornerRadius: Dp = 18.dp,
    val borderOpacity: Float = 0.85f,
) {
    val subtleBorder: Color
        get() = border.copy(alpha = if (isDark) borderOpacity * 0.70f else borderOpacity)

    companion object {
        fun resolve(scheme: HappyClawColorScheme, isDark: Boolean): HappyClawColorTokens {
            val base =
                when (scheme to isDark) {
                HappyClawColorScheme.orange to false ->
                    HappyClawColorTokens(
                        canvas = Color(0xFFFAF9F5),
                        surface = Color(0xFFF0EEE6),
                        elevated = Color(0xFFFDFCFA),
                        codeBackground = Color(0xFFEDEAE0),
                        userBubble = Color(0xFFEFECE3),
                        accent = Color(0xFFC96442),
                        accentSoft = Color(0xFFC96442).copy(alpha = 0.13f),
                        textPrimary = Color(0xFF141413),
                        textSecondary = Color(0xFF4B4843),
                        textMuted = Color(0xFF78736C),
                        border = Color(0xFFE1DFD8),
                        success = Color(0xFF2E7D5B),
                        warning = Color(0xFFB45309),
                        danger = Color(0xFFC53B3B),
                        isDark = false,
                    )
                HappyClawColorScheme.orange to true ->
                    HappyClawColorTokens(
                        canvas = Color(0xFF1A1917),
                        surface = Color(0xFF252320),
                        elevated = Color(0xFF2E2B27),
                        codeBackground = Color(0xFF141311),
                        userBubble = Color(0xFF322E2A),
                        accent = Color(0xFFDF7B54),
                        accentSoft = Color(0xFFDF7B54).copy(alpha = 0.18f),
                        textPrimary = Color(0xFFF6F4EE),
                        textSecondary = Color(0xFFCFCAC0),
                        textMuted = Color(0xFF9B958C),
                        border = Color(0xFF3A3631),
                        success = Color(0xFF4ADE80),
                        warning = Color(0xFFFBBF24),
                        danger = Color(0xFFF87171),
                        isDark = true,
                    )
                HappyClawColorScheme.teal to false ->
                    HappyClawColorTokens(
                        canvas = Color(0xFFF8FAFC),
                        surface = Color(0xFFEFF4F8),
                        elevated = Color(0xFFFFFFFF),
                        codeBackground = Color(0xFFE8EFF5),
                        userBubble = Color(0xFFE6F4F1),
                        accent = Color(0xFF0D9488),
                        accentSoft = Color(0xFF0D9488).copy(alpha = 0.12f),
                        textPrimary = Color(0xFF0F172A),
                        textSecondary = Color(0xFF334155),
                        textMuted = Color(0xFF64748B),
                        border = Color(0xFFDCE4EC),
                        success = Color(0xFF0F9D58),
                        warning = Color(0xFFD97706),
                        danger = Color(0xFFDC2626),
                        isDark = false,
                    )
                HappyClawColorScheme.teal to true ->
                    HappyClawColorTokens(
                        canvas = Color(0xFF0F172A),
                        surface = Color(0xFF172236),
                        elevated = Color(0xFF1E293B),
                        codeBackground = Color(0xFF0A1120),
                        userBubble = Color(0xFF16333B),
                        accent = Color(0xFF2DD4BF),
                        accentSoft = Color(0xFF2DD4BF).copy(alpha = 0.16f),
                        textPrimary = Color(0xFFF8FAFC),
                        textSecondary = Color(0xFFCBD5E1),
                        textMuted = Color(0xFF94A3B8),
                        border = Color(0xFF2B3A52),
                        success = Color(0xFF34D399),
                        warning = Color(0xFFFBBF24),
                        danger = Color(0xFFF87171),
                        isDark = true,
                    )
                HappyClawColorScheme.neutral to false ->
                    HappyClawColorTokens(
                        canvas = Color(0xFFFAFAFA),
                        surface = Color(0xFFF2F2F4),
                        elevated = Color(0xFFFFFFFF),
                        codeBackground = Color(0xFFEBEBEF),
                        userBubble = Color(0xFFECECEE),
                        accent = Color(0xFF18181B),
                        accentSoft = Color(0xFF18181B).copy(alpha = 0.09f),
                        textPrimary = Color(0xFF111113),
                        textSecondary = Color(0xFF3F3F46),
                        textMuted = Color(0xFF71717A),
                        border = Color(0xFFE4E4E7),
                        success = Color(0xFF16A34A),
                        warning = Color(0xFFCA8A04),
                        danger = Color(0xFFDC2626),
                        isDark = false,
                    )
                HappyClawColorScheme.neutral to true ->
                    HappyClawColorTokens(
                        canvas = Color(0xFF0C0C0E),
                        surface = Color(0xFF16161A),
                        elevated = Color(0xFF1F1F24),
                        codeBackground = Color(0xFF08080A),
                        userBubble = Color(0xFF27272D),
                        accent = Color(0xFFF4F4F5),
                        accentSoft = Color(0xFFF4F4F5).copy(alpha = 0.14f),
                        textPrimary = Color(0xFFFAFAFA),
                        textSecondary = Color(0xFFD4D4D8),
                        textMuted = Color(0xFFA1A1AA),
                        border = Color(0xFF2E2E35),
                        success = Color(0xFF4ADE80),
                        warning = Color(0xFFFACC15),
                        danger = Color(0xFFF87171),
                        isDark = true,
                    )
                HappyClawColorScheme.paper to false ->
                    HappyClawColorTokens(
                        canvas = Color(0xFFF8F4EC),
                        surface = Color(0xFFEFE9DD),
                        elevated = Color(0xFFFCF9F3),
                        codeBackground = Color(0xFFE9E1D2),
                        userBubble = Color(0xFFEAE2D3),
                        accent = Color(0xFF8F5213),
                        accentSoft = Color(0xFF8F5213).copy(alpha = 0.12f),
                        textPrimary = Color(0xFF2A2520),
                        textSecondary = Color(0xFF584F45),
                        textMuted = Color(0xFF7A7065),
                        border = Color(0xFFE2DACB),
                        success = Color(0xFF2A7349),
                        warning = Color(0xFFA66314),
                        danger = Color(0xFFB83C38),
                        isDark = false,
                    )
                HappyClawColorScheme.paper to true ->
                    HappyClawColorTokens(
                        canvas = Color(0xFF1F1E1C),
                        surface = Color(0xFF2A2926),
                        elevated = Color(0xFF33312D),
                        codeBackground = Color(0xFF171614),
                        userBubble = Color(0xFF35322C),
                        accent = Color(0xFFE0A25E),
                        accentSoft = Color(0xFFE0A25E).copy(alpha = 0.18f),
                        textPrimary = Color(0xFFF1EEE8),
                        textSecondary = Color(0xFFC7C2B8),
                        textMuted = Color(0xFF9B968C),
                        border = Color(0xFF3C3933),
                        success = Color(0xFF58C98A),
                        warning = Color(0xFFF4BE71),
                        danger = Color(0xFFF87171),
                        isDark = true,
                    )
                HappyClawColorScheme.midnight to false ->
                    HappyClawColorTokens(
                        canvas = Color(0xFFF5F7FC),
                        surface = Color(0xFFE9EDF7),
                        elevated = Color(0xFFFFFFFF),
                        codeBackground = Color(0xFFE2E8F5),
                        userBubble = Color(0xFFE4EAFB),
                        accent = Color(0xFF3558E8),
                        accentSoft = Color(0xFF3558E8).copy(alpha = 0.12f),
                        textPrimary = Color(0xFF12172A),
                        textSecondary = Color(0xFF414B69),
                        textMuted = Color(0xFF646E8A),
                        border = Color(0xFFD9DFEE),
                        success = Color(0xFF18794E),
                        warning = Color(0xFFB45309),
                        danger = Color(0xFFDC2626),
                        isDark = false,
                    )
                HappyClawColorScheme.midnight to true ->
                    HappyClawColorTokens(
                        canvas = Color(0xFF080B1F),
                        surface = Color(0xFF121734),
                        elevated = Color(0xFF1A2044),
                        codeBackground = Color(0xFF050716),
                        userBubble = Color(0xFF1B2452),
                        accent = Color(0xFF6E8BFF),
                        accentSoft = Color(0xFF6E8BFF).copy(alpha = 0.18f),
                        textPrimary = Color(0xFFEEF0FA),
                        textSecondary = Color(0xFFBAC0DC),
                        textMuted = Color(0xFF8F95B5),
                        border = Color(0xFF23294E),
                        success = Color(0xFF4ADE80),
                        warning = Color(0xFFFBBF24),
                        danger = Color(0xFFF87171),
                        isDark = true,
                    )
                HappyClawColorScheme.ocean to false ->
                    HappyClawColorTokens(
                        canvas = Color(0xFFF3F8FA),
                        surface = Color(0xFFE4F0F5),
                        elevated = Color(0xFFFFFFFF),
                        codeBackground = Color(0xFFDCEBF2),
                        userBubble = Color(0xFFDFEEF5),
                        accent = Color(0xFF0F6A9C),
                        accentSoft = Color(0xFF0F6A9C).copy(alpha = 0.12f),
                        textPrimary = Color(0xFF11262F),
                        textSecondary = Color(0xFF39525E),
                        textMuted = Color(0xFF5A727E),
                        border = Color(0xFFD0E2EA),
                        success = Color(0xFF16794B),
                        warning = Color(0xFFB45309),
                        danger = Color(0xFFC53B3B),
                        isDark = false,
                    )
                HappyClawColorScheme.ocean to true ->
                    HappyClawColorTokens(
                        canvas = Color(0xFF08141B),
                        surface = Color(0xFF102029),
                        elevated = Color(0xFF162B36),
                        codeBackground = Color(0xFF050E13),
                        userBubble = Color(0xFF14303F),
                        accent = Color(0xFF56B4E6),
                        accentSoft = Color(0xFF56B4E6).copy(alpha = 0.18f),
                        textPrimary = Color(0xFFE6F2F7),
                        textSecondary = Color(0xFFB1C8D3),
                        textMuted = Color(0xFF86A0AD),
                        border = Color(0xFF1E3440),
                        success = Color(0xFF4ADE80),
                        warning = Color(0xFFFBBF24),
                        danger = Color(0xFFF87171),
                        isDark = true,
                    )
                HappyClawColorScheme.iris to false ->
                    HappyClawColorTokens(
                        canvas = Color(0xFFF8F5FC),
                        surface = Color(0xFFEEE8F7),
                        elevated = Color(0xFFFFFFFF),
                        codeBackground = Color(0xFFE7DFF4),
                        userBubble = Color(0xFFEAE2F8),
                        accent = Color(0xFF6D3FC8),
                        accentSoft = Color(0xFF6D3FC8).copy(alpha = 0.12f),
                        textPrimary = Color(0xFF211A33),
                        textSecondary = Color(0xFF4D4366),
                        textMuted = Color(0xFF706689),
                        border = Color(0xFFE0D8EF),
                        success = Color(0xFF1F7A4C),
                        warning = Color(0xFFB45309),
                        danger = Color(0xFFC53B3B),
                        isDark = false,
                    )
                HappyClawColorScheme.iris to true ->
                    HappyClawColorTokens(
                        canvas = Color(0xFF100C1C),
                        surface = Color(0xFF1C162C),
                        elevated = Color(0xFF261F3B),
                        codeBackground = Color(0xFF0A0714),
                        userBubble = Color(0xFF292044),
                        accent = Color(0xFFA98BF5),
                        accentSoft = Color(0xFFA98BF5).copy(alpha = 0.18f),
                        textPrimary = Color(0xFFEFEAF8),
                        textSecondary = Color(0xFFC2B9D8),
                        textMuted = Color(0xFF9C92B5),
                        border = Color(0xFF302849),
                        success = Color(0xFF4ADE80),
                        warning = Color(0xFFFBBF24),
                        danger = Color(0xFFF87171),
                        isDark = true,
                    )
                else -> error("Unregistered HappyClaw palette")
            }
            return base.copy(
                cardCornerRadius = scheme.cardCornerRadius.toFloat().dp,
                bubbleCornerRadius = scheme.bubbleCornerRadius.toFloat().dp,
                borderOpacity = scheme.borderOpacity.toFloat(),
            )
        }
    }

    fun shapes(): Shapes =
        Shapes(
            extraSmall = RoundedCornerShape(maxOf(cardCornerRadius - 6.dp, 6.dp)),
            small = RoundedCornerShape(maxOf(cardCornerRadius - 4.dp, 8.dp)),
            medium = RoundedCornerShape(cardCornerRadius),
            large = RoundedCornerShape(bubbleCornerRadius),
            extraLarge = RoundedCornerShape(bubbleCornerRadius + 8.dp),
        )

    fun colorScheme(): ColorScheme {
        // Match HappyClawPalette.onAccent, including the dark monochrome exception.
        val onAccent = if (isDark && accent == Color(0xFFF4F4F5)) Color(0xFF0C0C0E) else Color.White
        val base = if (isDark) darkColorScheme() else lightColorScheme()
        val outlineColor = lerp(border, textMuted, if (isDark) 0.30f else 0.35f)
        val outlineVariantColor = subtleBorder
        val surfaceContainerLowest = if (isDark) codeBackground else elevated
        val surfaceContainerLow = if (isDark) lerp(canvas, surface, 0.55f) else lerp(canvas, surface, 0.50f)
        val surfaceContainer = surface
        val surfaceContainerHigh = if (isDark) elevated else lerp(surface, border, 0.35f)
        val surfaceContainerHighest = if (isDark) lerp(elevated, border, 0.55f) else lerp(surface, border, 0.70f)
        val surfaceDim = if (isDark) codeBackground else lerp(surface, border, 0.85f)
        val surfaceBright = if (isDark) lerp(elevated, border, 0.85f) else elevated
        return base.copy(
            primary = accent,
            onPrimary = onAccent,
            primaryContainer = accentSoft,
            onPrimaryContainer = textPrimary,
            secondary = textSecondary,
            onSecondary = canvas,
            secondaryContainer = userBubble,
            onSecondaryContainer = textPrimary,
            tertiary = success,
            onTertiary = canvas,
            tertiaryContainer = surface,
            onTertiaryContainer = textPrimary,
            background = canvas,
            onBackground = textPrimary,
            surface = surface,
            onSurface = textPrimary,
            surfaceVariant = elevated,
            onSurfaceVariant = textSecondary,
            surfaceTint = accent,
            outline = outlineColor,
            outlineVariant = outlineVariantColor,
            error = danger,
            onError = canvas,
            surfaceDim = surfaceDim,
            surfaceBright = surfaceBright,
            surfaceContainerLowest = surfaceContainerLowest,
            surfaceContainerLow = surfaceContainerLow,
            surfaceContainer = surfaceContainer,
            surfaceContainerHigh = surfaceContainerHigh,
            surfaceContainerHighest = surfaceContainerHighest,
        )
    }
}

val LocalHappyClawBrandAccent = staticCompositionLocalOf {
    HappyClawColorTokens.resolve(HappyClawColorScheme.orange, false).accent
}
val LocalHappyClawTokens = staticCompositionLocalOf {
    HappyClawColorTokens.resolve(HappyClawColorScheme.orange, false)
}

@Composable
fun HappyClawTheme(
    preferences: AppearancePreferences = AppearancePreferences(),
    content: @Composable () -> Unit,
) {
    val dark =
        when (preferences.appearanceMode) {
            HappyClawAppearanceMode.system -> isSystemInDarkTheme()
            HappyClawAppearanceMode.dark -> true
            HappyClawAppearanceMode.light -> false
        }
    val tokens = HappyClawColorTokens.resolve(preferences.resolvedScheme(dark), dark)
    val accent =
        preferences.brandAccentPreset.hex?.let { Color(android.graphics.Color.parseColor(it)) }
            ?: tokens.accent
    val resolvedTokens =
        tokens.copy(
            accent = accent,
            accentSoft = accent.copy(alpha = if (dark) .18f else .13f),
        )
    CompositionLocalProvider(
        LocalHappyClawTokens provides resolvedTokens,
        LocalHappyClawBrandAccent provides accent,
    ) {
        val font = when (preferences.fontFamily) {
            HCFontFamily.system -> FontFamily.Default
            HCFontFamily.rounded -> FontFamily(android.graphics.Typeface.create("sans-serif-rounded", android.graphics.Typeface.NORMAL))
            HCFontFamily.serif -> FontFamily.Serif
            HCFontFamily.mono -> FontFamily.Monospace
        }
        val typography = remember(font, preferences.textSize) {
            happyClawTypography(font, preferences.textSize.multiplier.toFloat())
        }
        MaterialTheme(
            colorScheme = resolvedTokens.colorScheme(),
            typography = typography,
            shapes = resolvedTokens.shapes(),
            content = content,
        )
    }
}

object HappyClawMetrics {
    const val cornerSmall = 12
    const val cornerMedium = 12
    const val cornerLarge = 24
    const val cornerPill = 999
    const val pagePadding = 16
    const val cardPadding = 16
    const val sectionSpacing = 24
}

/** Scale Compose typography while preserving the user's Android accessibility font scaling. */
internal fun happyClawTypography(font: FontFamily, scale: Float): Typography {
    fun TextStyle.scaled() = copy(fontFamily = font, fontSize = fontSize * scale, lineHeight = lineHeight * scale)
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.scaled(), displayMedium = base.displayMedium.scaled(), displaySmall = base.displaySmall.scaled(),
        headlineLarge = base.headlineLarge.scaled(), headlineMedium = base.headlineMedium.scaled(), headlineSmall = base.headlineSmall.scaled(),
        titleLarge = base.titleLarge.scaled(), titleMedium = base.titleMedium.scaled(), titleSmall = base.titleSmall.scaled(),
        bodyLarge = base.bodyLarge.scaled(), bodyMedium = base.bodyMedium.scaled(), bodySmall = base.bodySmall.scaled(),
        labelLarge = base.labelLarge.scaled(), labelMedium = base.labelMedium.scaled(), labelSmall = base.labelSmall.scaled(),
    )
}
