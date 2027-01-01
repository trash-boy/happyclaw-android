package io.happyclaw.android

import androidx.compose.ui.unit.dp
import io.happyclaw.android.CockpitLayoutPolicy.resolve
import org.junit.Assert.*
import org.junit.Test

class CockpitLayoutPolicyTest {
    @Test fun lateralInsetsConsumeGuttersBeforeTheyForceTheDeckIntoADrawer() {
        val wide = resolve(1560.dp, 960.dp)
        val retained = CockpitLayoutPolicy.fitToPane(wide, 1432.dp)
        assertEquals(756.dp, retained.mainWidth)
        assertEquals(348.dp, retained.deckWidth)
        val drawer = CockpitLayoutPolicy.fitToPane(wide, 1431.dp)
        assertTrue(drawer.deckInDrawer)
        assertEquals(1055.dp, drawer.mainWidth)
        val split = CockpitLayoutPolicy.fitToPane(resolve(853.dp, 700.dp), 749.dp)
        assertEquals(501.dp, split.mainWidth)
        assertEquals(0.dp, CockpitLayoutPolicy.fitToPane(wide, 0.dp).mainWidth)
    }

    @Test fun quantitiesIncludeSignsUnitsAndPercentagesButNotLabelsOrMissingValues() {
        for (value in listOf("91%", "-2.5 °C", "**38.6 km**", "1,200", "约 10台", "约 +3.2%", "16.2 kWh/100km", "0.48 元/度")) {
            assertTrue(value, numericCell(value))
        }
        for (value in listOf("", "—", "B2", "项目", "1.2.3", "2026/12/31", "1/3", "2 分钟前同步")) {
            assertFalse(value, numericCell(value))
        }
    }

    @Test fun narrowWindowsUseOverlaysAndOnlyHideBottomNavigationForIme() {
        for (width in listOf(0.dp, 393.dp, 520.dp, 540.dp, 599.9.dp)) {
            val plan = resolve(width, 720.dp)
            assertEquals(0.dp, plan.railWidth)
            assertTrue(plan.showBottomNavigation)
            assertTrue(plan.sessionsInSheet && plan.deckInDrawer)
            assertFalse(plan.compactSessionRows)
            assertEquals(width, plan.mainWidth)
            assertFalse(resolve(width, 196.dp, imeOpen = true).showBottomNavigation)
        }
        for (width in listOf(600.dp, 720.dp, 839.9.dp)) {
            val plan = resolve(width, 720.dp)
            assertEquals(72.dp, plan.railWidth)
            assertFalse(plan.showBottomNavigation)
            assertTrue(plan.sessionsInSheet && plan.deckInDrawer)
            assertTrue(plan.mainWidth in 500.dp..735.dp)
        }
    }

    @Test fun splitPreservesSingleRowComposerAndUsesTwoLineSessionRows() {
        for (width in listOf(840.dp, 853.dp, 1080.dp, 1100.dp, 1159.9.dp)) {
            val plan = resolve(width, 700.dp)
            assertEquals(72.dp, plan.railWidth)
            assertEquals(248.dp, plan.sessionsWidth)
            assertTrue(plan.compactSessionRows)
            assertTrue(plan.deckInDrawer)
            assertEquals(width - 320.dp, plan.mainContainerWidth)
            assertTrue(plan.mainWidth in 520.dp..800.dp)
        }
        assertEquals(520.dp, resolve(840.dp, 720.dp).mainContainerWidth)
    }

    @Test fun splitReadingGuttersYieldToTheEditorAndRespectCutouts() {
        val split = resolve(1100.dp, 800.dp)
        assertEquals(708.dp, CockpitLayoutPolicy.splitReadingWidth(split.mainContainerWidth - 32.dp))
        assertEquals(520.dp, CockpitLayoutPolicy.splitReadingWidth(533.dp))
        assertEquals(501.dp, CockpitLayoutPolicy.splitReadingWidth(501.dp))
        assertEquals(0.dp, CockpitLayoutPolicy.splitReadingWidth((-1).dp))
    }

    @Test fun splitReclaimsActualSessionWidthOnToggleAndTemporaryImeCollapse() {
        val hidden = CockpitLayoutPrefs(sessionsExpanded = false)
        for (width in listOf(840.dp, 853.dp, 1100.dp, 1159.dp)) {
            val open = resolve(width, 700.dp)
            val closed = resolve(width, 700.dp, userPrefs = hidden)
            assertTrue(closed.sessionsInSheet)
            assertFalse(closed.compactSessionRows)
            assertEquals(open.mainContainerWidth + open.sessionsWidth, closed.mainContainerWidth)
            assertEquals(width - 72.dp - 40.dp, closed.mainWidth)
            assertTrue(closed.mainWidth > open.mainWidth)

            val typing = resolve(width, 196.dp, imeOpen = true)
            assertEquals(closed.mainWidth, typing.mainWidth)
            val searching = resolve(width, 196.dp, imeOpen = true, sessionSearchFocused = true)
            assertEquals(open.mainWidth, searching.mainWidth)
            assertTrue(searching.compactSessionRows)
            assertEquals(open, resolve(width, 700.dp))
        }
        assertEquals(740.dp, resolve(1100.dp, 700.dp).mainWidth)
        assertEquals(988.dp, resolve(1100.dp, 700.dp, userPrefs = hidden).mainWidth)
    }

