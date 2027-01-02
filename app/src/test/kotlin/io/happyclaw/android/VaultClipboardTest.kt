package io.happyclaw.android

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class VaultClipboardTest {
    internal class FakeClipboard {
        var time = 100L
        var label: String? = null
        var readable = true
        var denyRead = false
        var denyWrite = false
        var denyClear = false
        var reads = 0
        var clears = 0
        var onRead: (() -> Unit)? = null
        var onCommitRead: (() -> Unit)? = null
        var commitReads = 0
        var changed: (() -> Unit)? = null
        var defer = false
        var rejectPost = false
        var rejectListener = false
        val posted = ArrayDeque<Runnable>()
        val timers = mutableListOf<Runnable>()
        val clipboard = VaultClipboard(
            write = { marker, _ ->
                if (denyWrite) throw SecurityException()
                label = marker
            },
            readMarker = {
                reads++
                if (denyRead) throw SecurityException()
                val observed = label
                onRead?.invoke()
                if (readable) observed else null
            },
            observeChanges = { listener ->
                if (rejectListener) throw SecurityException()
                assertNull(changed)
                changed = listener
                val stop: () -> Unit = { assertSame(listener, changed); changed = null }
                stop
            },
            post = { task ->
                if (rejectPost) throw IllegalStateException()
                if (defer) posted.addLast(task) else task.run()
            },
            clearIfMatching = { marker, stillPending ->
                clearMatchingVaultClip(marker, stillPending, current = {
                    commitReads++
                    if (denyRead) throw SecurityException()
                    val observed = label
                    onCommitRead?.invoke()
                    if (readable) observed else null
                }, clear = {
                    if (denyClear) throw SecurityException()
                    clears++
                    label = null
                })
            },
            now = { time },
            schedule = { delay, task ->
                assertEquals(60_000L, delay)
                timers += task
            },
        )
    }

    private class RestartableClipboard {
        var time = 500L
        var label: String? = null
        var disk: Pair<String, Long>? = null
        var next: Pair<Long, Runnable>? = null
        var readable = true
        var storageFailed = false
        var rejectCopy = false
        var clears = 0

        fun start(): VaultClipboard {
            next = null // Process death discards callbacks and the in-memory record.
            return VaultClipboard(
                restore = {
                    check(!storageFailed)
                    disk?.let { PendingVaultClip(it.first, it.second) }
                },
                persist = { clip ->
                    check(!storageFailed)
                    disk = clip?.let { it.marker to it.expiresAt }
                },
                now = { time }, schedule = { delay, task -> next = delay to task },
                write = { marker, _ -> check(!rejectCopy); label = marker },
                readMarker = { label.takeIf { readable } },
                observeChanges = { {} }, post = { it.run() },
                clearIfMatching = { marker, pending ->
                    clearMatchingVaultClip(marker, pending, { label }) { clears++; label = null }
                },
            )
        }
    }

    @Test fun restartBeforeDeadlineSchedulesOnlyTheRemainingTimeAndRetiresTheRecord() = with(RestartableClipboard()) {
        start().copy("never persist this value")
        val marker = UUID.fromString(label).toString()
        assertEquals(marker to 60_500L, disk)
        time += 45_000
        val restored = start()
        val (delay, callback) = checkNotNull(next)
        assertEquals(15_000L, delay)
        restored.checkExpired()
        assertEquals(marker, label)
        time += delay
        callback.run()
        assertNull(label)
        assertNull(disk)
        label = marker
        start().checkExpired()
        assertEquals(1, clears)
        assertEquals(marker, label)
    }

    @Test fun expiredRestartWaitsForFocusAndOnlyClearsItsOwnCopy() {
        for (replaced in listOf(false, true)) with(RestartableClipboard()) {
            val original = start()
            original.copy("test")
            val record = checkNotNull(disk)
            rejectCopy = true
            original.copy("rejected")
            assertEquals(record, disk)
            time += 90_000
            val restored = start()
            assertNull(next)
            assertEquals(0, clears)
            readable = false
            restored.checkExpired()
            assertEquals(record, disk)
            if (replaced) label = "other-app"
            readable = true
            restored.checkExpired()
            assertNull(disk)
            assertEquals(if (replaced) "other-app" else null, label)
            assertEquals(if (replaced) 0 else 1, clears)
        }
    }

    @Test fun resetElapsedClockDoesNotExtendTheLifetimeOfARestoredCopy() = with(RestartableClipboard()) {
        time = 1_000_000L
        start().copy("temporary")
        time = 100L
        val restored = start()
        assertNull(next)
        assertEquals(0, clears)
        restored.checkExpired()
        assertEquals(1, clears)
        assertNull(disk)
    }

    @Test fun storageFailureStillAllowsInProcessCleanup() = with(RestartableClipboard()) {
        storageFailed = true
        start().copy("temporary")
        assertNull(disk)
        time += 60_000
        checkNotNull(next).second.run()
        assertEquals(1, clears)
    }

    @Test fun cancelledVerificationReleasesListenerAndCanRetry() = with(FakeClipboard()) {
        clipboard.copy("temporary")
        time += 60_000
        onCommitRead = { throw java.util.concurrent.CancellationException() }
        assertThrows(java.util.concurrent.CancellationException::class.java) { clipboard.checkExpired() }
        assertNull(changed)
        assertEquals(0, clears)
        onCommitRead = null
        clipboard.checkExpired()
        assertEquals(1, clears)
    }

    @Test fun pendingCleanupOnlyRetainsTheRandomMarkerAndOriginalDeadline() = with(FakeClipboard()) {
        clipboard.copy("vault-only-test-value")
        val marker = UUID.fromString(checkNotNull(label)).toString()
        val deadline = time + 60_000L
        readable = false
        time = deadline
        timers.single().run()

        // Inspect the actual retained fields without exposing the cleanup record to callers.
        val field = VaultClipboard::class.java.getDeclaredField("pending").apply { isAccessible = true }
        val record = checkNotNull(field.get(clipboard))
        val retained = record.javaClass.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .associate { it.isAccessible = true; it.name to it.get(record) }
        assertEquals(mapOf("marker" to marker, "expiresAt" to deadline), retained)
    }

    @Test fun timeoutClearsOnlyAtDeadlineAndOnlyOnce() = with(FakeClipboard()) {
        clipboard.checkExpired()
        clipboard.copy("test-value")
        val marker = checkNotNull(label)
        assertEquals(marker, UUID.fromString(marker).toString())
        time += 59_999
        clipboard.checkExpired()
        assertEquals(0, reads)
        assertEquals(marker, label)
        time++
        timers.single().run()
        assertEquals(2, reads) // Initial match and immediate confirmation.
        assertEquals(1, commitReads)
        assertNull(changed)
        clipboard.checkExpired()
        assertNull(label)
        assertEquals(2, reads)
        assertEquals(1, commitReads)
        assertEquals(1, clears)
    }

    @Test fun unavailableAtTimeoutRetriesOnFocusEvenIfTheTimerWasDelayed() = with(FakeClipboard()) {
        clipboard.copy("test-value")
        readable = false
        time += 60_000
        timers.single().run()
        time += 90_000
        clipboard.checkExpired()
        assertEquals(0, clears)
        assertEquals(2, reads)
        readable = true
        clipboard.checkExpired()
        assertEquals(1, clears)
        assertEquals(4, reads)

        clipboard.copy("another-value")
        time += 120_000
        clipboard.checkExpired()
        assertEquals(6, reads)
        timers.last().run()
        assertEquals(2, clears)
        assertEquals(6, reads)
    }

    @Test fun deniedReadsAndClearsRemainRetryableWithoutExtendingExpiry() = with(FakeClipboard()) {
        clipboard.copy("test-value")
        time += 60_000
        denyRead = true
        timers.single().run()
        assertEquals(1, reads)
        denyRead = false
        denyClear = true
        clipboard.checkExpired()
        assertEquals(0, clears)
        assertEquals(3, reads)
        denyClear = false
        clipboard.checkExpired()
        assertEquals(1, clears)
        assertEquals(5, reads)
    }

    @Test fun replacementBeforeExpiryOrDuringLossOfAccessRetiresTheMarker() {
        for (replacement in listOf("other-app", "")) {
            for (availableAtTimeout in listOf(true, false)) {
                with(FakeClipboard()) {
                    clipboard.copy("test-value")
                    val original = label
                    readable = availableAtTimeout
                    if (readable) label = replacement
                    time += 60_000
                    timers.single().run()
                    if (!readable) label = replacement
                    readable = true
                    clipboard.checkExpired()
                    assertEquals(replacement, label)
                    // Even restoring a clip from history must not reactivate a retired marker.
                    label = original
                    clipboard.checkExpired()
                    assertEquals(0, clears)
                    assertEquals(if (availableAtTimeout) 1 else 2, reads)
                }
            }
        }
    }

    @Test fun externalReplacementAfterTheFirstSnapshotSurvivesExpiryAndFocusRetry() {
        for (retry in listOf(false, true)) {
            for (replacement in listOf("other-app", "")) {
                with(FakeClipboard()) {
                    clipboard.copy("test-value")
                    val original = label
                    time += 60_000
                    if (retry) {
                        readable = false
                        timers.single().run()
                        readable = true
                        time += 90_000
                    }
                    // Another writer changes the system clipboard without touching vault state.
                    onRead = { onRead = null; label = replacement }
                    if (retry) clipboard.checkExpired() else timers.single().run()
                    assertEquals(replacement, label)
                    assertEquals(0, clears)
                    assertEquals(if (retry) 3 else 2, reads)
                    label = original
                    clipboard.checkExpired()
                    assertEquals(original, label)
                    assertEquals(0, clears)
                }
            }
        }
    }

    @Test fun replacementAfterSecondSnapshotSurvivesBothTimeoutAndFocusRecovery() {
        for (retry in listOf(false, true)) {
            for (replacement in listOf("other-app", "")) {
                with(FakeClipboard()) {
                    defer = true
                    clipboard.copy("first")
                    val original = label
                    time += 60_000
                    if (retry) {
                        readable = false
                        timers.single().run()
                        assertNull(changed)
                        readable = true
                        time += 90_000
                    }
                    val second = reads + 2
                    // The system took its snapshot but has not delivered a change notification.
                    onRead = { if (reads == second) label = replacement }
                    if (retry) clipboard.checkExpired() else timers.single().run()
                    assertEquals(second, reads)
                    assertEquals(0, clears)
                    posted.removeFirst().run()
                    assertEquals(1, commitReads)
                    assertEquals(replacement, label)
                    assertNull(changed)
                    label = original
                    clipboard.checkExpired()
                    assertEquals(second, reads)
                    assertTrue(posted.isEmpty())
                    assertEquals(0, clears)
                }
            }
        }
    }

    @Test fun changeNotificationInvalidatesQueuedCheckEvenIfHistoryRestoresTheLabel() = with(FakeClipboard()) {
        defer = true
        clipboard.copy("first")
        val original = label
        time += 60_000
        timers.single().run()
        clipboard.checkExpired()
        assertEquals(1, posted.size)
        label = "other-app"
        checkNotNull(changed).invoke()
        label = original
        posted.removeFirst().run()
        clipboard.checkExpired()
        assertNull(changed)
        assertEquals(0, commitReads)
        assertEquals(0, clears)
        assertEquals(original, label)
    }

    @Test fun queuedCleanupCannotConsumeTheNextCopyOrItsTimer() = with(FakeClipboard()) {
        defer = true
        clipboard.copy("first")
        time += 60_000
        timers.single().run()
        clipboard.copy("second")
        val second = label
        posted.removeFirst().run()
        assertNull(changed)
        assertEquals(0, commitReads)
        time += 59_999
        clipboard.checkExpired()
        assertTrue(posted.isEmpty())
        assertEquals(second, label)
        time++
        timers.last().run()
        assertEquals(0, clears)
        posted.removeFirst().run()
        assertEquals(1, commitReads)
        assertEquals(1, clears)
        assertNull(changed)
        assertNull(label)
    }

    @Test fun changeOrNewCopyDuringFinalReadCancelsTheMutation() {
        for (vaultCopy in listOf(false, true)) {
            with(FakeClipboard()) {
                clipboard.copy("first")
                val original = label
                time += 60_000
                onCommitRead = {
                    if (vaultCopy) clipboard.copy("second") else label = "other-app"
                    checkNotNull(changed).invoke()
                }
                timers.single().run()
                assertEquals(1, commitReads)
                assertNotEquals(original, label)
                assertEquals(0, clears)
                assertNull(changed)
                onCommitRead = null
                time += 59_999
                clipboard.checkExpired()
                assertEquals(0, clears)
                time++
                timers.last().run()
                assertEquals(if (vaultCopy) 1 else 0, clears)
                if (!vaultCopy) assertEquals("other-app", label)
            }
        }
    }

    @Test fun failedObservationPostingAndFinalAccessReleaseListenerAndRetryAtOriginalDeadline() {
        for (failure in listOf("listener", "post", "missing", "denied", "clear")) {
            with(FakeClipboard()) {
                defer = true
                clipboard.copy("first")
                val original = label
                time += 60_000
                rejectListener = failure == "listener"
                rejectPost = failure == "post"
                timers.single().run()
                if (!rejectListener && !rejectPost) {
                    readable = failure != "missing"
                    denyRead = failure == "denied"
                    denyClear = failure == "clear"
                    posted.removeFirst().run()
                }
                assertNull(changed)
                assertEquals(original, label)
                assertEquals(0, clears)
                rejectListener = false
                rejectPost = false
                denyClear = false
                denyRead = false
                readable = true
                clipboard.checkExpired()
                posted.removeFirst().run()
                assertNull(changed)
                assertEquals(1, clears)
                assertNull(label)
            }
        }
    }

    @Test fun lostAccessDuringConfirmationLeavesTheExpiredCheckPending() {
        for (throws in listOf(false, true)) {
            with(FakeClipboard()) {
                clipboard.copy("test-value")
                val original = label
                time += 60_000
                onRead = {
                    if (reads == 2) {
                        if (throws) throw SecurityException()
                        readable = false
                    }
                }
                timers.single().run()
                assertEquals(2, reads)
                assertEquals(original, label)
                assertEquals(0, clears)
                onRead = null
                readable = true
                clipboard.checkExpired()
                assertEquals(1, clears)
                assertNull(label)
            }
        }
    }

    @Test fun newVaultCopyDuringConfirmationKeepsItsOwnDeadline() = with(FakeClipboard()) {
        clipboard.copy("first")
        val first = label
        time += 60_000
        onRead = { if (reads == 2) clipboard.copy("second") }
        timers.single().run()
        assertEquals(2, reads)
        assertNotEquals(first, label)
        assertEquals(0, clears)
        time += 59_999
        clipboard.checkExpired()
        assertEquals(0, clears)
        time++
        timers.last().run()
        assertEquals(1, clears)
    }

    @Test fun newerCopyGetsItsOwnDeadlineEvenForTheSameValueAndAStaleTimer() = with(FakeClipboard()) {
        clipboard.copy("same-value")
        val first = label
        time += 50_000
        clipboard.copy("same-value")
        assertNotEquals(first, label)
        time += 10_000
        timers.first().run()
        assertEquals(0, reads)
        time += 50_000
        timers.last().run()
        assertEquals(1, clears)
    }

    @Test fun rejectedCopyDoesNotReplacePreviousCleanup() = with(FakeClipboard()) {
        clipboard.copy("first")
        val first = label
        time += 40_000
        denyWrite = true
        clipboard.copy("rejected")
        assertEquals(first, label)
        time += 20_000
        timers.single().run()
        assertEquals(1, clears)
    }

    @Test fun reentrantCopyDuringDescriptionReadCannotBeClearedByTheOldCheck() = with(FakeClipboard()) {
        clipboard.copy("first")
        val first = label
        time += 60_000
        onRead = { clipboard.copy("second") }
        timers.single().run()
        assertEquals(0, clears)
        assertNotEquals(first, label)
        onRead = null
        time += 60_000
        timers.last().run()
        assertEquals(1, clears)
    }
}
