package io.happyclaw.android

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
        store.select(app); runCurrent(); store.reveal("e"); runCurrent(); store.hideAll()
        pending.complete("late-value"); runCurrent()
        assertTrue(store.state.value.revealed.isEmpty()); store.close()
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
    @Test fun unsupportedVaultHidesAndUnauthorizedClearsSecrets() = runTest {
        var expired = false; var unsupported: ServerCapability? = null
        val api = object : VaultService {
            override suspend fun credentialApps(): List<CredentialApp> = throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.credentials)
            override suspend fun credentialApp(id: String) = app
            override suspend fun revealCredential(app: String, id: String): String = throw HappyClawApiError.Unauthorized()
        }
        val store = VaultStore(api, backgroundScope, unauthorized = { expired = true }, onUnsupported = { unsupported = it })
        store.load(); runCurrent(); assertTrue(store.state.value.unsupported); assertEquals(ServerCapability.credentials, unsupported)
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
