package io.happyclaw.android

import android.view.KeyCharacterMap
import android.view.KeyEvent
import io.happyclaw.domain.AppTab
import io.happyclaw.domain.HCTextSizeScale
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

    @Test fun splitSidebarStaysVisibleWithoutActiveConversation() {
        assertFalse(splitListHidden(putAway = false, hasConversation = true))
        assertTrue(splitListHidden(putAway = true, hasConversation = true))
        assertFalse(splitListHidden(putAway = true, hasConversation = false))
    }

    @Test fun carTwoColumnLoginRequiresJituoAndWideLandscape() {
        assertTrue(useCarTwoColumnLogin(jituo = true, widthDp = 1280f, heightDp = 720f))
        assertTrue(useCarTwoColumnLogin(jituo = true, widthDp = 720f, heightDp = 540f))
        assertTrue(useCarTwoColumnLogin(jituo = true, widthDp = 900f, heightDp = 280f))
        assertFalse(useCarTwoColumnLogin(jituo = true, widthDp = 719f, heightDp = 540f))
        assertFalse(useCarTwoColumnLogin(jituo = true, widthDp = 800f, heightDp = 800f))
        assertFalse(useCarTwoColumnLogin(jituo = true, widthDp = 600f, heightDp = 900f))
        assertFalse(useCarTwoColumnLogin(jituo = false, widthDp = 1280f, heightDp = 720f))
    }

    @Test fun carLoginLayoutCompactsOnShortLandscapeWindows() {
        val compact = carLoginLayoutSpec(jituo = true, widthDp = 900f, heightDp = 280f)
        assertTrue(compact.twoColumn)
        assertTrue(compact.compactHeight)
        assertTrue(compact.horizontalBrandHeader)
        assertTrue(compact.sideBySidePairing)
        assertTrue(compact.sideBySideCredentials)
        assertTrue(compact.outerVerticalPaddingDp < 16)
        assertTrue(compact.cardVerticalPaddingDp < 20)
        assertTrue(compact.primaryButtonHeightDp >= 48)
        assertTrue(compact.secondaryButtonMinHeightDp >= 48)

        val tall = carLoginLayoutSpec(jituo = true, widthDp = 1280f, heightDp = 720f)
        assertTrue(tall.twoColumn)
        assertFalse(tall.compactHeight)
        assertFalse(tall.horizontalBrandHeader)
        assertFalse(tall.sideBySidePairing)
        assertFalse(tall.sideBySideCredentials)

        val phone = carLoginLayoutSpec(jituo = false, widthDp = 900f, heightDp = 280f)
        assertFalse(phone.twoColumn)
        assertFalse(phone.compactHeight)
    }

    @Test fun carNavigationRailLayoutAdaptsSpacingAndHeaderToAvailableHeight() {
        val phoneDefault = carNavigationRailLayout(jituo = false, usableHeightDp = 400f)
        assertEquals(0, phoneDefault.itemVerticalPaddingDp)
        assertTrue(phoneDefault.showHeader)
        assertEquals(40, phoneDefault.headerSizeDp)
        assertEquals(12, phoneDefault.headerTopPaddingDp)
        assertEquals(24, phoneDefault.headerBottomPaddingDp)

        val tallCar = carNavigationRailLayout(jituo = true, usableHeightDp = 720f)
        assertTrue(tallCar.showHeader)
        assertEquals(40, tallCar.headerSizeDp)
        assertEquals(8, tallCar.itemVerticalPaddingDp)

        val shortCar = carNavigationRailLayout(jituo = true, usableHeightDp = 400f)
        assertTrue(shortCar.showHeader)
        assertTrue(shortCar.headerSizeDp < tallCar.headerSizeDp)
        assertTrue(shortCar.itemVerticalPaddingDp in 1..7)

        val ultraShortCar = carNavigationRailLayout(jituo = true, usableHeightDp = 360f)
        assertFalse(ultraShortCar.showHeader)
        assertTrue(ultraShortCar.itemVerticalPaddingDp > 0)

        val minimalCar = carNavigationRailLayout(jituo = true, usableHeightDp = 320f)
        assertFalse(minimalCar.showHeader)
        assertEquals(0, minimalCar.itemVerticalPaddingDp)

        assertEquals(0, navigationRailItemVerticalPaddingDp(jituo = false))
        assertEquals(8, navigationRailItemVerticalPaddingDp(jituo = true))
        assertTrue(navigationRailItemVerticalPaddingDp(jituo = true, usableHeightDp = 400f) > 0)
    }

    @Test fun carTopBarRefreshDisabledInDemoOrWhileRefreshingWorkspaces() {
        assertTrue(carTopBarRefreshEnabled(isDemo = false, refreshingTabs = emptySet()))
        assertTrue(carTopBarRefreshEnabled(isDemo = false, refreshingTabs = setOf(AppTab.agents)))
        assertFalse(carTopBarRefreshEnabled(isDemo = true, refreshingTabs = emptySet()))
        assertFalse(carTopBarRefreshEnabled(isDemo = false, refreshingTabs = setOf(AppTab.workspaces)))
    }

    @Test fun carDefaultAppearanceUsesComfortableTextSizeOnlyInJituoMode() {
        assertEquals(HCTextSizeScale.standard, defaultAppearancePreferences(jituo = false).textSize)
        assertEquals(HCTextSizeScale.comfortable, defaultAppearancePreferences(jituo = true).textSize)
    }
}
