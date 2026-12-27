package io.happyclaw.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class CockpitMetrics(
    val touchTarget: Dp,
    val iconSize: Dp,
    val sessionMinHeight: Dp,
    val avatarSize: Dp,
    val actionGap: Dp,
) {
    Standard(48.dp, 20.dp, 56.dp, 32.dp, 0.dp),
    Cockpit(56.dp, 24.dp, 64.dp, 40.dp, 12.dp),
}

// Build identity is independent of orientation, split-screen width and theme.
internal val LocalCockpitMetrics = staticCompositionLocalOf {
    if (BuildConfig.JITUO) CockpitMetrics.Cockpit else CockpitMetrics.Standard
}

/** Leave Material's native phone sizing intact, including its icon button ripple. */
@Composable
internal fun Modifier.cockpitTarget(): Modifier {
    val metrics = LocalCockpitMetrics.current
    return if (metrics == CockpitMetrics.Standard) this
    else sizeIn(minWidth = metrics.touchTarget, minHeight = metrics.touchTarget)
}

/** Wrap before a narrow pane can constrain the last action below its minimum width. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CockpitActionRow(
    modifier: Modifier = Modifier,
    endAligned: Boolean = false,
    content: @Composable () -> Unit,
) {
    val metrics = LocalCockpitMetrics.current
    if (metrics == CockpitMetrics.Standard) {
        Row(modifier, horizontalArrangement = if (endAligned) Arrangement.End else Arrangement.Start) { content() }
    } else {
        FlowRow(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(metrics.actionGap, if (endAligned) Alignment.End else Alignment.Start),
            verticalArrangement = Arrangement.spacedBy(metrics.actionGap),
        ) { content() }
    }
}
