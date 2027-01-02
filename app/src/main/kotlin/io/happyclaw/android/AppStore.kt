package io.happyclaw.android

import io.happyclaw.domain.*
import io.happyclaw.kit.*
import java.io.Closeable
import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Resource-backed errors keep state tests independent of Context and all UI copy localizable. */
data class AppMessage(val resource: Int, val detail: String? = null)
enum class ConnectionState { signedOut, authenticating, connected }
enum class WorkspaceSync { pending, ready, failed }

data class AppState(
    val identity: Long = 0,
    val connection: ConnectionState = ConnectionState.signedOut,
    val restoring: Boolean = false,
    val isDemo: Boolean = false,
    val serverURL: String = "",
    val currentUser: UserPublic? = null,
    val mfaChallenge: String? = null,
    val pendingPairing: HCPairingLink? = null,
    val authError: AppMessage? = null,
    val banner: AppMessage? = null,
    val wsConnected: Boolean = false,
    val selectedTab: AppTab = AppTab.chat,
    val data: StateSnapshot = StateSnapshot(),
    val offline: Boolean = false,
    val loadingTabs: Set<AppTab> = emptySet(),
    val refreshingTabs: Set<AppTab> = emptySet(),
    val refreshFailed: Boolean = false,
    val workspaceSync: WorkspaceSync = WorkspaceSync.pending,
    val platform: PlatformState = PlatformState(),
    val workflow: WorkflowState = WorkflowState(),
    val demoMessages: List<ChatMessage> = emptyList(),
)

internal val AppState.showConnectionRecovery: Boolean
    get() = !isDemo && (!wsConnected || refreshFailed)

/**
 * Application-owned state. Each identity has a cancellable lifetime, so replies from a retired
 * login/restore/refresh cannot write into the next account or resurrect a logged-out shell.
 * Call commands on the main dispatcher; injected scope lets JVM tests drive the same lifecycle.
 */
