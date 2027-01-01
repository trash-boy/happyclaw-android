package io.happyclaw.android

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.happyclaw.domain.CockpitHandedness
import kotlin.math.max

internal val LocalCockpitHandedness = compositionLocalOf { CockpitHandedness.DriverLeft }

/**
 * Physical outer-slot layout for Sunflower swivel displays (`DriverLeft` <-> `PassengerRight`).
 *
 * CRITICAL invariants:
 * 1. Never alters `LocalLayoutDirection` (stays `Ltr`) and never applies `scaleX = -1f`.
 * 2. Always composes [center] at the exact same call site (`layoutId("center")`), so toggling
 *    [reverseSlots] or resizing across pane thresholds never recreates `LazyListState`, editor
 *    focus, draft state, or active speech/recording controllers.
 */
@Composable
internal fun CockpitThreeSlotRow(
    reverseSlots: Boolean,
    modifier: Modifier = Modifier,
    spacing: Dp = 0.dp,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    leading: (@Composable () -> Unit)? = null,
    center: @Composable () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Layout(
        modifier = modifier,
        content = {
            if (leading != null) Box(Modifier.layoutId("leading")) { leading() }
            Box(Modifier.layoutId("center")) { center() }
            if (trailing != null) Box(Modifier.layoutId("trailing")) { trailing() }
        },
    ) { measurables, constraints ->
        val gap = spacing.roundToPx()
        val looseSide = constraints.copy(minWidth = 0, minHeight = 0)
        val leadingPlaceable = measurables.firstOrNull { it.layoutId == "leading" }?.measure(looseSide)
        val trailingPlaceable = measurables.firstOrNull { it.layoutId == "trailing" }?.measure(looseSide)

        val leadingW = leadingPlaceable?.width ?: 0
        val trailingW = trailingPlaceable?.width ?: 0
        val gapCount = (if (leadingPlaceable != null) 1 else 0) + (if (trailingPlaceable != null) 1 else 0)
        val centerAvail = (constraints.maxWidth - leadingW - trailingW - gapCount * gap).coerceAtLeast(0)
        val centerPlaceable = measurables.first { it.layoutId == "center" }.measure(
            Constraints(
                minWidth = centerAvail,
                maxWidth = centerAvail,
                minHeight = 0,
                maxHeight = constraints.maxHeight,
            )
        )

        val totalWidth = if (constraints.hasBoundedWidth) {
            constraints.maxWidth
        } else {
            leadingW + centerPlaceable.width + trailingW + gapCount * gap
        }
        val totalHeight = if (constraints.hasBoundedHeight && constraints.minHeight == constraints.maxHeight) {
            constraints.maxHeight
        } else {
            max(
                constraints.minHeight,
                max(centerPlaceable.height, max(leadingPlaceable?.height ?: 0, trailingPlaceable?.height ?: 0)),
            )
        }

        layout(totalWidth, totalHeight) {
            val first = if (reverseSlots) trailingPlaceable else leadingPlaceable
            val last = if (reverseSlots) leadingPlaceable else trailingPlaceable
            var x = 0
            if (first != null) {
                first.place(x, verticalAlignment.align(first.height, totalHeight))
                x += first.width + gap
            }
            centerPlaceable.place(x, verticalAlignment.align(centerPlaceable.height, totalHeight))
            x += centerPlaceable.width
            if (last != null) {
                x += gap
                last.place(x, verticalAlignment.align(last.height, totalHeight))
            }
        }
    }
}
