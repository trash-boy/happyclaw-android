package io.happyclaw.android

import androidx.compose.runtime.snapshots.Snapshot
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.createGraph
import app.cash.paparazzi.Paparazzi
import io.happyclaw.domain.AppTab
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runners.model.Statement

@OptIn(ExperimentalCoroutinesApi::class)
class ShellNavigationTest {
    // Layoutlib supplies Android's Context, Uri and Bundle for the real navigation graph.
    @get:Rule(order = 0) val paparazzi = Paparazzi()

    // ComposeNavigator writes to an internal mutableStateOf(false) (`isPop`) on navigate/popBackStack.
    // Running outside a Paparazzi Compose render session would otherwise write to the GlobalSnapshot
    // after earlier Paparazzi UI tests have started GlobalSnapshotManager against a torn-down layoutlib
    // Handler, leaving GlobalSnapshotManager.sent stuck at true and stalling recomposition in
    // subsequent Paparazzi UI tests (such as ShellShortcutUiTest).
    @get:Rule(order = 1) val isolateSnapshotWrites = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                val snapshot = Snapshot.takeMutableSnapshot()
                try {
                    snapshot.enter { base.evaluate() }
                } finally {
                    snapshot.dispose()
                }
            }
        }
    }

    private fun controller(start: AppTab) = NavHostController(paparazzi.context).apply {
        navigatorProvider.addNavigator(ComposeNavigator())
        graph = createGraph(startDestination = start.name) {
            shellDestinations(home = {}, platformDetail = {}, appearance = {}, settings = {})
        }
    }

    @Test fun sharedPagesAreRootDestinationsAndBackRestoresTheExactCaller() {
        for (source in listOf(AppTab.chat, AppTab.platform)) {
            val other = if (source == AppTab.chat) AppTab.platform else AppTab.chat
            val nav = controller(other)
            nav.navigateToTab(source)
            val caller = nav.currentBackStackEntry!!
            assertEquals("${source.name}/home", caller.destination.route)
            assertNull(nav.shellTabChange(null, source))
            for (page in listOf("appearance", "settings")) {
                repeat(2) { nav.openShellPage(page) }
                val destination = nav.currentDestination!!
                assertEquals(page, destination.route)
                assertSame(nav.graph, destination.parent)
                assertSame(caller, nav.previousBackStackEntry)
                assertNull(nav.shellTabChange(destination, source))
                assertEquals(source, nav.shellTabChange(destination, other))
                assertTrue(nav.popBackStack())
                assertSame(caller, nav.currentBackStackEntry)
                assertNull(nav.shellTabChange(nav.currentDestination, source))
            }
        }
    }

    @Test fun tabSwitchDoesNotSaveASharedPageForLaterRestoration() {
        for (page in listOf("appearance", "settings")) {
            val nav = controller(AppTab.chat)
            nav.openShellPage(page)
            nav.navigateToTab(AppTab.platform)
            assertEquals("platform/home", nav.currentDestination?.route)
            nav.openShellPage(page)
            nav.navigateToTab(AppTab.chat)
            assertEquals("chat/home", nav.currentDestination?.route)
            nav.navigateToTab(AppTab.platform)
            assertEquals("platform/home", nav.currentDestination?.route)
            val caller = nav.currentBackStackEntry
            nav.openShellPage(page)
            nav.navigateToTab(AppTab.platform)
            assertSame(caller, nav.currentBackStackEntry)
        }
    }

    @Test fun regularDetailsStillBelongToPlatform() {
        val nav = controller(AppTab.platform)
        for (page in listOf("inbox", "credentials", "plugins", BRIEFING_ROUTE)) {
            nav.openShellPage(page)
            assertEquals("platform", nav.currentDestination?.parent?.route)
            assertEquals(page, nav.currentBackStackEntry?.arguments?.getString("destination"))
            assertEquals(AppTab.platform, nav.shellTabChange(nav.currentDestination, AppTab.chat))
            assertNull(nav.shellTabChange(nav.currentDestination, AppTab.platform))
            assertTrue(nav.popBackStack())
        }
    }

    @Test fun onlySwitchingToPlatformStartsOverviewEvenWithAnUncachedFailure() = runTest {
        val nav = controller(AppTab.chat)
        val api = PlatformStoreTest.Fake()
        api.failures["plugins"] = IOException("offline")
        val app = AppStore(MemoryCredentials(), MemoryAppearance(), { _, _ -> api }, MemorySnapshots(),
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), autoRestore = false)
        fun syncTab() {
            nav.shellTabChange(nav.currentDestination, app.state.value.selectedTab)?.let(app::selectTab)
            advanceUntilIdle()
        }
        try {
            app.signIn("https://claw.example", "alice", "pw")
            advanceUntilIdle()
            api.calls.clear()
            for (source in listOf(AppTab.chat, AppTab.platform)) {
                if (source == AppTab.platform) {
                    nav.navigateToTab(source)
                    syncTab()
                    assertEquals(1, api.calls["plugins"])
                    assertEquals(1, api.calls["skills"])
                }
                val before = api.calls.toMap()
                for (page in listOf("appearance", "settings")) {
                    repeat(2) {
                        nav.openShellPage(page)
                        syncTab()
                        assertEquals(source, app.state.value.selectedTab)
                        assertEquals("Opening $page from $source must not refresh the tab", before, api.calls)
                    }
                    assertTrue(nav.popBackStack())
                    syncTab()
                    assertEquals(source, app.state.value.selectedTab)
                    assertEquals(before, api.calls)
                }
            }
        } finally {
            app.close()
        }
    }
}
