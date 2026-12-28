package io.happyclaw.android

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Classify the window before the rail and display cutout consume horizontal space. */
internal enum class ShellWidth {
    Compact, Medium, Split, Expanded;

    val showRail get() = this != Compact
    // Keep the existing 920dp outer limit when the split-window list is put away.
    val conversationMaxWidth get() = if (this == Expanded) 720.dp else 920.dp - conversationGutter * 2

    fun sidebarWidth(paneWidth: Dp): Dp? = when (this) {
        Compact, Medium -> null
        Split -> compactSidebar
        // Let the list grow once the conversation, its gutters and the divider fit.
        Expanded -> (paneWidth - conversationMaxWidth - conversationGutter * 2 - 1.dp).coerceIn(compactSidebar, 320.dp)
    }

    companion object {
        val conversationGutter = 16.dp
        private val compactSidebar = 248.dp

        fun from(width: Dp) = when {
            width >= 1100.dp -> Expanded
            width >= 840.dp -> Split
            width >= 600.dp -> Medium
            else -> Compact
        }
    }
}

internal val LocalShellWidth = compositionLocalOf<ShellWidth?> { null }

/**
 * Collapsible split-view sidebar state (inspired by Alma's SplitSidebar).
 * Lets landscape car / tablet users hide the session list when reading wide replies or typing.
 */
internal class SplitSidebarState(
    val hidden: Boolean,
    val toggle: () -> Unit,
)

internal val LocalSplitSidebar = staticCompositionLocalOf<SplitSidebarState?> { null }

/** Keep the sidebar visible if no conversation is open beside it. */
internal fun splitListHidden(putAway: Boolean, hasConversation: Boolean): Boolean =
    putAway && hasConversation
