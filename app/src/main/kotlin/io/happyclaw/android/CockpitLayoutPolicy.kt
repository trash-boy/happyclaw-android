package io.happyclaw.android

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Persistent choices only. Keyboard and resize decisions must never be saved here. */
internal data class CockpitLayoutPrefs(
    val sessionsExpanded: Boolean = true,
    val deckExpanded: Boolean = true,
)

internal enum class CockpitHeight(val topBarHeight: Dp) {
    Full(60.dp), Compact(56.dp), QueueSummary(56.dp), Minimal(44.dp), Extreme(44.dp);

    val collapseQueue get() = this >= QueueSummary
    val hideBanners get() = this >= Minimal
}

/** Zero-width side panes remain accessible as overlays. Insets and dividers are inside each pane. */
internal data class CockpitLayoutPlan(
    val railWidth: Dp,
    val showBottomNavigation: Boolean,
    val sessionsWidth: Dp,
    val deckWidth: Dp,
    val compactSessionRows: Boolean,
    val mainContainerWidth: Dp,
    val mainWidth: Dp,
    val height: CockpitHeight,
    /** Width eligibility survives a temporary IME collapse or a manual toggle. */
    val supportsThreePanes: Boolean,
) {
    val sessionsInSheet get() = sessionsWidth == 0.dp
    val deckInDrawer get() = deckWidth == 0.dp
}

internal object CockpitLayoutPolicy {
    private val splitMinimum = 520.dp
    private val wideRail = 80.dp
    private val wideSessions = 328.dp
    private val standardSessions = 300.dp
    private val deck = 348.dp
    private val minimumThreePaneMain = 756.dp
    private val wideMargins = 48.dp

    private fun readingWidth(window: Dp, container: Dp, threePane: Boolean): Dp = when {
        threePane -> (container - wideMargins).coerceAtLeast(minimumThreePaneMain)
        window >= 1160.dp -> (container - wideMargins).coerceAtMost(1130.dp)
        window >= 840.dp -> splitReadingWidth(container)
        window >= 600.dp -> (container - 32.dp).coerceIn(500.dp, 735.dp)
        else -> container
    }.coerceIn(0.dp, container)

    /** The rail and lateral cutouts were consumed by the shell after width classification. */
    fun fitToPane(plan: CockpitLayoutPlan, pane: Dp): CockpitLayoutPlan {
        val available = (pane - plan.sessionsWidth).coerceAtLeast(0.dp)
        val dockable = plan.supportsThreePanes && available >= deck + minimumThreePaneMain
        val deckWidth = if (dockable) plan.deckWidth else 0.dp
        val container = available - deckWidth
        val window = plan.railWidth + plan.sessionsWidth + plan.mainContainerWidth + plan.deckWidth
        val reading = if (plan.railWidth == 0.dp) (container - 32.dp).coerceAtLeast(0.dp)
            else readingWidth(window, container, dockable)
        return plan.copy(deckWidth = deckWidth, mainContainerWidth = container,
            mainWidth = reading, supportsThreePanes = dockable)
    }

    /** Reapply the same reading gutters after the shell consumes lateral display insets. */
    fun splitReadingWidth(container: Dp): Dp =
        (container - 40.dp).coerceAtLeast(splitMinimum).coerceAtMost(container.coerceAtLeast(0.dp))

    /**
     * [widthDp] is the usable window before the rail. [heightDp] is the remaining height
     * after the shell consumes IME insets. Pass the last plan's [CockpitLayoutPlan.supportsThreePanes]
     * as [previouslyThreePane] during live resizing, independently for each window.
     */
    fun resolve(
        widthDp: Dp,
        heightDp: Dp,
        imeOpen: Boolean = false,
        userPrefs: CockpitLayoutPrefs = CockpitLayoutPrefs(),
        previouslyThreePane: Boolean = false,
        sessionSearchFocused: Boolean = false,
    ): CockpitLayoutPlan {
        val width = widthDp.coerceAtLeast(0.dp)
        val height = when {
            heightDp >= 560.dp -> CockpitHeight.Full
            heightDp >= 420.dp -> CockpitHeight.Compact
            heightDp >= 300.dp -> CockpitHeight.QueueSummary
            heightDp >= 200.dp -> CockpitHeight.Minimal
            // Same short-editor threshold as the composer. Keep the 44dp bar even at 196dp.
            else -> CockpitHeight.Extreme
        }
        val rail = when {
            width >= 1160.dp -> wideRail
            width >= 600.dp -> 72.dp
            else -> 0.dp
        }

        // Enter at 1560dp. On the way down use the standard list and allow margins to
        // shrink to 8dp per side, so even at 1500dp the stage still has 756dp net.
        val available = width - rail - deck
        val wide = available - wideSessions - wideMargins >= minimumThreePaneMain
        val threePane = wide || (previouslyThreePane &&
            available - standardSessions - 16.dp >= minimumThreePaneMain)
        val sessions = when {
            !userPrefs.sessionsExpanded || (height.collapseQueue && !sessionSearchFocused) -> 0.dp
            wide -> wideSessions
            width >= 1160.dp -> standardSessions
            width >= 840.dp -> 248.dp
            else -> 0.dp
        }
        val deckWidth = if (threePane && userPrefs.deckExpanded && height == CockpitHeight.Full) deck else 0.dp
        val container = width - rail - sessions - deckWidth
        // The composer measures the container. Reading gutters yield to its 520dp split minimum.
        val main = readingWidth(width, container, threePane)
        return CockpitLayoutPlan(
            railWidth = rail,
            showBottomNavigation = rail == 0.dp && !imeOpen,
            sessionsWidth = sessions,
            deckWidth = deckWidth,
            compactSessionRows = sessions == 248.dp,
            mainContainerWidth = container,
            mainWidth = main,
            height = height,
            supportsThreePanes = threePane,
        )
    }
}
