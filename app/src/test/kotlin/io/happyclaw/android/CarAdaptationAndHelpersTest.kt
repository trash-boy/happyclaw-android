package io.happyclaw.android

import android.view.KeyCharacterMap
import android.view.KeyEvent
import io.happyclaw.domain.AppTab
import io.happyclaw.domain.FeatureCategory
import io.happyclaw.domain.PlatformDestination
import org.junit.Assert.*
import org.junit.Test

class CarAdaptationAndHelpersTest {
    @Test fun linkTargetsNormalizesSafeUrlsAndRejectsUnsafeSchemes() {
        assertEquals("https://example.com/a", LinkTargets.target("https://example.com/a"))
        assertEquals("https://www.example.com", LinkTargets.target("  www.example.com "))
        assertEquals("happyclaw://pair?server=https://a&code=1", LinkTargets.target("happyclaw://pair?server=https://a&code=1"))
        assertEquals("mailto:test@example.com", LinkTargets.target("mailto:test@example.com"))
        assertNull(LinkTargets.target(""))
        assertNull(LinkTargets.target("#heading"))
        assertNull(LinkTargets.target("notes/readme.md"))
        assertNull(LinkTargets.target("file:///etc/hosts"))
        assertNull(LinkTargets.target("FILE:///sdcard/test.png"))
    }

    @Test fun keyboardPutAwayClearsFocusOnlyWhenManuallyDismissedBeforeLeaving() {
        val state = KeyboardPutAway()
        assertFalse(state.step(imeUp = true, windowFocused = true, nowMs = 1000))
        // User dismisses keyboard manually, then switches to car navigation 1s later.
        assertFalse(state.step(imeUp = false, windowFocused = true, nowMs = 1500))
        assertTrue(state.step(imeUp = false, windowFocused = false, nowMs = 2500))

        // Keyboard closed by system right as window leaves (< 400ms): keep focus so it returns.
        val systemClose = KeyboardPutAway()
        assertFalse(systemClose.step(imeUp = true, windowFocused = true, nowMs = 1000))
        assertFalse(systemClose.step(imeUp = false, windowFocused = true, nowMs = 1500))
        assertFalse(systemClose.step(imeUp = false, windowFocused = false, nowMs = 1700))

        // Keyboard still open when leaving: keep focus.
        val leftOpen = KeyboardPutAway()
        assertFalse(leftOpen.step(imeUp = true, windowFocused = true, nowMs = 1000))
        assertFalse(leftOpen.step(imeUp = true, windowFocused = false, nowMs = 2000))
    }

    @Test fun hardwareKeyDistinguishesPhysicalFromVirtualKeyboard() {
        assertTrue(isHardwareKey(deviceId = 3, flags = 0, deviceIsVirtual = false))
        assertTrue(isHardwareKey(deviceId = 3, flags = 0, deviceIsVirtual = null))
        assertFalse(isHardwareKey(deviceId = KeyCharacterMap.VIRTUAL_KEYBOARD, flags = 0, deviceIsVirtual = false))
        assertFalse(isHardwareKey(deviceId = 3, flags = KeyEvent.FLAG_SOFT_KEYBOARD, deviceIsVirtual = false))
        assertFalse(isHardwareKey(deviceId = 3, flags = 0, deviceIsVirtual = true))
    }

    @Test fun hardwareReturnPolicyRespectsComposingModifiersAndAutocomplete() {
        assertEquals(HardwareReturnAction.Send, resolveHardwareReturnAction(isHardwareKeyboard = true, isShiftPressed = false, isAltPressed = false, isComposing = false, hasCompletion = false))
        assertEquals(HardwareReturnAction.ApplyCompletion, resolveHardwareReturnAction(isHardwareKeyboard = true, isShiftPressed = false, isAltPressed = false, isComposing = false, hasCompletion = true))
        assertEquals(HardwareReturnAction.Ignore, resolveHardwareReturnAction(isHardwareKeyboard = true, isShiftPressed = false, isAltPressed = false, isComposing = true, hasCompletion = false))
        assertEquals(HardwareReturnAction.Ignore, resolveHardwareReturnAction(isHardwareKeyboard = true, isShiftPressed = true, isAltPressed = false, isComposing = false, hasCompletion = false))
        assertEquals(HardwareReturnAction.Ignore, resolveHardwareReturnAction(isHardwareKeyboard = true, isShiftPressed = false, isAltPressed = true, isComposing = false, hasCompletion = false))
        assertEquals(HardwareReturnAction.Ignore, resolveHardwareReturnAction(isHardwareKeyboard = false, isShiftPressed = false, isAltPressed = false, isComposing = false, hasCompletion = true))
    }