    @Test fun standardLandscapeUsesTheReadingBudgetWithoutA1400DpCliff() {
        for (width in listOf(1160, 1280, 1399, 1400, 1500, 1559)) {
            val plan = resolve(width.dp, 720.dp)
            assertEquals(80.dp, plan.railWidth)
            assertEquals(300.dp, plan.sessionsWidth)
            assertFalse(plan.compactSessionRows)
            assertTrue(plan.deckInDrawer)
            assertFalse(plan.supportsThreePanes)
            assertEquals(minOf(1130, width - 428).dp, plan.mainWidth)
        }
        assertFalse(resolve(1559.9.dp, 960.dp).supportsThreePanes)
        assertEquals(852.dp, resolve(1280.dp, 720.dp).mainWidth)
        assertEquals(720.dp, ShellWidth.from(1280.dp).conversationMaxWidth)
    }

    @Test fun wideViewportReclaimsSpaceFromIndependentlyCollapsedPanes() {
        for (width in listOf(1560, 1640, 1920)) {
            val plan = resolve(width.dp, 960.dp)
            assertEquals(80.dp, plan.railWidth)
            assertEquals(328.dp, plan.sessionsWidth)
            assertEquals(348.dp, plan.deckWidth)
            assertEquals((width - 804).dp, plan.mainWidth)
        }
        val noDeck = resolve(1640.dp, 960.dp, userPrefs = CockpitLayoutPrefs(deckExpanded = false))
        assertEquals(1184.dp, noDeck.mainWidth)
        assertTrue(noDeck.deckInDrawer)
        val noList = resolve(1640.dp, 960.dp, userPrefs = CockpitLayoutPrefs(sessionsExpanded = false))
        assertEquals(1164.dp, noList.mainWidth)
        assertTrue(noList.sessionsInSheet)
        assertFalse(noList.deckInDrawer)
    }

    @Test fun hysteresisIsLocalToEachWindowAndSurvivesTemporaryCollapse() {
        val full = resolve(1560.dp, 960.dp)
        val retained = resolve(1500.dp, 960.dp, previouslyThreePane = full.supportsThreePanes)
        assertEquals(348.dp, retained.deckWidth)
        assertEquals(756.dp, retained.mainWidth)
        val typing = resolve(1500.dp, 196.dp, imeOpen = true, previouslyThreePane = retained.supportsThreePanes)
        assertTrue(typing.deckInDrawer)
        assertEquals(retained, resolve(1500.dp, 960.dp, previouslyThreePane = typing.supportsThreePanes))
        assertTrue(resolve(1500.dp, 960.dp).deckInDrawer)
        val shrunk = resolve(1499.9.dp, 960.dp, previouslyThreePane = retained.supportsThreePanes)
        assertTrue(shrunk.deckInDrawer)
        assertTrue(resolve(1559.dp, 960.dp, previouslyThreePane = shrunk.supportsThreePanes).deckInDrawer)
        assertEquals(full, resolve(1560.dp, 960.dp, previouslyThreePane = shrunk.supportsThreePanes))
    }

    @Test fun paneBudgetsNeverOverflowWhileDraggingInEitherDirection() {
        for (width in 0..1800) for (previous in listOf(false, true)) {
            val plan = resolve(width.dp, 720.dp, previouslyThreePane = previous)
            assertEquals(width.dp, plan.railWidth + plan.sessionsWidth + plan.deckWidth + plan.mainContainerWidth)
            assertTrue(plan.mainWidth in 0.dp..plan.mainContainerWidth)
            assertEquals(width >= if (previous) 1500 else 1560, plan.supportsThreePanes)
            if (!plan.deckInDrawer) assertTrue(plan.mainWidth >= 756.dp)
        }
    }

    @Test fun effectiveHeightIsNotReducedTwiceAndSearchKeepsFocus() {
        fun typing(height: Int, focused: Boolean = false) =
            resolve(1640.dp, height.dp, imeOpen = true, sessionSearchFocused = focused)
        val full = typing(560)
        assertEquals(CockpitHeight.Full, full.height)
        assertFalse(full.deckInDrawer)
        assertEquals(60.dp, full.height.topBarHeight)
        for (height in listOf(559, 420)) {
            val plan = typing(height)
            assertEquals(CockpitHeight.Compact, plan.height)
            assertTrue(plan.deckInDrawer)
            assertFalse(plan.sessionsInSheet)
            assertFalse(plan.height.collapseQueue)
            assertEquals(56.dp, plan.height.topBarHeight)
        }
        for ((height, expected) in listOf(
            419 to CockpitHeight.QueueSummary, 300 to CockpitHeight.QueueSummary,
            299 to CockpitHeight.Minimal, 200 to CockpitHeight.Minimal,
            199 to CockpitHeight.Extreme, 196 to CockpitHeight.Extreme,
        )) {
            val plan = typing(height)
            assertEquals(expected, plan.height)
            assertTrue(plan.sessionsInSheet && plan.deckInDrawer)
            assertTrue(plan.height.collapseQueue)
            assertEquals(height < 300, plan.height.hideBanners)
            assertEquals(if (height < 300) 44.dp else 56.dp, plan.height.topBarHeight)
            assertEquals(328.dp, typing(height, focused = true).sessionsWidth)
        }
        val prefs = CockpitLayoutPrefs(sessionsExpanded = false)
        val before = resolve(1640.dp, 960.dp, userPrefs = prefs)
        val extreme = resolve(1640.dp, 196.dp, true, prefs, sessionSearchFocused = true)
        assertTrue(extreme.sessionsInSheet && extreme.deckInDrawer)
        assertEquals(before, resolve(1640.dp, 960.dp, userPrefs = prefs))
        assertFalse(before.deckInDrawer)
    }
}
