package io.happyclaw.android

import io.happyclaw.kit.*
import io.happyclaw.domain.HappyClawFixtures
import io.happyclaw.domain.credentialApps
import io.happyclaw.domain.loginQrEvents
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

interface VaultService {
    suspend fun credentialApps(): List<CredentialApp> = emptyList()
    suspend fun credentialApp(id: String): CredentialApp = error("Unsupported")
    suspend fun createCredential(name: String, slug: String, url: String?, notes: String): CredentialApp = error("Unsupported")
    suspend fun deleteCredential(id: String) { error("Unsupported") }
    suspend fun bulkCredentials(id: String, values: Map<String, String>) { error("Unsupported") }
    suspend fun addCredential(app: String, key: String, value: String, expose: Boolean, env: String?) { error("Unsupported") }
    suspend fun editCredential(app: String, id: String, value: String?, expose: Boolean, env: String?, expiryAlert: String? = null) { error("Unsupported") }
    suspend fun deleteCredentialEntry(app: String, id: String) { error("Unsupported") }
    suspend fun revealCredential(app: String, id: String): String = error("Unsupported")
    suspend fun credentialAudit(before: Long?): CredentialAuditPage = CredentialAuditPage()
    suspend fun credentialSources(app: String): List<CredentialSource> = emptyList()
    suspend fun syncSource(app: String, source: String): CredentialSource = error("Unsupported")
    suspend fun startLogin(app: String, method: String? = null): String = error("Unsupported")
    suspend fun pollLogin(app: String, session: String, after: Long): CredentialLoginPage = error("Unsupported")
    suspend fun answerLogin(app: String, session: String, id: String, value: String) { error("Unsupported") }
    suspend fun cancelLogin(app: String, session: String) { error("Unsupported") }
    suspend fun serverVersion(): ServerVersion? = null
}
class ApiVaultService(private val api: HappyClawApiClient) : VaultService {
    override suspend fun credentialApps() = api.fetchCredentialApps()
    override suspend fun credentialApp(id: String) = api.fetchCredentialApp(id)
    override suspend fun createCredential(name: String, slug: String, url: String?, notes: String) = api.createCredentialApp(name, slug, url, notes)
    override suspend fun deleteCredential(id: String) = api.deleteCredentialApp(id)
    override suspend fun bulkCredentials(id: String, values: Map<String, String>) = api.bulkCredentialEntries(id, values)
    override suspend fun addCredential(app: String, key: String, value: String, expose: Boolean, env: String?) = api.addCredentialEntry(app, key, value, expose, env)
    override suspend fun editCredential(app: String, id: String, value: String?, expose: Boolean, env: String?, expiryAlert: String?) = api.updateCredentialEntry(app, id, value, expose, env, expiryAlert)
    override suspend fun deleteCredentialEntry(app: String, id: String) = api.deleteCredentialEntry(app, id)
    override suspend fun revealCredential(app: String, id: String) = api.revealCredentialEntry(app, id)
    override suspend fun credentialAudit(before: Long?) = api.fetchCredentialAudit(before)
    override suspend fun credentialSources(app: String) = api.fetchCredentialSources(app)
    override suspend fun syncSource(app: String, source: String) = api.syncCredentialSource(app, source)
    override suspend fun startLogin(app: String, method: String?) = api.startCredentialLogin(app, method)
    override suspend fun pollLogin(app: String, session: String, after: Long) = api.pollCredentialLogin(app, session, after)
    override suspend fun answerLogin(app: String, session: String, id: String, value: String) = api.answerCredentialLogin(app, session, id, value)
    override suspend fun cancelLogin(app: String, session: String) = api.cancelCredentialLogin(app, session)
    override suspend fun serverVersion() = api.fetchServerVersion()
}

/** A replacement is reviewed against the same app and keys that will be submitted. */
internal class VaultBulkUpdate private constructor(val app: CredentialApp, val values: Map<String, String>) {
    // The server only returns metadata. Each submitted existing key is an overwrite.
    val modified = app.entries.count { it.key in values }
    val added = values.size - modified
    val deleted = app.entries.size - modified
    val requiresConfirmation get() = deleted > 0

