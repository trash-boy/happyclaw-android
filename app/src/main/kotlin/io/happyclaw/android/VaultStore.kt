package io.happyclaw.android

import io.happyclaw.kit.*
import io.happyclaw.domain.HappyClawFixtures
import io.happyclaw.domain.credentialApps
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

interface VaultService {
    suspend fun credentialApps(): List<CredentialApp> = emptyList()
    suspend fun credentialApp(id: String): CredentialApp = error("Unsupported")
    suspend fun createCredential(name: String, slug: String, url: String?, notes: String): CredentialApp = error("Unsupported")
    suspend fun deleteCredential(id: String) { error("Unsupported") }
    suspend fun bulkCredentials(id: String, values: Map<String, String>) { error("Unsupported") }
    suspend fun addCredential(app: String, key: String, value: String, expose: Boolean, env: String?) { error("Unsupported") }
    suspend fun editCredential(app: String, id: String, value: String?, expose: Boolean, env: String?) { error("Unsupported") }
    suspend fun deleteCredentialEntry(app: String, id: String) { error("Unsupported") }
    suspend fun revealCredential(app: String, id: String): String = error("Unsupported")
    suspend fun credentialAudit(before: Long?): CredentialAuditPage = CredentialAuditPage()
    suspend fun serverVersion(): ServerVersion? = null
}
class ApiVaultService(private val api: HappyClawApiClient) : VaultService {
    override suspend fun credentialApps() = api.fetchCredentialApps()
    override suspend fun credentialApp(id: String) = api.fetchCredentialApp(id)
    override suspend fun createCredential(name: String, slug: String, url: String?, notes: String) = api.createCredentialApp(name, slug, url, notes)
    override suspend fun deleteCredential(id: String) = api.deleteCredentialApp(id)
    override suspend fun bulkCredentials(id: String, values: Map<String, String>) = api.bulkCredentialEntries(id, values)
    override suspend fun addCredential(app: String, key: String, value: String, expose: Boolean, env: String?) = api.addCredentialEntry(app, key, value, expose, env)
    override suspend fun editCredential(app: String, id: String, value: String?, expose: Boolean, env: String?) = api.updateCredentialEntry(app, id, value, expose, env)
    override suspend fun deleteCredentialEntry(app: String, id: String) = api.deleteCredentialEntry(app, id)
    override suspend fun revealCredential(app: String, id: String) = api.revealCredentialEntry(app, id)
    override suspend fun credentialAudit(before: Long?) = api.fetchCredentialAudit(before)
    override suspend fun serverVersion() = api.fetchServerVersion()
}

/** Screen-owned only. Never included in AppState, disk snapshots or saved instance state. */
data class VaultState(
    val apps: List<CredentialApp> = emptyList(), val selected: CredentialApp? = null,
    val revealed: Map<String, String> = emptyMap(), val audit: CredentialAuditPage = CredentialAuditPage(),
    val busy: Boolean = false, val error: Int? = null, val unsupported: Boolean = false,
)
class VaultStore(private val api: VaultService, parent: CoroutineScope, private val demo: Boolean = false,
    private val unauthorized: suspend () -> Unit = {},
    private val onUnsupported: (ServerCapability) -> Unit = {},
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val mutable = MutableStateFlow(VaultState())
    val state = mutable.asStateFlow()
    private var generation = 0L
    private val reveals = mutableMapOf<String, Job>()
    private fun command(block: suspend () -> Unit): Job = scope.launch {
        if (state.value.busy) return@launch
        mutable.update { it.copy(busy = true, error = null) }
        try { block(); ensureActive() }
        catch (e: CancellationException) { throw e }
        catch (e: HappyClawApiError.UnsupportedEndpoint) { hideAll(); mutable.update { it.copy(unsupported = true) }; onUnsupported(e.capability) }
        catch (e: Exception) { e.rethrowIfCancellation(); ensureActive(); if (e is HappyClawApiError.Unauthorized) { hideAll(); unauthorized() }; mutable.update { it.copy(error = R.string.request_failed) } }
        finally { mutable.update { it.copy(busy = false) } }
    }
    fun load() = command { val apps = if (demo) HappyClawFixtures.credentialApps else api.credentialApps(); mutable.update { it.copy(apps = apps) } }
    fun select(app: CredentialApp?) {
        hideAll()
        mutable.update { it.copy(selected = app) }
        if (app != null && !demo) {
            command {
                val fresh = api.credentialApp(app.id)
                currentCoroutineContext().ensureActive()
                if (state.value.selected?.id == app.id) {
                    mutable.update { it.copy(selected = fresh) }
                }
            }
        }
    }
    fun hideAll() {
        generation++
        reveals.values.forEach { it.cancel() }
        reveals.clear()
        mutable.update { it.copy(revealed = emptyMap()) }
    }
    fun hide(id: String) {
        reveals.remove(id)?.cancel()
        mutable.update { it.copy(revealed = it.revealed - id) }
    }
    fun reveal(id: String): Job? {
        val app = state.value.selected ?: return null
        if (reveals[id]?.isActive == true) {
            return reveals[id]
        }
        val revision = generation
        return scope.launch {
            try {
                val value = if (demo) "demo-value" else api.revealCredential(app.id, id)
                ensureActive()
                if (generation != revision || state.value.selected?.id != app.id) {
                    return@launch
                }
                mutable.update { it.copy(revealed = it.revealed + (id to value)) }
                delay(30_000)
                mutable.update { it.copy(revealed = it.revealed - id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HappyClawApiError.UnsupportedEndpoint) {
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
        }.also { reveals[id] = it }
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
        val fresh = if (demo) checkNotNull(state.value.selected).let { it.copy(entries = demoEntries(it.entries)) } else api.credentialApp(app)
        currentCoroutineContext().ensureActive()
        mutable.update { it.copy(apps = it.apps.map { a -> if (a.id == app) fresh else a }, selected = if (it.selected?.id == app) fresh else it.selected) }
    }
    fun save(entry: CredentialEntry?, key: String, value: String?, expose: Boolean, env: String?) = command {
        require(CredentialInput.validEnvName(env.orEmpty()))
        val app = checkNotNull(state.value.selected).id; hideAll()
        if (!demo) { if (entry == null) api.addCredential(app, key, value.orEmpty(), expose, env) else api.editCredential(app, entry.id, value, expose, env) }
        refresh(app) { entries -> entries.filterNot { it.id == entry?.id || it.key == key } + CredentialEntry(entry?.id ?: java.util.UUID.randomUUID().toString(), key, expose, env) }
    }
    fun delete(entry: CredentialEntry) = command {
        val app = checkNotNull(state.value.selected).id; hideAll()
        if (!demo) api.deleteCredentialEntry(app, entry.id)
        refresh(app) { it.filterNot { e -> e.id == entry.id } }
    }
    fun bulk(text: String) = command {
        val values = CredentialInput.parseBulk(text); val app = checkNotNull(state.value.selected).id; hideAll()
        if (!demo) api.bulkCredentials(app, values)
        refresh(app) { entries -> values.keys.map { key -> entries.find { it.key == key } ?: CredentialEntry(java.util.UUID.randomUUID().toString(), key) } }
    }
    fun audit(more: Boolean = false) = command {
        hideAll(); val cursor = if (more) state.value.audit.nextCursor ?: return@command else null
        val page = if (demo) CredentialAuditPage() else api.credentialAudit(cursor)
        mutable.update { it.copy(audit = page.copy(items = ((if (more) it.audit.items else emptyList()) + page.items).distinctBy { a -> a.id })) }
    }
    fun close() { hideAll(); scope.cancel(); mutable.value = VaultState() }
}
