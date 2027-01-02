package io.happyclaw.android

import io.happyclaw.domain.*
import io.happyclaw.kit.*
import java.util.UUID
import kotlinx.coroutines.*

data class PlatformState(
    val memories: List<WorkspaceMemoryItem> = emptyList(),
    val memoryWorkspace: String? = null,
    val versions: Map<String, MemoryVersionPage> = emptyMap(),
    val workDetails: Map<String, WorkItem> = emptyMap(),
    val runs: Map<String, List<AutomationRunRecord>> = emptyMap(),
    val loadedRunHistories: Set<String> = emptySet(),
    val loadedInboxSessions: Set<String> = emptySet(),
    val readyMemories: Set<String> = emptySet(),
    val mcp: List<McpServerItem> = emptyList(),
    val plugins: List<PluginItem> = emptyList(),
    val channels: List<ChannelAccountItem> = emptyList(),
    val usage: UsageSummary? = null,
    val billing: BillingBalance? = null,
    val monitor: MonitorSystemStatus? = null,
    val cockpitSnapshot: CockpitSnapshot? = null,
    val serverVersion: ServerVersion? = null,
    val credentialCount: Int = 0,
    val credentialWarningCount: Int = 0,
    val loaded: Set<ServerCapability> = emptySet(),
    val busy: Set<String> = emptySet(),
    val errors: Map<String, AppMessage> = emptyMap(),
    val completed: Map<String, Long> = emptyMap(),
)

internal const val DECK_SOURCES = "deckSources"

internal val AppState.canLoadDeck: Boolean
    get() = isDemo || (connection == ConnectionState.connected && currentUser != null && !offline)

private val AppState.workspaceListReady: Boolean
    get() = isDemo || (workspaceSync == WorkspaceSync.ready && AppTab.workspaces !in loadingTabs)

// Empty pages count as loaded. A socket delta or a cached session list does not.
internal val AppState.briefingSourcesReady: Boolean
    get() {
        if (ServerCapability.workItems !in platform.loaded && ServerCapability.workItems !in workflow.unsupported) return false
        if (!workspaceListReady) return false
        if (!isDemo && !platform.loadedInboxSessions.containsAll(data.sessionsByWorkspace.sessionKeys())) return false
        if (ServerCapability.automations in workflow.unsupported) return true
        if (!isDemo && ServerCapability.automations !in platform.loaded) return false
        return ServerCapability.automationRuns in workflow.unsupported || data.automations.all { it.id in platform.loadedRunHistories }
    }

internal enum class BadgeAvailability { hidden, loading, ready }
internal fun AppState.badgeAvailability(destination: PlatformDestination): BadgeAvailability {
    val cap = destination.capability() ?: return BadgeAvailability.ready
    if (cap in workflow.unsupported) return BadgeAvailability.hidden
    if (cap.name in platform.busy) return BadgeAvailability.loading
    if (cap.name in platform.errors || cap !in platform.loaded) return BadgeAvailability.hidden
    if (cap == ServerCapability.memory && platform.memoryWorkspace != data.selectedWorkspaceJid) return BadgeAvailability.hidden
    return BadgeAvailability.ready
}

