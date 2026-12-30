package io.happyclaw.android

import io.happyclaw.domain.*
import io.happyclaw.kit.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AppStoreTest {
    @get:Rule val files = TemporaryFolder()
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
    private var socketCloseError: Exception? = null
    private val socketEvents = MutableSharedFlow<Boolean>()

    private fun TestScope.store(autoRestore: Boolean = false, factory: ((String, String?) -> AppService)? = null, monitor: NetworkMonitor? = null) = AppStore(
        credentials, appearance, factory ?: { _, _ -> creates++; service }, snapshots,
        socketFactory = { sockets++; object : AppSocket {
            override val events = flow { socketError?.let { throw it }; emitAll(socketEvents.map { if (it) HappyClawSocketEvent.Connected else HappyClawSocketEvent.Disconnected(null) }) }
            override fun close() { socketCloses++; socketCloseError?.let { throw it } }
            override fun reconnect() { socketReconnects++ }
        } },
        scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), autoRestore = autoRestore,
        networkMonitor = monitor,
        clearMarker = SessionClearMarker(files.root, StandardTestDispatcher(testScheduler)),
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

    @Test fun snapshotDeletionFailureOnAccountMismatchCannotRestorePreviousUsersData() = runTest {
        credentials.value = saved
        snapshots.values[saved] = initial
        snapshots.clearError = IOException("cache unavailable")
        service.meUser = user.copy(username = "bob")
        service.workspaceError = IOException("offline")
        val store = store(autoRestore = true); advanceUntilIdle()
        assertEquals("bob", store.state.value.currentUser?.username)
        assertEquals(StateSnapshot(), store.state.value.data)
    }

    @Test fun offlineRetryWithChangedAccountDropsOldStateEvenWhenSnapshotDeletionFails() = runTest {
        credentials.value = saved
        snapshots.values[saved] = initial
        service.meError = IOException("offline")
        val store = store(autoRestore = true); advanceUntilIdle()
        assertTrue(store.state.value.offline)
        assertEquals(initial, store.state.value.data)
        val generation = store.workflows.generation

        service.meError = null
        service.meUser = user.copy(username = "bob")
        snapshots.clearError = IOException("cache unavailable")
        service.workspaceError = IOException("unavailable")
        store.refresh(); advanceUntilIdle()
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertTrue(store.workflows.generation > generation)
        assertFalse(store.state.value.offline)
        assertEquals("bob", store.state.value.currentUser?.username)
        assertEquals("bob", credentials.value?.username)
        assertEquals(StateSnapshot(), store.state.value.data)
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
        assertNull(store.state.value.authError)
        assertFalse(store.state.value.clearingSession)
    }

    @Test fun logoutBeforeRestoreDispatchClearsOnlyTheSavedAccountsSnapshot() = runTest {
        credentials.value = saved
        snapshots.values[saved] = initial
        val other = saved.copy(username = "bob")
        snapshots.values[other] = initial
        val store = store(autoRestore = true)
        store.signOut().join()
        store.signOut().join()
        advanceUntilIdle()
        assertNull(credentials.value)
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertEquals(mapOf(other to initial), snapshots.values)
        assertEquals(0, creates)
        assertNull(store.state.value.authError)
    }

    @Test fun ownerReadFailureStillRemovesCredentialsAndReportsUnverifiedCacheRemoval() = runTest {
        credentials.value = saved
        credentials.readError = IOException("unavailable")
        val store = store(autoRestore = true)
        store.signOut().join()
        assertNull(credentials.value)
        assertTrue(snapshots.clearAttempts.isEmpty())
        assertEquals(AppMessage(R.string.snapshot_clear_failed), store.state.value.authError)
        assertFalse(store.state.value.clearingSession)
        assertEquals(0, creates)
    }

    @Test fun cancelledOwnerLookupStillClearsCredentialsAndReleasesLogout() = runTest {
        credentials.value = saved
        credentials.readError = CancellationException("read cancelled")
        val store = store(autoRestore = true)
        val logout = store.signOut()
        logout.join()
        assertTrue(logout.isCancelled)
        assertNull(credentials.value)
        assertEquals(1, credentials.clears)
        assertFalse(store.state.value.clearingSession)
        assertEquals(AppMessage(R.string.snapshot_clear_failed), store.state.value.authError)
        assertEquals(0, creates)
    }

    @Test fun repeatedSignOutWaitsForPendingExpirationAndKeepsItsStorageWarning() = runTest {
        val store = store()
        store.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        credentials.beforeClear = { gate.await(); throw IOException("write failed") }
        service.agentsError = HappyClawApiError.Unauthorized()
        store.selectTab(AppTab.agents); runCurrent()
        assertTrue(store.state.value.clearingSession)
        assertNull(store.state.value.currentUser)
        val duplicate = store.signOut(); runCurrent()
        assertFalse(duplicate.isCompleted)
        gate.complete(Unit); advanceUntilIdle()
        assertTrue(duplicate.isCompleted)
        assertEquals(1, credentials.clears)
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertEquals(0, service.logouts)
        assertEquals(AppMessage(R.string.credential_clear_failed), store.state.value.authError)
        assertFalse(store.state.value.clearingSession)
    }

    @Test fun failedCredentialClearOfflineStillClearsSnapshotAndBlocksColdRestore() = runTest {
        val original = store()
        original.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        assertEquals(saved, credentials.value)
        assertNotNull(snapshots.values[saved])
        credentials.beforeClear = { throw IOException("commit failed") }
        service.logoutError = IOException("offline")
        original.signOut().join()
        assertEquals(ConnectionState.signedOut, original.state.value.connection)
        assertEquals(AppMessage(R.string.credential_clear_failed), original.state.value.authError)
        assertFalse(original.state.value.clearingSession)
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertNull(snapshots.values[saved])
        assertEquals(1, service.logouts)
        assertEquals(1, service.closes)
        original.close()

        val restarted = store(autoRestore = true); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, restarted.state.value.connection)
        assertFalse(restarted.state.value.restoring)
        assertNull(restarted.state.value.currentUser)
        assertEquals(1, creates)
        assertEquals(1, sockets)

        service.loginResult = LoginOutcome.Authenticated(user, "replacement")
        restarted.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        assertEquals(saved.copy(sessionToken = "replacement"), credentials.value)
        restarted.close()
        val next = store(autoRestore = true); advanceUntilIdle()
        assertEquals(user, next.state.value.currentUser)
    }

    @Test fun interruptedLogoutOnColdStartPurgesPendingDictationsBeforeCleanupRetry() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        credentials.value = saved
        snapshots.values[saved] = initial
        val previous = PendingDictationQueue(files.root, io = io)
        previous.reset(saved)
        assertTrue(previous.enqueue(files.newFile().apply { writeBytes(byteArrayOf(1)) }))
        val marker = SessionClearMarker(files.root, io)
        marker.begin()

        val queue = PendingDictationQueue(files.root, io = io)
        val restarted = AppStore(credentials, appearance, { _, _ -> creates++; service }, snapshots,
            scope = backgroundScope, pendingDictations = queue, clearMarker = marker)
        runCurrent()
        assertTrue(restarted.state.value.sessionClearBlocked)
        assertEquals(ConnectionState.signedOut, restarted.state.value.connection)
        assertEquals(0, creates)
        assertTrue(files.root.resolve("pending_dictations").listFiles()!!.isEmpty())
        restarted.retrySessionClear().join()
        assertFalse(restarted.state.value.sessionClearBlocked)
        assertFalse(marker.isPending())
        assertNull(credentials.value)
        assertNull(snapshots.values[saved])
    }

    @Test fun unconfirmedOfflineLogoutBlocksNewSessionsUntilMarkerRetrySucceeds() = runTest {
        val original = store()
        original.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        credentials.beforeClear = { gate.await(); throw IOException("removal failed") }
        credentials.beforeSave = { throw IOException("marker failed") }
        service.logoutError = IOException("offline")
        snapshots.clearError = IOException("cache unavailable")
        original.signOut(); runCurrent()
        original.signIn(saved.serverURL, user.username, "password")
        original.restoreSavedSession()
        original.enterDemoMode()
        gate.complete(Unit); advanceUntilIdle()
        assertTrue(original.state.value.sessionClearBlocked)
        assertFalse(original.state.value.clearingSession)
        assertEquals(saved, credentials.value)
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertEquals(1, service.logouts)
        assertEquals(1, creates)
        original.close()

        val restarted = store(autoRestore = true); advanceUntilIdle()
        restarted.restoreSavedSession().join()
        restarted.signIn(saved.serverURL, user.username, "password").join()
        restarted.enterDemoMode()
        assertTrue(restarted.state.value.sessionClearBlocked)
        assertEquals(ConnectionState.signedOut, restarted.state.value.connection)
        assertEquals(StateSnapshot(), restarted.state.value.data)
        assertEquals(1, creates)
        credentials.beforeSave = {}
        snapshots.clearError = null
        restarted.retrySessionClear().join()
        assertFalse(restarted.state.value.sessionClearBlocked)
        assertEquals(AppMessage(R.string.credential_clear_failed), restarted.state.value.authError)
        assertTrue(credentials.value!!.sessionToken.isBlank())
        assertNull(snapshots.values[saved])
        assertEquals(1, service.logouts)
        restarted.close()

        val next = store(autoRestore = true); advanceUntilIdle()
        assertFalse(next.state.value.sessionClearBlocked)
        assertEquals(ConnectionState.signedOut, next.state.value.connection)
        assertEquals(1, creates)
    }

    @Test fun snapshotFailureDoesNotPreventCredentialRemovalOrRemoteLogout() = runTest {
        val original = store()
        original.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        snapshots.clearError = IOException("cache unavailable")
        original.signOut().join()
        assertNull(credentials.value)
        assertEquals(AppMessage(R.string.snapshot_clear_failed), original.state.value.authError)
        assertEquals(1, service.logouts)
        assertNotNull(snapshots.values[saved])
        val restarted = store(autoRestore = true); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, restarted.state.value.connection)
        assertEquals(StateSnapshot(), restarted.state.value.data)
        assertEquals(1, creates)
    }

    @Test fun restore401SurvivesBothCleanupFailuresAndNeverReopensCachedAccount() = runTest {
        credentials.value = saved
        snapshots.values[saved] = initial
        credentials.beforeClear = { throw IllegalStateException("credential removal failed") }
        snapshots.clearError = IOException("cache unavailable")
        service.meError = HappyClawApiError.Unauthorized()
        val original = store(autoRestore = true); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, original.state.value.connection)
        assertEquals(StateSnapshot(), original.state.value.data)
        assertEquals(AppMessage(R.string.credential_clear_failed), original.state.value.authError)
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertEquals(0, service.logouts)
        assertEquals(1, service.closes)
        original.close()

        service.meError = IOException("offline")
        val restarted = store(autoRestore = true); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, restarted.state.value.connection)
        assertEquals(StateSnapshot(), restarted.state.value.data)
        assertEquals(1, creates)
    }

    @Test fun restore401ClearsLocalDataEvenWhenServiceCloseThrows() = runTest {
        credentials.value = saved
        snapshots.values[saved] = initial
        service.meError = HappyClawApiError.Unauthorized()
        service.closeError = IOException("close failed")
        val original = store(autoRestore = true); advanceUntilIdle()
        assertEquals(1, service.closes)
        assertEquals(0, service.logouts)
        assertNull(credentials.value)
        assertNull(snapshots.values[saved])
        assertFalse(original.state.value.clearingSession)
        assertEquals(AppMessage(R.string.session_expired), original.state.value.authError)
        original.close()

        val restarted = store(autoRestore = true); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, restarted.state.value.connection)
        assertEquals(1, creates)
    }

    @Test fun refresh401PreservesCredentialWarningWhenServiceCloseIsCancelled() = runTest {
        val store = store()
        store.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        credentials.beforeClear = { throw IOException("commit failed") }
        service.closeError = CancellationException("close cancelled")
        service.agentsError = HappyClawApiError.Unauthorized()
        store.selectTab(AppTab.agents); advanceUntilIdle()
        assertEquals(1, service.closes)
        assertEquals(1, socketCloses)
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertNull(snapshots.values[saved])
        assertFalse(store.state.value.clearingSession)
        assertEquals(AppMessage(R.string.credential_clear_failed), store.state.value.authError)
        val restarted = store(autoRestore = true); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, restarted.state.value.connection)
        assertEquals(1, creates)
    }

    @Test fun offlineLogoutSucceedsEvenWhenServiceCloseThrows() = runTest {
        val store = store()
        store.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        service.logoutError = IOException("offline")
        service.closeError = IllegalStateException("close failed")
        val logout = store.signOut()
        logout.join()
        assertFalse(logout.isCancelled)
        assertEquals(1, service.logouts)
        assertEquals(1, service.closes)
        assertNull(credentials.value)
        assertNull(snapshots.values[saved])
        assertFalse(store.state.value.clearingSession)
        assertNull(store.state.value.authError)
    }

    @Test fun offlineLogoutStillClearsLocalDataWhenSocketCloseFails() = runTest {
        val original = store()
        original.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        socketCloseError = IOException("socket unavailable")
        service.logoutError = IOException("offline")
        val logout = original.signOut()
        logout.join()
        assertFalse(logout.isCancelled)
        assertNull(credentials.value)
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertNull(snapshots.values[saved])
        assertEquals(ConnectionState.signedOut, original.state.value.connection)
        assertFalse(original.state.value.clearingSession)
        assertNull(original.state.value.authError)
        assertEquals(1, service.logouts)
        original.close()
        assertEquals(1, socketCloses)
        assertEquals(1, service.closes)
    }

    @Test fun socketCloseCancellationPropagatesAfterLogoutCleanup() = runTest {
        val original = store()
        original.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        socketCloseError = CancellationException("socket cancelled")
        val logout = original.signOut()
        logout.join()
        assertTrue(logout.isCancelled)
        assertNull(credentials.value)
        assertNull(snapshots.values[saved])
        assertFalse(original.state.value.clearingSession)
        assertEquals(1, socketCloses)
        assertEquals(0, service.logouts)
        assertEquals(1, service.closes)
    }

    @Test fun refresh401WithSocketAndCredentialFailuresCannotRestoreRetiredAccount() = runTest {
        val original = store()
        original.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        socketCloseError = IllegalStateException("socket close failed")
        credentials.beforeClear = { throw IOException("commit failed") }
        service.agentsError = HappyClawApiError.Unauthorized()
        original.selectTab(AppTab.agents); advanceUntilIdle()
        assertEquals(AppMessage(R.string.credential_clear_failed), original.state.value.authError)
        assertFalse(original.state.value.clearingSession)
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertNull(snapshots.values[saved])
        assertEquals(1, socketCloses)
        assertEquals(1, service.closes)
        assertEquals(0, service.logouts)
        original.close()

        val restarted = store(autoRestore = true); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, restarted.state.value.connection)
        assertNull(restarted.state.value.currentUser)
        assertEquals(1, creates)
        assertEquals(1, sockets)
    }

    @Test fun credentialCancellationStillInvalidatesRecordAndClearsSnapshotBeforePropagating() = runTest {
        val store = store()
        store.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        credentials.beforeClear = { throw CancellationException("clear cancelled") }
        val logout = store.signOut()
        logout.join()
        assertTrue(logout.isCancelled)
        assertEquals(0, service.logouts)
        assertEquals(1, service.closes)
        assertNull(snapshots.values[saved])
        assertFalse(store.state.value.clearingSession)
        assertEquals(AppMessage(R.string.credential_clear_failed), store.state.value.authError)
        val restarted = store(autoRestore = true); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, restarted.state.value.connection)
        assertEquals(1, creates)
    }

    @Test fun snapshotCancellationReleasesPendingLogoutAndSkipsRemoteCall() = runTest {
        val store = store()
        store.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        snapshots.clearError = CancellationException("cache clear cancelled")
        val logout = store.signOut()
        logout.join()
        assertTrue(logout.isCancelled)
        assertNull(credentials.value)
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertFalse(store.state.value.clearingSession)
        assertEquals(AppMessage(R.string.snapshot_clear_failed), store.state.value.authError)
        assertEquals(0, service.logouts)
        assertEquals(1, service.closes)
    }

    @Test fun failedFallbackWriteDuringRefresh401StillClearsSnapshotAndReportsFailure() = runTest {
        val store = store()
        store.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        credentials.beforeClear = { throw IOException("removal failed") }
        credentials.beforeSave = { throw IOException("write failed") }
        service.agentsError = HappyClawApiError.Unauthorized()
        store.selectTab(AppTab.agents); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
        assertEquals(AppMessage(R.string.credential_clear_failed), store.state.value.authError)
        assertNull(snapshots.values[saved])
        assertEquals(1, socketCloses)
        assertTrue(store.state.value.sessionClearBlocked)
        assertEquals(saved, credentials.value)
        store.close()

        service.meError = IOException("offline")
        val restarted = store(autoRestore = true); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, restarted.state.value.connection)
        assertTrue(restarted.state.value.sessionClearBlocked)
        assertFalse(restarted.state.value.restoring)
        assertEquals(AppMessage(R.string.credential_clear_failed), restarted.state.value.authError)
        assertNull(restarted.state.value.currentUser)
        assertEquals(1, creates)
        assertEquals(1, sockets)

        restarted.retrySessionClear().join()
        assertTrue(restarted.state.value.sessionClearBlocked)
        assertEquals(saved, credentials.value)
        credentials.beforeClear = {}
        restarted.retrySessionClear().join()
        assertFalse(restarted.state.value.sessionClearBlocked)
        assertNull(credentials.value)
        restarted.close()

        val next = store(autoRestore = true); advanceUntilIdle()
        assertFalse(next.state.value.sessionClearBlocked)
        assertEquals(ConnectionState.signedOut, next.state.value.connection)
        assertEquals(1, creates)
    }

    @Test fun cancelledLogoutFinishesCleanupBeforeNextLoginWithoutPublishingStaleError() = runTest {
        val store = store()
        store.signIn(saved.serverURL, user.username, "password"); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        credentials.beforeClear = { gate.await(); throw IOException("removal failed") }
        val logout = store.signOut()
        assertTrue(store.state.value.clearingSession)
        assertNull(store.state.value.currentUser)
        logout.cancel()
        service.loginResult = LoginOutcome.Authenticated(user, "replacement")
        store.signIn(saved.serverURL, user.username, "password"); runCurrent()
        assertEquals(saved, credentials.value)
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf(saved), snapshots.clearAttempts)
        assertEquals(saved.copy(sessionToken = "replacement"), credentials.value)
        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertNull(store.state.value.authError)
        assertFalse(store.state.value.clearingSession)
        assertEquals(1, service.closes)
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
        var loginResult: LoginOutcome = LoginOutcome.Authenticated(user, "secret")
        var loginError: Exception? = null
        var mfaError: Exception? = null
        var pairError: Exception? = null
        var pairResult = LoginOutcome.Authenticated(user, "secret")
        var beforePair: suspend () -> Unit = {}
        var meError: Exception? = null
        var logoutError: Exception? = null
        var closeError: Exception? = null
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
        override fun close() { closes++; closeError?.let { throw it } }
    }
}

internal class MemoryCredentials : CredentialStore {
    var value: ServerCredentials? = null
    var clears = 0
    var readError: Exception? = null
    override suspend fun read(): ServerCredentials? { readError?.let { throw it }; return value }
    var beforeSave: suspend () -> Unit = {}
    override suspend fun save(credentials: ServerCredentials) { beforeSave(); value = credentials }
    var beforeClear: suspend () -> Unit = {}
    override suspend fun clear() { clears++; beforeClear(); value = null }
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
    var clearError: Exception? = null
    val clearAttempts = mutableListOf<ServerCredentials>()
    override suspend fun clear(credentials: ServerCredentials) {
        clearAttempts += credentials
        clearError?.let { throw it }
        values.remove(credentials)
    }
}
