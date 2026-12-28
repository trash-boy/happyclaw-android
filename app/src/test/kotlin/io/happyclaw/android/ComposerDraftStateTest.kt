package io.happyclaw.android

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class ComposerDraftStateTest {
    // Keep local state writes out of Paparazzi's global snapshot observer in the shared JVM.
    private fun withEditor(initial: String, test: ComposerDraftState.() -> Unit) {
        val snapshot = Snapshot.takeMutableSnapshot()
        try {
            snapshot.enter { ComposerDraftState(initial).test() }
        } finally {
            snapshot.dispose()
        }
    }

    @Test fun rapidPinyinSurvivesRepeatedOldFramesAndConflatedEcho() = withEditor("") {
        val published = mutableListOf<String>()
        for (text in listOf("n", "ni", "nih", "nihao")) {
            val composing = TextFieldValue(text, TextRange(text.length), TextRange(0, text.length))
            edit(composing) { published += it }
            repeat(2) { observeDraft("") }
            assertSame(composing, value)
        }
        val latest = value
        observeDraft("nihao")
        assertSame(latest, value)
        assertEquals(HardwareReturnAction.Ignore, resolveHardwareReturnAction(
            isHardwareKeyboard = true, isShiftPressed = false, isAltPressed = false,
            isComposing = value.composition != null, hasCompletion = true,
        ))
        edit(TextFieldValue("你好", TextRange(2))) { published += it }
        observeDraft("nihao")
        assertEquals(TextFieldValue("你好", TextRange(2)), value)
        assertEquals(listOf("n", "ni", "nih", "nihao", "你好"), published)
    }

    @Test fun intermediateEchoCannotReplaceNewerEditButExternalClearStillApplies() = withEditor("") {
        var state = AppState()
        state = state.copy(data = state.data.copy(selectedWorkspaceJid = "ws"))
        val store = WorkflowStore({ null }, { error("Draft edits are synchronous") }, { state }, { state = it(state) }, {})
        val target = requireNotNull(state.composerKey())
        val latest = { store.currentDraft(target) }
        edit(TextFieldValue("n", TextRange(1), TextRange(0, 1)), store::draft)
        val intermediate = requireNotNull(latest())
        val composing = TextFieldValue("ni", TextRange(2), TextRange(0, 2))
        edit(composing, store::draft)
        assertEquals("ni", latest())
        assertNull(store.currentDraft(null))
        assertNull(store.currentDraft("other"))
        observeDraft(intermediate, latest)
        assertSame(composing, value)
        observeDraft("ni", latest)
        assertSame(composing, value)
        store.draft("")
        observeDraft("", latest)
        assertEquals(TextFieldValue(""), value)
    }

    @Test fun middleInsertionAndSelectionOnlyChangesKeepImeRanges() = withEditor("前后") {
        val inserted = TextFieldValue("前zh后", TextRange(3), TextRange(1, 3))
        edit(inserted) { assertEquals("前zh后", it) }
        observeDraft("前后")
        assertSame(inserted, value)
        val moved = inserted.copy(selection = TextRange(2))
        edit(moved) { fail("Cursor movement must not publish another edit") }
        observeDraft("前zh后")
        assertSame(moved, value)
        val committed = moved.copy(composition = null)
        edit(committed) { fail("Committing unchanged text must not publish another edit") }
        observeDraft("前zh后")
        assertSame(committed, value)
    }

    @Test fun revertingBeforeCollectionStillPublishesDeletion() = withEditor("") {
        val published = mutableListOf<String>()
        edit(TextFieldValue("a", TextRange(1))) { published += it }
        edit(TextFieldValue("")) { published += it }
        observeDraft("")
        assertEquals(listOf("a", ""), published)
        assertEquals(TextFieldValue(""), value)
    }

    @Test fun demoSendClearsEvenWhenCollectionSkipsTheTypedDraft() = runTest {
        var state = AppState(isDemo = true, data = StateSnapshot(selectedWorkspaceJid = "ws", selectedSessionId = "s1"))
        val store = WorkflowStore({ null }, { backgroundScope }, { state }, { state = it(state) }, {})
        val target = requireNotNull(state.composerKey())
        val latest = { store.currentDraft(target) }
        withEditor("") {
            val typed = TextFieldValue("你好", TextRange(1))
            edit(typed, store::draft)
            assertEquals(typed.text, latest())
            observeDraft("", latest)
            assertSame(typed, value)

            requireNotNull(store.send())
            assertEquals(typed.text, state.activeChat().messages.single().content)
            assertEquals("", latest())
            observeDraft(state.activeChat().draft, latest)
            assertEquals(TextFieldValue(""), value)

            val next = TextFieldValue("ni", TextRange(2), TextRange(0, 2))
            edit(next, store::draft)
            observeDraft("", latest)
            observeDraft(typed.text, latest)
            assertSame(next, value)
        }
    }

    @Test fun externalRestoreToOriginalTextNeedsNoIntermediateEcho() = withEditor("前后") {
        var stored = "前后"
        val inserted = TextFieldValue("前zh后", TextRange(3), TextRange(1, 3))
        edit(inserted) { stored = it }
        observeDraft("前后") { stored }
        assertSame(inserted, value)
        stored = "前后"
        observeDraft("前后") { stored }
        assertEquals(TextFieldValue("前后", TextRange(2)), value)
    }

    @Test fun matchingEchoAdvancesBaselineForSendClear() = withEditor("") {
        val typed = TextFieldValue("发送", TextRange(1))
        edit(typed) {}
        observeDraft(typed.text)
        assertSame(typed, value)
        observeDraft("")
        assertEquals(TextFieldValue(""), value)
        val next = TextFieldValue("x", TextRange(1), TextRange(0, 1))
        edit(next) {}
        observeDraft("")
        assertSame(next, value)
    }

    @Test fun completionAndDictationReplaceCompositionAndMoveToEnd() = withEditor("/cl") {
        assertEquals(TextFieldValue("/cl", TextRange(3)), value)
        edit(TextFieldValue("/cl", TextRange(2), TextRange(1, 3))) { fail() }
        observeDraft("/clear ")
        assertEquals(TextFieldValue("/clear ", TextRange(7)), value)
        edit(value.copy(selection = TextRange(1, 4))) { fail() }
        observeDraft("/clear ")
        assertEquals(TextRange(1, 4), value.selection)
        val dictated = "/clear 语音追加"
        observeDraft(dictated)
        assertEquals(TextFieldValue(dictated, TextRange(dictated.length)), value)
    }
}