    @Test fun autocompleteSuppressesExactSlashCommandSoHardwareEnterSubmits() {
        val state = AppState(
            workflow = WorkflowState(
                skills = listOf(io.happyclaw.kit.SkillItem(id = "deploy", name = "deploy", enabled = true)),
            ),
        )
        assertNotNull(autocompleteMatches("/cl", state))
        assertNull(autocompleteMatches("/clear", state))
        assertNull(autocompleteMatches("/deploy", state))
        assertNotNull(autocompleteMatches("/dep", state))
    }

    @Test fun compactImeRequiresAnOpenKeyboardAndEitherAShortPaneOrJituo() {
        for (jituo in listOf(false, true)) {
            assertFalse(useCompactIme(imeOpen = false, compactHeight = true, jituo = jituo))
            assertFalse(useCompactIme(imeOpen = false, compactHeight = false, jituo = jituo))
            assertTrue(useCompactIme(imeOpen = true, compactHeight = true, jituo = jituo))
        }
        assertFalse(useCompactIme(imeOpen = true, compactHeight = false, jituo = false))
        assertTrue(useCompactIme(imeOpen = true, compactHeight = false, jituo = true))
    }

    @Test fun railRefreshTracksTheSameInFlightJobAsPullToRefresh() {
        val idle = AppState()
        for (tab in AppTab.entries) {
            assertFalse(idle.refreshing(tab))
            val refreshing = idle.copy(refreshingTabs = setOf(tab))
            assertEquals(tab == AppTab.workspaces, refreshing.refreshing(AppTab.chat))
            assertEquals(tab == AppTab.workspaces, refreshing.refreshing(AppTab.workspaces))
            assertEquals(tab == AppTab.platform, refreshing.refreshing(AppTab.platform))
            assertEquals(tab == AppTab.agents, refreshing.refreshing(AppTab.agents))
            assertEquals(tab == AppTab.automations, refreshing.refreshing(AppTab.automations))
        }
    }

    @Test fun splitSidebarStaysVisibleWithoutActiveConversation() {
        assertFalse(splitListHidden(putAway = false, hasConversation = true))
        assertTrue(splitListHidden(putAway = true, hasConversation = true))
        assertFalse(splitListHidden(putAway = true, hasConversation = false))
    }

    @Test fun platformHubLayoutKeepsWebParityInMainGridForStandardPhone() {
        val layout = platformHubLayout(AppState(isDemo = true), query = "", jituo = false)
        val personalization = layout.categories.first { it.first == FeatureCategory.personalization }.second
        assertTrue(personalization.any { it.platformDestination == PlatformDestination.webParityRegistry })
        assertTrue(layout.developerEntries.isEmpty())
    }

    @Test fun platformHubLayoutFoldsWebParityIntoDeveloperSectionForJituo() {
        val layout = platformHubLayout(AppState(isDemo = true), query = "", jituo = true)
        val mainDestinations = layout.categories.flatMap { it.second }.mapNotNull { it.platformDestination }
        assertFalse(PlatformDestination.webParityRegistry in mainDestinations)
        assertTrue(PlatformDestination.appearance in mainDestinations)
        assertTrue(PlatformDestination.settings in mainDestinations)
        assertEquals(listOf(PlatformDestination.webParityRegistry), layout.developerEntries.map { it.platformDestination })
    }

    @Test fun platformHubLayoutFiltersDeveloperEntriesByQueryForJituo() {
        val matchingDev = platformHubLayout(AppState(isDemo = true), query = "映射", jituo = true)
        assertEquals(listOf(PlatformDestination.webParityRegistry), matchingDev.developerEntries.map { it.platformDestination })
        assertTrue(matchingDev.categories.first { it.first == FeatureCategory.personalization }.second.isEmpty())

        val matchingMain = platformHubLayout(AppState(isDemo = true), query = "主题", jituo = true)
        assertTrue(matchingMain.developerEntries.isEmpty())
        assertTrue(
            matchingMain.categories
                .first { it.first == FeatureCategory.personalization }
                .second
                .any { it.platformDestination == PlatformDestination.appearance },
        )
    }
}
