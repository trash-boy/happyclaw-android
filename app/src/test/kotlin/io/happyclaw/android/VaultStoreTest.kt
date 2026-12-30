package io.happyclaw.android

import androidx.compose.runtime.snapshots.Snapshot
import io.happyclaw.kit.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VaultStoreTest {
    private val entry = CredentialEntry("e", "KEY")
    private val app = CredentialApp("a", "Tools", "tools", entries = listOf(entry))
    @Test fun entryEditsPreserveAutomaticPairingUnlessReminderIsExplicitlyChanged() = runTest {
        val paired = entry.copy(expiry_alert = "auto", expiry_alert_effective = "off")
        val submitted = mutableListOf<String?>()
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = app.copy(entries = listOf(paired))
            override suspend fun editCredential(app: String, id: String, value: String?, expose: Boolean, env: String?, expiryAlert: String?) { submitted += expiryAlert }
        }
        val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent()
        store.save(paired, paired.key, null, true, "TOOLS_KEY"); runCurrent()
        store.save(paired, paired.key, null, true, "TOOLS_KEY", "off"); runCurrent()
        store.save(paired, paired.key, null, true, "TOOLS_KEY", "auto"); runCurrent()
        assertEquals(listOf(null, "off", "auto"), submitted)
        assertTrue(store.state.value.selected!!.entries.single().automaticallyRenews)
        // Old servers may still edit all existing fields, but cannot receive the new preference.
        store.save(entry, entry.key, null, false, null); runCurrent()
        assertNull(submitted.last())
        store.save(entry, entry.key, null, false, null, "off"); runCurrent()
        assertEquals(4, submitted.size); assertNotNull(store.state.value.error)
        store.close()
    }

    @Test fun demoEditsPreserveExpiryAndReminderMetadata() = runTest {
        val store = VaultStore(object : VaultService {}, backgroundScope, demo = true)
        val paired = entry.copy(expires_at = "2031-01-01T00:00:00Z", expiry_alert = "auto", expiry_alert_effective = "off")
        store.select(app.copy(entries = listOf(paired)))
        store.save(paired, paired.key, null, true, "TOOLS_KEY"); runCurrent()
        val saved = store.state.value.selected!!.entries.single()
        assertTrue(saved.automaticallyRenews); assertEquals(paired.expires_at, saved.expires_at)
        store.save(saved, saved.key, null, true, null, "off"); runCurrent()
        assertEquals("off", store.state.value.selected!!.entries.single().expiry_alert_effective)
        assertFalse(store.state.value.selected!!.needsRenewal); store.close()
    }
    @Test fun revealExpiresAtThirtySecondsAndLeavingClearsIt() = runTest {
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = app
            override suspend fun revealCredential(app: String, id: String) = "test-value"
        }
        val store = VaultStore(api, backgroundScope)
        store.onWindowFocusChanged(true)
        store.select(app); runCurrent(); store.reveal("e"); runCurrent()
        assertEquals("test-value", store.state.value.revealed["e"])
        advanceTimeBy(29_999); runCurrent(); assertTrue(store.state.value.revealed.isNotEmpty())
        advanceTimeBy(1); runCurrent(); assertTrue(store.state.value.revealed.isEmpty())
        store.reveal("e"); runCurrent(); store.select(null)
        assertTrue(store.state.value.revealed.isEmpty()); store.close()
    }
    @Test fun inFlightRevealCannotReturnAfterBackgroundOrNavigation() = runTest {
        val pending = CompletableDeferred<String>()
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = app
            override suspend fun revealCredential(app: String, id: String) = withContext(NonCancellable) { pending.await() }
        }
        val store = VaultStore(api, backgroundScope)
        store.onWindowFocusChanged(true)
        store.select(app); runCurrent(); store.reveal("e"); runCurrent(); store.hideAll()
        pending.complete("late-value"); runCurrent()
        assertTrue(store.state.value.revealed.isEmpty()); store.close()
    }
    @Test fun splitScreenLossMasksAllEntriesUntilAnotherExplicitReveal() = runTest {
        val requests = mutableListOf<String>()
        val initial = app.copy(entries = app.entries + CredentialEntry("second", "OTHER"))
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = initial
            override suspend fun revealCredential(app: String, id: String): String {
                requests += id
                return "value-$id"
            }
        }
        val store = VaultStore(api, backgroundScope)
        store.select(initial); runCurrent()
        assertNull(store.reveal("e"))
        store.onWindowFocusChanged(true)
        val first = store.reveal("e")!!
        assertSame(first, store.reveal("e"))
        val second = store.reveal("second")!!
        runCurrent()
        store.onWindowFocusChanged(true)
        assertEquals(setOf("e", "second"), store.state.value.revealed.keys)

        store.onWindowFocusChanged(false)
        assertTrue(store.state.value.revealed.isEmpty())
        assertTrue(first.isCancelled && second.isCancelled)
        assertNull(store.reveal("e"))
        store.onWindowFocusChanged(false)
        store.onWindowFocusChanged(true); runCurrent()
        assertTrue(store.state.value.revealed.isEmpty())
        assertEquals(listOf("e", "second"), requests)
        store.reveal("e"); runCurrent()
        assertEquals(mapOf("e" to "value-e"), store.state.value.revealed)
        assertEquals(3, requests.size)
        store.close()
    }

    @Test fun lateResponseOrFailureCannotReplaceANewRevealAfterRapidRefocus() = runTest {
        for (fail in listOf(false, true)) {
            val pending = CompletableDeferred<Unit>()
            var calls = 0
            val api = object : VaultService {
                override suspend fun credentialApp(id: String) = app
                override suspend fun revealCredential(app: String, id: String): String {
                    if (++calls > 1) return "new"
                    return withContext(NonCancellable) {
                        pending.await()
                        if (fail) throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.credentials)
                        "old"
                    }
                }
            }
            val store = VaultStore(api, backgroundScope)
            store.select(app); store.onWindowFocusChanged(true); runCurrent()
            val old = store.reveal("e")!!
            runCurrent(); assertEquals(1, calls)
            store.onWindowFocusChanged(false)
            store.onWindowFocusChanged(true)
            assertTrue(old.isCancelled)
            runCurrent(); assertEquals(1, calls)
            assertTrue(store.state.value.revealed.isEmpty())
            store.reveal("e"); runCurrent()
            pending.complete(Unit); runCurrent()
            assertEquals("new", store.state.value.revealed["e"])
            assertFalse(store.state.value.unsupported)
            assertNull(store.state.value.error)
            store.close()
        }
    }

    @Test fun focusLossDuringInlineRequestCancelsItBeforeItReturns() = runTest {
        lateinit var store: VaultStore
        val response = CompletableDeferred<String>()
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = app
            override suspend fun revealCredential(app: String, id: String): String {
                store.onWindowFocusChanged(false)
                return withContext(NonCancellable) { response.await() }
            }
        }
        store = VaultStore(api, backgroundScope + UnconfinedTestDispatcher(testScheduler))
        store.select(app); store.onWindowFocusChanged(true)
        val request = store.reveal("e")!!
        assertTrue(request.isCancelled)
        response.complete("late"); runCurrent()
        assertTrue(store.state.value.revealed.isEmpty())
        store.onWindowFocusChanged(true); runCurrent()
        assertTrue(store.state.value.revealed.isEmpty())
        store.close()
    }

    @Test fun stoppedWindowIgnoresFocusUntilStartedAndFocusedAgain() = runTest {
        val store = VaultStore(object : VaultService {}, backgroundScope, demo = true)
        store.select(app); store.onWindowFocusChanged(true)
        store.reveal("e"); runCurrent()
        assertNotNull(store.state.value.revealed["e"])
        store.pauseLogin(); store.onWindowFocusChanged(true)
        assertNull(store.reveal("e"))
        store.resumeLogin()
        assertTrue(store.state.value.revealed.isEmpty())
        assertNull(store.reveal("e"))
        store.onWindowFocusChanged(true)
        store.reveal("e"); runCurrent()
        assertEquals("demo-value", store.state.value.revealed["e"])
        store.close()
    }

    @Test fun secureEditorCanSaveWhileTheUnderlyingWindowIsMasked() = runTest {
        val store = VaultStore(object : VaultService {}, backgroundScope, demo = true)
        store.select(app); store.onWindowFocusChanged(true)
        store.reveal("e"); runCurrent()
        store.onWindowFocusChanged(false)
        assertEquals(app, store.state.value.selected)
        assertTrue(store.state.value.revealed.isEmpty())
        store.save(entry, entry.key, "replacement", true, "TOOLS_KEY"); runCurrent()
        store.onWindowFocusChanged(true)
        assertTrue(store.state.value.selected!!.entries.single().expose_to_agents)
        assertTrue(store.state.value.revealed.isEmpty())
        assertFalse(store.state.value.toString().contains("replacement"))
        store.close()
    }

    @Test fun bulkPreservesParsedValuesAndRefreshesMaskedEntries() = runTest {
        var submitted = emptyMap<String, String>()
        val api = object : VaultService {
            override suspend fun credentialApp(id: String) = app
            override suspend fun bulkCredentials(id: String, values: Map<String, String>) { submitted = values }
        }
        val store = VaultStore(api, backgroundScope)
        store.select(app); runCurrent(); store.bulk("KEY='value=with#hash' # comment"); runCurrent()
        assertEquals(mapOf("KEY" to "value=with#hash"), submitted)
        assertTrue(store.state.value.revealed.isEmpty()); assertEquals(app, store.state.value.selected)
        store.save(entry, "KEY", null, false, "9INVALID"); runCurrent()
        assertNotNull(store.state.value.error); store.close()
    }
    @Test fun bulkRejectsEmptyCommentOnlyOrMalformedDraftsEvenWhenConfirmed() = runTest {
        var calls = 0
        val store = VaultStore(object : VaultService {
            override suspend fun credentialApp(id: String) = app
            override suspend fun bulkCredentials(id: String, values: Map<String, String>) { calls++ }
        }, backgroundScope)
        store.select(app); runCurrent()
        for (draft in listOf("", " \n\t", " # nothing\n# here", "KEY", "KEY=x\nKEY=y")) {
            val update = VaultBulkUpdate.parse(app, draft)
            assertNull(update)
            store.bulk(draft); runCurrent()
            store.bulk(update, confirmed = true); runCurrent()
            assertEquals(0, calls)
            assertFalse(store.state.value.busy)
            assertEquals(app, store.state.value.selected)
        }
        // An explicitly supplied empty value still represents a real key.
        val valid = checkNotNull(VaultBulkUpdate.parse(app, "KEY=\nNEW=123"))
        assertEquals(listOf(1, 1, 0), listOf(valid.added, valid.modified, valid.deleted))
        assertFalse(valid.requiresConfirmation)
        store.bulk(valid); runCurrent()
        assertEquals(1, calls)
        assertNull(store.state.value.error)
        store.close()
    }

    // Discard draft mutations locally. Publishing them to the shared JVM's global
    // snapshot can leave a notification pending between Paparazzi render sessions.
    private fun withBulkDraft(test: (VaultBulkDraft) -> Unit) {
        val snapshot = Snapshot.takeMutableSnapshot()
        try {
            snapshot.enter { test(VaultBulkDraft(app)) }
        } finally {
            snapshot.dispose()
        }
    }

    @Test fun bulkSaveIgnoresTapsFromBeforeAnEditAndConsumesTheCurrentDraftOnce() = withBulkDraft { draft ->
        val writes = mutableListOf<Pair<VaultBulkUpdate, Boolean>>()
        fun save(update: VaultBulkUpdate, confirmed: Boolean) { writes += update to confirmed }
        assertNull(draft.update)
        draft.submit(null, false, ::save)
        draft.edit("KEY=old")
        val old = checkNotNull(draft.update)
        for (changed in listOf("", "  ", "# comment", "KEY", "KEY=new")) {
            draft.edit(changed)
            draft.submit(old, false, ::save)
            assertTrue(writes.isEmpty())
            assertFalse(draft.confirming)
        }
        val current = checkNotNull(draft.update)
        assertEquals(mapOf("KEY" to "new"), current.values)
        repeat(2) { draft.submit(current, false, ::save) }
        assertEquals(listOf(current to false), writes)
        assertNull(draft.update)
        assertEquals("", draft.text)
    }

    @Test fun bulkConfirmationCannotSurviveCancelOrAnInterveningEdit() = withBulkDraft { draft ->
        val writes = mutableListOf<Pair<VaultBulkUpdate, Boolean>>()
        fun save(update: VaultBulkUpdate, confirmed: Boolean) { writes += update to confirmed }
        draft.edit("NEW=value")
        val original = checkNotNull(draft.update)
        draft.submit(original, true, ::save)
        repeat(2) { draft.submit(original, false, ::save) }
        assertTrue(draft.confirming)
        draft.cancelDeletion()
        draft.submit(original, true, ::save)
        assertFalse(draft.confirming)
        assertEquals("NEW=value", draft.text)
        val reopened = checkNotNull(draft.update)
        draft.submit(reopened, false, ::save)
        assertTrue(draft.confirming)
        draft.edit("")
        assertFalse(draft.confirming)
        draft.submit(reopened, true, ::save)
        draft.edit("NEW=value")
        val current = checkNotNull(draft.update)
        draft.submit(current, false, ::save)
        draft.submit(original, true, ::save)
        draft.submit(reopened, true, ::save)
        assertTrue(writes.isEmpty())
        assertTrue(draft.confirming)
        repeat(2) { draft.submit(current, true, ::save) }
        assertEquals(listOf(current to true), writes)
        assertFalse(draft.confirming)
        assertNull(draft.update)
    }

    @Test fun reopeningDeletionWithoutEditingOnlyAcceptsTheNewConfirmationOnce() = withBulkDraft { draft ->
        val writes = mutableListOf<VaultBulkUpdate>()
        fun save(update: VaultBulkUpdate, confirmed: Boolean) {
            assertTrue(confirmed)
            writes += update
        }
        draft.edit("NEW=value")
        val first = checkNotNull(draft.update)
        draft.submit(first, false, ::save)
        draft.cancelDeletion()
        draft.submit(first, false, ::save)
        assertFalse(draft.confirming)
        val second = checkNotNull(draft.update)
        assertEquals(first.values, second.values)
        draft.submit(second, false, ::save)
        draft.submit(first, true, ::save)
        assertTrue(writes.isEmpty())
        repeat(2) { draft.submit(second, true, ::save) }
        assertEquals(listOf(second), writes)
        assertFalse(draft.confirming)
    }

    @Test fun bulkDeletionRequiresConfirmationOfTheCurrentAppAndKeySet() = runTest {
        var current = app.copy(entries = listOf(entry, CredentialEntry("b", "DROP"), CredentialEntry("c", "OLD")))
        val submitted = mutableListOf<Map<String, String>>()
        val store = VaultStore(object : VaultService {
            override suspend fun credentialApp(id: String) = current
            override suspend fun bulkCredentials(id: String, values: Map<String, String>) { submitted += values }
        }, backgroundScope)
        store.select(current); runCurrent()
        val text = "KEY='updated#value'\nADD=new"
        val update = checkNotNull(VaultBulkUpdate.parse(current, text))
        assertEquals(listOf(1, 1, 2), listOf(update.added, update.modified, update.deleted))
        assertTrue(update.requiresConfirmation)
        store.bulk(text); runCurrent()
        store.bulk(update, confirmed = false); runCurrent()
        assertTrue(submitted.isEmpty())
        current = current.copy(entries = current.entries + CredentialEntry("d", "ANOTHER"))
        store.select(current); runCurrent()
        store.bulk(update, confirmed = true); runCurrent()
        assertTrue(submitted.isEmpty())
        val fresh = checkNotNull(VaultBulkUpdate.parse(current, text))
        assertEquals(3, fresh.deleted)
        store.onWindowFocusChanged(false) // The confirmation dialog owns focus.
        store.bulk(fresh, confirmed = true); runCurrent()
        assertEquals(mapOf("KEY" to "updated#value", "ADD" to "new"), submitted.single())
        assertFalse(store.state.value.toString().contains("updated#value"))
        current = current.copy(id = "other")
        store.select(current); runCurrent()
        store.bulk(fresh, confirmed = true); runCurrent()
        assertEquals(1, submitted.size)
        store.close()
    }

    @Test fun bulkIgnoresReentryAndNeverRefreshesAfterCancellation() = runTest {
        var calls = 0
        var reads = 0
        val release = CompletableDeferred<Unit>()
        val store = VaultStore(object : VaultService {
            override suspend fun credentialApp(id: String): CredentialApp { reads++; return app }
            override suspend fun bulkCredentials(id: String, values: Map<String, String>) {
                calls++
                if (calls == 1) withContext(NonCancellable) { release.await() } else error("write failed")
            }
        }, backgroundScope)
        store.select(app); runCurrent()
        val request = store.bulk("KEY=one"); runCurrent()
        store.bulk("KEY=two"); runCurrent()
        assertTrue(store.state.value.busy)
        assertEquals(1, calls)
        request.cancel(); release.complete(Unit); runCurrent()
        assertTrue(request.isCancelled)
        assertEquals(1, reads)
        assertFalse(store.state.value.busy)
        assertNull(store.state.value.error)
        store.bulk("KEY=three"); runCurrent()
        assertEquals(2, calls)
        assertEquals(1, reads)
        assertFalse(store.state.value.busy)
        assertEquals(R.string.request_failed, store.state.value.error)
        store.close()
    }

    @Test fun unsupportedVaultHidesAndUnauthorizedClearsSecrets() = runTest {
        var expired = false; var unsupported: ServerCapability? = null
        val api = object : VaultService {
            override suspend fun credentialApps(): List<CredentialApp> = throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.credentials)
            override suspend fun credentialApp(id: String) = app
            override suspend fun revealCredential(app: String, id: String): String = throw HappyClawApiError.Unauthorized()
        }
        val store = VaultStore(api, backgroundScope, unauthorized = { expired = true }, onUnsupported = { unsupported = it })
        store.load(); runCurrent(); assertTrue(store.state.value.unsupported); assertEquals(ServerCapability.credentials, unsupported)
        store.onWindowFocusChanged(true)
        store.select(app); runCurrent(); store.reveal("e"); runCurrent()
        assertTrue(expired); assertTrue(store.state.value.revealed.isEmpty()); store.close()
    }
    @Test fun demoVaultIsFullyOffline() = runTest {
        val store = VaultStore(object : VaultService {}, backgroundScope, demo = true)
        store.load(); runCurrent(); assertTrue(store.state.value.apps.isNotEmpty())
        store.select(store.state.value.apps.first()); store.save(null, "NEW", "sample", true, "TOOLS_KEY"); runCurrent()
        assertTrue(store.state.value.selected!!.entries.any { it.key == "NEW" }); store.close()
    }
}
