package io.happyclaw.android

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class ShellWidthTest {
    @Test fun compactWindowHasBottomNavigationAndNoSessionPane() {
        for (width in listOf(0.dp, 427.dp, 599.9.dp)) {
            val layout = ShellWidth.from(width)
            assertFalse(layout.showRail)
            assertNull(layout.sidebarWidth(width))
        }
    }

    @Test fun railAppearsBeforeTheSessionPane() {
        for (width in listOf(600.dp, 760.dp, 839.9.dp)) {
            val layout = ShellWidth.from(width)
            assertTrue(layout.showRail)
            assertNull(layout.sidebarWidth(width))
        }
    }

    @Test fun splitWindowKeepsACompactListAfterRailAndCutoutInsets() {
        for (width in listOf(840.dp, 853.dp, 1099.9.dp)) {
            val layout = ShellWidth.from(width)
            assertTrue(layout.showRail)
            assertEquals(248.dp, layout.sidebarWidth(width - 113.dp))
            assertEquals(888.dp, layout.conversationMaxWidth)
        }
    }

    @Test fun expandedWindowPrioritizesReadingSpaceBeforeGrowingTheList() {
        val layout = ShellWidth.from(1100.dp)
        assertEquals(720.dp, layout.conversationMaxWidth)
        assertEquals(248.dp, layout.sidebarWidth(987.dp))
        assertEquals(266.dp, layout.sidebarWidth(1019.dp))
        val full = ShellWidth.from(1280.dp)
        assertEquals(320.dp, full.sidebarWidth(1167.dp))
        assertEquals(720.dp, full.conversationMaxWidth)
    }
}
