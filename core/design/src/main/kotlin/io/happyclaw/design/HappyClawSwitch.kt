package io.happyclaw.design

import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** A visible unchecked thumb on every warm-paper palette, especially in dark mode. */
@Composable
fun HappyClawSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val tokens = LocalHappyClawTokens.current
    Switch(checked, onCheckedChange, modifier, enabled = enabled, colors = SwitchDefaults.colors(
        uncheckedThumbColor = tokens.textSecondary,
        uncheckedTrackColor = tokens.surface,
        uncheckedBorderColor = tokens.border,
    ))
}
