package io.happyclaw.android

import io.happyclaw.domain.*
import io.happyclaw.kit.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppStoreTest {
    private val stores = mutableListOf<AppStore>()
    private val user = UserPublic("alice-id", "alice")
    private val saved = ServerCredentials("https://claw.example", "alice", "secret")
    private val initial = StateSnapshot(HappyClawFixtures.workspaces, HappyClawFixtures.workspaces.associate { it.jid to HappyClawFixtures.sessions })
    private val credentials = MemoryCredentials()
    private val appearance = MemoryAppearance()
    private val snapshots = MemorySnapshots()
    private val service = FakeService()
    private var creates = 0
    private var sockets = 0
    private var socketCloses = 0
    private var socketReconnects = 0
    private var socketError: Exception? = null
    private val socketEvents = MutableSharedFlow<Boolean>()

    private fun TestScope.store(autoRestore: Boolean = false, factory: ((String, String?) -> AppService)? = null,
        monitor: NetworkMonitor? = null, trust: CleartextTrust = MemoryCleartextTrust()) = AppStore(
        credentials, appearance, factory ?: { _, _ -> creates++; service }, snapshots,
        socketFactory = { sockets++; object : AppSocket {
            override val events = flow { socketError?.let { throw it }; emitAll(socketEvents.map { if (it) HappyClawSocketEvent.Connected else HappyClawSocketEvent.Disconnected(null) }) }
            override fun close() { socketCloses++ }
            override fun reconnect() { socketReconnects++ }
        } },
        scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), autoRestore = autoRestore,
        networkMonitor = monitor, cleartextTrust = trust,
    ).also { stores += it }

    @After fun cleanUp() { stores.forEach { it.close() } }

    @Test fun newViewModelKeepsApplicationStateAndSocket() = runTest {
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        val first = AppViewModel(store)
        val recreated = AppViewModel(store)
        assertSame(first.state, recreated.state)
        assertSame(first.workflows, recreated.workflows)
        assertSame(first.vaultStore(), recreated.vaultStore())
        assertEquals(ConnectionState.connected, recreated.state.value.connection)
        assertEquals(1, sockets)
        assertEquals(0, socketCloses)
    }

    @Test fun revealedCredentialStaysOutOfApplicationStateAndPersistedSnapshots() = runTest {
        val secret = "vault-only-test-value"
        val app = CredentialApp("a", "Tools", "tools", entries = listOf(CredentialEntry("e", "KEY")))
        val api = object : AppService by service {
            override suspend fun credentialApp(id: String) = app
            override suspend fun revealCredential(app: String, id: String) = secret
        }
        val store = store(factory = { _, _ -> api })
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        val vault = store.vaultStore()
        vault.select(app); vault.onWindowFocusChanged(true); runCurrent()
        vault.reveal("e"); runCurrent()
        snapshots.values.clear()
        store.selectSession(initial.workspaces.last().jid, HappyClawFixtures.sessions.last().id)
        runCurrent()
        assertEquals(secret, vault.state.value.revealed["e"])
        assertFalse(store.state.value.toString().contains(secret))
        val snapshot = checkNotNull(snapshots.values[saved])
        assertFalse(HappyClawJson.encodeToString(StateSnapshot.serializer(), snapshot).contains(secret))
        vault.onWindowFocusChanged(false)
        assertTrue(AppViewModel(store).vaultStore().state.value.revealed.isEmpty())
    }

    @Test fun vaultLoginSurvivesViewModelRecreationAndRetiresWithAccount() = runTest {
        val store = store()
        store.enterDemoMode(); runCurrent()
        val vault = AppViewModel(store).vaultStore()
        vault.load(); runCurrent(); vault.select(vault.state.value.apps.first())
        vault.startLogin(); runCurrent()
        val recreated = AppViewModel(store).vaultStore()
        assertSame(vault, recreated)
        assertEquals("demo-login", recreated.state.value.login!!.sessionId)
        assertNotNull(recreated.state.value.login!!.qr)
        store.signOut(); runCurrent()
        assertNull(vault.state.value.login)
        assertTrue(vault.state.value.apps.isEmpty())
    }

    @Test fun cancelledRequestsNeverPublishBannersOrRecoveryErrors() = runTest {
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        for (error in listOf(CancellationException("cancel"), IOException("Canceled"), IOException("wrapped", CancellationException("cancel")))) {
            service.workspaceError = error
            store.refresh(AppTab.workspaces, userInitiated = true); advanceUntilIdle()
            assertNull(store.state.value.banner)
            assertFalse(store.state.value.refreshFailed)
            assertTrue(store.state.value.loadingTabs.isEmpty())
            assertTrue(store.state.value.refreshingTabs.isEmpty())
        }
        service.workspaceError = null
        store.refresh(AppTab.workspaces); advanceUntilIdle()
        assertEquals(1, sockets)
        assertEquals(ConnectionState.connected, store.state.value.connection)
    }

    @Test fun loginSavesBearerAndBootstrapsOnlyWorkspaces() = runTest {
        val store = store()
        store.signIn("claw.example/", " alice ", " password ")
        advanceUntilIdle()
        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertEquals(saved, credentials.value)
        assertEquals("alice" to " password ", service.loginArguments)
        assertEquals(initial.workspaces, store.state.value.data.workspaces)
        assertEquals(1, sockets)
        assertEquals(0, service.agentCalls)
        assertEquals(0, service.automationCalls)
        assertEquals(initial.workspaces, snapshots.values[saved]?.workspaces)
    }

    @Test fun twoFactorDoesNotPersistUntilVerified() = runTest {
        service.loginResult = LoginOutcome.MfaRequired("challenge")
        val store = store()
        store.signIn(saved.serverURL, "alice", "password")
        advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertEquals("challenge", store.state.value.mfaChallenge)
        assertNull(credentials.value)
        assertEquals(0, sockets)
        store.submitTwoFactor(" 123456 ")
        advanceUntilIdle()
        assertEquals("challenge" to "123456", service.mfaArguments)
        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertNull(store.state.value.mfaChallenge)
        assertEquals(saved, credentials.value)
    }

    @Test fun failedTwoFactorCanRetrySameChallenge() = runTest {
        service.loginResult = LoginOutcome.MfaRequired("challenge")
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        service.mfaError = HappyClawApiError.Unauthorized()
        store.submitTwoFactor("bad"); advanceUntilIdle()
        assertEquals("challenge", store.state.value.mfaChallenge)
        assertNotNull(store.state.value.authError)
        service.mfaError = null
        store.submitTwoFactor("valid"); advanceUntilIdle()
        assertEquals(ConnectionState.connected, store.state.value.connection)
    }

    @Test fun cancelMfaRetiresClientAndChallenge() = runTest {
        service.loginResult = LoginOutcome.MfaRequired("challenge")
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        store.cancelTwoFactor()
        store.submitTwoFactor("unused"); advanceUntilIdle()
        assertNull(store.state.value.mfaChallenge)
        assertNull(service.mfaArguments)
        assertTrue(service.closes > 0)
    }

    @Test fun cleartextLoginBlocksUntilExplicitApprovalAndTrustIsScopedToOrigin() = runTest {
        val trust = MemoryCleartextTrust()
        val store = store(trust = trust)
        store.signIn("HTTP://NAS.local:80/root", "alice", "pw"); runCurrent()
        val first = checkNotNull(store.state.value.cleartextPrompt)
        assertEquals("http://nas.local", first.origin)
        assertFalse(first.audioUpload)
        store.answerCleartext(first, false); runCurrent()
        assertFalse(trust.contains(first.origin))
        assertNull(service.loginArguments)
        assertNull(credentials.value)
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        store.signIn("nas.local", "alice", "pw"); runCurrent()
        val second = checkNotNull(store.state.value.cleartextPrompt)
        store.answerCleartext(first, true); runCurrent()
        assertEquals(0, creates)
        assertEquals(0, sockets)
        store.answerCleartext(second, true); store.answerCleartext(second, true); advanceUntilIdle()
        assertTrue(trust.contains(first.origin))
        assertEquals("alice" to "pw", service.loginArguments)
        assertEquals(1, sockets)
        store.signIn("http://NAS.local:80/other", "alice", "pw"); advanceUntilIdle()
        assertNull(store.state.value.cleartextPrompt)
        assertEquals("http://nas.local/other", credentials.value?.serverURL)
        for (other in listOf("http://nas.local:8080", "http://other.local")) {
            store.signIn(other, "alice", "pw"); runCurrent()
            val prompt = checkNotNull(store.state.value.cleartextPrompt)
            assertEquals(other, prompt.origin)
            store.answerCleartext(prompt, false); runCurrent()
        }
        assertEquals(2, creates)
        assertEquals(2, sockets)
    }

    @Test fun httpMfaRequiresTrustAndCannotPreapproveVaultDuringLogin() = runTest {
        val store = store()
        service.loginResult = LoginOutcome.MfaRequired("challenge")
        store.signIn("nas.local", "alice", "pw"); runCurrent()
        val prompt = checkNotNull(store.state.value.cleartextPrompt)
        assertNull(store.state.value.cleartextOrigin)
        assertNull(store.state.value.mfaChallenge)
        assertEquals(0, creates)
        store.answerCleartext(prompt, true); advanceUntilIdle()
        assertEquals("challenge", store.state.value.mfaChallenge)
        store.confirmVaultAccess(store.state.value.identity, prompt.origin)
        assertFalse(store.state.value.vaultConfirmed)
        service.mfaError = CancellationException("cancelled")
        val cancelled = store.submitTwoFactor("123456"); advanceUntilIdle()
        assertTrue(cancelled.isCancelled)
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertNull(store.state.value.authError)
        assertNull(credentials.value)
        assertEquals(0, sockets)
        service.mfaError = null
        store.submitTwoFactor("123456"); advanceUntilIdle()
        assertNull(store.state.value.cleartextPrompt)
        assertTrue(store.state.value.vaultConfirmationRequired)
        assertEquals(prompt.origin, credentials.value?.serverURL)
        assertEquals(1, sockets)
    }

    @Test fun publicTlsSupersedesAnOutstandingHttpLoginWithoutGrantingTrust() = runTest {
        val trust = MemoryCleartextTrust()
        val store = store(trust = trust)
        val old = store.signIn("http://claw.example:8443", "alice", "old"); runCurrent()
        val prompt = checkNotNull(store.state.value.cleartextPrompt)
        store.signIn("claw.example:8443/path", "alice", "new"); advanceUntilIdle()
        store.answerCleartext(prompt, true); runCurrent()
        assertTrue(old.isCancelled)
        assertFalse(trust.contains(prompt.origin))
        assertNull(store.state.value.cleartextPrompt)
        assertFalse(store.state.value.vaultConfirmationRequired)
        assertEquals("https://claw.example:8443/path", credentials.value?.serverURL)
        assertEquals("alice" to "new", service.loginArguments)
        assertEquals(1, creates)
        assertEquals(1, sockets)
    }

    @Test fun restoreWaitsForTrustBeforeUsingSavedTokenAndRemembersItAcrossStores() = runTest {
        val trust = MemoryCleartextTrust()
        val http = saved.copy(serverURL = "http://nas.local:3000")
        credentials.value = http
        val first = store(autoRestore = true, trust = trust); runCurrent()
        first.answerCleartext(first.state.value.cleartextPrompt!!, false); advanceUntilIdle()
        assertEquals(http, credentials.value)
        assertFalse(first.state.value.restoring)
        assertEquals(ConnectionState.signedOut, first.state.value.connection)
        first.restoreSavedSession(); runCurrent()
        assertEquals(0, creates)
        assertEquals(0, sockets)
        first.answerCleartext(first.state.value.cleartextPrompt!!, true); advanceUntilIdle()
        assertEquals(1, sockets)
        first.close()
        val restored = store(autoRestore = true, trust = trust); advanceUntilIdle()
        assertNull(restored.state.value.cleartextPrompt)
        assertEquals(http.serverURL, restored.state.value.cleartextOrigin)
        assertTrue(restored.state.value.vaultConfirmationRequired)
        assertEquals(2, sockets)
    }

    @Test fun cleartextPairingAndSwitchRequireConsentAndDecliningPreservesExistingAccount() = runTest {
        val store = store()
        val link = "happyclaw://pair?server=http://NAS.local:3000/root&code=0123456789abcdef"
        store.handleIncomingURL(link); store.confirmPairing(); runCurrent()
        assertEquals(0, creates)
        assertNull(service.pairCode)
        store.answerCleartext(store.state.value.cleartextPrompt!!, true); advanceUntilIdle()
        assertEquals("0123456789abcdef", service.pairCode)
        val original = credentials.value
        val identity = store.state.value.identity
        service.pairCode = null
        for (allow in listOf(false, true)) {
            store.handleIncomingURL(link.replace("NAS", "other")); store.confirmPairing(); runCurrent()
            val prompt = checkNotNull(store.state.value.cleartextPrompt)
            assertEquals("http://other.local:3000", prompt.origin)
            assertNull(service.pairCode)
            assertEquals(1, creates)
            assertEquals(1, sockets)
            assertEquals(original, credentials.value)
            assertEquals(identity, store.state.value.identity)
            store.answerCleartext(prompt, allow); advanceUntilIdle()
        }
        assertEquals("http://other.local:3000/root", credentials.value?.serverURL)
        assertEquals(2, sockets)
    }

    @Test fun stalePairingDialogCannotRedeemOrDismissAReplacementLink() = runTest {
        val store = store()
        store.handleIncomingURL("http://nas.local/pair?code=0123456789abcdef")
        val displayed = checkNotNull(store.state.value.pendingPairing)
        store.handleIncomingURL("https://other.example/pair?code=abcdef0123456789")
        val latest = checkNotNull(store.state.value.pendingPairing)
        assertNull(store.confirmPairing(displayed))
        store.dismissPairing(displayed); advanceUntilIdle()
        assertSame(latest, store.state.value.pendingPairing)
        assertEquals(0, creates)
        assertNull(service.pairCode)
        store.confirmPairing(latest); advanceUntilIdle()
        assertEquals(latest.serverURL, credentials.value?.serverURL)
        assertEquals(latest.code, service.pairCode)
        assertEquals(1, sockets)
    }

    @Test fun replacementPairingReleasesOnlyTheOldRequestAndIgnoresItsAnswer() = runTest {
        val trust = MemoryCleartextTrust()
        val store = store(trust = trust)
        store.signIn(saved.serverURL, saved.username, "pw"); advanceUntilIdle()
        val link = "happyclaw://pair?server=http://first.local&code=0123456789abcdef"
        store.handleIncomingURL(link)
        val old = checkNotNull(store.confirmPairing()); runCurrent()
        val stale = checkNotNull(store.state.value.cleartextPrompt)
        store.handleIncomingURL(link.replace("first", "second"))
        val replacement = checkNotNull(store.confirmPairing())
        assertTrue(old.isCancelled)
        assertNotSame(stale, store.state.value.cleartextPrompt)
        store.answerCleartext(stale, true); runCurrent()
        val current = checkNotNull(store.state.value.cleartextPrompt)
        assertEquals("http://second.local", current.origin)
        assertFalse(trust.contains(stale.origin))
        assertNull(service.pairCode)
        assertEquals(1, creates)
        store.answerCleartext(current, true); advanceUntilIdle()
        assertTrue(replacement.isCompleted && !replacement.isCancelled)
        assertEquals(current.origin, credentials.value?.serverURL)
        assertTrue(trust.contains(current.origin))
        assertEquals(2, sockets)
    }

    @Test fun replacingAPairingJobCannotConsumeAnAudioPrompt() = runTest {
        val store = store()
        store.signIn("nas.local", "alice", "pw"); runCurrent()
        store.answerCleartext(checkNotNull(store.state.value.cleartextPrompt), true); advanceUntilIdle()
        val upload = launch { store.workflows.transcribeDictationAudio(byteArrayOf(1)) }
        runCurrent()
        val audio = checkNotNull(store.state.value.cleartextPrompt)
        assertTrue(audio.audioUpload)
        repeat(2) {
            store.handleIncomingURL("happyclaw://pair?server=http://other.local&code=0123456789abcdef")
            checkNotNull(store.confirmPairing())
        }
        runCurrent()
        assertSame(audio, store.state.value.cleartextPrompt)
        assertNull(service.pairCode)
        assertEquals(1, creates)
        upload.cancel(); advanceUntilIdle()
        assertNull(store.state.value.cleartextPrompt)
    }

    @Test fun cancelledRestoreReleasesLoginAndCannotDismissANewerPrompt() = runTest {
        val store = store()
        credentials.value = saved.copy(serverURL = "http://NAS.local:80/proxy/")
        store.restoreSavedSession().cancel(); runCurrent()
        assertFalse(store.state.value.restoring)
        val restore = store.restoreSavedSession(); runCurrent()
        val stale = checkNotNull(store.state.value.cleartextPrompt)
        restore.cancel()
        val retry = store.restoreSavedSession(); runCurrent()
        val current = checkNotNull(store.state.value.cleartextPrompt)
        assertNotSame(stale, current)
        store.answerCleartext(stale, true); runCurrent()
        assertSame(current, store.state.value.cleartextPrompt)
        assertTrue(store.state.value.restoring)
        retry.cancel(); advanceUntilIdle()
        assertNull(store.state.value.cleartextPrompt)
        assertFalse(store.state.value.restoring)
        assertEquals("http://nas.local/proxy", store.state.value.serverURL)
        assertEquals(0, creates)
        assertEquals(0, sockets)
    }

    @Test fun cancellingSignedOutPairingBlocksRedemptionAndHttpsNeverReadsTrust() = runTest {
        val store = store(trust = object : CleartextTrust {
            override suspend fun contains(origin: String): Boolean {
                assertEquals("http://nas.local", origin)
                return false
            }
            override suspend fun remember(origin: String) = fail("No trust should be saved")
        })
        val code = "0123456789abcdef"
        store.handleIncomingURL("http://NAS.local:80/pair?code=$code")
        store.confirmPairing(); runCurrent()
        store.answerCleartext(checkNotNull(store.state.value.cleartextPrompt), false); runCurrent()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertNull(store.state.value.pendingPairing)
        assertNull(service.pairCode)
        assertEquals(0, creates)
        assertEquals(0, sockets)
        store.handleIncomingURL("https://NAS.local:8443/pair?code=$code")
        store.confirmPairing(); advanceUntilIdle()
        assertNull(store.state.value.cleartextPrompt)
        assertNull(store.state.value.cleartextOrigin)
        assertEquals(code, service.pairCode)
        assertEquals(1, sockets)
        store.vaultStore().load(); advanceUntilIdle()
        assertEquals(1, service.vaultReads)
    }

    @Test fun unsuccessfulSignedOutPairingPreservesOriginalServerUrlUntilSuccess() = runTest {
        val store = store()
        service.loginError = HappyClawApiError.Unauthorized()
        store.signIn("https://a.example", "alice", "wrong"); advanceUntilIdle()
        assertEquals("https://a.example", store.state.value.serverURL)

        service.pairError = HappyClawApiError.Unauthorized()
        store.handleIncomingURL("https://b.example/pair?code=0123456789abcdef")
        store.confirmPairing(); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertEquals(AppMessage(R.string.auth_rejected), store.state.value.authError)
        assertEquals("https://a.example", store.state.value.serverURL)

        store.handleIncomingURL("http://c.local:3000/pair?code=0123456789abcdef")
        store.confirmPairing(); runCurrent()
        val prompt = checkNotNull(store.state.value.cleartextPrompt)
        assertEquals("http://c.local:3000", prompt.origin)
        assertEquals("https://a.example", store.state.value.serverURL)
        store.answerCleartext(prompt, false); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertEquals("https://a.example", store.state.value.serverURL)
        assertNull(store.state.value.cleartextOrigin)

        service.pairError = null
        store.handleIncomingURL("https://b.example/pair?code=0123456789abcdef")
        store.confirmPairing(); advanceUntilIdle()
        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertEquals("https://b.example", store.state.value.serverURL)
        assertEquals("https://b.example", credentials.value?.serverURL)
    }

    @Test fun cancelledTrustReadNeverConnectsOrLeavesAnAuthenticationInProgress() = runTest {
        val store = store(trust = object : CleartextTrust {
            override suspend fun contains(origin: String): Boolean = throw IOException("wrapped", CancellationException())
            override suspend fun remember(origin: String) = fail("Cancelled")
        })
        val login = store.signIn("nas.local", "alice", "pw"); advanceUntilIdle()
        assertTrue(login.isCancelled)
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertNull(store.state.value.authError)
        assertNull(store.state.value.cleartextPrompt)
        assertEquals(0, creates)
        assertEquals(0, sockets)
    }

    @Test fun trustStorageErrorsFailClosedWithoutAClient() = runTest {
        val store = store(trust = object : CleartextTrust {
            override suspend fun contains(origin: String) = false
            override suspend fun remember(origin: String) { throw IOException("disk") }
        })
        store.signIn("localhost:3000", "alice", "pw"); runCurrent()
        store.answerCleartext(store.state.value.cleartextPrompt!!, true); advanceUntilIdle()
        assertNull(store.state.value.cleartextPrompt)
        assertNotNull(store.state.value.authError)
        assertEquals(0, creates)
        assertEquals(0, sockets)
    }

    @Test fun vaultConsentIsSessionSpecificAndAlsoBlocksSummaryPrefetch() = runTest {
        val store = store()
        val origin = "http://nas.local"
        store.signIn(origin, "alice", "pw"); runCurrent()
        store.answerCleartext(store.state.value.cleartextPrompt!!, true); advanceUntilIdle()
        val identity = store.state.value.identity
        store.platforms.overview(true); advanceUntilIdle()
        assertEquals(0, service.vaultReads)
        for (car in listOf(true, false)) {
            val entries = platformHubLayout(store.state.value, "", car).categories.flatMap { it.second }
            assertTrue(entries.any { it.platformDestination == PlatformDestination.credentials })
        }
        store.confirmVaultAccess(identity, "http://other.local")
        assertThrows(IllegalStateException::class.java) { store.vaultStore() }
        store.confirmVaultAccess(identity, origin)
        store.vaultStore().load(); advanceUntilIdle()
        assertEquals(1, service.vaultReads)
        store.signIn(origin, "alice", "pw"); advanceUntilIdle()
        store.confirmVaultAccess(identity, origin)
        assertTrue(store.state.value.vaultConfirmationRequired)
        assertNull(store.state.value.cleartextPrompt)
    }

    @Test fun invalidServerIsRejectedBeforeCreatingAClient() = runTest {
        val store = store()
        for (url in listOf("", "ftp://claw.example", "https://", "not a host")) {
            store.signIn(url, "alice", "password"); advanceUntilIdle()
            assertEquals(url, AppMessage(R.string.invalid_server), store.state.value.authError)
        }
        assertEquals(0, creates)
    }

    @Test fun failedPasswordIsChineseResourceAndDoesNotConnect() = runTest {
        service.loginError = HappyClawApiError.Unauthorized()
        val store = store()
        store.signIn(saved.serverURL, "alice", "bad"); advanceUntilIdle()
        assertEquals(AppMessage(R.string.auth_rejected), store.state.value.authError)
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertNull(credentials.value)
    }

    @Test fun restoreSuccessRevalidatesAndConnects() = runTest {
        credentials.value = saved
        val store = store(autoRestore = true)
        advanceUntilIdle()
        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertEquals(user, store.state.value.currentUser)
        assertFalse(store.state.value.restoring)
        assertEquals(1, sockets)
    }

    @Test fun noSavedSessionNeverCreatesTransport() = runTest {
        val store = store(autoRestore = true); advanceUntilIdle()
        assertEquals(0, creates)
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertFalse(store.state.value.restoring)
    }

    @Test fun restoreTransientAnd503PreserveCredentialsBut401ClearsThem() = runTest {
        credentials.value = saved
        val store = store()
        for (failure in listOf(IOException("offline"), HappyClawApiError.ServerError(503, "unavailable"))) {
            service.meError = failure
            store.restoreSavedSession(); advanceUntilIdle()
            assertEquals(saved, credentials.value)
            assertEquals(0, credentials.clears)
            assertEquals(ConnectionState.connected, store.state.value.connection)
            assertTrue(store.state.value.offline)
        }
        service.meError = HappyClawApiError.Unauthorized()
        store.restoreSavedSession(); advanceUntilIdle()
        assertNull(credentials.value)
        assertEquals(1, credentials.clears)
        assertEquals(AppMessage(R.string.session_expired), store.state.value.authError)
    }

    @Test fun cachedWorkspacesPaintBeforeMeAndRemainBrowsableOffline() = runTest {
        credentials.value = saved
        snapshots.values[saved] = initial
        val gate = CompletableDeferred<Unit>()
        service.beforeMe = { gate.await() }
        val store = store()
        store.restoreSavedSession(); runCurrent()
        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertEquals(initial, store.state.value.data)
        assertNull(store.state.value.currentUser)
        service.meError = IOException("offline")
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(initial, store.state.value.data)
        assertEquals(AppMessage(R.string.offline_cache), store.state.value.banner)
        assertEquals(saved, credentials.value)
    }

    @Test fun restoreCompletingAfterDemoCannotReplaceFixtures() = runTest {
        credentials.value = saved
        val gate = CompletableDeferred<Unit>()
        service.beforeMe = { withContext(NonCancellable) { gate.await() } }
        val store = store()
        store.restoreSavedSession(); runCurrent()
        store.enterDemoMode()
        gate.complete(Unit); advanceUntilIdle()
        assertTrue(store.state.value.isDemo)
        assertEquals(HappyClawFixtures.demoUser, store.state.value.currentUser)
        assertEquals(HappyClawFixtures.initialMessages, store.state.value.demoMessages)
        assertEquals(0, sockets)
    }

    @Test fun cachedRestore401ErasesVisibleDataAndSnapshot() = runTest {
        credentials.value = saved
        snapshots.values[saved] = initial
        service.meError = HappyClawApiError.Unauthorized()
        val store = store()
        store.restoreSavedSession(); advanceUntilIdle()
        assertTrue(store.state.value.data.workspaces.isEmpty())
        assertNull(snapshots.values[saved])
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
    }

    @Test fun restoredUserMismatchDiscardsOtherUsersCachedData() = runTest {
        credentials.value = saved
        snapshots.values[saved] = initial
        service.meUser = user.copy(username = "bob")
        service.workspaceResult = HappyClawApiClient.WorkspacesWithSessions(emptyList(), emptyMap())
        val store = store()
        store.restoreSavedSession(); advanceUntilIdle()
        assertNull(snapshots.values[saved])
        assertTrue(store.state.value.data.workspaces.isEmpty())
        assertEquals("bob", credentials.value?.username)
    }

    @Test fun authenticatedRefresh401ReturnsToLoginAndClosesSocket() = runTest {
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        service.agentsError = HappyClawApiError.Unauthorized()
        store.selectTab(AppTab.agents); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertEquals(AppMessage(R.string.login_expired), store.state.value.authError)
        assertNull(credentials.value)
        assertEquals(1, socketCloses)
        assertTrue(store.state.value.data.workspaces.isEmpty())
    }

    @Test fun recoveryAppearsOnDisconnectOrRefreshFailureAndClearsAfterRecovery() = runTest {
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        socketEvents.emit(true); advanceUntilIdle()
        assertFalse(store.state.value.showConnectionRecovery)
        store.reconnect()
        assertEquals(0, socketReconnects)

        socketEvents.emit(false); advanceUntilIdle()
        assertTrue(store.state.value.showConnectionRecovery)
        store.reconnect()
        assertEquals(1, socketReconnects)
        socketEvents.emit(true); advanceUntilIdle()
        assertFalse(store.state.value.showConnectionRecovery)
    }

    @Test fun foregroundResumeAndNetworkSwitchTriggerRecovery() = runTest {
        val available = MutableStateFlow(true)
        val changes = MutableSharedFlow<Unit>()
        val monitor = object : NetworkMonitor {
            override val available = available
            override val changes = changes
        }
        val store = store(monitor = monitor)
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        socketEvents.emit(true); advanceUntilIdle()
        val before = socketReconnects

        // Foreground without prior background suspension leaves a healthy connected socket untouched.
        store.onForeground(); advanceUntilIdle()
        assertEquals(before, socketReconnects)

        // Returning from background suspension cycles a potentially half-open connected socket.
        store.onBackground()
        store.onForeground(); advanceUntilIdle()
        assertEquals(before + 1, socketReconnects)

        // Switching networks (e.g., car hotspot <-> 5G) triggers socket recovery even while available stays true.
        changes.emit(Unit); advanceUntilIdle()
        assertEquals(before + 2, socketReconnects)

        // Returning from background suspension while disconnected wakes reconnect immediately.
        socketEvents.emit(false); advanceUntilIdle()
        store.onBackground()
        store.onForeground(); advanceUntilIdle()
        assertEquals(before + 3, socketReconnects)
    }

    @Test fun networkReturnRetriesFailedTabAndHandoffClearsRecoveryOnlyOnSuccess() = runTest {
        val monitor = WakeMonitor()
        val store = store(monitor = monitor)
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        socketEvents.emit(true); advanceUntilIdle()
        service.agentsError = IOException("offline")
        store.selectTab(AppTab.agents); advanceUntilIdle()
        assertTrue(store.state.value.wsConnected && store.state.value.refreshFailed)

        val evictionsAtRetry = mutableListOf<Int>()
        service.beforeAgents = { evictionsAtRetry.add(service.evictions) }
        monitor.available.value = true
        advanceUntilIdle()
        assertEquals(listOf(1), evictionsAtRetry)
        assertEquals(2, service.agentCalls)
        assertEquals(1, socketReconnects)
        assertTrue(store.state.value.showConnectionRecovery)
        assertNotNull(store.state.value.banner)

        service.agentsError = null
        monitor.changes.emit(Unit); advanceUntilIdle()
        assertEquals(listOf(1, 2), evictionsAtRetry)
        assertEquals(3, service.agentCalls)
        assertEquals(2, socketReconnects)
        assertFalse(store.state.value.refreshFailed)
        assertFalse(store.state.value.showConnectionRecovery)
        assertNull(store.state.value.banner)

        monitor.changes.emit(Unit); advanceUntilIdle()
        assertEquals(3, service.evictions)
        assertEquals(3, service.agentCalls)
    }

    @Test fun foregroundRetriesFailedChatRefreshOnceAcrossConcurrentRecoverySignals() = runTest {
        val monitor = WakeMonitor()
        val store = store(monitor = monitor)
        service.workspaceError = IOException("offline")
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        socketEvents.emit(true); advanceUntilIdle()
        assertTrue(store.state.value.wsConnected && store.state.value.refreshFailed)
        val gate = CompletableDeferred<Unit>()
        var retries = 0
        service.workspaceError = null
        service.beforeWorkspace = { retries++; gate.await() }

        store.onForeground(); runCurrent()
        assertEquals(0, service.evictions)
        assertEquals(0, retries)
        store.onBackground()
        store.onForeground(); runCurrent()
        assertEquals(1, service.evictions)
        assertEquals(1, socketReconnects)
        assertEquals(1, retries)
        assertTrue(store.state.value.refreshingTabs.isEmpty())
        monitor.available.value = true
        runCurrent()
        assertEquals(1, retries)
        assertTrue(store.state.value.refreshFailed)
        gate.complete(Unit); advanceUntilIdle()
        assertFalse(store.state.value.showConnectionRecovery)
        assertNull(store.state.value.banner)
        assertEquals(initial.workspaces, store.state.value.data.workspaces)

        store.onBackground()
        store.onForeground(); advanceUntilIdle()
        assertEquals(3, service.evictions)
        assertEquals(1, retries)
    }

    @Test fun foregroundRetriesFailedWorkspaceSyncWhileOnPlatformTab() = runTest {
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        store.selectTab(AppTab.platform); advanceUntilIdle()
        service.workspaceError = IOException("offline")
        store.refresh(userInitiated = true); advanceUntilIdle()
        assertTrue(store.state.value.refreshFailed)
        service.workspaceError = null
        store.onBackground()
        store.onForeground(); advanceUntilIdle()
        assertFalse(store.state.value.refreshFailed)
        assertNull(store.state.value.banner)
    }

    @Test fun recoveryRetriesLateWorkspaceFailureWhilePlatformOverviewIsStillLoading() = runTest {
        val monitor = WakeMonitor()
        val overview = CompletableDeferred<Unit>()
        val slowService = object : AppService by service {
            override suspend fun plugins(): List<PluginItem> {
                overview.await()
                return emptyList()
            }
        }
        val store = store(factory = { _, _ -> slowService }, monitor = monitor)
        val bootstrap = CompletableDeferred<Unit>()
        service.beforeWorkspace = { bootstrap.await() }
        service.workspaceError = IOException("offline")
        store.signIn(saved.serverURL, "alice", "password"); runCurrent()
        store.selectTab(AppTab.platform); runCurrent()
        assertFalse(store.state.value.refreshFailed)
        assertTrue(ServerCapability.plugins.name in store.state.value.platform.busy)

        bootstrap.complete(Unit); runCurrent()
        assertTrue(store.state.value.refreshFailed)
        val retry = CompletableDeferred<Unit>()
        var retries = 0
        service.workspaceError = null
        service.beforeWorkspace = { retries++; retry.await() }
        monitor.available.value = true
        runCurrent()
        assertEquals(1, retries)
        store.onBackground()
        store.onForeground(); runCurrent()
        assertEquals(1, retries)
        assertTrue(store.state.value.refreshFailed)

        retry.complete(Unit); runCurrent()
        assertTrue(AppTab.platform in store.state.value.loadingTabs)
        assertEquals(initial.workspaces, store.state.value.data.workspaces)
        assertFalse(store.state.value.refreshFailed)
        assertNull(store.state.value.banner)
        monitor.changes.emit(Unit); runCurrent()
        overview.complete(Unit); advanceUntilIdle()
        assertEquals(1, retries)
        assertTrue(store.state.value.loadingTabs.isEmpty())
    }

    @Test fun pendingEvictionCannotReconnectOrRefreshAfterIdentityChange() = runTest {
        val monitor = WakeMonitor()
        val store = store(monitor = monitor)
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        service.agentsError = IOException("offline")
        store.selectTab(AppTab.agents); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        service.onEviction = { withContext(NonCancellable) { gate.await() } }
        monitor.available.value = true
        runCurrent()
        assertEquals(1, service.evictions)
        assertEquals(0, socketReconnects)
        assertEquals(1, service.agentCalls)
        store.enterDemoMode()
        monitor.changes.emit(Unit); runCurrent()
        assertEquals(1, service.evictions)
        store.signIn(saved.serverURL, "alice", "password"); runCurrent()
        assertEquals(2, sockets)
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(0, socketReconnects)
        assertEquals(1, service.agentCalls)
    }

    @Test fun foregroundStillRevalidatesOfflineSessionIfClosingIdleSocketsFails() = runTest {
        credentials.value = saved
        service.meError = IOException("offline")
        val store = store(autoRestore = true)
        advanceUntilIdle()
        assertTrue(store.state.value.offline)
        service.onEviction = { throw IOException("socket close failed") }
        service.meError = null
        store.onBackground()
        store.onForeground(); advanceUntilIdle()
        assertEquals(1, service.evictions)
        assertFalse(store.state.value.offline)
        assertEquals(user, store.state.value.currentUser)
        assertEquals(1, sockets)
    }

    @Test fun networkHandoffRetriesOfflineSavedSessionValidation() = runTest {
        val available = MutableStateFlow(true)
        val changes = MutableSharedFlow<Unit>()
        val monitor = object : NetworkMonitor {
            override val available = available
            override val changes = changes
        }
        credentials.value = saved
        service.meError = IOException("captive-wifi")
        val store = store(monitor = monitor)
        store.restoreSavedSession(); advanceUntilIdle()
        assertTrue(store.state.value.offline)
        assertEquals(0, sockets)

        // Switching directly from broken Wi-Fi to working 5G keeps available=true, emitting changes only.
        service.meError = null
        val before = service.evictions
        service.beforeMe = { assertEquals(before + 1, service.evictions) }
        changes.emit(Unit); advanceUntilIdle()
        assertFalse(store.state.value.offline)
        assertEquals(1, sockets)
        assertEquals(user, store.state.value.currentUser)
    }

    private class WakeMonitor : NetworkMonitor {
        override val available = MutableStateFlow(false)
        override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val tracker = DefaultNetworkTracker<String>(
            availability = { available.value = it },
            change = { check(changes.tryEmit(Unit)) },
        )
    }

    @Test fun validationAfterFailedHotspotWakeRecoversAndRouteChangeRedialsOnce() = runTest {
        val monitor = WakeMonitor()
        credentials.value = saved
        var attempts = 0
        service.beforeMe = { attempts++ }
        service.meError = IOException("not routed yet")
        val store = store(autoRestore = true, monitor = monitor)
        advanceUntilIdle()
        monitor.tracker.onAvailable(1)
        monitor.tracker.onValidation(1, false)
        val initialLink = LinkSnapshot<String>(emptySet(), emptyList(), emptySet())
        monitor.tracker.onLink(1, initialLink)
        advanceUntilIdle()
        assertEquals(2, attempts)
        assertTrue(store.state.value.offline)
        assertEquals(0, sockets)

        service.meError = null
        monitor.tracker.onValidation(1, true)
        advanceUntilIdle()
        assertEquals(3, attempts)
        assertFalse(store.state.value.offline)
        assertEquals(1, sockets)
        monitor.tracker.onValidation(1, true)
        monitor.tracker.onLink(1, initialLink)
        advanceUntilIdle()
        assertEquals(0, socketReconnects)
        val routed = initialLink.copy(routes = setOf("default"))
        monitor.tracker.onLink(1, routed)
        advanceUntilIdle()
        monitor.tracker.onLink(1, routed)
        advanceUntilIdle()
        assertEquals(1, socketReconnects)
    }

    @Test fun changesDuringFailedRetryCoalesceWithoutParallelSessionChecks() = runTest {
        val monitor = WakeMonitor()
        credentials.value = saved
        service.meError = IOException("offline")
        val store = store(autoRestore = true, monitor = monitor)
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        var attempts = 0
        service.meError = null
        service.beforeMe = {
            if (++attempts == 1) {
                gate.await()
                throw IOException("previous path")
            }
        }
        monitor.tracker.onAvailable(1)
        runCurrent()
        monitor.tracker.onValidation(1, true)
        runCurrent()
        monitor.tracker.onLink(1, LinkSnapshot(emptySet(), emptyList(), emptySet()))
        monitor.tracker.onLink(1, LinkSnapshot(emptySet(), emptyList(), setOf("default")))
        runCurrent()
        assertEquals(1, attempts)
        assertTrue(store.state.value.offline)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, attempts)
        assertFalse(store.state.value.offline)
        assertEquals(1, sockets)
    }

    @Test fun validationDuringRestoreCannotRetryAnExpiredSession() = runTest {
        val monitor = WakeMonitor()
        credentials.value = saved
        val gate = CompletableDeferred<Unit>()
        var attempts = 0
        service.beforeMe = { attempts++; gate.await() }
        service.meError = HappyClawApiError.Unauthorized()
        val store = store(autoRestore = true, monitor = monitor)
        runCurrent()
        monitor.tracker.onAvailable(1)
        monitor.tracker.onValidation(1, true)
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, attempts)
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertNull(credentials.value)
        assertEquals(0, sockets)
    }

    @Test fun networkChangeCannotReviveCancelledRestoreAfterEnteringDemo() = runTest {
        val monitor = WakeMonitor()
        credentials.value = saved
        val gate = CompletableDeferred<Unit>()
        var attempts = 0
        service.beforeMe = {
            attempts++
            withContext(NonCancellable) { gate.await() }
            throw IOException("old network")
        }
        val store = store(autoRestore = true, monitor = monitor)
        runCurrent()
        monitor.tracker.onAvailable(1)
        monitor.tracker.onValidation(1, true)
        runCurrent()
        store.enterDemoMode()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, attempts)
        assertTrue(store.state.value.isDemo)
        assertEquals(HappyClawFixtures.demoUser, store.state.value.currentUser)
        assertEquals(0, sockets)
    }

    @Test fun refreshFailureKeepsRecoveryVisibleAfterBannerDismiss() = runTest {
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        socketEvents.emit(true); advanceUntilIdle()

        service.agentsError = IOException("offline")
        store.selectTab(AppTab.agents); advanceUntilIdle()
        assertTrue(store.state.value.wsConnected)
        assertTrue(store.state.value.refreshFailed)
        assertTrue(store.state.value.showConnectionRecovery)
        store.dismissBanner()
        assertTrue(store.state.value.showConnectionRecovery)
        store.reconnect()
        assertEquals(1, socketReconnects)
        assertTrue(store.state.value.refreshFailed)
        service.agentsError = null
        store.refresh(); advanceUntilIdle()
        assertFalse(store.state.value.refreshFailed)
        assertFalse(store.state.value.showConnectionRecovery)
    }

    @Test fun socketUnauthorizedExpiresSessionWithoutWaitingForHttpRefresh() = runTest {
        socketError = HappyClawApiError.Unauthorized()
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertEquals(AppMessage(R.string.login_expired), store.state.value.authError)
        assertNull(credentials.value)
        assertEquals(1, socketCloses)
    }

    @Test fun bootstrap401AlsoExpiresNewlyCreatedSession() = runTest {
        service.workspaceError = HappyClawApiError.Unauthorized()
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertNull(credentials.value)
    }

    @Test fun demoHasFixturesAndNeverCreatesHttpOrWebSocket() = runTest {
        credentials.value = saved
        val store = store(autoRestore = true)
        store.enterDemoMode(); advanceUntilIdle()
        AppTab.entries.forEach { store.selectTab(it); store.refresh(it) }
        advanceUntilIdle()
        assertEquals(0, creates)
        assertEquals(0, sockets)
        assertEquals(HappyClawFixtures.demoUser, store.state.value.currentUser)
        assertEquals(HappyClawFixtures.initialMessages, store.state.value.demoMessages)
        assertEquals(HappyClawFixtures.agentProfiles, store.state.value.data.agents)
        assertEquals(HappyClawFixtures.automations, store.state.value.data.automations)
        store.signOut(); advanceUntilIdle()
        assertEquals(saved, credentials.value)
        assertEquals(0, credentials.clears)
        assertEquals(0, service.logouts)
    }

    @Test fun logoutClearsAllSessionStateAndDiskEvenWhenServerIsOffline() = runTest {
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        socketEvents.emit(true); runCurrent()
        service.logoutError = IOException("offline")
        store.signOut(); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertNull(store.state.value.currentUser)
        assertFalse(store.state.value.wsConnected)
        assertTrue(store.state.value.data.workspaces.isEmpty())
        assertNull(credentials.value)
        assertNull(snapshots.values[saved])
        assertEquals(1, service.logouts)
        assertEquals(1, socketCloses)
    }

    @Test fun responseAfterLogoutCannotResurrectAccount() = runTest {
        val gate = CompletableDeferred<Unit>()
        service.beforeLogin = { withContext(NonCancellable) { gate.await() } }
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); runCurrent()
        store.signOut(); runCurrent()
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertNull(credentials.value)
        assertEquals(0, sockets)
    }

    @Test fun lateRefreshCannotPopulateDemoOrLogItOut() = runTest {
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        service.beforeAgents = { withContext(NonCancellable) { gate.await() } }
        service.agentsError = HappyClawApiError.Unauthorized()
        store.selectTab(AppTab.agents); runCurrent()
        store.enterDemoMode(); gate.complete(Unit); advanceUntilIdle()
        assertTrue(store.state.value.isDemo)
        assertEquals(HappyClawFixtures.agentProfiles, store.state.value.data.agents)
        assertNull(store.state.value.authError)
    }

    @Test fun pairingWaitsForConfirmationThenSavesSession() = runTest {
        val store = store()
        store.handleIncomingURL("happyclaw://pair?server=https%3A%2F%2Fclaw.example&code=0123456789abcdef")
        advanceUntilIdle()
        assertEquals(0, creates)
        assertNotNull(store.state.value.pendingPairing)
        store.confirmPairing(); advanceUntilIdle()
        assertEquals("0123456789abcdef", service.pairCode)
        assertEquals(saved, credentials.value)
        assertNull(store.state.value.pendingPairing)
        assertEquals(ConnectionState.connected, store.state.value.connection)
    }

    private val pairingLink = "happyclaw://pair?server=https%3A%2F%2Fother.example&code=0123456789abcdef"

    @Test fun failedPairingKeepsSignedInSessionAndClosesOnlyTemporaryClient() = runTest {
        val candidates = mutableListOf<FakeService>()
        val store = store(factory = { server, token ->
            if (server == saved.serverURL) service else {
                assertEquals("https://other.example", server)
                assertNull(token)
                candidates.removeAt(0)
            }
        })
        store.signIn(saved.serverURL, saved.username, "password"); advanceUntilIdle()
        socketEvents.emit(true); runCurrent()
        val original = store.state.value
        val vault = store.vaultStore()
        for ((error, banner) in listOf(
            HappyClawApiError.Unauthorized() to AppMessage(R.string.pairing_rejected),
            HappyClawApiError.ServerError(410, "配对码已过期") to AppMessage(R.string.server_error, "配对码已过期"),
            IOException("offline") to AppMessage(R.string.network_error),
            HappyClawApiError.UnsupportedEndpoint(ServerCapability.pairing) to AppMessage(R.string.server_unsupported),
            HappyClawApiError.MissingSessionToken() to AppMessage(R.string.request_failed),
        )) {
            val candidate = FakeService().apply { pairError = error }
            candidates += candidate
            store.handleIncomingURL(pairingLink)
            store.confirmPairing(); advanceUntilIdle()
            assertEquals("0123456789abcdef", candidate.pairCode)
            assertEquals(1, candidate.closes)
            assertEquals(original.copy(banner = banner), store.state.value)
            assertSame(vault, store.vaultStore())
            assertEquals(saved, credentials.value)
            assertEquals(0, credentials.clears)
            assertEquals(0, service.closes)
            assertEquals(0, socketCloses)
            assertEquals(1, sockets)
        }
        store.refresh(AppTab.agents); advanceUntilIdle()
        assertEquals(1, service.agentCalls)
    }

    @Test fun signedInPairingSwitchesOnlyAfterRedemptionAndUsesPairedClient() = runTest {
        val gate = CompletableDeferred<Unit>()
        val other = UserPublic("other-id", "bob")
        val candidate = FakeService().apply {
            beforePair = { gate.await() }
            pairResult = LoginOutcome.Authenticated(other, "new-token")
            workspaceResult = HappyClawApiClient.WorkspacesWithSessions(emptyList(), emptyMap())
        }
        val store = store(factory = { server, _ -> if (server == saved.serverURL) service else candidate })
        store.signIn(saved.serverURL, saved.username, "password"); advanceUntilIdle()
        val original = store.state.value
        store.handleIncomingURL(pairingLink)
        val request = store.confirmPairing()!!
        assertNull(store.confirmPairing())
        runCurrent()
        assertEquals("0123456789abcdef", candidate.pairCode)
        assertEquals(original, store.state.value)
        assertEquals(saved, credentials.value)
        assertEquals(0, socketCloses)
        assertEquals(0, service.closes)

        gate.complete(Unit); advanceUntilIdle()
        assertFalse(request.isCancelled)
        assertEquals(original.identity + 1, store.state.value.identity)
        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertEquals(other, store.state.value.currentUser)
        assertEquals("https://other.example", store.state.value.serverURL)
        assertEquals(ServerCredentials("https://other.example", "bob", "new-token"), credentials.value)
        assertTrue(store.state.value.data.workspaces.isEmpty())
        assertNull(store.state.value.banner)
        assertEquals(1, service.closes)
        assertEquals(0, candidate.closes)
        assertEquals(1, socketCloses)
        assertEquals(2, sockets)
        store.refresh(AppTab.agents); advanceUntilIdle()
        assertEquals(1, candidate.agentCalls)
    }

    @Test fun latePairingCannotReplaceNewerConfirmationOrResurrectLoggedOutSession() = runTest {
        val gate = CompletableDeferred<Unit>()
        val first = FakeService().apply { beforePair = { withContext(NonCancellable) { gate.await() } } }
        val second = FakeService().apply {
            beforePair = { withContext(NonCancellable) { gate.await() } }
            pairError = IOException("offline")
        }
        val clients = listOf(service, first, second).iterator()
        val store = store(factory = { _, _ -> clients.next() })
        store.signIn(saved.serverURL, saved.username, "password"); advanceUntilIdle()
        store.handleIncomingURL(pairingLink)
        val old = store.confirmPairing()!!; runCurrent()
        store.handleIncomingURL(pairingLink + "1")
        val latest = store.confirmPairing()!!; runCurrent()
        assertTrue(old.isCancelled)
        assertTrue(latest.isActive)
        store.signOut(); runCurrent()
        assertTrue(latest.isCancelled)
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(1, first.closes)
        assertEquals(1, second.closes)
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertNull(store.state.value.banner)
        assertNull(credentials.value)
        assertEquals(1, sockets)
    }

    @Test fun cancelledPairingWriteRestoresPreviousCredentialsAndLeavesSessionUsable() = runTest {
        val gate = CompletableDeferred<Unit>()
        val candidate = FakeService()
        val store = store(factory = { server, _ -> if (server == saved.serverURL) service else candidate })
        store.signIn(saved.serverURL, saved.username, "password"); advanceUntilIdle()
        val original = store.state.value
        credentials.beforeSave = { withContext(NonCancellable) { gate.await() } }
        store.handleIncomingURL(pairingLink)
        val request = store.confirmPairing()!!; runCurrent()
        assertEquals(original, store.state.value)
        request.cancel()
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(original, store.state.value)
        assertEquals(saved, credentials.value)
        assertEquals(1, candidate.closes)
        assertEquals(0, service.closes)
        assertEquals(0, socketCloses)
    }

    @Test fun pairingSaveFailureKeepsRestoredSessionEvenBeforeUserIsAvailable() = runTest {
        credentials.value = saved
        snapshots.values[saved] = initial
        service.meError = IOException("offline")
        val candidate = FakeService()
        val store = store(autoRestore = true, factory = { _, token -> if (token == null) candidate else service })
        advanceUntilIdle()
        val original = store.state.value
        assertTrue(original.offline)
        assertNull(original.currentUser)
        credentials.beforeSave = { error("storage unavailable") }
        store.handleIncomingURL(pairingLink)
        store.confirmPairing(); advanceUntilIdle()
        assertEquals(original.copy(banner = AppMessage(R.string.request_failed)), store.state.value)
        assertEquals(saved, credentials.value)
        assertEquals(1, candidate.closes)
        assertEquals(0, service.closes)
    }

    @Test fun signedOutPairingFailureStillUsesLoginError() = runTest {
        service.pairError = HappyClawApiError.Unauthorized()
        val store = store()
        store.handleIncomingURL(pairingLink)
        store.confirmPairing(); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertEquals(AppMessage(R.string.auth_rejected), store.state.value.authError)
        assertNull(store.state.value.banner)
        assertNull(store.state.value.pendingPairing)
        assertNull(credentials.value)
        assertEquals(0, sockets)
    }

    @Test fun missingPairingCapabilityKeepsPasswordLoginAvailable() = runTest {
        val store = store()
        service.pairError = HappyClawApiError.UnsupportedEndpoint(ServerCapability.pairing)
        val server = java.net.URLEncoder.encode(saved.serverURL, "UTF-8")
        store.handleIncomingURL("happyclaw://pair?server=$server&code=${"a".repeat(16)}")
        store.confirmPairing(); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertTrue(ServerCapability.pairing in store.state.value.workflow.unsupported)
        store.signIn(saved.serverURL, saved.username, "sample"); advanceUntilIdle()
        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertFalse(ServerCapability.pairing in store.state.value.workflow.unsupported)
    }

    @Test fun invalidPairingAndDismissNeverCreateTransport() = runTest {
        val store = store()
        store.handleIncomingURL("happyclaw://pair?server=evil&code=short")
        assertEquals(AppMessage(R.string.invalid_pairing), store.state.value.banner)
        store.handleIncomingURL("happyclaw://pair?server=https%3A%2F%2Fclaw.example&code=0123456789abcdef")
        store.dismissPairing(); store.confirmPairing(); advanceUntilIdle()
        assertEquals(0, creates)
    }

    @Test fun settingsApplyImmediatelyPersistAndSurviveLogout() = runTest {
        val store = store(); runCurrent()
        val next = AppearancePreferences(colorScheme = HappyClawColorScheme.iris, appearanceMode = HappyClawAppearanceMode.dark,
            fontFamily = HCFontFamily.mono, textSize = HCTextSizeScale.large, brandAccentPreset = HCBrandAccentPreset.cobalt)
        store.updateAppearance(next)
        assertEquals(next, store.appearance.value)
        advanceUntilIdle()
        assertEquals(next, appearance.preferences.value)
        store.enterDemoMode(); store.signOut(); advanceUntilIdle()
        assertEquals(next, store.appearance.value)
    }

    @Test fun launchReadsPersistedAppearanceAndRapidEditsKeepLastValue() = runTest {
        appearance.preferences.value = AppearancePreferences(colorScheme = HappyClawColorScheme.paper)
        val store = store(); runCurrent()
        assertEquals(HappyClawColorScheme.paper, store.appearance.value.colorScheme)
        HappyClawColorScheme.entries.forEach { store.updateAppearance(AppearancePreferences(colorScheme = it)) }
        advanceUntilIdle()
        assertEquals(HappyClawColorScheme.iris, appearance.preferences.value.colorScheme)
    }

    @Test fun selectingSessionValidatesAndPersistsSelection() = runTest {
        val store = store()
        store.signIn(saved.serverURL, "alice", "password"); advanceUntilIdle()
        store.selectSession(initial.workspaces.last().jid, HappyClawFixtures.sessions.last().id)
        advanceUntilIdle()
        assertEquals(initial.workspaces.last().jid, store.state.value.data.selectedWorkspaceJid)
        assertEquals(AppTab.chat, store.state.value.selectedTab)
        assertEquals(store.state.value.data, snapshots.values[saved])
        store.selectSession("unknown", "invalid")
        assertEquals(initial.workspaces.last().jid, store.state.value.data.selectedWorkspaceJid)
    }

    @Test fun loadingAndUserRefreshFlagsResetAfterSuccessFailureAndCancellation() = runTest {
        val s = store()
        s.signIn(saved.serverURL, "alice", "pw"); advanceUntilIdle()
        assertTrue(s.state.value.loadingTabs.isEmpty())
        for (tab in listOf(AppTab.workspaces, AppTab.automations)) {
            for (outcome in listOf("success", "failure", "cancel", "cancel-before-dispatch")) {
                val gate = CompletableDeferred<Unit>()
                service.beforeWorkspace = { gate.await() }
                service.beforeAutomations = { gate.await() }
                service.workspaceError = if (outcome == "failure") IOException() else null
                service.automationError = if (outcome == "failure") IOException() else null
                val job = s.refresh(tab, userInitiated = true)!!
                if (outcome == "cancel-before-dispatch") job.cancel()
                else {
                    runCurrent()
                    assertTrue(tab in s.state.value.loadingTabs)
                    assertEquals(setOf(tab), s.state.value.refreshingTabs)
                    if (outcome == "cancel") job.cancel() else gate.complete(Unit)
                }
                advanceUntilIdle()
                assertTrue("$tab $outcome loading", s.state.value.loadingTabs.isEmpty())
                assertTrue("$tab $outcome refresh", s.state.value.refreshingTabs.isEmpty())
                service.beforeWorkspace = {}; service.beforeAutomations = {}
                service.workspaceError = null; service.automationError = null
            }
        }
        val gate = CompletableDeferred<Unit>()
        service.beforeWorkspace = { gate.await() }
        s.refresh(AppTab.workspaces); runCurrent()
        assertTrue(s.state.value.refreshingTabs.isEmpty())
        val joined = s.refresh(AppTab.chat, userInitiated = true)!!
        assertEquals(setOf(AppTab.workspaces), s.state.value.refreshingTabs)
        joined.cancel(); advanceUntilIdle()
        assertTrue(s.state.value.loadingTabs.isEmpty()); assertTrue(s.state.value.refreshingTabs.isEmpty())
    }

    @Test fun cancelledRefreshCannotClearReplacementRequestsFlags() = runTest {
        val s = store(); s.signIn(saved.serverURL, "alice", "pw"); advanceUntilIdle()
        val oldGate = CompletableDeferred<Unit>(); val newGate = CompletableDeferred<Unit>()
        service.beforeWorkspace = { withContext(NonCancellable) { oldGate.await() } }
        val old = s.refresh(AppTab.workspaces, userInitiated = true)!!; runCurrent(); old.cancel()
        service.beforeWorkspace = { newGate.await() }
        s.refresh(AppTab.workspaces, userInitiated = true); runCurrent()
        oldGate.complete(Unit); runCurrent()
        assertEquals(setOf(AppTab.workspaces), s.state.value.loadingTabs)
        assertEquals(setOf(AppTab.workspaces), s.state.value.refreshingTabs)
        newGate.complete(Unit); advanceUntilIdle()
        assertTrue(s.state.value.loadingTabs.isEmpty()); assertTrue(s.state.value.refreshingTabs.isEmpty())
    }

    @Test fun cancellingReplacementBeforeDispatchAlsoClearsRetiredRefreshFlags() = runTest {
        val s = store(); s.signIn(saved.serverURL, "alice", "pw"); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        service.beforeWorkspace = { withContext(NonCancellable) { gate.await() } }
        val old = s.refresh(AppTab.workspaces, userInitiated = true)!!; runCurrent(); old.cancel()
        s.refresh(AppTab.workspaces, userInitiated = true)!!.cancel()
        runCurrent()
        assertTrue(s.state.value.loadingTabs.isEmpty()); assertTrue(s.state.value.refreshingTabs.isEmpty())
        gate.complete(Unit); advanceUntilIdle()
        assertTrue(s.state.value.loadingTabs.isEmpty())
    }

    private inner class FakeService : AppService {
        var vaultReads = 0
        override suspend fun credentialApps(): List<CredentialApp> { vaultReads++; return emptyList() }
        var loginResult: LoginOutcome = LoginOutcome.Authenticated(user, "secret")
        var loginError: Exception? = null
        var mfaError: Exception? = null
        var pairError: Exception? = null
        var pairResult = LoginOutcome.Authenticated(user, "secret")
        var beforePair: suspend () -> Unit = {}
        var meError: Exception? = null
        var logoutError: Exception? = null
        var workspaceError: Exception? = null
        var agentsError: Exception? = null
        var automationError: Exception? = null
        var beforeWorkspace: suspend () -> Unit = {}
        var beforeAutomations: suspend () -> Unit = {}
        var meUser = user
        var beforeLogin: suspend () -> Unit = {}
        var beforeMe: suspend () -> Unit = {}
        var beforeAgents: suspend () -> Unit = {}
        var loginArguments: Pair<String, String>? = null
        var mfaArguments: Pair<String, String>? = null
        var pairCode: String? = null
        var logouts = 0
        var evictions = 0
        var onEviction: suspend () -> Unit = {}
        var closes = 0
        var agentCalls = 0
        var automationCalls = 0
        var workspaceResult = HappyClawApiClient.WorkspacesWithSessions(initial.workspaces, initial.sessionsByWorkspace)
        override suspend fun login(username: String, password: String): LoginOutcome {
            loginArguments = username to password; beforeLogin(); loginError?.let { throw it }; return loginResult
        }
        override suspend fun verifyTwoFactor(challenge: String, code: String): LoginOutcome.Authenticated {
            mfaArguments = challenge to code; mfaError?.let { throw it }; return LoginOutcome.Authenticated(user, "secret")
        }
        override suspend fun pair(code: String): LoginOutcome.Authenticated {
            pairCode = code; beforePair(); pairError?.let { throw it }; return pairResult
        }
        override suspend fun me(): UserPublic { beforeMe(); meError?.let { throw it }; return meUser }
        override suspend fun logout() { logouts++; logoutError?.let { throw it } }
        override suspend fun evictIdleConnections() { evictions++; onEviction() }
        override suspend fun workspaces(): HappyClawApiClient.WorkspacesWithSessions { beforeWorkspace(); workspaceError?.let { throw it }; return workspaceResult }
        override suspend fun agents(): List<AgentProfile> { agentCalls++; beforeAgents(); agentsError?.let { throw it }; return emptyList() }
        override suspend fun automations(): List<AutomationItem> { automationCalls++; beforeAutomations(); automationError?.let { throw it }; return emptyList() }
        override fun close() { closes++ }
    }
}

internal class MemoryCredentials : CredentialStore {
    var value: ServerCredentials? = null
    var clears = 0
    override suspend fun read() = value
    var beforeSave: suspend () -> Unit = {}
    override suspend fun save(credentials: ServerCredentials) { beforeSave(); value = credentials }
    override suspend fun clear() { clears++; value = null }
}
internal class MemoryAppearance : AppearanceRepository {
    override val preferences = MutableStateFlow(AppearancePreferences())
    override suspend fun save(value: AppearancePreferences) { preferences.value = value }
}
internal class MemorySnapshots : StateSnapshotStore {
    // Production scopes by server/account, independent of the token.
    val values = mutableMapOf<ServerCredentials, StateSnapshot>()
    override suspend fun read(credentials: ServerCredentials) = values[credentials]
    override suspend fun save(credentials: ServerCredentials, value: StateSnapshot) { values[credentials] = value }
    override suspend fun clear(credentials: ServerCredentials) { values.remove(credentials) }
}
