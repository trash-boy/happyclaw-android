package io.happyclaw.android

import io.happyclaw.domain.*
import io.happyclaw.kit.*
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val INBOX_AUTOMATIONS = 8
internal const val INBOX_SESSIONS = 12
private const val INBOX_TRACES_PER_SESSION = 2
private const val INBOX_BUDGET_MS = 8_000L

internal fun activityTime(value: String?): Instant = try {
    if (value == null) Instant.MIN else OffsetDateTime.parse(value).toInstant()
} catch (_: DateTimeParseException) {
    Instant.MIN
}

internal data class BriefingResult(
    val items: List<CarBriefingItem>,
    val partial: Boolean = false,
    val error: AppMessage? = null,
)

data class PlatformState(
    val memories: List<WorkspaceMemoryItem> = emptyList(),
    val memoryWorkspace: String? = null,
    val versions: Map<String, MemoryVersionPage> = emptyMap(),
    val workDetails: Map<String, WorkItem> = emptyMap(),
    val runs: Map<String, List<AutomationRunRecord>> = emptyMap(),
    val inboxLimited: Boolean = false,
    val readyMemories: Set<String> = emptySet(),
    val mcp: List<McpServerItem> = emptyList(),
    val plugins: List<PluginItem> = emptyList(),
    val channels: List<ChannelAccountItem> = emptyList(),
    val usage: UsageSummary? = null,
    val billing: BillingBalance? = null,
    val monitor: MonitorSystemStatus? = null,
    val serverVersion: ServerVersion? = null,
    val credentialCount: Int = 0,
    val credentialWarningCount: Int = 0,
    val loaded: Set<ServerCapability> = emptySet(),
    val busy: Set<String> = emptySet(),
    val errors: Map<String, AppMessage> = emptyMap(),
    val completed: Map<String, Long> = emptyMap(),
)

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
    private val pendingWorkspaceRefresh: () -> Job? = { null },
    private val cancelWorkspaceRefresh: (Job) -> Unit = { it.cancel() },
    private val workspaceDirectoryLimited: () -> Boolean = { false },
) {
    private val jobs = mutableMapOf<String, Job>()
    private val freshness = mutableMapOf<String, Long>()
    private val workRevisions = mutableMapOf<String, Int>()
    private val runRevisions = mutableMapOf<String, Int>()
    private var memoryRequest: String? = null
    private var demoMemories = HappyClawFixtures.memories
    fun reset() { jobs.values.forEach { it.cancel() }; jobs.clear(); freshness.clear(); workRevisions.clear(); runRevisions.clear(); memoryRequest = null; demoMemories = HappyClawFixtures.memories }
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
                runRevisions[event.id] = (runRevisions[event.id] ?: 0) + 1
                edit { it.copy(runs = it.runs + (event.id to (listOf(event.run) + it.runs[event.id].orEmpty().filterNot { run -> run.id == event.run.id }))) }
            }
            is HappyClawSocketEvent.AutomationChanged -> {
                runRevisions[event.id] = (runRevisions[event.id] ?: 0) + 1
                if (event.deleted) update { it.copy(data = it.data.copy(automations = it.data.automations.filterNot { a -> a.id == event.id }), platform = it.platform.copy(runs = it.platform.runs - event.id)) }
            }
            else -> Unit
        }
    }
    fun runs(id: String) = command("runs:$id") {
        val before = runRevisions[id]
        val values = if (state().isDemo) state().platform.runs[id] ?: HappyClawFixtures.automationRuns else fetch { it.runs(id) }
        if (before == runRevisions[id]) edit { it.copy(runs = it.runs + (id to values)) }
    }
    fun cancelRun(id: String, run: AutomationRunRecord) = command("runAction:$id") {
        if (!state().isDemo) fetch { it.cancelRun(id, run.id) }
        else edit { it.copy(runs = it.runs + (id to it.runs[id].orEmpty().map { r -> if (r.id == run.id) r.copy(status = "cancelled") else r })) }
        if (!state().isDemo) { val before = runRevisions[id]; val values = fetch { it.runs(id) }; if (before == runRevisions[id]) edit { it.copy(runs = it.runs + (id to values)) } }
    }
    fun markRunsRead(id: String) = command("runAction:$id") {
        val unread = state().platform.runs[id].orEmpty().filter { it.isFailure && it.readAt == null }.map { it.id }
        if (unread.isNotEmpty()) {
            if (!state().isDemo) fetch { it.readRuns(id, unread) }
            runRevisions[id] = (runRevisions[id] ?: 0) + 1
            edit { it.copy(runs = it.runs + (id to it.runs[id].orEmpty().map { r -> if (r.id in unread) r.copy(readAt = java.time.Instant.now().toString()) else r })) }
        }
    }
    /** Join the hub's refresh and freeze one playlist for the trip. */
    internal suspend fun commuteBriefing(force: Boolean = false): BriefingResult {
        val identity = state().identity
        val fresh = freshness["inbox"]?.let { clock() - it in 0L until 30_000L } == true
        val shared = jobs["inbox"]?.takeIf { it.isActive }
        val pending = shared ?: if (force || (!state().offline && !fresh)) inbox(force) else null
        pending?.awaitRead(owned = shared == null)
        val snapshot = state()
        if (snapshot.identity != identity) throw CancellationException("Briefing identity changed")
        val items = withContext(Dispatchers.Default) { snapshot.briefingItems() }
        if (state().identity != identity) throw CancellationException("Briefing identity changed")
        val failed = snapshot.offline || "inbox" in snapshot.platform.errors
        return BriefingResult(items, partial = snapshot.platform.inboxLimited || (failed && items.isNotEmpty()),
            error = if (failed && items.isEmpty()) AppMessage(R.string.briefing_failed) else null)
    }

    // Command jobs live in the session scope. Retire only reads started by this scan on timeout.
    private suspend fun Job.awaitRead(owned: Boolean, cancelOwned: (Job) -> Unit = { it.cancel() }) {
        try {
            join()
            if (isCancelled) throw CancellationException("Inbox read cancelled")
        } finally {
            if (owned && !currentCoroutineContext().isActive) cancelOwned(this)
        }
    }

    private fun inboxFailed() = edit { it.copy(errors = it.errors + ("inbox" to AppMessage(R.string.request_failed))) }

    private suspend fun inboxRead(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: HappyClawApiError.UnsupportedEndpoint) {
            currentCoroutineContext().ensureActive()
            update { it.copy(workflow = it.workflow.copy(unsupported = it.workflow.unsupported + e.capability)) }
        } catch (e: HappyClawApiError.Unauthorized) {
            throw e
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            currentCoroutineContext().ensureActive()
            inboxFailed()
        }
    }

    fun inbox(force: Boolean = false) = command("inbox") {
        freshness.remove("inbox")
        edit { it.copy(inboxLimited = false) }
        val complete = withTimeoutOrNull(INBOX_BUDGET_MS) {
            val recovering = state().offline
            if (recovering) {
                refreshWorkspaces()?.awaitRead(owned = false) // Revalidate the saved identity first.
                if (state().offline) return@withTimeoutOrNull false
            }
            val permits = Semaphore(4)
            listOf(
                async {
                    val key = ServerCapability.workItems.name
                    val shared = jobs[key]?.isActive == true
                    load(PlatformDestination.workItems, force)?.awaitRead(owned = !shared)
                    if (key in state().platform.errors) inboxFailed()
                },
                async { scanAutomations(permits) },
                async { if (!state().isDemo) scanSessions(permits, recovering) },
            ).awaitAll()
            true
        }
        if (complete != true) inboxFailed()
        else if ("inbox" !in state().platform.errors) freshness["inbox"] = clock()
    }

    private suspend fun scanAutomations(permits: Semaphore) = coroutineScope {
        if (!state().isDemo) inboxRead {
            val before = state().data.automations
            val revisions = runRevisions.toMap()
            val values = fetch { it.automations() }
            // Concurrent edits and deletions own the newer directory.
            if (state().data.automations === before && revisions == runRevisions) {
                update { it.copy(data = it.data.copy(automations = values)) }
            }
        }
        val recent = state().data.automations.sortedByDescending { activityTime(it.lastRunAt) }.distinctBy { it.id }
        if (recent.size > INBOX_AUTOMATIONS) edit { it.copy(inboxLimited = true) }
        recent.take(INBOX_AUTOMATIONS).map { task -> async {
            permits.withPermit {
                if (ServerCapability.automationRuns in state().workflow.unsupported ||
                    state().data.automations.none { it.id == task.id }) return@withPermit
                val key = "runs:${task.id}"
                val shared = jobs[key]?.isActive == true
                runs(task.id)?.awaitRead(owned = !shared)
                if (key in state().platform.errors) inboxFailed()
            }
        } }.awaitAll()
    }

    private suspend fun scanSessions(permits: Semaphore, recovering: Boolean) = coroutineScope {
        // Successful revalidation starts a separate workspace sync. It may already have finished.
        val shared = pendingWorkspaceRefresh()?.takeIf { it.isActive }
        if (shared != null) shared.awaitRead(owned = false)
        else if (!recovering) refreshWorkspaces()?.awaitRead(owned = true, cancelOwned = cancelWorkspaceRefresh)
        if (state().refreshFailed) inboxFailed()
        if (workspaceDirectoryLimited()) edit { it.copy(inboxLimited = true) }
        val recent = state().data.sessionsByWorkspace.flatMap { (ws, sessions) -> sessions.map { ws to it } }
            .sortedByDescending { (_, session) ->
                activityTime(session.lastActiveAt ?: session.latestMessage?.timestamp ?: session.createdAt)
            }.distinctBy { (ws, session) -> ws to session.id }
        if (recent.size > INBOX_SESSIONS) edit { it.copy(inboxLimited = true) }
        recent.take(INBOX_SESSIONS).map { (ws, session) -> async {
            permits.withPermit { inboxRead { readInboxSession(ws, session.id) } }
        } }.awaitAll()
    }

    private suspend fun readInboxSession(ws: String, sid: String) {
        val key = SessionAddress.runtimeJid(ws, sid)
        val before = state().workflow.chats[key]?.messages
        fun current() = state().data.sessionsByWorkspace[ws]?.any { it.id == sid } == true &&
            state().workflow.chats[key]?.messages === before
        if (!current()) return
        val page = fetch { it.messages(ws, sid, null) }
        if (!current()) return
        update { app ->
            val chat = app.workflow.chats[key] ?: ChatSessionState()
            val merged = chat.copy(messages = mergeMessageLists(page.messages, chat.messages), hasMore = page.hasMore || chat.hasMore)
            app.copy(workflow = app.workflow.copy(chats = app.workflow.chats + (key to merged)))
        }
        // Bound trace fan-out even for a page full of consecutive assistant messages.
        if (ServerCapability.turnTraces in state().workflow.unsupported) return
        val messages = state().workflow.chats[key]?.messages ?: page.messages
        val missing = messages.asReversed().asSequence()
            .filterNot { it.isHiddenFollowUpInTimeline }
            .takeWhile { it.isFromMe }
            .filter { it.hasTrace == true }
            .mapNotNull { it.turnId }
            .distinct()
            .filter { "$key:$it" !in state().workflow.traces }
            .toList()
        for (turn in missing.take(INBOX_TRACES_PER_SESSION)) {
            val traceKey = "$key:$turn"
            if (ServerCapability.turnTraces in state().workflow.unsupported || traceKey in state().workflow.traces) continue
            val trace = fetch { it.trace(key, turn) }
            update { app ->
                if (app.data.sessionsByWorkspace[ws]?.any { it.id == sid } != true ||
                    app.workflow.chats[key]?.messages?.any { it.turnId == turn } != true || traceKey in app.workflow.traces) app
                else app.copy(workflow = app.workflow.copy(traces = app.workflow.traces + (traceKey to trace)))
            }
        }
        if (ServerCapability.turnTraces !in state().workflow.unsupported &&
            missing.drop(INBOX_TRACES_PER_SESSION).any { "$key:$it" !in state().workflow.traces }) {
            edit { it.copy(inboxLimited = true) }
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
