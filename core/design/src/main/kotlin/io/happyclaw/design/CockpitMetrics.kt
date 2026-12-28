package io.happyclaw.design

import androidx.compose.foundation.layout.sizeIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class CockpitMetrics(
    val actionSize: Dp,
    val iconSize: Dp,
    val sessionMinHeight: Dp,
    val avatarSize: Dp,
    val actionSpacing: Dp,
) {
    Standard(48.dp, 20.dp, 0.dp, 32.dp, 0.dp),
    Cockpit(56.dp, 24.dp, 64.dp, 40.dp, 12.dp),
}

val LocalCockpitMetrics = staticCompositionLocalOf { CockpitMetrics.Standard }

/** Leave Material's default sizing intact on phones, including its visual and touch insets. */
@Composable
fun Modifier.cockpitAction(): Modifier {
    val metrics = LocalCockpitMetrics.current
    return if (metrics == CockpitMetrics.Standard) this
    else sizeIn(minWidth = metrics.actionSize, minHeight = metrics.actionSize)
}