    companion object {
        fun parse(app: CredentialApp, text: String): VaultBulkUpdate? {
            val values = try {
                CredentialInput.parseBulk(text)
            } catch (e: IllegalArgumentException) {
                e.rethrowIfCancellation()
                return null
            }
            return if (values.isEmpty()) null else VaultBulkUpdate(app, values)
        }
    }
}

/** Account-owned memory only. Never included in AppState, disk snapshots or saved instance state. */
data class VaultState(
    val apps: List<CredentialApp> = emptyList(), val selected: CredentialApp? = null,
    val revealed: Map<String, String> = emptyMap(), val audit: CredentialAuditPage = CredentialAuditPage(),
    val busy: Boolean = false, val error: Int? = null, val unsupported: Boolean = false,
    val sourcesUnsupported: Boolean = false, val loginUnsupported: Boolean = false,
    val notice: Int? = null, val login: VaultLoginState? = null, val loginWorking: Boolean = false,
    val loginNetworkError: Boolean = false,
)
class VaultStore(private val api: VaultService, parent: CoroutineScope, private val demo: Boolean = false,
    private val unauthorized: suspend () -> Unit = {},
    private val onUnsupported: (ServerCapability) -> Unit = {},
    private val onAppsChanged: (List<CredentialApp>) -> Unit = {},
    private val loginMethods: LoginMethodRepository = MemoryLoginMethodRepository(),
    private val loginMethodOwner: String = "",
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val mutable = MutableStateFlow(VaultState())
    val state = mutable.asStateFlow()
    private var generation = 0L
    private var windowFocused = false
    private val reveals = mutableMapOf<String, Job>()
    private fun command(block: suspend () -> Unit): Job = scope.launch {
        if (state.value.busy) return@launch
        mutable.update { it.copy(busy = true, error = null, notice = null) }
        try { block(); ensureActive() }
        catch (e: CancellationException) { throw e }
        catch (e: HappyClawApiError.UnsupportedEndpoint) { unsupported(e.capability) }
        catch (e: HappyClawApiError.ServerError) {
            if (e.status == 409 && e.code == "SOURCE_CHANGED") {
                mutable.update { it.copy(notice = R.string.vault_source_changed) }
                try {
                    state.value.selected?.id?.let { refresh(it) { entries -> entries }; loadSources(it) }
                } catch (reload: CancellationException) { throw reload }
                catch (reload: Exception) {
                    reload.rethrowIfCancellation(); ensureActive()
                    if (reload is HappyClawApiError.Unauthorized) unauthorized()
                    mutable.update { it.copy(error = R.string.request_failed) }
                }
            } else mutable.update { it.copy(error = R.string.request_failed) }
        }
        catch (e: Exception) { e.rethrowIfCancellation(); ensureActive(); if (e is HappyClawApiError.Unauthorized) { hideAll(); unauthorized() }; mutable.update { it.copy(error = R.string.request_failed) } }
        finally { mutable.update { it.copy(busy = false) }; if (scope.isActive) onAppsChanged(state.value.apps) }
    }
    fun load() = command { val apps = if (demo) HappyClawFixtures.credentialApps else api.credentialApps(); mutable.update { it.copy(apps = apps.expiryFirst()) } }
    fun select(app: CredentialApp?) {
        hideAll()
        mutable.update { it.copy(selected = app, error = null, notice = null) }
        if (app != null && !demo) {
            command {
                val fresh = api.credentialApp(app.id)
                currentCoroutineContext().ensureActive()
                if (state.value.selected?.id == app.id) {
                    mutable.update { it.copy(selected = fresh) }
                }
                loadSources(app.id)
            }
        }
    }
    private fun unsupported(cap: ServerCapability) {
        when (cap) {
            ServerCapability.credentialSources -> mutable.update { it.copy(sourcesUnsupported = true) }
            ServerCapability.credentialLogin -> mutable.update { it.copy(loginUnsupported = true, loginWorking = false) }
            else -> { hideAll(); mutable.update { it.copy(unsupported = true) } }
        }
        onUnsupported(cap)
    }
    private suspend fun loadSources(app: String) {
        if (demo || state.value.sourcesUnsupported) return
        try {
            val sources = api.credentialSources(app)
            currentCoroutineContext().ensureActive()
            mutable.update { it.copy(selected = it.selected?.let { a -> if (a.id == app) a.copy(sources = sources) else a }) }
        } catch (e: HappyClawApiError.UnsupportedEndpoint) { unsupported(e.capability) }
    }
    fun sync(source: CredentialSource) = command {
        val app = checkNotNull(state.value.selected).id
        try {
            if (!demo) api.syncSource(app, source.id)
            else mutable.update { state ->
                val fresh = checkNotNull(state.selected).let { current -> current.copy(sources = current.sources.map {
                    if (it.id == source.id) it.copy(last_error = null, last_synced_at = java.time.Instant.now().toString()) else it
                }) }
                state.copy(selected = fresh, apps = state.apps.map { if (it.id == app) fresh else it })
            }
        }
        catch (e: Exception) {
            e.rethrowIfCancellation(); currentCoroutineContext().ensureActive()
            // Failed syncs also persist last_error on the source.
            try { loadSources(app) } catch (reload: Exception) { reload.rethrowIfCancellation() }
            throw e
        }
        refresh(app) { it }; loadSources(app)
    }
    // A secure editor can take focus just like another split-screen window. Mask the
    // underlying entries in both cases without stopping the editor or login session.
    fun onWindowFocusChanged(focused: Boolean) {
        windowFocused = focused && foreground
        if (!windowFocused) hideAll()
    }

    fun hideAll() {
        generation++
        val requests = reveals.values.toList()
        reveals.clear()
        mutable.update { it.copy(revealed = emptyMap()) }
        requests.forEach { it.cancel() }
    }
    fun hide(id: String) {
        reveals.remove(id)?.cancel()
        mutable.update { it.copy(revealed = it.revealed - id) }
    }
    fun reveal(id: String): Job? {
        if (!windowFocused) return null
        val app = state.value.selected ?: return null
        if (reveals[id]?.isActive == true) {
            return reveals[id]
        }
        val revision = generation
        // Register before starting: Main.immediate can enter the service inline.
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val value = if (demo) "demo-value" else api.revealCredential(app.id, id)
                ensureActive()
                if (!windowFocused || generation != revision || state.value.selected?.id != app.id) {
                    return@launch
                }
                mutable.update { it.copy(revealed = it.revealed + (id to value)) }
                delay(30_000)
                mutable.update { it.copy(revealed = it.revealed - id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HappyClawApiError.UnsupportedEndpoint) {
                ensureActive()
                hideAll()
                mutable.update { it.copy(unsupported = true) }
                onUnsupported(e.capability)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                ensureActive()
                if (e is HappyClawApiError.Unauthorized) {
                    hideAll()
                    unauthorized()
                }
                mutable.update { it.copy(error = R.string.request_failed) }
            }
        }
        reveals[id] = request
        request.start()
        return request
    }
    fun create(name: String, slug: String, url: String?, notes: String) = command {
        val app = if (demo) CredentialApp(java.util.UUID.randomUUID().toString(), name, slug, url = url, notes = notes) else api.createCredential(name, slug, url, notes)
        mutable.update { it.copy(apps = it.apps + app) }
    }
    fun delete(app: CredentialApp) = command {
        hideAll(); if (!demo) api.deleteCredential(app.id)
        mutable.update { it.copy(apps = it.apps.filterNot { a -> a.id == app.id }, selected = null) }
    }
    private suspend fun refresh(app: String, demoEntries: (List<CredentialEntry>) -> List<CredentialEntry>) {
        val fresh = if (demo) checkNotNull(state.value.selected).let { current ->
            val entries = demoEntries(current.entries)
            current.copy(entries = entries, expires_at = entries.mapNotNull { it.expires_at }.minOrNull(),
                expired = entries.any { it.expired }, expiring_soon = entries.any { it.expiring_soon })
        } else api.credentialApp(app)
        currentCoroutineContext().ensureActive()
        mutable.update { it.copy(apps = it.apps.map { a -> if (a.id == app) fresh else a }.expiryFirst(), selected = if (it.selected?.id == app) fresh else it.selected) }
        onAppsChanged(state.value.apps)
    }
    fun save(entry: CredentialEntry?, key: String, value: String?, expose: Boolean, env: String?, expiryAlert: String? = null) = command {
        require(CredentialInput.validEnvName(env.orEmpty()))
        require(expiryAlert == null || (entry?.supportsExpiryAlert == true && expiryAlert in listOf("auto", "off")))
        val app = checkNotNull(state.value.selected).id; hideAll()
        if (!demo) { if (entry == null) api.addCredential(app, key, value.orEmpty(), expose, env) else api.editCredential(app, entry.id, value, expose, env, expiryAlert) }
        refresh(app) { entries -> entries.filterNot { it.id == entry?.id || it.key == key } +
            (entry ?: CredentialEntry(java.util.UUID.randomUUID().toString(), key)).let { current ->
                current.copy(expose_to_agents = expose, env_var_name = env,
                    expiry_alert = expiryAlert ?: current.expiry_alert,
                    expiry_alert_effective = expiryAlert ?: current.expiry_alert_effective,
                    expired = current.expired && expiryAlert != "off", expiring_soon = current.expiring_soon && expiryAlert != "off")
            }
        }
    }
    fun delete(entry: CredentialEntry) = command {
        val app = checkNotNull(state.value.selected).id; hideAll()
        if (!demo) api.deleteCredentialEntry(app, entry.id)
        refresh(app) { it.filterNot { e -> e.id == entry.id } }
    }
    fun bulk(text: String) = bulk(state.value.selected?.let { VaultBulkUpdate.parse(it, text) })

    internal fun bulk(update: VaultBulkUpdate?, confirmed: Boolean = false) = command {
        requireNotNull(update)
        require(update.app == state.value.selected && update.values.isNotEmpty())
        require(!update.requiresConfirmation || confirmed)
        val app = update.app.id
        hideAll()
        if (!demo) api.bulkCredentials(app, update.values)
        currentCoroutineContext().ensureActive()
        refresh(app) { entries -> update.values.keys.map { key -> entries.find { it.key == key } ?: CredentialEntry(java.util.UUID.randomUUID().toString(), key) } }
    }
    fun audit(more: Boolean = false) = command {
        hideAll(); val cursor = if (more) state.value.audit.nextCursor ?: return@command else null
        val page = if (demo) CredentialAuditPage() else api.credentialAudit(cursor)
        mutable.update { it.copy(audit = page.copy(items = ((if (more) it.audit.items else emptyList()) + page.items).distinctBy { a -> a.id })) }
    }
    private var pollJob: Job? = null
    private var foreground = true
    private var socketConnected = false
    private var lastPush = 0L
    private var needsReplay = true
    private var loginJob: Job? = null
    private fun loginCommand(block: suspend () -> Unit): Job = scope.launch {
        if (state.value.loginWorking) return@launch
        loginJob = coroutineContext.job
        mutable.update { it.copy(loginWorking = true, loginNetworkError = false, error = null) }
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: HappyClawApiError.UnsupportedEndpoint) { ensureActive(); unsupported(e.capability) }
        catch (e: Exception) {
            e.rethrowIfCancellation(); ensureActive()
            if (e is HappyClawApiError.Unauthorized) unauthorized()
            ensureActive()
            mutable.update { it.copy(loginNetworkError = true) }
        } finally {
            // A cancelled command may finish after another login has started.
            if (loginJob === coroutineContext.job) {
                loginJob = null
                mutable.update { it.copy(loginWorking = false) }
            }
        }
    }
    private val answerRedactions = mutableMapOf<String, String>()
    private fun clearLoginSession() {
        pollJob?.cancel(); pollJob = null
        answerRedactions.clear()
    }
    fun startLogin() = loginCommand {
        val app = checkNotNull(state.value.selected)
        val previous = state.value.login
        if (previous?.sessionId != null && !previous.done) return@loginCommand
        clearLoginSession()
        val methods = app.login_helper?.methods.orEmpty()
        val saved = if (methods.isEmpty()) null else loginMethods.lastMethod(loginMethodOwner, app.id)
        currentCoroutineContext().ensureActive()
        mutable.update { it.copy(login = VaultLoginState(app.id, methods = methods,
            selectedMethod = methods.firstOrNull { m -> m.id == saved }?.id ?: methods.firstOrNull()?.id,
            choosingMethod = methods.isNotEmpty())) }
        if (methods.isEmpty()) beginLogin()
    }
    fun selectLoginMethod(id: String) {
        if (state.value.loginWorking) return
        mutable.update { state -> state.copy(login = state.login?.let { login ->
            if (login.choosingMethod && login.methods.any { it.id == id }) login.copy(selectedMethod = id) else login
        }) }
    }
    fun confirmLoginMethod() = loginCommand {
        val login = state.value.login ?: return@loginCommand
        if (!login.choosingMethod || login.methods.none { it.id == login.selectedMethod }) return@loginCommand
        beginLogin()
    }
    private suspend fun beginLogin() {
        val login = checkNotNull(state.value.login)
        mutable.update { it.copy(login = login.copy(choosingMethod = false)) }
        val id = if (demo) "demo-login" else api.startLogin(login.appId, login.selectedMethod)
        currentCoroutineContext().ensureActive()
        mutable.update { it.copy(login = login.copy(sessionId = id, choosingMethod = false)) }
        // Only method IDs are persisted, after a successful start; answers never enter DataStore.
        login.selectedMethod?.let { method ->
            try { loginMethods.saveMethod(loginMethodOwner, login.appId, method) }
            catch (e: java.io.IOException) { /* A preference write must not lose an active login. */ }
        }
        currentCoroutineContext().ensureActive()
        if (demo) accept(HappyClawFixtures.loginQrEvents) else if (foreground) resumeLogin()
    }
    fun answerLogin(id: String, value: String) = loginCommand {
        val login = state.value.login ?: return@loginCommand
        val prompt = login.prompts.firstOrNull { it.id == id } ?: return@loginCommand
        if (login.done) return@loginCommand
        if (value.isNotEmpty() && (prompt.kind in listOf("password", "code") || prompt.id == "phone")) answerRedactions[value] = if (prompt.id == "phone") maskLoginPhone(value) else "[已隐藏]"
        mutable.update { it.copy(login = it.login?.redactDisplay(::redactLoginText)) }
        if (!demo) api.answerLogin(login.appId, checkNotNull(login.sessionId), id, value)
        currentCoroutineContext().ensureActive()
        mutable.update { state -> state.copy(login = state.login?.let { current ->
            current.copy(prompts = current.prompts.filterNot { p -> p.id == id && p.seq == prompt.seq },
                submitted = !current.done && current.prompts.none { it.seq > prompt.seq })
        }) }
        if (demo) {
            accept(listOf(CredentialLoginEvent("result", login.seq + 1, keys = listOf("API_KEY"))))
        }
    }
    fun cancelLogin(): Job {
        val login = state.value.login
        val appId = login?.appId
        val sessionId = login?.takeUnless { it.done || demo }?.sessionId
        clearLoginSession()
        loginJob?.cancel(); loginJob = null
        mutable.update { it.copy(login = null, loginWorking = false, loginNetworkError = false) }

        // Keep only the identifiers while cleanup runs, without locking the next login.
        return scope.launch {
            if (appId == null || sessionId == null) return@launch
            try { api.cancelLogin(appId, sessionId) }
            catch (e: Exception) {
                e.rethrowIfCancellation(); ensureActive()
                if (e is HappyClawApiError.Unauthorized) unauthorized()
            }
        }
    }
    fun dismissLogin() {
        if (!state.value.loginWorking && (state.value.login?.done == true || state.value.login?.sessionId == null)) {
            clearLoginSession()
            mutable.update { it.copy(login = null, loginNetworkError = false) }
        }
    }
    fun demoSms() {
        val login = state.value.login ?: return
        if (demo) accept(listOf(CredentialLoginEvent("prompt", login.seq + 1, id = "sms", label = "短信验证码", kind = "code")))
    }
    private fun accept(events: List<CredentialLoginEvent>) {
        val before = state.value.login ?: return
        mutable.update { it.copy(login = events.sortedBy { e -> e.seq }.fold(before) { login, event -> login.reduce(redactLoginEvent(event, ::redactLoginText)) }) }
        val after = state.value.login ?: return
        if (!before.done && after.done && after.result != null) scope.launch {
            try {
                refresh(after.appId) { entries -> entries.map { entry ->
                    if (entry.key in after.result) entry.copy(expires_at = "2031-01-01T00:00:00Z", expired = false, expiring_soon = false) else entry
                } }
                val app = state.value.apps.find { it.id == after.appId } ?: state.value.selected
                val newExpiry = app?.entries?.filter { it.key in after.result }?.mapNotNull { it.expires_at }?.minOrNull()
                mutable.update { it.copy(login = it.login?.takeIf { login -> login.sessionId == after.sessionId }?.copy(expiresAt = newExpiry) ?: it.login) }
                loadSources(after.appId)
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { e.rethrowIfCancellation(); if (e is HappyClawApiError.Unauthorized) unauthorized(); mutable.update { it.copy(error = R.string.request_failed) } }
        }
    }
    fun handle(event: HappyClawSocketEvent) {
        when (event) {
            HappyClawSocketEvent.Connected -> { socketConnected = true; needsReplay = true }
            is HappyClawSocketEvent.Disconnected -> socketConnected = false
            is HappyClawSocketEvent.CredentialLogin -> {
                val login = state.value.login ?: return
                if (login.appId != event.appId || login.sessionId != event.sessionId || login.done) return
                lastPush = System.currentTimeMillis()
                if (event.event.seq == login.seq + 1) accept(listOf(event.event))
                else if (event.event.seq > login.seq) needsReplay = true
            }
            else -> Unit
        }
    }
    fun pauseLogin() { foreground = false; pollJob?.cancel(); pollJob = null; onWindowFocusChanged(false) }
    fun resumeLogin() {
        foreground = true
        if (demo || pollJob?.isActive == true) return
        needsReplay = true
        pollJob = scope.launch {
            while (isActive && foreground) {
                val login = state.value.login ?: break
                if (login.done || login.sessionId == null || state.value.loginUnsupported) break
                // Push updates render immediately. REST recovers missed pushes on resume or silence.
                if (!needsReplay && socketConnected && System.currentTimeMillis() - lastPush < 15_000) { delay(1_000); continue }
                needsReplay = false
                try {
                    val page = api.pollLogin(login.appId, login.sessionId, login.seq)
                    ensureActive()
                    if (state.value.login?.sessionId != login.sessionId) break
                    accept(page.events)
                    if (socketConnected) lastPush = System.currentTimeMillis()
                    mutable.update { it.copy(loginNetworkError = false) }
                    if (page.done) {
                        if (state.value.login?.done != true) mutable.update { it.copy(login = it.login?.copy(error = "LOGIN_SESSION_ENDED", submitted = false, qr = null, prompts = emptyList())) }
                        break
                    }
                    delay(250)
                } catch (e: CancellationException) { throw e }
                catch (e: HappyClawApiError.UnsupportedEndpoint) { ensureActive(); unsupported(e.capability); break }
                catch (e: Exception) {
                    e.rethrowIfCancellation(); ensureActive()
                    if (e is HappyClawApiError.Unauthorized) { unauthorized(); break }
                    if (e is HappyClawApiError.ServerError && e.status == 404) {
                        mutable.update { it.copy(login = it.login?.copy(error = "LOGIN_SESSION_ENDED", submitted = false, qr = null, prompts = emptyList())) }; break
                    }
                    mutable.update { it.copy(loginNetworkError = true) }; delay(3_000)
                }
            }
        }
    }
    fun retryLogin() = loginCommand {
        val login = state.value.login ?: return@loginCommand
        // The server permits one session per app. A missing session is already gone.
        if (!login.done && login.sessionId != null && !demo) {
            try { api.cancelLogin(login.appId, login.sessionId) }
            catch (e: HappyClawApiError.ServerError) { if (e.status != 404) throw e }
            currentCoroutineContext().ensureActive()
        }
        clearLoginSession()
        val methods = state.value.selected?.login_helper?.methods.orEmpty()
        mutable.update { it.copy(loginNetworkError = false, login = VaultLoginState(login.appId, methods = methods,
            selectedMethod = methods.firstOrNull { m -> m.id == login.selectedMethod }?.id ?: methods.firstOrNull()?.id,
            choosingMethod = methods.isNotEmpty())) }
        if (methods.isEmpty()) beginLogin()
    }
    private fun redactLoginText(text: String): String = maskLoginPhones(
        answerRedactions.entries.sortedByDescending { it.key.length }.fold(text) { result, (value, replacement) -> result.replace(value, replacement) })
    fun close() { hideAll(); scope.cancel(); answerRedactions.clear(); mutable.value = VaultState() }

}

