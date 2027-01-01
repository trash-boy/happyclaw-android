package io.happyclaw.domain

import java.time.Clock
import java.time.LocalTime
import kotlinx.serialization.Serializable

@Serializable
enum class CockpitHandedness { DriverLeft, PassengerRight }

@Serializable
data class AppearancePreferences(
    var colorScheme: HappyClawColorScheme = HappyClawColorScheme.orange,
    var separateLightDarkThemes: Boolean = false,
    var lightColorScheme: HappyClawColorScheme = colorScheme,
    var darkColorScheme: HappyClawColorScheme = colorScheme,
    var appearanceMode: HappyClawAppearanceMode = HappyClawAppearanceMode.system,
    var useAnthropicSerif: Boolean = false,
    var fontFamily: HCFontFamily =
        if (useAnthropicSerif) HCFontFamily.serif else HCFontFamily.system,
    var textSize: HCTextSizeScale = HCTextSizeScale.standard,
    var wrapsCodeLines: Boolean = false,
    var codeFontSize: Double = 13.0,
    var brandAccentPreset: HCBrandAccentPreset = HCBrandAccentPreset.themeDefault,
    var carAutoNight: Boolean = false,
    var cockpitHandedness: CockpitHandedness = CockpitHandedness.DriverLeft,
) {
    fun resolveHandedness(carMode: Boolean, windowWidthDp: Float): CockpitHandedness =
        if (carMode && windowWidthDp >= 600f) cockpitHandedness else CockpitHandedness.DriverLeft
    fun resolveDark(systemDark: Boolean, carMode: Boolean, clock: Clock = Clock.systemDefaultZone()): Boolean {
        if (carMode && carAutoNight) {
            val time = LocalTime.now(clock)
            if (time >= LocalTime.of(18, 30) || time < LocalTime.of(6, 30)) return true
        }
        return when (appearanceMode) {
            HappyClawAppearanceMode.system -> systemDark
            HappyClawAppearanceMode.dark -> true
            HappyClawAppearanceMode.light -> false
        }
    }

    init {
        codeFontSize = codeFontSize.coerceIn(codeFontSizeRange)
    }

    fun resolvedScheme(isDark: Boolean) =
        if (!separateLightDarkThemes) colorScheme
        else if (isDark) darkColorScheme else lightColorScheme

    companion object {
        val codeFontSizeRange = 10.0..24.0
    }
}

object HCUserBubbleFoldPolicy {
    const val maxUnfoldedCharacters = 320
    const val maxUnfoldedLines = 8
    const val foldedLineLimit = 6

    fun shouldFold(content: String): Boolean {
        val trimmed = content.trim()
        return trimmed.isNotEmpty() &&
            (trimmed.length > maxUnfoldedCharacters ||
                trimmed.count { it == '\n' } + 1 > maxUnfoldedLines)
    }
}