class AppStore(
    private val credentials: CredentialStore,
    private val appearanceRepository: AppearanceRepository,
    private val serviceFactory: (String, String?) -> AppService,
    private val snapshots: StateSnapshotStore,
    private val socketFactory: ((ServerCredentials) -> AppSocket)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    autoRestore: Boolean = true,
    networkMonitor: NetworkMonitor? = null,
    streamClock: () -> Long = System::currentTimeMillis,
    text: (Int) -> String = { "" },
    private val loginMethods: LoginMethodRepository = MemoryLoginMethodRepository(),
    private val pendingDictations: PendingDictationQueue? = null,
    private val dictationCacheDir: java.io.File? = null,
    private val dictationDispatcher: CoroutineDispatcher = dictationAudioDispatcher,
    private val speechCache: EncryptedSpeechDiskCache? = null,
) : Closeable {
    private val mutableState = MutableStateFlow(AppState(restoring = autoRestore))
    val state = mutableState.asStateFlow()
    private val mutableAppearance = MutableStateFlow(defaultAppearance())
    val appearance = mutableAppearance.asStateFlow()
    private val appearanceWrites = Channel<AppearancePreferences>(Channel.CONFLATED)
    private var appearanceEdited = false
    // Disk mutation is serialized across identities, including cancelled IO finishing its write.
    private val persistence = Mutex()
    private var identity = 0L
    private var lifetime = SupervisorJob(scope.coroutineContext[Job])
    private var sessionScope = CoroutineScope(scope.coroutineContext + lifetime)
    private var service: AppService? = null
    private var socket: AppSocket? = null
    private var activeCredentials: ServerCredentials? = null
    private var speechCleanup: Job? = null
    private var retryJob: Job? = null
    private var pairingJob: Job? = null
    private var networkRevision = 0L
    private var wasSuspended = false
    private val refreshJobs = mutableMapOf<AppTab, Job>()

    private var vault: VaultStore? = null
    fun vaultStore(): VaultStore = vault ?: VaultStore(checkNotNull(if (state.value.isDemo) object : VaultService {} else service), sessionScope, state.value.isDemo,
        loginMethods = loginMethods, loginMethodOwner = "${state.value.serverURL}\u0000${state.value.currentUser?.id.orEmpty()}",
        unauthorized = { expire(R.string.login_expired) },
        onUnsupported = { cap -> mutableState.update { it.copy(workflow = it.workflow.copy(unsupported = it.workflow.unsupported + cap)) } },
        onAppsChanged = { apps -> mutableState.update { it.copy(platform = it.platform.copy(credentialCount = apps.size,
            credentialWarningCount = apps.sumOf { a -> a.entries.count { e -> e.expired || e.expiring_soon } })) } }).also { vault = it; if (state.value.wsConnected) it.handle(HappyClawSocketEvent.Connected) }

    val workflows = WorkflowStore({ service }, { sessionScope }, { state.value }, { block -> mutableState.update(block) },
        unauthorized = { expire(R.string.login_expired) }, onMutation = { persistSnapshot() }, clockMs = streamClock,
        pendingDictations = pendingDictations, text = text,
        onSessionRetired = { platforms.retireSession(it) })

    val platforms = PlatformStore({ service }, { sessionScope }, { state.value }, { block -> mutableState.update(block) },
        unauthorized = { expire(R.string.login_expired) }, clock = streamClock, refreshWorkspaces = { refresh(AppTab.workspaces) })

    private fun cleanDictationCache() {
        dictationCacheDir?.let { dir ->
            scope.launch(dictationDispatcher) { cleanupStaleCarDictationFiles(dir) }
        }
    }

    init {
        pendingDictations?.let { queue -> scope.launch { queue.watchExpiry() } }
        cleanDictationCache()
        networkMonitor?.let { monitor ->
            scope.launch {
                monitor.available.distinctUntilChanged().collect { available ->
                    if (available) onNetworkReady()
                }
            }
            scope.launch { monitor.changes.collect { onNetworkReady() } }
        }

        scope.launch {
            try {
                val saved = appearanceRepository.preferences.first()
                if (!appearanceEdited) mutableAppearance.value = saved
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Malformed/missing preferences use defaults. */ }
            for (value in appearanceWrites) {
                try { appearanceRepository.save(value) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { mutableState.update { it.copy(banner = AppMessage(R.string.appearance_save_failed)) } }
            }
        }
        if (autoRestore) restoreSavedSession()
    }

    fun updateAppearance(value: AppearancePreferences) {
        appearanceEdited = true
        mutableAppearance.value = value.copy(codeFontSize = value.codeFontSize.coerceIn(AppearancePreferences.codeFontSizeRange))
        appearanceWrites.trySend(mutableAppearance.value)
    }

    /** The caller must obtain explicit consent before requesting a sentence from SpeechSentenceSplitter. */
    internal suspend fun synthesizeSpeech(
        workspaceScope: String, sentence: String, voice: String, cloudSpeechEnabled: Boolean, model: String? = null,
    ): ByteArray {
        val current = state.value
        check(cloudSpeechEnabled && current.connection == ConnectionState.connected && !current.isDemo)
        val account = checkNotNull(current.currentUser).id
        val client = checkNotNull(service)
        val text = SpeechSentenceSplitter.split(sentence).single()
        require(account.isNotBlank() && workspaceScope.isNotBlank() && text.isNotBlank() && voice.isNotBlank())
        val key = SpeechCacheKey(current.serverURL, account, workspaceScope, text, voice, model = model)
        fun checkIdentity() {
            if (state.value.identity != current.identity || state.value.currentUser?.id != account || service !== client) {
                throw CancellationException("Speech identity changed")
            }
        }
        val load: suspend () -> ByteArray = {
            checkIdentity()
            client.synthesizeSpeech(text, voice, current.isDemo, model)
        }
        val result = speechCache?.getOrLoad(key, load) ?: load()
        checkIdentity()
        return result
    }

    internal val cloudSpeech: CloudSentenceSynthesizer = object : CloudSentenceSynthesizer {
        override fun isAvailable(): Boolean {
            val current = state.value
            return current.connection == ConnectionState.connected &&
                !current.isDemo &&
                current.currentUser?.id?.isNotBlank() == true &&
                service != null &&
                ServerCapability.audioSpeech !in current.workflow.unsupported
        }

        override fun markUnsupported() {
            mutableState.update { current ->
                current.copy(workflow = current.workflow.copy(unsupported = current.workflow.unsupported + ServerCapability.audioSpeech))
            }
        }

        override suspend fun synthesize(sentence: String): ByteArray {
            val scopeKey = state.value.data.selectedWorkspaceJid?.takeIf { it.isNotBlank() } ?: "_global_"
            return synthesizeSpeech(scopeKey, sentence, voice = "alloy", cloudSpeechEnabled = true)
        }
    }

    private fun retire(): AppService? {
        if (service != null || state.value.isDemo) {
            cleanDictationCache()
            speechCleanup = speechCache?.invalidate(scope)
        }
        pairingJob?.cancel()
        pairingJob = null
        vault?.close(); vault = null
        lifetime.cancel()
        socket?.close()
        socket = null
        refreshJobs.clear()
        retryJob = null
        wasSuspended = false
        platforms.reset()
        workflows.reset()
        val old = service
        service = null
        activeCredentials = null
        lifetime = SupervisorJob(scope.coroutineContext[Job])
        sessionScope = CoroutineScope(scope.coroutineContext + lifetime)
        val server = state.value.serverURL
        mutableState.value = AppState(identity = ++identity, serverURL = server)
        return old
    }

    private fun onNetworkReady() {
        networkRevision++
        recoverConnection(networkChanged = true)
    }

    private fun recoverConnection(networkChanged: Boolean) {
        if (state.value.connection != ConnectionState.connected || state.value.isDemo) return
        val client = service ?: return
        sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
            // A socket close failure must not prevent redial or session validation.
            optional { client.evictIdleConnections() }
            ensureActive()
            val current = state.value
            if (current.offline) {
                retrySavedSession()
                return@launch
            }
            socket?.reconnect()
            if (current.refreshFailed) refresh()
            // A workspace refresh already loads the selected session after updating its selection.
            val refreshLoadsSession = current.refreshFailed && when (current.selectedTab) {
                AppTab.chat, AppTab.workspaces, AppTab.platform -> true
                AppTab.agents, AppTab.automations -> false
            }
            if (!refreshLoadsSession && (networkChanged || !current.wsConnected)) workflows.loadSession()
        }
    }

    // A validation or link change can arrive while the previous path's request is still
    // running. Coalesce those signals into one new attempt only if that request fails.
    private suspend fun validateSavedSession(client: AppService): UserPublic {
        while (true) {
            val revision = networkRevision
            try {
                return client.me()
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                currentCoroutineContext().ensureActive()
                if (revision == networkRevision || e is HappyClawApiError.Unauthorized) throw e
            }
        }
    }

    fun restoreSavedSession(): Job {
        retire()?.close()
        mutableState.update { it.copy(restoring = true) }
        return sessionScope.launch {
            try {
                val saved = persistence.withLock { credentials.read() }
                ensureActive()
                if (saved == null) {
                    speechCleanup = speechCache?.invalidate(scope)
                    pendingDictations?.reset()
                    mutableState.update { it.copy(restoring = false) }
                    return@launch
                }
                pendingDictations?.restore(saved)
                activeCredentials = saved
                val client = serviceFactory(saved.serverURL, saved.sessionToken)
                service = client
                val cached = optional { snapshots.read(saved) }
                ensureActive()
                mutableState.update { it.copy(serverURL = saved.serverURL, restoring = false,
                    connection = ConnectionState.connected,
                    data = cached ?: StateSnapshot()) }
                val user = validateSavedSession(client)
                ensureActive()
                val verified = verifiedCredentials(saved, user)
                activeCredentials = verified
                persistence.withLock { credentials.save(verified) }
                ensureActive()
                mutableState.update { it.copy(currentUser = user, connection = ConnectionState.connected) }
                bootstrap(verified)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { e.rethrowIfCancellation();
                ensureActive()
                if (e is HappyClawApiError.Unauthorized) expire(R.string.session_expired)
                else if (activeCredentials != null) {
                    mutableState.update { it.copy(restoring = false, connection = ConnectionState.connected,
                        offline = true, banner = AppMessage(if (it.data.workspaces.isEmpty()) R.string.offline_retry else R.string.offline_cache)) }
                } else mutableState.update { it.copy(restoring = false, authError = errorMessage(e)) }
            }
        }
    }

    private suspend fun verifiedCredentials(saved: ServerCredentials, user: UserPublic): ServerCredentials {
        val verified = saved.copy(username = user.username)
        if (user.username != saved.username) {
            // Invalidate pending recorder callbacks before suspending for snapshot cleanup.
            workflows.reset()
            platforms.reset()
            speechCleanup = speechCache?.invalidate(scope)
            pendingDictations?.reset(verified)
            mutableState.update { it.copy(data = StateSnapshot(), workflow = WorkflowState(), platform = PlatformState()) }
            persistence.withLock { snapshots.clear(saved) }
            currentCoroutineContext().ensureActive()
        }
        return verified
    }

    /** Revalidate the current identity without retiring its shell, drafts, or paginated history. */
    private fun retrySavedSession(): Job? {
        if (retryJob?.isActive == true) return retryJob
        val saved = activeCredentials ?: return null
        val client = service ?: return null
        return sessionScope.launch {
            try {
                val user = validateSavedSession(client)
                ensureActive()
                val verified = verifiedCredentials(saved, user)
                persistence.withLock { credentials.save(verified) }
                ensureActive()
                activeCredentials = verified
                mutableState.update { it.copy(currentUser = user, connection = ConnectionState.connected, offline = false, banner = null) }
                bootstrap(verified)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { e.rethrowIfCancellation();
                ensureActive()
                if (e is HappyClawApiError.Unauthorized) expire(R.string.session_expired)
                else mutableState.update { it.copy(offline = true, banner = AppMessage(if (it.data.workspaces.isEmpty()) R.string.offline_retry else R.string.offline_cache)) }
            }
        }.also { retryJob = it }
    }

    fun signIn(serverURL: String, username: String, password: String): Job {
        retire()?.close()
        return sessionScope.launch {
            try {
                require(!serverURL.contains("://") || serverURL.trim().startsWith("http://") || serverURL.trim().startsWith("https://"))
                if (serverURL.contains("://")) require(serverURL.trim().toHttpUrlOrNull() != null)
                val normalized = ServerUrl.normalize(serverURL)
                require(normalized.toHttpUrlOrNull() != null)
                val client = serviceFactory(normalized, null)
                service = client
                mutableState.update { it.copy(serverURL = normalized, connection = ConnectionState.authenticating) }
                when (val outcome = client.login(username.trim(), password)) {
                    is LoginOutcome.MfaRequired -> {
                        ensureActive()
                        mutableState.update { it.copy(connection = ConnectionState.signedOut, mfaChallenge = outcome.challenge) }
                    }
                    is LoginOutcome.Authenticated -> authenticated(outcome)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { e.rethrowIfCancellation(); ensureActive(); authFailed(e) }
        }
    }

    fun submitTwoFactor(code: String): Job = sessionScope.launch {
        val challenge = state.value.mfaChallenge ?: return@launch
        val client = service ?: return@launch
        if (state.value.connection == ConnectionState.authenticating) return@launch
        mutableState.update { it.copy(connection = ConnectionState.authenticating, authError = null) }
        try { authenticated(client.verifyTwoFactor(challenge, code.trim())) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { e.rethrowIfCancellation(); ensureActive(); authFailed(e) }
    }

    fun cancelTwoFactor() { retire()?.close() }

    fun handleIncomingURL(raw: String) {
        val link = HCPairingLink.parse(raw)
        if (link == null) mutableState.update { it.copy(banner = AppMessage(R.string.invalid_pairing)) }
        else mutableState.update { it.copy(pendingPairing = link) }
    }
    fun dismissPairing() { mutableState.update { it.copy(pendingPairing = null) } }

    fun confirmPairing(): Job? {
        val link = state.value.pendingPairing ?: return null
        if (state.value.connection == ConnectionState.connected) return switchByPairing(link)
        retire()?.close()
        return sessionScope.launch {
            try {
                val client = serviceFactory(link.serverURL, null)
                service = client
                mutableState.update { it.copy(serverURL = link.serverURL, connection = ConnectionState.authenticating) }
                authenticated(client.pair(link.code))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { e.rethrowIfCancellation(); ensureActive(); authFailed(e) }
        }
    }

    private fun switchByPairing(link: HCPairingLink): Job {
        dismissPairing()
        pairingJob?.cancel()
        // The handoff must survive retiring the old session. Until then retire() cancels this job.
        return scope.launch(start = CoroutineStart.LAZY) {
            var candidate: AppService? = null
            try {
                candidate = serviceFactory(link.serverURL, null)
                val outcome = candidate.pair(link.code)
                val saved = ServerCredentials(link.serverURL, outcome.user.username, outcome.sessionToken)
                savePairingCredentials(saved)
                pairingJob = null
                val old = retire()
                service = candidate
                candidate = null
                if (old !== service) optional { old?.close() }
                connect(saved, outcome.user)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                ensureActive()
                val message = when (e) {
                    is HappyClawApiError.Unauthorized -> AppMessage(R.string.pairing_rejected)
                    is HappyClawApiError.UnsupportedEndpoint -> AppMessage(R.string.server_unsupported)
                    else -> errorMessage(e)
                }
                mutableState.update { it.copy(banner = message) }
            } finally {
                if (candidate !== service) candidate?.close()
                if (pairingJob === coroutineContext[Job]) pairingJob = null
            }
        }.also { job -> pairingJob = job; job.start() }
    }

    private suspend fun savePairingCredentials(saved: ServerCredentials) {
        currentCoroutineContext().ensureActive()
        persistence.withLock {
            // Demo mode can have a saved account without active credentials.
            val previous = activeCredentials ?: credentials.read()
            try {
                credentials.save(saved)
                currentCoroutineContext().ensureActive()
            } catch (e: CancellationException) {
                // Disk IO can finish after cancellation. Roll back before another writer runs.
                withContext(NonCancellable) {
                    if (previous == null) credentials.clear() else credentials.save(previous)
                }
                throw e
            }
        }
    }

    private suspend fun authenticated(outcome: LoginOutcome.Authenticated) {
        currentCoroutineContext().ensureActive()
        val saved = ServerCredentials(state.value.serverURL, outcome.user.username, outcome.sessionToken)
        persistence.withLock { credentials.save(saved) }
        currentCoroutineContext().ensureActive()
        connect(saved, outcome.user)
    }

    private fun connect(saved: ServerCredentials, user: UserPublic) {
        pendingDictations?.reset(saved)
        activeCredentials = saved
        mutableState.update { it.copy(serverURL = saved.serverURL, connection = ConnectionState.connected,
            currentUser = user, mfaChallenge = null, authError = null) }
        bootstrap(saved)
    }

    private fun bootstrap(saved: ServerCredentials) {
        socketFactory?.let { factory ->
            sessionScope.launch {
                try {
                    socket = factory(saved)
                    socket!!.events.collect { event -> workflows.handle(event); platforms.handle(event); vault?.handle(event) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { e.rethrowIfCancellation();
                    ensureActive()
                    if (e is HappyClawApiError.Unauthorized) expire(R.string.login_expired)
                    else mutableState.update { it.copy(wsConnected = false) }
                }
            }
        }
        refresh(AppTab.workspaces)
    }

    fun selectTab(tab: AppTab) {
        mutableState.update { it.copy(selectedTab = tab) }
        refresh(tab)
    }

    fun selectSession(workspace: String, session: String) {
        if (state.value.data.sessionsByWorkspace[workspace]?.none { it.id == session } != false) return
        mutableState.update {
            it.copy(selectedTab = AppTab.chat).withSessionData(it.data.copy(selectedWorkspaceJid = workspace, selectedSessionId = session))
        }
        persistSnapshot()
        workflows.loadSession()
    }

    fun reconnect() {
        if (state.value.showConnectionRecovery) socket?.reconnect()
    }

    fun onBackground() {
        if (state.value.connection == ConnectionState.connected && !state.value.isDemo) {
            wasSuspended = true
        }
    }

    /** Returning from background suspension (mirrors Apple's HCReconnectPlan): cycle half-open sockets or retry offline. */
    fun onForeground() {
        pendingDictations?.prune()
        if (!wasSuspended) return
        wasSuspended = false
        recoverConnection(networkChanged = false)
    }

    fun refresh(tab: AppTab = state.value.selectedTab, userInitiated: Boolean = false): Job? {
        if (state.value.offline) return retrySavedSession()
        if (state.value.isDemo || state.value.connection != ConnectionState.connected) return null
        val client = service ?: return null
        val key = if (tab == AppTab.chat) AppTab.workspaces else tab
        refreshJobs[key]?.takeIf { it.isActive }?.let { job ->
            if (userInitiated) mutableState.update { it.copy(refreshingTabs = it.refreshingTabs + key) }
            // Workspace sync may have failed after the overview started. Its own job coalesces retries.
            if (key == AppTab.platform && state.value.refreshFailed) refresh(AppTab.workspaces)
            return job
        }
        val requestIdentity = identity
        // A completed Job can still mean a failed request or a partially cached session list.
        var workspaceResult = WorkspaceSync.failed
        fun cleanup(job: Job?) {
            if (refreshJobs[key] != job) return
            if (identity == requestIdentity) mutableState.update {
                it.copy(loadingTabs = it.loadingTabs - key, refreshingTabs = it.refreshingTabs - key,
                    workspaceSync = if (key == AppTab.workspaces) workspaceResult else it.workspaceSync)
            }
            refreshJobs.remove(key)
        }
        return sessionScope.launch(start = CoroutineStart.LAZY) {
            mutableState.update { it.copy(loadingTabs = it.loadingTabs + key,
                refreshingTabs = if (userInitiated) it.refreshingTabs + key else it.refreshingTabs) }
            try {
                when (key) {
                    AppTab.platform -> {
                        // Overview reads have their own errors and cannot clear a failed workspace sync.
                        val workspaces = if (userInitiated || state.value.refreshFailed) refresh(AppTab.workspaces) else null
                        try { workspaces?.join() } finally { if (!isActive) workspaces?.cancel() }
                        val overview = platforms.overview(userInitiated)
                        try { overview?.join() } finally { if (!isActive) overview?.cancel() }
                    }
                    AppTab.workspaces -> {
                        val revision = state.value.workflow.deletionRevision
                        val beforeWorkspaces = state.value.data.sessionsByWorkspace
                        val result = client.workspaces()
                        ensureActive()
                        var sessionError: Exception? = null
                        val atRequest = mutableMapOf<String, List<SessionInfo>>()
                        val fetched = result.workspaces.associate { ws ->
                            val baseline = if (result.sessionsByWorkspace != null) beforeWorkspaces else state.value.data.sessionsByWorkspace
                            atRequest[ws.jid] = baseline[ws.jid].orEmpty()
                            val list = result.sessionsByWorkspace?.let { it[ws.jid].orEmpty() } ?: try {
                                client.sessions(ws.jid)
                            } catch (e: HappyClawApiError.Unauthorized) { throw e }
                            catch (e: Exception) {
                                e.rethrowIfCancellation()
                                ensureActive()
                                sessionError = e
                                // Keep cached sessions on transient failures, never on explicit loss of access.
                                if (e is HappyClawApiError.ServerError && e.status in setOf(403, 404)) {
                                    atRequest.remove(ws.jid)
                                    emptyList()
                                } else state.value.data.sessionsByWorkspace[ws.jid].orEmpty()
                            }
                            ws.jid to list
                        }
                        ensureActive()
                        val sessions = workflows.reconcileSessions(fetched, revision, atRequest)
                        mutableState.update { old ->
                            val ws = result.workspaces.firstOrNull { it.jid == old.data.selectedWorkspaceJid } ?: result.workspaces.firstOrNull()
                            val sid = sessions[ws?.jid]?.firstOrNull { it.id == old.data.selectedSessionId } ?: sessions[ws?.jid]?.firstOrNull()
                            old.copy(refreshFailed = sessionError != null, banner = sessionError?.let { errorMessage(it) })
                                .withSessionData(old.data.copy(workspaces = result.workspaces, sessionsByWorkspace = sessions,
                                    selectedWorkspaceJid = ws?.jid, selectedSessionId = sid?.id))
                        }
                        if (sessionError == null) workspaceResult = WorkspaceSync.ready
                    }
                    AppTab.agents -> { val items = client.agents(); ensureActive(); mutableState.update { it.copy(refreshFailed = false, banner = null, data = it.data.copy(agents = items)) } }
                    AppTab.automations -> {
                        try {
                            val items = client.automations()
                            ensureActive()
                            mutableState.update { it.copy(banner = null, data = it.data.copy(automations = items),
                                platform = it.platform.copy(loaded = it.platform.loaded + ServerCapability.automations)) }
                            persistSnapshot()
                        } catch (e: HappyClawApiError.UnsupportedEndpoint) {
                            ensureActive()
                            workflows.unsupported(e)
                            mutableState.update { it.copy(banner = null) }
                        }
                        val work = client.workItems()
                        ensureActive()
                        mutableState.update { it.copy(refreshFailed = false, workflow = it.workflow.copy(workItems = work),
                            platform = it.platform.copy(loaded = it.platform.loaded + ServerCapability.workItems)) }
                    }
                    else -> Unit
                }
                persistSnapshot()
                if (key == AppTab.workspaces) workflows.loadSession()
            } catch (e: CancellationException) { throw e }
            catch (e: HappyClawApiError.UnsupportedEndpoint) {
                ensureActive()
                workflows.unsupported(e)
                mutableState.update { it.copy(refreshFailed = false, banner = null) }
            }
            catch (e: Exception) { e.rethrowIfCancellation();
                ensureActive()
                if (e is HappyClawApiError.Unauthorized) expire(R.string.login_expired)
                else mutableState.update { it.copy(refreshFailed = true, banner = errorMessage(e)) }
            } finally {
                // Cancellation still owns cleanup, unless this identity has been retired.
                cleanup(currentCoroutineContext()[Job])
            }
        }.also { job ->
            refreshJobs[key] = job
            // A coroutine cancelled before its first dispatch never enters its finally block.
            job.invokeOnCompletion { cleanup(job) }
            job.start()
        }
    }

    private fun persistSnapshot() {
        val saved = activeCredentials ?: return
        val data = state.value.data
        sessionScope.launch { optional { persistence.withLock { snapshots.save(saved, data) } } }
    }

    fun enterDemoMode() {
        retire()?.close()
        val fixtures = HappyClawFixtures
        mutableState.value = AppState(identity = identity, connection = ConnectionState.connected, isDemo = true,
            currentUser = fixtures.demoUser,
            data = StateSnapshot(fixtures.workspaces, fixtures.workspaces.associate { it.jid to fixtures.sessions }, fixtures.agentProfiles,
                fixtures.automations, fixtures.workspaces.firstOrNull()?.jid, fixtures.sessions.firstOrNull()?.id),
            demoMessages = fixtures.initialMessages)
        workflows.seedDemo()
        platforms.overview()
    }

    fun signOut(): Job {
        val wasDemo = state.value.isDemo
        val saved = activeCredentials
        pendingDictations?.reset()
        val old = retire()
        // Cleanup has application lifetime and completes before any later credential save.
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!wasDemo) optional {
                persistence.withLock { credentials.clear(); saved?.let { snapshots.clear(it) } }
            }
            try {
                speechCleanup?.join()
                if (!wasDemo) old?.logout()
            }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Local logout still succeeds offline. */ }
            finally { old?.close() }
        }
    }

    private suspend fun expire(message: Int) {
        val saved = activeCredentials
        pendingDictations?.reset()
        val old = retire()
        old?.close()
        mutableState.update { it.copy(authError = AppMessage(message)) }
        // Retiring cancels this coroutine; durable cleanup must survive that cancellation.
        withContext(NonCancellable) {
            persistence.withLock { credentials.clear(); saved?.let { optional { snapshots.clear(it) } } }
        }
    }

    fun showScannerError() { mutableState.update { it.copy(banner = AppMessage(R.string.scanner_failed)) } }
    fun dismissBanner() { mutableState.update { it.copy(banner = null) } }
    private fun authFailed(e: Exception) {
        mutableState.update { current -> current.copy(connection = ConnectionState.signedOut, authError = errorMessage(e),
            workflow = if (e is HappyClawApiError.UnsupportedEndpoint) current.workflow.copy(unsupported = current.workflow.unsupported + e.capability) else current.workflow) }
    }
    private fun errorMessage(e: Exception) = when (e) {
        is HappyClawApiError.InvalidBaseUrl, is IllegalArgumentException -> AppMessage(R.string.invalid_server)
        is HappyClawApiError.Unauthorized -> AppMessage(R.string.auth_rejected)
        is HappyClawApiError.ServerError -> AppMessage(R.string.server_error, e.message)
        is IOException -> AppMessage(R.string.network_error)
        else -> AppMessage(R.string.request_failed)
    }
    private suspend fun <T> optional(block: suspend () -> T): T? = try { block() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }

    override fun close() { vault?.close(); lifetime.cancel(); socket?.close(); service?.close(); scope.cancel() }
}