/** No input answers: only the server session, cursor and display events survive recreation. */
data class VaultLoginState(
    val appId: String, val sessionId: String? = null, val seq: Long = 0,
    val statuses: List<String> = emptyList(), val qr: CredentialLoginEvent? = null,
    val prompts: List<CredentialLoginEvent> = emptyList(), val result: List<String>? = null, val error: String? = null,
    val expiresAt: String? = null, val errorCode: String? = null, val errorHint: String? = null,
    val methods: List<CredentialLoginMethod> = emptyList(), val selectedMethod: String? = null,
    val choosingMethod: Boolean = false, val submitted: Boolean = false,
) {
    val done get() = result != null || error != null
    fun reduce(event: CredentialLoginEvent): VaultLoginState {
        if (done || event.seq <= seq) return this
        val event = redactLoginEvent(event, ::maskLoginPhones)
        val next = copy(seq = event.seq)
        return when (event.type) {
            "status" -> next.copy(statuses = (statuses + event.message.orEmpty()).takeLast(30))
            "qr" -> next.copy(qr = event)
            "prompt" -> next.copy(submitted = false, qr = null, prompts = (prompts.filterNot { it.id == event.id } + event).takeLast(16))
            "result" -> next.copy(submitted = false, result = event.keys, qr = null, prompts = emptyList())
            "error" -> next.copy(submitted = false, error = event.message?.takeIf { it.isNotBlank() } ?: event.code.orEmpty(), errorCode = event.code, errorHint = event.hint?.takeIf { it.isNotBlank() }, qr = null, prompts = emptyList())
            else -> next
        }
    }
}

// Keep phone numbers masked even when a helper echoes one before an answer is submitted.
internal fun maskLoginPhone(value: String): String = when {
    value.length >= 8 -> value.take(3) + "****" + value.takeLast(4)
    value.length >= 5 -> value.take(2) + "****" + value.takeLast(2)
    else -> "[已隐藏]"
}
internal fun maskLoginPhones(value: String): String = value.replace(Regex("(?<![0-9])1[3-9][0-9]{9}(?![0-9])")) { maskLoginPhone(it.value) }
private fun redactLoginEvent(event: CredentialLoginEvent, redact: (String) -> String) = event.copy(
    message = event.message?.let(redact), label = event.label?.let(redact),
    code = event.code?.let(redact), hint = event.hint?.let(redact))
private fun VaultLoginState.redactDisplay(redact: (String) -> String) = copy(
    statuses = statuses.map(redact), prompts = prompts.map { redactLoginEvent(it, redact) },
    error = error?.let(redact), errorCode = errorCode?.let(redact), errorHint = errorHint?.let(redact))
