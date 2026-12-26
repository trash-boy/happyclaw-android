package io.happyclaw.android

import androidx.compose.runtime.staticCompositionLocalOf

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