/** Per-identity jobs, endpoint freshness and errors mirror AppStore+PlatformDomains. */
class PlatformStore(
    private val service: () -> AppService?,
    private val scope: () -> CoroutineScope,
    private val state: () -> AppState,
    private val update: ((AppState) -> AppState) -> Unit,
    private val unauthorized: suspend () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val refreshWorkspaces: () -> Job? = { null },
) {
    private val jobs = mutableMapOf<String, Job>()
    private val inboxReads = mutableMapOf<String, Job>()
    private class SessionRetired : CancellationException()

    internal fun retireSession(key: String) {
        inboxReads.remove(key)?.cancel(SessionRetired())
        if (key in state().platform.loadedInboxSessions) edit { it.copy(loadedInboxSessions = it.loadedInboxSessions - key) }
    }

    private val freshness = mutableMapOf<String, Long>()
    private val workRevisions = mutableMapOf<String, Int>()
    private val automationDeletes = mutableMapOf<String, Int>()
    private var memoryRequest: String? = null
    private var demoMemories = HappyClawFixtures.memories
    fun reset() {
        jobs.values.toList().forEach { it.cancel() }
        jobs.clear(); inboxReads.clear(); freshness.clear(); workRevisions.clear()
        automationDeletes.clear()
        memoryRequest = null; demoMemories = HappyClawFixtures.memories
    }
    private fun edit(block: (PlatformState) -> PlatformState) = update { it.copy(platform = block(it.platform)) }
    private fun command(key: String, block: suspend () -> Unit): Job? {
        if (jobs[key]?.isActive == true) return jobs[key]
        val identity = state().identity
        fun cleanup(job: Job?) {
            if (jobs[key] != job) return
            if (state().identity == identity) edit { it.copy(busy = it.busy - key) }
            jobs.remove(key)
        }
        return scope().launch(start = CoroutineStart.LAZY) {
            edit { it.copy(busy = it.busy + key, errors = it.errors - key) }
            try { block(); ensureActive(); edit { it.copy(completed = it.completed + (key to ((it.completed[key] ?: 0) + 1))) } }
            catch (e: CancellationException) { throw e }
            catch (e: HappyClawApiError.UnsupportedEndpoint) { ensureActive(); update { it.copy(workflow = it.workflow.copy(unsupported = it.workflow.unsupported + e.capability)) } }
            catch (e: Exception) { e.rethrowIfCancellation(); ensureActive(); if (e is HappyClawApiError.Unauthorized) unauthorized() else edit { it.copy(errors = it.errors + (key to AppMessage(if (e is IllegalArgumentException) R.string.memory_required else if (e is HappyClawApiError.ServerError && e.status == 409) R.string.memory_conflict else R.string.request_failed))) } }
            finally { cleanup(currentCoroutineContext()[Job]) }
        }.also { job ->
            jobs[key] = job
            job.invokeOnCompletion { cleanup(job) }
            job.start()
        }
    }
    private suspend fun <T> fetch(block: suspend (AppService) -> T): T { val value = block(checkNotNull(service())); currentCoroutineContext().ensureActive(); return value }
    private fun <T> load(cap: ServerCapability, force: Boolean, demo: () -> T, read: suspend (AppService) -> T, apply: (T) -> Unit): Job? {
        val key = cap.name
        if (state().isDemo && cap in state().platform.loaded) return null
        if (cap in state().workflow.unsupported) return null
        val ttl = if (cap in setOf(ServerCapability.skills, ServerCapability.mcpServers, ServerCapability.plugins, ServerCapability.channelAccounts)) 45_000 else 30_000
        if (!force && freshness[key]?.let { clock() - it < ttl } == true) return null
        freshness.remove(key)
        return command(key) {
            val value = if (state().isDemo) demo() else fetch(read)
            apply(value); freshness[key] = clock(); edit { it.copy(loaded = it.loaded + cap) }
        }
    }
    fun overview(force: Boolean = false): Job? {
        // Start every independent read before waiting, so a slow domain cannot delay counts.
        version(force)
        val reads = listOf(PlatformDestination.credentials, PlatformDestination.workItems, PlatformDestination.skills, PlatformDestination.mcpServers,
            PlatformDestination.plugins, PlatformDestination.channels, PlatformDestination.usage,
            PlatformDestination.monitor, PlatformDestination.memory).mapNotNull { load(it, force) }
        val allReads = (reads + listOfNotNull(jobs[ServerCapability.billing.name])).distinct()
        return scope().launch(start = CoroutineStart.UNDISPATCHED) {
            try { allReads.joinAll() }
            finally { if (!isActive) allReads.forEach { it.cancel() } }
        }
    }
    fun version(force: Boolean = false) = load(ServerCapability.serverVersion, force, { ServerVersion("demo") }, { it.serverVersion() }) { v -> edit { it.copy(serverVersion = v) } }
    /**
     * Passive cache-only vehicle/cockpit snapshot read. Never called for real accounts unless requested
     * by the cockpit deck, and never mixes Demo telemetry into a real account.
     */
    fun cockpitSnapshot(force: Boolean = false): Job? {
        val cap = ServerCapability.cockpitSnapshot
        val key = cap.name
        if (cap in state().workflow.unsupported) return null
        if (state().isDemo) {
            if (cap !in state().platform.loaded) {
                edit {
                    it.copy(
                        cockpitSnapshot = CockpitSnapshot(
                            status = CockpitSnapshotStatus.Fresh,
                            capturedAt = "2026-12-05T11:30:00Z",
                            socPercent = 82,
                            rangeKm = 548,
                            tripDistanceKm = 18.6,
                            energyKwhPer100Km = 15.4,
                        ),
                        loaded = it.loaded + cap,
                    )
                }
            }
            return null
        }
        if (!force && freshness[key]?.let { clock() - it < 60_000L } == true) return null
        freshness.remove(key)
        return command(key) {
            val snapshot = fetch { it.cockpitSnapshot() }
            if (snapshot.status == CockpitSnapshotStatus.Unsupported) {
                update {
                    it.copy(
                        workflow = it.workflow.copy(unsupported = it.workflow.unsupported + cap),
                        platform = it.platform.copy(cockpitSnapshot = null, loaded = it.platform.loaded + cap),
                    )
                }
            } else {
                freshness[key] = clock()
                edit { it.copy(cockpitSnapshot = snapshot, loaded = it.loaded + cap) }
            }
        }
    }
    fun load(destination: PlatformDestination, force: Boolean = false): Job? = when (destination) {
        PlatformDestination.credentials -> load(ServerCapability.credentials, force, { HappyClawFixtures.credentialApps }, { it.credentialApps() }) { v -> edit { it.copy(credentialCount = v.size, credentialWarningCount = v.sumOf { a -> a.entries.count { e -> e.expired || e.expiring_soon } }) } }
        PlatformDestination.memory -> memories(force = force)
        PlatformDestination.workItems -> load(ServerCapability.workItems, force, { HappyClawFixtures.workItems to emptyMap<String, Int>() }, { api -> val before = workRevisions.toMap(); api.workItems() to before }) { (items, before) ->
            val fetched = items.map { item -> if (before[item.id] != workRevisions[item.id]) state().platform.workDetails[item.id] ?: item else item }
            val changed = workRevisions.filter { (id, revision) -> before[id] != revision && fetched.none { it.id == id } }.keys.mapNotNull { state().platform.workDetails[it] }
            val latest = fetched + changed
            update { it.copy(workflow = it.workflow.copy(workItems = latest), platform = it.platform.copy(workDetails = it.platform.workDetails + latest.associateBy { w -> w.id })) }
        }
        PlatformDestination.skills -> load(ServerCapability.skills, force, { HappyClawFixtures.skills }, { it.skills() }) { v -> update { it.copy(workflow = it.workflow.copy(skills = v)) } }
        PlatformDestination.mcpServers -> load(ServerCapability.mcpServers, force, { HappyClawFixtures.mcpServers }, { it.mcpServers() }) { v -> edit { it.copy(mcp = v) } }
        PlatformDestination.plugins -> load(ServerCapability.plugins, force, { HappyClawFixtures.plugins }, { it.plugins() }) { v -> edit { it.copy(plugins = v) } }
        PlatformDestination.channels -> load(ServerCapability.channelAccounts, force, { HappyClawFixtures.channels }, { it.channels() }) { v -> edit { it.copy(channels = v) } }
        PlatformDestination.usage -> {
            load(ServerCapability.billing, force, { HappyClawFixtures.billingBalance }, { it.billing() }) { v -> edit { it.copy(billing = v) } }
            load(ServerCapability.usage, force, { HappyClawFixtures.usageSummary }, { it.usage() }) { v -> edit { it.copy(usage = v) } }
        }
        PlatformDestination.monitor -> load(ServerCapability.monitor, force, { HappyClawFixtures.monitorStatus }, { it.monitor() }) { v -> edit { it.copy(monitor = v) } }
        else -> null
    }
    fun memories(query: String? = null, force: Boolean = true): Job? {
        val ws = state().data.selectedWorkspaceJid ?: return null
        if (ServerCapability.memory in state().workflow.unsupported) return null
        val key = "memory:$ws:${query.orEmpty()}"
        if (!force && memoryRequest == key && state().platform.memoryWorkspace == ws && freshness[key]?.let { clock() - it < 30_000 } == true) return null
        if (jobs["memory"]?.isActive == true && memoryRequest == key) return jobs["memory"]
        freshness.remove(key)
        memoryRequest = key
        // A newer search owns the result; cancel the old request before replacing it.
        jobs["memory"]?.cancel()
        if (state().platform.memoryWorkspace != ws) {
            val oldKeys = jobs.keys.filter { it.startsWith("memoryDetail:") || it.startsWith("versions:") }
            oldKeys.forEach { jobs[it]?.cancel() }
            edit { it.copy(busy = it.busy - oldKeys.toSet()) }
        }
        edit { if (it.memoryWorkspace != ws) it.copy(memories = emptyList(), memoryWorkspace = ws, readyMemories = emptySet(), versions = emptyMap(), loaded = it.loaded - ServerCapability.memory) else it }
        return command("memory") {
            val values = if (state().isDemo) demoMemories.filter { query.isNullOrBlank() || it.title.contains(query, true) || it.content.contains(query, true) } else fetch { it.memories(ws, query) }
            if (state().data.selectedWorkspaceJid == ws) { edit { it.copy(memories = values, memoryWorkspace = ws, loaded = it.loaded + ServerCapability.memory) }; freshness.keys.removeAll { it.startsWith("memory:") }; freshness[key] = clock() }
        }
    }
    fun memoryDetails(item: WorkspaceMemoryItem, ws: String) = command("memoryDetail:${item.id}") {
        val value = if (state().isDemo) demoMemories.first { it.id == item.id } else fetch { it.memory(ws, item.id) }
        if (state().data.selectedWorkspaceJid == ws) edit { it.copy(memories = if (it.memories.any { old -> old.id == item.id }) it.memories.map { old -> if (old.id == item.id) value else old } else it.memories + value, readyMemories = it.readyMemories + item.id) }
    }
    fun versions(item: WorkspaceMemoryItem, ws: String, cursor: String? = null) = command("versions:${item.id}") {
        val page = if (state().isDemo) HappyClawFixtures.memoryVersionPage(demoMemories.firstOrNull { it.id == item.id } ?: item) else fetch { it.versions(ws, item.id, cursor) }
        if (state().data.selectedWorkspaceJid == ws) edit { current -> current.copy(versions = current.versions + (item.id to page.copy(versions = ((if (cursor == null) emptyList() else current.versions[item.id]?.versions.orEmpty()) + page.versions).distinctBy { it.revision }))) }
    }
    fun saveMemory(ws: String, item: WorkspaceMemoryItem?, kind: MemoryKind, title: String, content: String) = command("memoryAction") {
        require(title.isNotBlank() && content.isNotBlank())
        val value = if (state().isDemo) (item ?: WorkspaceMemoryItem(UUID.randomUUID().toString(), kind, title.trim(), content.trim(), revision = 0)).copy(title = title.trim(), content = content.trim(), revision = (item?.revision ?: 0) + 1)
        else fetch { if (item == null) it.createMemory(ws, kind, title.trim(), content.trim()) else it.saveMemory(ws, item, title.trim(), content.trim()) }
        if (memoryRequest?.startsWith("memory:$ws:") == true) { jobs["memory"]?.cancel(); edit { it.copy(busy = it.busy - "memory") } }
        demoMemories = listOf(value) + demoMemories.filterNot { it.id == value.id }
        if (state().data.selectedWorkspaceJid == ws) edit { it.copy(memories = listOf(value) + it.memories.filterNot { m -> m.id == value.id }) }
        freshness.keys.removeAll { it.startsWith("memory:$ws:") }
    }
    fun forget(item: WorkspaceMemoryItem, ws: String) = command("memoryAction") {
        if (!state().isDemo) fetch { it.forgetMemory(ws, item) }
        if (memoryRequest?.startsWith("memory:$ws:") == true) { jobs["memory"]?.cancel(); edit { it.copy(busy = it.busy - "memory") } }
        demoMemories = demoMemories.filterNot { it.id == item.id }
        if (state().data.selectedWorkspaceJid == ws) edit { it.copy(memories = it.memories.filterNot { m -> m.id == item.id }) }
        freshness.keys.removeAll { it.startsWith("memory:$ws:") }
    }
    fun workItem(item: WorkItem, approve: Boolean? = null): Job? {
        if (item.id !in state().platform.workDetails) edit { it.copy(workDetails = it.workDetails + (item.id to item)) }
        return command("workItem:${item.id}") {
            val version = workRevisions[item.id]
            val value = if (state().isDemo) if (approve == null) item else item.copy(status = if (approve) "open" else "ended", stage = if (approve) "working" else "ended")
                else fetch { if (approve == null) it.workItem(item.id) else it.workItemAction(item.id, approve) }
            if (version == workRevisions[item.id]) mergeWork(value)
        }
    }
    private fun mergeWork(value: WorkItem) {
        workRevisions[value.id] = (workRevisions[value.id] ?: 0) + 1
        update { it.copy(workflow = it.workflow.copy(workItems = listOf(value) + it.workflow.workItems.filterNot { w -> w.id == value.id }), platform = it.platform.copy(workDetails = it.platform.workDetails + (value.id to value))) }
    }
    fun handle(event: HappyClawSocketEvent) {
        when (event) {
            is HappyClawSocketEvent.WorkItemUpdated -> mergeWork(event.item)
            is HappyClawSocketEvent.AutomationRunUpdated -> {
                if (event.id in automationDeletes && state().data.automations.none { it.id == event.id }) return
                edit { current ->
                    val rows = current.runs[event.id].orEmpty()
                    val merged = mergeRuns(rows, listOf(event.run))
                    current.copy(runs = current.runs + (event.id to merged))
                }
            }
            is HappyClawSocketEvent.AutomationChanged -> if (event.deleted) {
                automationDeletes[event.id] = (automationDeletes[event.id] ?: 0) + 1
                jobs["runs:${event.id}"]?.cancel()
                jobs["runAction:${event.id}"]?.cancel()
                update { current ->
                    current.copy(
                        data = current.data.copy(automations = current.data.automations.filterNot { it.id == event.id }),
                        platform = current.platform.copy(runs = current.platform.runs - event.id,
                            loadedRunHistories = current.platform.loadedRunHistories - event.id),
                    )
                }
            }
            else -> Unit
        }
    }
    private fun mergeRuns(history: List<AutomationRunRecord>, updates: List<AutomationRunRecord>): List<AutomationRunRecord> {
        if (updates.isEmpty()) return history
        val byId = history.associateBy { it.id }
        val latest = updates.map { delta ->
            val row = byId[delta.id] ?: return@map delta
            // A delayed queued/running event cannot undo completion or a read acknowledgement.
            val winner = when (delta.status) {
                "queued" -> if (row.status != "queued") row else delta
                "running" -> if (row.status != "queued" && row.status != "running") row else delta
                else -> delta
            }
            winner.copy(readAt = winner.readAt ?: delta.readAt ?: row.readAt)
        }
        return (latest + history).distinctBy { it.id }
    }

    fun runs(id: String) = command("runs:$id") { loadRunHistory(id) }

    private suspend fun loadRunHistory(id: String) {
        val initial = state().platform
        // Before the first successful page, every cached row came from a live event.
        val baseline = if (id in initial.loadedRunHistories) initial.runs[id].orEmpty().associateBy { it.id } else emptyMap()
        val values = if (state().isDemo) initial.runs[id] ?: HappyClawFixtures.automationRuns else fetch { it.runs(id) }
        edit { current ->
            val changes = current.runs[id].orEmpty().filter { baseline[it.id] != it }
            current.copy(runs = current.runs + (id to mergeRuns(values, changes)),
                loadedRunHistories = current.loadedRunHistories + id)
        }
    }
    fun cancelRun(id: String, run: AutomationRunRecord) = command("runAction:$id") {
        if (!state().isDemo) {
            fetch { it.cancelRun(id, run.id) }
            jobs["runs:$id"]?.cancel()
            loadRunHistory(id)
        } else edit { it.copy(runs = it.runs + (id to it.runs[id].orEmpty().map { r -> if (r.id == run.id) r.copy(status = "cancelled") else r })) }
    }
    fun markRunsRead(id: String) = command("runAction:$id") {
        val unread = state().platform.runs[id].orEmpty().filter { it.isFailure && it.readAt == null }.map { it.id }
        if (unread.isNotEmpty()) {
            if (!state().isDemo) fetch { it.readRuns(id, unread) }
            edit { it.copy(runs = it.runs + (id to it.runs[id].orEmpty().map { r -> if (r.id in unread) r.copy(readAt = java.time.Instant.now().toString()) else r })) }
        }
    }
    /** Join the hub's in-flight refresh, then freeze one playlist even if socket events arrive. */
    internal suspend fun commuteBriefing(): List<CarBriefingItem> {
        val identity = state().identity
        if (!state().offline) {
            val pending = jobs["inbox"] ?: jobs[DECK_SOURCES]
            pending?.join()
            val current = state()
            if (current.identity != identity) return emptyList()
            // A failed workspace sync must be retriable even after an earlier inbox command completed.
            if (!current.offline && (!current.workspaceListReady || (pending == null && "inbox" !in current.platform.completed))) {
                inbox()?.join()
            }
        }
        while (true) {
            val snapshot = state()
            if (identity != snapshot.identity) return emptyList()
            val nowInstant = if (snapshot.isDemo) null else clock().takeIf { it >= 1_000_000_000_000L }?.let(java.time.Instant::ofEpochMilli)
            val queue = withContext(Dispatchers.Default) { snapshot.briefingItems(now = nowInstant) }
            val current = state()
            if (identity != current.identity) return emptyList()
            // A removal during background text processing invalidates the unpublished playlist.
            if (snapshot.workflow.deletionRevision == current.workflow.deletionRevision &&
                snapshot.data.sessionsByWorkspace == current.data.sessionsByWorkspace) return queue
        }
    }

    /** The deck needs the same summary inputs as the radio, without paging through every chat. */
    internal fun loadCockpitDeck(identity: Long, demo: Boolean) {
        val current = state()
        if (current.identity != identity || current.isDemo != demo || !current.canLoadDeck) return
        cockpitSnapshot()
        if (current.briefingSourcesReady || jobs["inbox"]?.isActive == true) return
        command(DECK_SOURCES) {
            loadBriefingSources(force = false, missingOnly = true)
            // Sign-in can mount the deck before bootstrap has published the live session list.
            if (!demo && AppTab.workspaces in state().loadingTabs) refreshWorkspaces()?.join()
            loadInboxSessions(missingOnly = true, errorKey = DECK_SOURCES)
            if (state().workspaceListReady) freshness[DECK_SOURCES] = clock()
            else freshness.remove(DECK_SOURCES)
        }
    }

    private suspend fun loadBriefingSources(force: Boolean, missingOnly: Boolean) {
        val work = if (!missingOnly || ServerCapability.workItems !in state().platform.loaded) {
            load(PlatformDestination.workItems, force)
        } else null
        val cap = ServerCapability.automations
        if (!state().isDemo && cap !in state().workflow.unsupported && (!missingOnly || cap !in state().platform.loaded)) {
            val before = state().data.automations
            val deletes = automationDeletes.toMap()
            try {
                val values = fetch { it.automations() }
                // Do not resurrect a deleted task or discard the other reports in the same response.
                fun removed(item: AutomationItem) = deletes[item.id] != automationDeletes[item.id]
                if (state().data.automations == before.filterNot(::removed)) {
                    update { it.copy(data = it.data.copy(automations = values.filterNot(::removed)),
                        platform = it.platform.copy(loaded = it.platform.loaded + cap)) }
                }
            } catch (e: HappyClawApiError.UnsupportedEndpoint) {
                currentCoroutineContext().ensureActive()
                update { it.copy(workflow = it.workflow.copy(unsupported = it.workflow.unsupported + e.capability)) }
            }
        }
        if (cap !in state().workflow.unsupported) {
            for (automation in state().data.automations) {
                if (ServerCapability.automationRuns in state().workflow.unsupported) break
                if (missingOnly && automation.id in state().platform.loadedRunHistories) continue
                if (state().data.automations.any { it.id == automation.id }) runs(automation.id)?.join()
            }
        }
        work?.join()
    }

    fun inbox(force: Boolean = false) = command("inbox") {
        jobs[DECK_SOURCES]?.join()
        val missingOnly = !force && state().workspaceListReady && freshness[DECK_SOURCES]?.let { clock() - it < 30_000L } == true
        if (!state().isDemo && !missingOnly) refreshWorkspaces()?.join()
        loadBriefingSources(force, missingOnly)
        loadInboxSessions(missingOnly, errorKey = "inbox")
    }

    private suspend fun loadInboxSessions(missingOnly: Boolean, errorKey: String) {
        if (state().isDemo) return
        // Session changes can coalesce into this job while a page or trace is suspended. Drain
        // new keys before finishing, but never retry failed or retired reads in the same pass.
        val attempted = mutableSetOf<String>()
        while (true) {
            val current = state()
            if (current.workspaceSync != WorkspaceSync.ready) return
            val addresses = current.data.sessionsByWorkspace.flatMap { (ws, sessions) ->
                sessions.mapNotNull { session ->
                    val key = SessionAddress.runtimeJid(ws, session.id)
                    if (!attempted.add(key) || (missingOnly && key in current.platform.loadedInboxSessions)) null
                    else ws to session.id
                }
            }
            if (addresses.isEmpty()) return
            // Bound parallel reads. Retiring one child must not cancel its live siblings.
            for (batch in addresses.chunked(4)) coroutineScope {
                val reads = batch.map { (ws, sid) -> async { readInboxSession(ws, sid, missingOnly, errorKey) } }
                for (read in reads) {
                    try { read.await() }
                    catch (_: SessionRetired) { currentCoroutineContext().ensureActive() }
                }
            }
        }
    }

    private suspend fun readInboxSession(ws: String, sid: String, missingOnly: Boolean, errorKey: String) {
        fun AppState.isLive() = data.sessionsByWorkspace[ws]?.any { it.id == sid } == true
        if (!state().isLive()) return
        val key = SessionAddress.runtimeJid(ws, sid)
        val job = currentCoroutineContext().job
        inboxReads[key] = job
        val revision = state().workflow.deletionRevision
        try {
            // Reuse a chat page already hydrated by bootstrap, but still resolve pending questions.
            val cached = state().workflow.chats[key]?.takeIf { missingOnly && it.latestPageLoaded && !it.olderPageLoaded }
            val page = if (cached == null) fetch { it.messages(ws, sid, null) } else null
            val messages = page?.messages ?: checkNotNull(cached).messages
            val traces = mutableMapOf<String, TurnTraceData>()
            for (message in messages.asReversed()) {
                if (!state().isLive()) return
                if (message.isHiddenFollowUpInTimeline || state().workflow.deletedSince(key, message.id, revision)) continue
                if (!message.isFromMe) break
                val turn = message.turnId ?: continue
                if (message.hasTrace == true && ServerCapability.turnTraces !in state().workflow.unsupported) {
                    try { traces[message.id] = fetch { it.trace(key, turn) } }
                    catch (e: HappyClawApiError.UnsupportedEndpoint) {
                        currentCoroutineContext().ensureActive()
                        update { it.copy(workflow = it.workflow.copy(unsupported = it.workflow.unsupported + e.capability)) }
                    }
                }
            }
            // A deletion can arrive during any trace read, including a later row's lookup.
            update { current ->
                if (!current.isLive()) return@update current
                val workflow = current.workflow
                val chat = workflow.chats[key] ?: ChatSessionState()
                val rows = messages.filterNot { workflow.deletedSince(key, it.id, revision) }.map { it.copy(chatJid = key) }
                val validTraces = rows.mapNotNull { row -> traces[row.id]?.let { "$key:${row.turnId}" to it } }
                val merged = if (page == null) chat else chat.copy(
                    messages = mergeMessageLists(rows, chat.messages, paginated = chat.olderPageLoaded),
                    hasMore = page.hasMore || chat.hasMore)
                current.copy(
                    workflow = workflow.copy(chats = workflow.chats + (key to merged), traces = workflow.traces + validTraces),
                    platform = current.platform.copy(loadedInboxSessions = current.platform.loadedInboxSessions + key),
                )
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            e.rethrowIfCancellation()
            currentCoroutineContext().ensureActive()
            if (e is HappyClawApiError.Unauthorized) throw e
            edit { it.copy(errors = it.errors + (errorKey to AppMessage(R.string.request_failed))) }
        } finally {
            inboxReads.remove(key, job)
        }
    }
    fun toggle(item: SkillItem) = command("skill:${item.id}") {
        if (!state().isDemo) fetch { it.toggleSkill(item.id, !item.enabled) }
        update { it.copy(workflow = it.workflow.copy(skills = it.workflow.skills.map { s -> if (s.id == item.id) s.copy(enabled = !item.enabled) else s })) }
    }
    fun toggle(item: McpServerItem) = command("mcp:${item.id}") {
        if (item.readOnly) return@command
        if (!state().isDemo) fetch { it.toggleMcp(item.id, !item.enabled) }
        edit { it.copy(mcp = it.mcp.map { s -> if (s.id == item.id) s.copy(enabled = !item.enabled, status = if (item.enabled) "disabled" else "connected") else s }) }
    }
    fun toggle(item: PluginItem) = command("plugin:${item.id}") {
        if (!state().isDemo) fetch { it.togglePlugin(item.id, !item.enabled) }
        edit { it.copy(plugins = it.plugins.map { s -> if (s.id == item.id) s.copy(enabled = !item.enabled) else s }) }
    }
}
