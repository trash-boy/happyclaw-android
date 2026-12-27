package io.happyclaw.android

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class ComposerDraftStateTest {
    @Test fun pinyinCompositionSurvivesStateFlowLagWithoutDroppingCharsOrComposition() {
        val state = ComposerDraftState("")

        // Frame 1: user types "n" with active IME composition; StateFlow has not emitted yet.
        val first = TextFieldValue("n", selection = TextRange(1), composition = TextRange(0, 1))
        assertEquals(LocalDraftEdit("n", 1L), state.onValueChange(first))
        assertEquals(first, state.syncExternalDraft("", DraftSyncState()))

        // Frame 2: user rapidly types "i" and "h" before StateFlow catches up.
        val second = TextFieldValue("ni", selection = TextRange(2), composition = TextRange(0, 2))
        val third = TextFieldValue("nih", selection = TextRange(3), composition = TextRange(0, 3))
        assertEquals(LocalDraftEdit("ni", 2L), state.onValueChange(second))
        assertEquals(LocalDraftEdit("nih", 3L), state.onValueChange(third))

        // Lagged StateFlow delivers seq 1 ("n") first — must be recognized as our own stale echo.
        assertEquals(third, state.syncExternalDraft("n", DraftSyncState(localSeq = 1L)))

        // StateFlow conflates seq 2 ("ni") and delivers seq 3 ("nih") — composition and cursor stay intact.
        assertEquals(third, state.syncExternalDraft("nih", DraftSyncState(localSeq = 3L)))

        // IME commits Chinese candidate "你好".
        val committed = TextFieldValue("你好", selection = TextRange(2), composition = null)
        assertEquals(LocalDraftEdit("你好", 4L), state.onValueChange(committed))
        assertEquals(committed, state.syncExternalDraft("nih", DraftSyncState(localSeq = 3L)))
        assertEquals(committed, state.syncExternalDraft("你好", DraftSyncState(localSeq = 4L)))
    }

    @Test fun middleInsertionPreservesCursorAndComposition() {
        val state = ComposerDraftState("你好世界")
        assertEquals(TextRange(4), state.value.selection)

        // Move cursor to the middle without changing text — must not emit a redundant draft update.
        val moved = TextFieldValue("你好世界", selection = TextRange(2))
        assertNull(state.onValueChange(moved))
        assertEquals(moved, state.syncExternalDraft("你好世界", DraftSyncState()))

        // Compose Pinyin in the middle of existing text while StateFlow lags by a frame.
        val composing1 = TextFieldValue("你好x世界", selection = TextRange(3), composition = TextRange(2, 3))
        assertEquals(LocalDraftEdit("你好x世界", 1L), state.onValueChange(composing1))
        assertEquals(composing1, state.syncExternalDraft("你好世界", DraftSyncState()))

        val composing2 = TextFieldValue("你好xi世界", selection = TextRange(4), composition = TextRange(2, 4))
        assertEquals(LocalDraftEdit("你好xi世界", 2L), state.onValueChange(composing2))
        assertEquals(composing2, state.syncExternalDraft("你好x世界", DraftSyncState(localSeq = 1L)))

        // Commit candidate "小" — cursor stays at 3 (after "小"), never jumps to end (5).
        val committed = TextFieldValue("你好小世界", selection = TextRange(3), composition = null)
        assertEquals(LocalDraftEdit("你好小世界", 3L), state.onValueChange(committed))
        assertEquals(committed, state.syncExternalDraft("你好xi世界", DraftSyncState(localSeq = 2L)))
        assertEquals(committed, state.syncExternalDraft("你好小世界", DraftSyncState(localSeq = 3L)))
        assertEquals(TextRange(3), state.value.selection)
    }

    @Test fun insertThenUndoInMiddleIgnoresStaleOldDraftAndDelayedIntermediateEcho() {
        val state = ComposerDraftState("ab")
        val cursorMiddle = TextFieldValue("ab", selection = TextRange(1))
        assertNull(state.onValueChange(cursorMiddle))

        // Insert "x" at index 1 then immediately delete it back to "ab" with cursor at 1.
        assertEquals(LocalDraftEdit("axb", 1L), state.onValueChange(TextFieldValue("axb", selection = TextRange(2))))
        assertEquals(LocalDraftEdit("ab", 2L), state.onValueChange(cursorMiddle))

        // Recomposition 1 arrives with the old pre-edit snapshot ("ab", seq 0) — must NOT forget in-flight seq 1/2.
        assertEquals(cursorMiddle, state.syncExternalDraft("ab", DraftSyncState(localSeq = 0L)))

        // Recomposition 2 delivers the delayed intermediate echo ("axb", seq 1) — must NOT resurrect "x" or move cursor.
        assertEquals(cursorMiddle, state.syncExternalDraft("axb", DraftSyncState(localSeq = 1L)))

        // Recomposition 3 delivers the final echo ("ab", seq 2) — cursor must remain at 1.
        assertEquals(cursorMiddle, state.syncExternalDraft("ab", DraftSyncState(localSeq = 2L)))
        assertEquals(TextRange(1), state.value.selection)

        // Subsequent external dictation append is applied and moves cursor to end.
        val dictated = state.syncExternalDraft(
            "ab c",
            DraftSyncState(localSeq = 2L, externalVersion = 1L, lastWriteWasExternal = true),
        )
        assertEquals("ab c", dictated.text)
        assertEquals(TextRange(4), dictated.selection)
        assertNull(dictated.composition)
    }

    @Test fun externalClearAfterSendResetsEvenWhenEmptyStringWasTypedLocally() {
        val state = ComposerDraftState("旧")

        // User deletes all text to "" and types "新" before StateFlow emits either edit.
        assertEquals(LocalDraftEdit("", 1L), state.onValueChange(TextFieldValue("", TextRange(0))))
        assertEquals(LocalDraftEdit("新", 2L), state.onValueChange(TextFieldValue("新", TextRange(1))))

        // Send completes and StateFlow conflates intermediate updates, delivering only "" with externalVersion = 1.
        val clearedSync = DraftSyncState(localSeq = 2L, externalVersion = 1L, lastWriteWasExternal = true)
        val cleared = state.syncExternalDraft("", clearedSync)
        assertEquals("", cleared.text)
        assertEquals(TextRange(0), cleared.selection)
        assertNull(cleared.composition)

        // Repeated recomposition with the same cleared snapshot stays empty.
        assertEquals(TextFieldValue("", TextRange(0)), state.syncExternalDraft("", clearedSync))

        // Typing a new draft after send-clear is not clobbered by the previous cleared snapshot.
        val nextMsg = TextFieldValue("再发", TextRange(2), composition = TextRange(0, 2))
        assertEquals(LocalDraftEdit("再发", 3L), state.onValueChange(nextMsg))
        assertEquals(nextMsg, state.syncExternalDraft("", clearedSync))
        assertEquals(nextMsg, state.syncExternalDraft("再发", clearedSync.localEdit(3L)))
    }

    @Test fun externalClearWhileLocalEditPendingResetsValueAndIgnoresOlderEcho() {
        val state = ComposerDraftState("你")
        val local = TextFieldValue("你好", selection = TextRange(2), composition = TextRange(1, 2))
        assertEquals(LocalDraftEdit("你好", 1L), state.onValueChange(local))

        // Send completes and clears draft before "你好" echoed back.
        val cleared = state.syncExternalDraft(
            "",
            DraftSyncState(localSeq = 0L, externalVersion = 1L, lastWriteWasExternal = true),
        )
        assertEquals("", cleared.text)
        assertEquals(TextRange(0), cleared.selection)
        assertNull(cleared.composition)

        // Even an out-of-order older snapshot from externalVersion 0 is ignored.
        val afterStale = state.syncExternalDraft(
            "你好",
            DraftSyncState(localSeq = 1L, externalVersion = 0L, lastWriteWasExternal = false),
        )
        assertEquals("", afterStale.text)
        assertEquals(TextRange(0), afterStale.selection)
    }

    @Test fun localEditAfterExternalClearSupersedesConflatedExternalVersion() {
        val state = ComposerDraftState("旧")
        assertEquals(LocalDraftEdit("新", 1L), state.onValueChange(TextFieldValue("新", TextRange(1))))

        // External clear occurred in store (externalVersion = 1), then user typed seq 2 before Compose collected.
        val next = TextFieldValue("下", selection = TextRange(1), composition = TextRange(0, 1))
        assertEquals(LocalDraftEdit("下", 2L), state.onValueChange(next))

        // StateFlow conflated to the latest local edit (lastWriteWasExternal = false) carrying externalVersion = 1.
        assertEquals(
            next,
            state.syncExternalDraft("下", DraftSyncState(localSeq = 2L, externalVersion = 1L, lastWriteWasExternal = false)),
        )
    }

    @Test fun externalAutocompleteAndDictationReplaceTextAndMoveCursorToEnd() {
        val state = ComposerDraftState("")
        assertEquals(LocalDraftEdit("/cl", 1L), state.onValueChange(TextFieldValue("/cl", TextRange(3))))
        val afterLocal = DraftSyncState(localSeq = 1L)
        state.syncExternalDraft("/cl", afterLocal)

        // Autocomplete replaces "/cl" with "/clear".
        val afterAutocomplete = afterLocal.externalUpdate()
        val completed = state.syncExternalDraft("/clear", afterAutocomplete)
        assertEquals("/clear", completed.text)
        assertEquals(TextRange(6), completed.selection)
        assertNull(completed.composition)

        // Move cursor to middle, then voice dictation appends text — cursor moves to the new end.
        assertNull(state.onValueChange(TextFieldValue("/clear", TextRange(2))))
        val afterDictation = afterAutocomplete.externalUpdate()
        val appended = state.syncExternalDraft("/clear 明天提醒我", afterDictation)
        assertEquals("/clear 明天提醒我", appended.text)
        assertEquals(TextRange("/clear 明天提醒我".length), appended.selection)
        assertNull(appended.composition)
    }

    @Test fun sessionReentryContinuesLocalSequenceMonotonically() {
        val initialSync = DraftSyncState(localSeq = 5L, externalVersion = 2L, lastWriteWasExternal = false)
        val state = ComposerDraftState("已有", initialSync)

        val edited = TextFieldValue("已有!", TextRange(3))
        assertEquals(LocalDraftEdit("已有!", 6L), state.onValueChange(edited))
        assertEquals(edited, state.syncExternalDraft("已有", initialSync))
        assertEquals(edited, state.syncExternalDraft("已有!", initialSync.localEdit(6L)))
    }
}
