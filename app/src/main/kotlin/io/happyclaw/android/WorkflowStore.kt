package io.happyclaw.android

import io.happyclaw.domain.HappyClawFixtures
import io.happyclaw.domain.messageKind
import io.happyclaw.domain.MessageKind
import io.happyclaw.kit.*
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class ChatSessionState(
    val messages: List<ChatMessage> = emptyList(),
    val hasMore: Boolean = false,
    val loading: Boolean = false,
    // Runtime-only: cached messages and older pages cannot complete initial positioning.
    val latestPageLoaded: Boolean = false,
    // Once paginated, only the oldest page can tell us whether more history exists.
    val olderPageLoaded: Boolean = false,
    val sending: Boolean = false,
    val draft: String = "",
    val images: List<OutgoingImageAttachment> = emptyList(),
    val mode: FollowUpMode = FollowUpMode.queue,
    val partial: String = "",
    val steps: List<StreamingStep> = emptyList(),
    val streaming: Boolean = false,
    val phase: String = "",
    val runId: String? = null,
    val followUps: List<QueuedFollowUp> = emptyList(),
    val context: ContextUsage? = null,
    val model: SessionModelSelectionState? = null,
    val error: String? = null,
)

internal fun ChatSessionState.canUseQuickCommands() =
    messages.isEmpty() && !hasMore && !loading && !sending && !streaming && partial.isEmpty()

data class OriginalPreview(val sessionKey: String, val requestId: Long, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = this === other || (
        other is OriginalPreview &&
            sessionKey == other.sessionKey &&
            requestId == other.requestId &&
            bytes.contentEquals(other.bytes)
        )

    override fun hashCode(): Int {
        var result = sessionKey.hashCode()
        result = 31 * result + requestId.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

data class WorkflowState(
    val unsupported: Set<ServerCapability> = emptySet(),
    val runnerStates: Map<String, String> = emptyMap(),
    val chats: Map<String, ChatSessionState> = emptyMap(),
    val files: Map<String, List<WorkspaceFileEntry>> = emptyMap(),
    val filePaths: Map<String, String> = emptyMap(),
    val autocompleteFiles: Map<String, List<WorkspaceFileEntry>> = emptyMap(),
    val traces: Map<String, TurnTraceData> = emptyMap(),
    val traceErrors: Set<String> = emptySet(),
    val loadingTraces: Set<String> = emptySet(),
    val workItems: List<WorkItem> = emptyList(),
    val skills: List<SkillItem> = emptyList(),
    val busy: Set<String> = emptySet(),
    val error: String? = null,
    val selectionRevision: Long = 0,
    val originalRequest: Long = 0,
    val original: OriginalPreview? = null,
    // Runtime only. Both stores stamp reads before suspension, including inbox trace lookups.
    val deletionRevision: Long = 0,
    val deletedMessages: Map<String, Map<String, Long>> = emptyMap(),
) {
    internal fun deletedSince(key: String, id: String, revision: Long) =
        (deletedMessages[key]?.get(id) ?: 0L) > revision
}

internal fun Map<String, List<SessionInfo>>.sessionKeys() = flatMapTo(mutableSetOf()) { (ws, sessions) ->
    sessions.map { SessionAddress.runtimeJid(ws, it.id) }
}

// Selection can also change through workspace reconciliation, creation or a socket removal.
internal fun AppState.withSessionData(next: StateSnapshot): AppState {
    val result = copy(data = next)
    if (result.composerKey() == composerKey()) return result
    return result.copy(workflow = workflow.copy(
        selectionRevision = workflow.selectionRevision + 1,
        originalRequest = workflow.originalRequest + 1, original = null,
    ))
}

// A workspace header outside the selected workspace opens its first session.
internal fun AppState.fileSessionId(ws: String): String? =
    data.selectedSessionId?.takeIf { data.selectedWorkspaceJid == ws }
        ?: data.sessionsByWorkspace[ws]?.firstOrNull()?.id

internal fun AppState.activeKey(): String? = data.selectedWorkspaceJid?.let { ws -> data.selectedSessionId?.let { SessionAddress.runtimeJid(ws, it) } }
internal fun AppState.composerKey(): String? = activeKey() ?: data.selectedWorkspaceJid?.let { "$it#draft" }
internal fun AppState.activeChat() = workflow.chats[composerKey()] ?: ChatSessionState()

private const val INTERRUPT_PARTIAL = "interrupt_partial"

private fun ChatMessage.sameInterruptedReply(other: ChatMessage): Boolean {
    if ((sourceKind ?: other.sourceKind) != INTERRUPT_PARTIAL) return false
    if (!isFromMe || !other.isFromMe || chatJid != other.chatJid) return false
    return if (!turnId.isNullOrBlank() && !other.turnId.isNullOrBlank()) turnId == other.turnId else id == other.id
}

// RunFinished can drain the last deltas before either WS or REST delivers the stop-time prefix.
private fun ChatMessage.mergedContent(existing: ChatMessage): String = when {
    content.isEmpty() -> existing.content
    sameInterruptedReply(existing) && (content.isBlank() || existing.content.startsWith(content)) -> existing.content
    else -> content
}

/** Preserve rich message content, but take delivery state (including null) from the latest WS/REST row. */
internal fun mergeMessage(incoming: ChatMessage, existing: ChatMessage) = incoming.copy(
    content = incoming.mergedContent(existing), turnId = incoming.turnId ?: existing.turnId,
    steps = incoming.steps?.takeIf { it.isNotEmpty() } ?: existing.steps,
    attachments = incoming.attachments?.takeIf { it.isNotEmpty() } ?: existing.attachments,
    hasTrace = incoming.hasTrace ?: existing.hasTrace,
    sourceKind = incoming.sourceKind ?: existing.sourceKind,
    workflowRuns = incoming.workflowRuns ?: existing.workflowRuns,
    automationRunId = incoming.automationRunId ?: existing.automationRunId,
    automation = incoming.automation ?: existing.automation,
    sourceJid = incoming.sourceJid ?: existing.sourceJid,
    channelContext = incoming.channelContext ?: existing.channelContext,
    ingestSequence = incoming.ingestSequence ?: existing.ingestSequence,
    clientMessageId = incoming.clientMessageId ?: existing.clientMessageId,
)
internal fun favoriteModelKey(option: ModelOptionItem) = "${option.modelConfigId ?: "default"}::${option.model}"

private fun ChatMessage.sameUserSend(other: ChatMessage) = !isFromMe && !other.isFromMe &&
    chatJid == other.chatJid && sender == other.sender && !clientMessageId.isNullOrBlank() && clientMessageId == other.clientMessageId

internal fun sameReply(a: ChatMessage, b: ChatMessage) = a.isFromMe && b.isFromMe &&
    a.messageKind() == MessageKind.Assistant && b.messageKind() == MessageKind.Assistant &&
    ((!a.turnId.isNullOrEmpty() && a.turnId == b.turnId) || (a.content.isNotBlank() && a.content.trim() == b.content.trim()))

internal fun mergeMessageLists(
    fresh: List<ChatMessage>,
    existing: List<ChatMessage>,
    paginated: Boolean = false,
): List<ChatMessage> {
    if (fresh.isEmpty()) return existing
    val oldest = fresh.minOf { it.displayTimestamp }
    val newest = fresh.maxOf { it.displayTimestamp }
    val firstSequence = if (paginated) fresh.mapNotNull { it.ingestSequence }.minOrNull() else null
    val merged = fresh.map { msg ->
        val old = existing.find { it.id == msg.id || it.sameUserSend(msg) }
            ?: existing.find { msg.isFromMe && it.isFromMe && msg.messageKind() == MessageKind.Assistant && it.messageKind() == MessageKind.Assistant && !msg.turnId.isNullOrEmpty() && it.turnId == msg.turnId }
            ?: existing.find { msg.isFromMe && it.isFromMe && it.id.startsWith("reply-") && sameReply(it, msg) }
        if (old == null) msg else mergeMessage(msg, old)
    }.distinctBy { it.id }.toMutableList()
    // A page boundary can split rows with identical timestamps, including the scroll anchor.
    existing.forEach { old ->
        val sequence = old.ingestSequence
        val beforePage = if (firstSequence != null && sequence != null) sequence < firstSequence
            else old.displayTimestamp < oldest || (paginated && old.displayTimestamp == oldest)
        if (merged.none { it.id == old.id || it.sameUserSend(old) || (old.id.startsWith("reply-") && sameReply(it, old)) } &&
            (old.id.startsWith("reply-") || beforePage || old.displayTimestamp > newest)) merged += old
    }
    return merged.sortedWith(compareBy<ChatMessage> { it.displayTimestamp }.thenBy { it.id })
}

internal enum class TranscriptionCapability { Unknown, Available, Unsupported, TemporarilyUnavailable }

class WorkflowStore(
    private val service: () -> AppService?,
    private val scope: () -> CoroutineScope,
    private val state: () -> AppState,
    private val update: (((AppState) -> AppState) -> Unit),
    private val unauthorized: suspend () -> Unit,
    private val onMutation: () -> Unit = {},
    private val clockMs: () -> Long = System::currentTimeMillis,
    internal val pendingDictations: PendingDictationQueue? = null,
    private val text: (Int) -> String = { "" },
    private val onSessionRetired: (String) -> Unit = {},
    private val streamDeltaFlushIntervalMs: Long = if (BuildConfig.JITUO) 150L else 50L,
) {
    private var imageLoader: Pair<String, CachedMarkdownImageLoader>? = null
    internal fun markdownImageLoader(context: android.content.Context): MarkdownImageLoader {
        val namespace = markdownCacheNamespace()
        return imageLoader?.takeIf { it.first == namespace }?.second ?: CachedMarkdownImageLoader(
            context.applicationContext, namespace, ::markdownAsset).also { imageLoader = namespace to it }
    }
    fun markdownCacheNamespace() = service()?.markdownCacheNamespace() ?: "offline"
    suspend fun markdownAsset(asset: MarkdownAsset): ByteArray {
        if (asset is MarkdownAsset.Inline) return decodeMarkdownInlineImage(asset.uri)
        check(!state().isDemo) { "Offline" }
        return service()?.markdownAsset(asset) ?: error("Offline")
    }
    private val pendingDeltas = mutableMapOf<String, MutableList<StreamEventPayload>>()
    private var flushJob: Job? = null
    private var lastFlushAt: Long? = null
    private val reducers = mutableMapOf<String, StreamTurnReducer>()
    private class StoppedRun(
        val runId: String?,
        val messageId: String?,
        val timestamp: String?,
        val committedText: String,
        var dirty: Boolean = false,
    )
    private val stoppedRuns = mutableMapOf<String, StoppedRun>()
    private val synthetic = mutableMapOf<String, String>()
    private val unmatched = mutableMapOf<String, String>()
    private val started = mutableMapOf<String, MutableList<String>>()
    private val demoJobs = mutableMapOf<String, Job>()
    // Main-dispatcher confined and memory-only. Step actions must not consume a draft retry.
    private data class SendSlot(val key: String, val fromDraft: Boolean)
    private data class SendPayload(val rawText: String, val images: List<OutgoingImageAttachment>, val mode: FollowUpMode) {
        val text = rawText.trim()

        // The workspace composer may already have changed before the new session gets a send slot.
        fun confirmed(current: ChatSessionState, fromDraft: Boolean, keepMode: Boolean = false) = current.copy(
            draft = if (fromDraft && current.draft == rawText) "" else current.draft,
            images = if (fromDraft) current.images.filterNot { image -> images.any { it.id == image.id } } else current.images,
            mode = if (keepMode || current.mode != mode) current.mode else FollowUpMode.queue,
        )
    }
    private class PendingSend(val identity: Long, val payload: SendPayload) {
        val clientId = UUID.randomUUID().toString()
    }
    private val unconfirmed = mutableMapOf<SendSlot, PendingSend>()
    private val sendingJobs = mutableMapOf<String, Job>()
    // Picker and speech callbacks can outlive the workspace draft they captured.
    private val promotedDrafts = mutableMapOf<String, String>()
    // Main-dispatcher confined. Only server reconciliation sets the trailing refresh bit.
    private class SessionLoad(val job: Job, var pendingLatest: Boolean = false)
    private val sessionLoads = mutableMapOf<String, SessionLoad>()
    private val finishRefreshes = mutableMapOf<String, Job>()
    private val sessionCommands = mutableMapOf<String, MutableMap<String, Job>>()
    private val retiredSessions = mutableMapOf<String, Long>()

    internal fun reconcileSessions(
        sessions: Map<String, List<SessionInfo>>, revision: Long, atRequest: Map<String, List<SessionInfo>>,
    ): Map<String, List<SessionInfo>> {
        val current = state()
        val fresh = sessions.mapValues { (ws, list) ->
            val remaining = list.filterNot { (retiredSessions[SessionAddress.runtimeJid(ws, it.id)] ?: 0L) > revision }
            // A stale list cannot retire a replacement announced while the request was in flight.
            // Explicit access denial has no baseline and always clears the workspace.
            val before = atRequest[ws] ?: return@mapValues remaining
            val now = current.data.sessionsByWorkspace[ws].orEmpty()
            if (before === now) return@mapValues remaining
            val knownIds = before.mapTo(mutableSetOf()) { it.id }
            remaining.mapTo(knownIds) { it.id }
            val added = now.filterNot { it.id in knownIds }
            if (added.isEmpty()) remaining else SessionOrdering.sort(remaining + added)
        }
        val live = fresh.sessionKeys()
        retiredSessions.keys.removeAll(live)
        val known = current.data.sessionsByWorkspace.sessionKeys() + current.workflow.chats.keys +
            current.workflow.runnerStates.keys + current.workflow.autocompleteFiles.keys +
            current.workflow.files.keys + current.workflow.filePaths.keys + fileLoads.keys +
            pendingDeltas.keys + reducers.keys + sessionCommands.keys + sessionLoads.keys + finishRefreshes.keys
        for (key in known - live) if (SessionAddress.split(key).second != null) retireSession(key)
        return fresh
    }

    private fun retireSession(key: String) {
        val revision = state().workflow.deletionRevision + 1
        retiredSessions[key] = revision
        promotedDrafts.remove("${SessionAddress.split(key).first}#draft", key)
        discardPendingDeltas(key)
        stoppedRuns.remove(key)
        reducers.remove(key)
        started.remove(key)
        synthetic.remove(key)
        unmatched.remove(key)
        cancelSessionLoads(key)
        cancelSend(key)
        demoJobs.remove(key)?.cancel()
        val commands = sessionCommands.remove(key).orEmpty()
        commands.values.forEach { it.cancel() }
        fileLoads.remove(key)?.second?.cancel()
        fileRevisions.remove(key)
        rootRevisions.remove(key)
        onSessionRetired(key)
        work { current -> current.copy(
            chats = current.chats - key,
            files = current.files - key,
            filePaths = current.filePaths - key,
            runnerStates = current.runnerStates - key,
            autocompleteFiles = current.autocompleteFiles - key,
            traces = current.traces.filterKeys { !it.startsWith("$key:") },
            traceErrors = current.traceErrors.filterNotTo(mutableSetOf()) { it.startsWith("$key:") },
            loadingTraces = current.loadingTraces.filterNotTo(mutableSetOf()) { it.startsWith("$key:") },
            busy = current.busy - commands.keys - "files:$key",
            original = current.original?.takeUnless { it.sessionKey == key },
            deletionRevision = revision,
            deletedMessages = current.deletedMessages - key,
        ) }
    }

    // The audio worker checks the epoch immediately before starting the microphone.
    @Volatile var generation: Long = 0
        private set
    fun reset() {
        generation++
        statusLock = Mutex()
        statusCheckedAt = null
        transcriptionCapability = TranscriptionCapability.Unknown
        dictationUploadConfirmed = false
        fileLoads.values.toList().forEach { it.second.cancel() }
        fileLoads.clear()
        fileRevisions.clear()
        rootRevisions.clear()
        work { it.copy(original = null, originalRequest = it.originalRequest + 1, busy = emptySet()) }
        promotedDrafts.clear()
        retiredSessions.clear()
        val commands = sessionCommands.values.flatMap { it.values }
        sessionCommands.clear()
        commands.forEach { it.cancel() }
        demoJobs.values.toList().forEach { it.cancel() }
        unconfirmed.clear()
        sendingJobs.keys.toList().forEach(::cancelSend)
        (sessionLoads.keys + finishRefreshes.keys).forEach(::cancelSessionLoads)
        imageLoader = null; flushJob?.cancel(); flushJob = null; pendingDeltas.clear(); lastFlushAt = null
        reducers.clear(); stoppedRuns.clear(); started.clear(); synthetic.clear(); unmatched.clear(); demoJobs.clear()
    }
    private fun cancelSessionLoads(key: String) {
        finishRefreshes.remove(key)?.cancel()
        val load = sessionLoads.remove(key) ?: return
        load.job.cancel()
        if (chat(key).loading) edit(key) { it.copy(loading = false) }
    }
    private fun chat(key: String) = state().workflow.chats[key] ?: ChatSessionState()
    private fun edit(key: String, block: (ChatSessionState) -> ChatSessionState) {
        if (key in retiredSessions) return
        work { it.copy(chats = it.chats + (key to block(it.chats[key] ?: ChatSessionState()))) }
    }
    private fun work(block: (WorkflowState) -> WorkflowState) = update { it.copy(workflow = block(it.workflow)) }
    fun unsupported(error: HappyClawApiError.UnsupportedEndpoint) {
        work { it.copy(unsupported = it.unsupported + error.capability) }
    }
    private fun reducer(key: String) = reducers.getOrPut(key) { StreamTurnReducer() }
    private fun ChatSessionState.withStream(r: StreamTurnReducer, clearRunId: Boolean = false) = copy(
        partial = r.partialText, steps = r.steps, streaming = r.isStreaming, phase = r.phaseLabel,
        runId = if (clearRunId) null else runId,
    )
    private fun publish(key: String, clearRunId: Boolean = false) {
        val r = reducer(key)
        edit(key) { it.withStream(r, clearRunId) }
    }
    private fun command(
        id: String, session: String? = null, valid: () -> Boolean = { true }, block: suspend () -> Unit,
    ): Job? {
        if (id in state().workflow.busy || session in retiredSessions) return null
        val identity = state().identity
        val requestGeneration = generation
        fun current() = state().identity == identity && generation == requestGeneration
        return scope().launch(start = CoroutineStart.UNDISPATCHED) {
            ensureActive()
            if (session != null) sessionCommands.getOrPut(session) { mutableMapOf() }[id] = coroutineContext.job
            work { it.copy(busy = it.busy + id, error = null) }
            try {
                block()
                ensureActive()
                if (current() && valid()) onMutation()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                e.rethrowIfCancellation()
                ensureActive()
                if (current() && valid()) when (e) {
                    is HappyClawApiError.UnsupportedEndpoint -> unsupported(e)
                    is HappyClawApiError.Unauthorized -> unauthorized()
                    else -> work { it.copy(error = e.message ?: "") }
                }
            } finally {
                val owned = session == null || sessionCommands[session]?.remove(id, coroutineContext.job) == true
                if (session != null && sessionCommands[session]?.isEmpty() == true) sessionCommands.remove(session)
                if (owned && current()) work { it.copy(busy = it.busy - id) }
            }
        }
    }
    private suspend fun <T> guarded(block: suspend () -> T): T { val result = block(); currentCoroutineContext().ensureActive(); return result }
    private fun now(key: String): String {
        val last = chat(key).messages.maxOfOrNull { it.displayTimestamp }?.let { runCatching { Instant.parse(it) }.getOrNull() }
        return maxOf(Instant.now(), last?.plusMillis(1) ?: Instant.EPOCH).toString()
    }
    private fun insert(key: String, incoming: ChatMessage, priorReplyId: String? = null) {
        val message = incoming.copy(chatJid = key)
        edit(key) { current ->
            val list = current.messages.toMutableList()
            val isSynthetic = message.id.startsWith("reply-")
            var idx = list.indexOfFirst { it.id == message.id || it.id == priorReplyId || it.sameUserSend(message) }
            if (idx < 0 && message.isFromMe) {
                val candidate = if (isSynthetic) unmatched[key] else synthetic[key]
                idx = list.indexOfLast {
                    (it.id == candidate && sameReply(it, message)) ||
                        (isSynthetic && it.sourceKind == INTERRUPT_PARTIAL && message.sameInterruptedReply(it))
                }
            }
            if (idx < 0) {
                list += message
                if (message.isFromMe) {
                    if (isSynthetic) synthetic[key] = message.id else unmatched[key] = message.id
                }
            } else {
                val existing = list[idx]
                list[idx] = if (isSynthetic && !existing.id.startsWith("reply-")) mergeMessage(existing, message) else mergeMessage(message, existing)
                if (message.isFromMe) {
                    if (isSynthetic) unmatched.remove(key, existing.id) else synthetic.remove(key, existing.id)
                }
            }
            if (!message.isFromMe) { synthetic.remove(key); unmatched.remove(key) }
            current.copy(messages = list.sortedWith(compareBy<ChatMessage> { it.displayTimestamp }.thenBy { it.id }))
        }
    }
    private fun start(key: String, run: String?) {
        val recent = started.getOrPut(key) { mutableListOf() }
        if (!run.isNullOrEmpty() && run in recent) return
        val r = reducer(key)
        val stopped = stoppedRuns.remove(key)
        if (stopped != null) {
            pendingDeltas.remove(key)?.let { pending ->
                if (pendingDeltas.isEmpty()) {
                    flushJob?.cancel()
                    flushJob = null
                }
                val beforeText = r.partialText
                val beforeSteps = r.steps
                pending.forEach { r.apply(it) }
                if (r.partialText != beforeText || r.steps != beforeSteps) stopped.dirty = true
            }
            if (stopped.dirty && (r.partialText.isNotBlank() || r.steps.isNotEmpty())) {
                commitReply(
                    key,
                    r.partialText,
                    stopped.runId ?: chat(key).runId,
                    stopped = stopped,
                )
            } else {
                r.reset()
            }
        }
        if (!run.isNullOrEmpty()) {
            // A REST acknowledgement can start a replacement run before the socket event.
            if (chat(key).runId?.let { it != run } == true) {
                discardPendingDeltas(key)
                r.reset()
            }
            recent += run
            while (recent.size > 8) recent.removeAt(0)
        }
        if (!r.isStreaming) { r.reset(); r.start() }
        edit(key) { it.copy(runId = run ?: it.runId, error = null) }; publish(key)
    }
    private fun finishedSteps(steps: List<StreamingStep>, nowMs: Double = System.currentTimeMillis().toDouble()): List<StreamingStep> =
        steps.map { step ->
            if (step.status == StepStatus.running) {
                step.copy(
                    status = StepStatus.done,
                    endedAt = nowMs,
                    durationMs = if (step.kind == StepKind.thinking) {
                        step.durationMs ?: maxOf(0, (nowMs - step.at).toInt())
                    } else step.durationMs,
                )
            } else step
        }
    private fun commitReply(
        key: String,
        text: String,
        run: String?,
        clearRunId: Boolean = false,
        stopped: StoppedRun? = null,
    ) {
        val r = reducer(key); r.finish()
        if (text.isNotEmpty() || r.steps.isNotEmpty()) {
            insert(
                key,
                ChatMessage(
                    stopped?.messageId ?: "reply-${run ?: UUID.randomUUID()}",
                    key,
                    "assistant",
                    "HappyClaw",
                    text,
                    stopped?.timestamp ?: now(key),
                    true,
                    turnId = run,
                    sourceKind = if (stopped != null) INTERRUPT_PARTIAL else null,
                    steps = r.steps,
                ),
            )
        }
        r.reset(); publish(key, clearRunId = clearRunId)
    }
    private fun commitStoppedReply(key: String, run: String?) {
        val existing = stoppedRuns[key]
        if (existing != null && !existing.dirty) return
        val r = reducer(key)
        val text = r.partialText
        val steps = finishedSteps(r.steps)
        val hasContent = text.isNotEmpty() || steps.isNotEmpty()
        val messageId = existing?.messageId ?: if (hasContent) "reply-${run ?: UUID.randomUUID()}" else null
        val timestamp = existing?.timestamp ?: if (hasContent) now(key) else null
        if (hasContent && messageId != null && timestamp != null) {
            insert(key, ChatMessage(messageId, key, "assistant", "HappyClaw", text, timestamp, true,
                turnId = run, sourceKind = INTERRUPT_PARTIAL, steps = steps))
        }
        // Keep committed prefix and steps in the reducer until a terminal socket event reconciles the run.
        if (run != null || hasContent || r.isStreaming) {
            stoppedRuns[key] = StoppedRun(run, messageId, timestamp, text, dirty = false)
        }
        edit(key) { it.copy(partial = "", steps = emptyList(), streaming = false, phase = "") }
    }
    private fun discardPendingDeltas(key: String) {
        if (pendingDeltas.remove(key) != null && pendingDeltas.isEmpty()) {
            flushJob?.cancel()
            flushJob = null
        }
    }

    private fun flushDeltas() {
        if (pendingDeltas.isEmpty()) return
        flushJob?.cancel()
        flushJob = null
        // StateFlow may retry the update block. Consume each payload exactly once outside it.
        val streams = mutableMapOf<String, StreamTurnReducer>()
        pendingDeltas.forEach { (key, events) ->
            val stream = reducer(key)
            val stopped = stoppedRuns[key]
            if (stopped != null) {
                val beforeText = stream.partialText
                val beforeSteps = stream.steps
                events.forEach { stream.apply(it) }
                if (stream.partialText != beforeText || stream.steps != beforeSteps) stopped.dirty = true
            } else {
                events.forEach { stream.apply(it) }
                streams[key] = stream
            }
        }
        pendingDeltas.clear()
        if (streams.isEmpty()) return
        lastFlushAt = clockMs()
        work { current ->
            val chats = current.chats.toMutableMap()
            streams.forEach { (key, stream) ->
                chats[key] = (chats[key] ?: ChatSessionState()).withStream(stream)
            }
            current.copy(chats = chats)
        }
    }

    fun handle(event: HappyClawSocketEvent) {
        if (event is HappyClawSocketEvent.SessionUpdated && event.removed) {
            val key = SessionAddress.runtimeJid(event.workspaceJid, event.sessionId)
            val selected = state().activeKey() == key
            retireSession(key)
            // Discard the removed session's deltas before publishing the other live streams.
            flushDeltas()
            update { current ->
                val data = current.data
                val remaining = SessionOrdering.sort(data.sessionsByWorkspace[event.workspaceJid].orEmpty().filterNot { it.id == event.sessionId })
                current.withSessionData(data.copy(
                    sessionsByWorkspace = data.sessionsByWorkspace + (event.workspaceJid to remaining),
                    selectedSessionId = if (selected) remaining.firstOrNull()?.id else data.selectedSessionId,
                ))
            }
            onMutation()
            if (selected) loadSession()
            return
        }
        // Ignore late frames without discarding events that arrive before the first workspace list.
        val target = when (event) {
            is HappyClawSocketEvent.StreamEvent -> event.chatJid
            is HappyClawSocketEvent.RunStarted -> event.chatJid
            is HappyClawSocketEvent.RunFinished -> event.chatJid
            is HappyClawSocketEvent.StreamSnapshot -> event.chatJid
            is HappyClawSocketEvent.AgentReply -> event.chatJid
            is HappyClawSocketEvent.AgentError -> event.chatJid
            is HappyClawSocketEvent.NewMessage -> event.chatJid
            is HappyClawSocketEvent.MessageDeleted -> event.chatJid
            is HappyClawSocketEvent.MessageTrace -> event.chatJid
            is HappyClawSocketEvent.ContextUpdated -> event.chatJid
            is HappyClawSocketEvent.RunnerState -> event.chatJid
            is HappyClawSocketEvent.FollowUpUpdate -> event.chatJid
            else -> null
        }
        if (target in retiredSessions) return
        // The deployed server fences each stream frame with its exact runner attempt.
        if (event is HappyClawSocketEvent.StreamEvent && event.runId != null &&
            chat(event.chatJid).runId?.let { it != event.runId } == true) return
        if (event is HappyClawSocketEvent.StreamEvent &&
            (event.payload.eventType == "text_delta" || event.payload.eventType == "thinking_delta")) {
            pendingDeltas.getOrPut(event.chatJid) { mutableListOf() }.add(event.payload)
            // Show the first delta immediately. A delta racing the timer joins the same batch.
            val elapsed = lastFlushAt?.let { clockMs() - it }
            if (elapsed == null || elapsed < 0 || elapsed >= streamDeltaFlushIntervalMs) {
                flushDeltas()
            } else if (flushJob?.isActive != true) {
                flushJob = scope().launch(start = CoroutineStart.UNDISPATCHED) {
                    delay(streamDeltaFlushIntervalMs - elapsed)
                    if (flushJob !== coroutineContext.job) return@launch
                    flushJob = null
                    flushDeltas()
                }
            }
            return
        }
        // Terminal events and snapshots must see every buffered delta before reconciliation.
        flushDeltas()
        if (event is HappyClawSocketEvent.SessionUpdated && event.kind == "conversation") {
            retiredSessions.remove(SessionAddress.runtimeJid(event.workspaceJid, event.sessionId))
        }
        when (event) {
            is HappyClawSocketEvent.ContextUpdated -> edit(event.chatJid) { it.copy(context = event.usage) }
            is HappyClawSocketEvent.SessionUpdated -> update { current ->
                val sessions = current.data.sessionsByWorkspace[event.workspaceJid].orEmpty()
                val updated = if (sessions.any { it.id == event.sessionId }) sessions.map {
                    if (it.id == event.sessionId) it.copy(name = event.name, status = event.status) else it
                } else if (event.kind == "conversation") sessions + SessionInfo(event.sessionId, event.name, status = event.status)
                else sessions
                current.copy(data = current.data.copy(sessionsByWorkspace = current.data.sessionsByWorkspace +
                    (event.workspaceJid to SessionOrdering.sort(updated))))
            }
            is HappyClawSocketEvent.RunnerState -> work { it.copy(runnerStates = it.runnerStates + (event.chatJid to event.state)) }
            is HappyClawSocketEvent.WorkItemUpdated -> work { it.copy(workItems = listOf(event.item) + it.workItems.filterNot { w -> w.id == event.item.id }) }
            is HappyClawSocketEvent.CredentialLogin, is HappyClawSocketEvent.AutomationChanged, is HappyClawSocketEvent.AutomationRunUpdated -> Unit
            HappyClawSocketEvent.Connected -> { update { it.copy(wsConnected = true) }; loadSession() }
            is HappyClawSocketEvent.Disconnected -> update { it.copy(wsConnected = false) }
            is HappyClawSocketEvent.Resumed -> if (event.gap) state().activeKey()?.let { refreshHistory(it) }
            is HappyClawSocketEvent.StreamEvent -> {
                val stream = reducer(event.chatJid)
                val stopped = stoppedRuns[event.chatJid]
                if (stopped != null) {
                    val beforeText = stream.partialText
                    val beforeSteps = stream.steps
                    stream.apply(event.payload)
                    if (stream.partialText != beforeText || stream.steps != beforeSteps) stopped.dirty = true
                } else {
                    stream.apply(event.payload)
                    publish(event.chatJid)
                    lastFlushAt = clockMs()
                }
            }
            is HappyClawSocketEvent.RunStarted -> start(event.chatJid, event.runId)
            is HappyClawSocketEvent.StreamSnapshot -> {
                start(event.chatJid, event.runId)
                val stream = reducer(event.chatJid)
                val stopped = stoppedRuns[event.chatJid]
                if (stopped != null) {
                    val beforeText = stream.partialText
                    val beforeSteps = stream.steps
                    stream.applySnapshot(event.snapshot)
                    if (stream.partialText != beforeText || stream.steps != beforeSteps) stopped.dirty = true
                } else {
                    stream.applySnapshot(event.snapshot)
                    publish(event.chatJid)
                }
            }
            is HappyClawSocketEvent.ActiveRunSnapshot -> {
                event.runs.forEach { if (it.chatJid !in retiredSessions) start(it.chatJid, it.runId) }
                val active = event.runs.map { it.chatJid }.toSet() + event.queuedChatJids
                val known = state().data.sessionsByWorkspace.sessionKeys() + state().workflow.chats.keys + state().workflow.runnerStates.keys
                work { it.copy(runnerStates = known.associateWith { key -> if (key in active) "running" else "idle" }) }
                (reducers.keys + stoppedRuns.keys + state().workflow.chats.keys).filter { it !in active }.forEach { key ->
                    val stopped = stoppedRuns.remove(key)
                    val r = reducers[key]
                    val current = chat(key)
                    val hadStreamState = stopped != null || (r != null && (r.isStreaming || r.partialText.isNotEmpty() || r.steps.isNotEmpty())) ||
                        current.streaming || current.partial.isNotEmpty() || current.steps.isNotEmpty() || current.runId != null
                    if (hadStreamState) {
                        if (stopped != null && stopped.dirty && r != null && (r.partialText.isNotBlank() || r.steps.isNotEmpty())) {
                            commitReply(
                                key,
                                r.partialText,
                                stopped.runId ?: current.runId,
                                clearRunId = true,
                                stopped = stopped,
                            )
                        } else {
                            reducer(key).reset()
                            publish(key, clearRunId = true)
                        }
                        refreshHistory(key)
                    } else if (r != null) {
                        r.reset()
                    }
                }
            }
            is HappyClawSocketEvent.NewMessage -> {
                val m = event.message
                confirmEcho(event.chatJid, m)
                val terminal = m.isFromMe && m.sourceKind in listOf(null, "sdk_final", INTERRUPT_PARTIAL, "legacy")
                // A persisted interruption may belong to a completed run. Reconcile its row
                // without consuming the reducer or the stop acknowledgement of a newer run.
                if (m.isFromMe && (m.sourceKind == INTERRUPT_PARTIAL || m.sourceKind == null) &&
                    !m.turnId.isNullOrBlank() && m.turnId != chat(event.chatJid).runId) {
                    val row = m.copy(chatJid = event.chatJid)
                    val prior = chat(event.chatJid).messages.lastOrNull {
                        (it.id == row.id || it.id.startsWith("reply-")) && row.sameInterruptedReply(it)
                    }
                    if (prior != null) {
                        insert(event.chatJid, row, priorReplyId = prior.id)
                        return
                    }
                }
                val stream = reducer(event.chatJid)
                var outgoing = m
                if (terminal) {
                    val stopped = stoppedRuns.remove(event.chatJid)
                    stream.finish()
                    if (stopped != null && (stream.partialText.isNotEmpty() || stream.steps.isNotEmpty())) {
                        val mergedText = resolveStoppedTerminalText(m.content, stopped.committedText, stream.partialText)
                        val mergedSteps = if (m.steps.isNullOrEmpty()) stream.steps else m.steps
                        outgoing = m.copy(content = mergedText, steps = mergedSteps)
                        if (stopped.messageId != null && stopped.messageId != m.id) {
                            edit(event.chatJid) { it.copy(messages = it.messages.filterNot { existing -> existing.id == stopped.messageId }) }
                            if (synthetic[event.chatJid] == stopped.messageId) synthetic.remove(event.chatJid)
                        }
                    } else if (m.steps.isNullOrEmpty()) {
                        outgoing = m.copy(steps = stream.steps)
                    }
                }
                insert(event.chatJid, outgoing)
                if (!m.isFromMe && !m.isHiddenFollowUpInTimeline && m.deliveryStatus != "awaiting_companion") {
                    edit(event.chatJid) { it.copy(followUps = it.followUps.filterNot { q -> q.id == m.id }) }
                }
                if (terminal) { stream.reset(); publish(event.chatJid) }
            }
            is HappyClawSocketEvent.MessageDeleted -> work { current ->
                val key = event.chatJid
                val revision = current.deletionRevision + 1
                val deleted = current.deletedMessages[key].orEmpty() + (event.messageId to revision)
                val chat = current.chats[key]
                current.copy(
                    deletionRevision = revision,
                    deletedMessages = current.deletedMessages + (key to deleted),
                    chats = if (chat == null) current.chats else current.chats + (key to chat.copy(
                        messages = chat.messages.filterNot { it.id == event.messageId },
                        followUps = chat.followUps.filterNot { it.id == event.messageId },
                    )),
                )
            }
            is HappyClawSocketEvent.MessageTrace -> edit(event.chatJid) { it.copy(messages = it.messages.map { m -> if (m.id == event.messageId) m.copy(turnId = m.turnId ?: event.turnId, hasTrace = true) else m }) }
            is HappyClawSocketEvent.FollowUpUpdate -> {
                edit(event.chatJid) { it.copy(followUps = event.items, messages = it.messages.map { m ->
                    val item = event.items.find { q -> q.id == m.id }
                    val t = event.transition?.takeIf { t -> t.id == m.id }
                    m.copy(content = item?.content ?: m.content, attachments = item?.attachments ?: m.attachments,
                        deliveryStatus = t?.deliveryStatus ?: item?.deliveryStatus ?: m.deliveryStatus,
                        deliveryMode = item?.deliveryMode ?: m.deliveryMode,
                        deliveryUpdatedAt = t?.deliveryUpdatedAt ?: item?.deliveryUpdatedAt ?: m.deliveryUpdatedAt,
                        deliveryRunId = t?.deliveryRunId ?: m.deliveryRunId)
                }) }
                if (event.transition?.deliveryStatus == "released" && chat(event.chatJid).messages.none { it.id == event.transition?.id }) refreshHistory(event.chatJid)
            }
            is HappyClawSocketEvent.AgentReply -> {
                if (event.runId == null || chat(event.chatJid).runId == null || event.runId == chat(event.chatJid).runId) {
                    val stopped = stoppedRuns.remove(event.chatJid)
                    val r = reducer(event.chatJid)
                    if (stopped != null) {
                        val text = resolveStoppedTerminalText(event.text, stopped.committedText, r.partialText)
                        if (stopped.dirty || (text.isNotEmpty() && text != stopped.committedText)) {
                            commitReply(
                                event.chatJid,
                                text,
                                event.runId ?: stopped.runId,
                                stopped = stopped,
                            )
                        } else {
                            r.reset()
                            publish(event.chatJid)
                        }
                    } else {
                        val text = event.text.ifEmpty { r.partialText }
                        commitReply(event.chatJid, text, event.runId)
                    }
                }
            }
            is HappyClawSocketEvent.RunFinished -> {
                if (event.runId != null && chat(event.chatJid).runId != null && event.runId != chat(event.chatJid).runId) return
                val stopped = stoppedRuns.remove(event.chatJid)
                val r = reducer(event.chatJid)
                val shouldCommit = if (stopped != null) {
                    stopped.dirty && (r.partialText.isNotBlank() || r.steps.isNotEmpty())
                } else {
                    r.partialText.isNotBlank()
                }
                if (shouldCommit) {
                    commitReply(
                        event.chatJid,
                        r.partialText,
                        event.runId ?: stopped?.runId,
                        clearRunId = true,
                        stopped = stopped,
                    )
                } else {
                    r.reset()
                    publish(event.chatJid, clearRunId = true)
                }
                refreshHistory(event.chatJid, afterRun = true)
            }
            is HappyClawSocketEvent.AgentError -> {
                val stopped = stoppedRuns.remove(event.chatJid)
                val r = reducer(event.chatJid)
                if (stopped == null || stopped.dirty) {
                    commitReply(
                        event.chatJid,
                        r.partialText,
                        chat(event.chatJid).runId ?: stopped?.runId,
                        stopped = stopped,
                    )
                } else {
                    r.reset()
                    publish(event.chatJid)
                }
                edit(event.chatJid) { it.copy(error = event.message, runId = null) }
            }
        }
    }

    private fun resolveStoppedTerminalText(terminalText: String, committedText: String, accumulatedText: String): String =
        if (
            accumulatedText.isNotEmpty() &&
            (terminalText.isBlank() ||
                terminalText == committedText ||
                (accumulatedText.startsWith(terminalText) && accumulatedText.length > terminalText.length))
        ) {
            accumulatedText
        } else {
            terminalText.ifEmpty { accumulatedText }
        }

    private fun canRefreshHistory(key: String, beforeBootstrap: Boolean): Boolean {
        val current = state()
        if (current.isDemo || current.offline) return false
        val (ws, sid) = SessionAddress.split(key)
        if (sid == null) return false
        // An empty list after a workspace was removed is different from an early socket event.
        return current.data.sessionsByWorkspace[ws]?.any { it.id == sid }
            ?: (beforeBootstrap && current.data.workspaces.isEmpty())
    }

    private fun refreshHistory(key: String, afterRun: Boolean = false) {
        val beforeBootstrap = state().data.sessionsByWorkspace.isEmpty()
        val api = service() ?: return
        fun requestLatest() {
            val load = sessionLoads[key]
            if (load != null) load.pendingLatest = true else loadSession(key)
        }
        if (!canRefreshHistory(key, beforeBootstrap)) return
        if (afterRun) {
            // The server may persist the reply shortly after RunFinished. Keep one delayed check.
            val identity = state().identity
            val requestGeneration = generation
            finishRefreshes.remove(key)?.cancel()
            finishRefreshes[key] = scope().launch {
                delay(700)
                finishRefreshes.remove(key)
                if (generation == requestGeneration && state().identity == identity && service() === api &&
                    canRefreshHistory(key, beforeBootstrap)) requestLatest()
            }
        }
        requestLatest()
    }

    fun loadSession(key: String? = state().activeKey(), older: Boolean = false): Job? {
        if (key == null || key in retiredSessions) return null
        if (state().isDemo && chat(key).model == null) edit(key) { it.copy(model = HappyClawFixtures.demoModelSelectionState) }
        if (state().isDemo || state().offline || chat(key).loading || (older && !chat(key).hasMore)) return null
        val api = service() ?: return null
        val (ws, sid) = SessionAddress.split(key); sid ?: return null
        val identity = state().identity
        val requestGeneration = generation
        val beforeBootstrap = state().data.sessionsByWorkspace.isEmpty()
        return scope().launch(start = CoroutineStart.UNDISPATCHED) {
            ensureActive()
            val load = SessionLoad(coroutineContext.job)
            sessionLoads[key] = load
            suspend fun loadPage(older: Boolean, historyOnly: Boolean) {
                val before = if (older) chat(key).messages.firstOrNull()?.timestamp else null
                val beforeSequence = if (older) chat(key).messages.mapNotNull { it.ingestSequence }.minOrNull() else null
                val revision = state().workflow.deletionRevision
                val hydration = if (older) null else guarded { api.hydrate(ws, sid) }
                val page = hydration?.let { HappyClawApiClient.MessagesPage(it.messages, it.hasMore) } ?: guarded { api.messages(ws, sid, before, beforeSequence) }
                val current = state().workflow
                val fresh = page.messages.filterNot { current.deletedSince(key, it.id, revision) }
                fresh.forEach { confirmEcho(key, it) }
                edit(key) { c ->
                    val rows = fresh.map { it.copy(chatJid = key) }
                    if (older) {
                        val new = rows.filter { m -> c.messages.none { it.id == m.id } }
                        c.copy(messages = (new + c.messages).sortedBy { it.displayTimestamp },
                            hasMore = page.hasMore && (new.isNotEmpty() || fresh.size < page.messages.size), olderPageLoaded = true)
                    } else {
                        c.copy(messages = mergeMessageLists(rows, c.messages, paginated = c.olderPageLoaded), latestPageLoaded = true,
                            hasMore = if (c.olderPageLoaded) c.hasMore else page.hasMore || c.hasMore)
                    }
                }
                if (!older) {
                    // Older servers may lack one metadata endpoint; retain the healthy parts.
                    suspend fun part(block: suspend () -> Unit) {
                        try { block() }
                        catch (e: CancellationException) { throw e }
                        catch (e: HappyClawApiError.Unauthorized) { throw e }
                        catch (e: HappyClawApiError.UnsupportedEndpoint) { currentCoroutineContext().ensureActive(); unsupported(e) }
                        catch (e: Exception) { e.rethrowIfCancellation(); currentCoroutineContext().ensureActive(); edit(key) { it.copy(error = e.message) } }
                    }
                    fun applyQueue(items: List<QueuedFollowUp>) {
                        val workflow = state().workflow
                        val visible = items.filterNot { workflow.deletedSince(key, it.id, revision) }
                        handle(HappyClawSocketEvent.FollowUpUpdate(key, visible, null))
                    }
                    if (hydration != null) {
                        applyQueue(hydration.followUps)
                        edit(key) { it.copy(context = hydration.contextUsage, model = hydration.modelSelection) }
                    } else if (!historyOnly) {
                        part { applyQueue(guarded { api.followUps(key) }) }
                        part { val context = guarded { api.context(ws, sid) }; edit(key) { it.copy(context = context) } }
                        part { val model = guarded { api.model(ws, sid) }; edit(key) { it.copy(model = model) } }
                    }
                    // A trailing refresh must not wait a second time for unrelated metadata.
                    if (historyOnly) return
                    part {
                        // Session root files power @ autocomplete independently of the file browser's active subdirectory;
                        // a slow metadata read must not overwrite a newer navigation or upload.
                        val root = rootRevisions[key]
                        val files = guarded { api.files(ws, sid, "") }
                        work { current ->
                            when {
                                root !== rootRevisions[key] -> current
                                !current.filePaths[key].isNullOrEmpty() -> current.copy(autocompleteFiles = current.autocompleteFiles + (key to files))
                                "files:$key" in current.busy || "upload:$key" in current.busy -> current
                                else -> current.withFiles(key, "", files)
                            }
                        }
                    }
                    part { val skills = guarded { api.skills() }; work { it.copy(skills = skills) } }
                }
            }
            try {
                edit(key) { it.copy(loading = true, error = null) }
                var trailing = false
                while (true) {
                    try {
                        loadPage(older = older && !trailing, historyOnly = trailing)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        e.rethrowIfCancellation()
                        ensureActive()
                        if (e is HappyClawApiError.Unauthorized) {
                            unauthorized()
                            break
                        }
                        if (!load.pendingLatest) edit(key) { it.copy(error = e.message) }
                    }
                    if (!load.pendingLatest) break
                    // Coalesce through the next dispatch, then allow new gaps during that request.
                    yield()
                    if (generation != requestGeneration || state().identity != identity || service() !== api ||
                        !canRefreshHistory(key, beforeBootstrap)) break
                    load.pendingLatest = false
                    trailing = true
                }
            } finally {
                if (sessionLoads[key] === load) {
                    sessionLoads.remove(key)
                    if (state().identity == identity && generation == requestGeneration) edit(key) { it.copy(loading = false) }
                }
            }
        }
    }
    private fun editComposer(key: String, change: (ChatSessionState) -> ChatSessionState) {
        val before = chat(key)
        val after = change(before)
        // Even editing and reverting is a new intent. Ignore no-op callbacks and the image limit.
        if (before.draft != after.draft || before.images != after.images || before.mode != after.mode) {
            val draft = unconfirmed.remove(SendSlot(key, fromDraft = true))
            val action = if (before.mode != after.mode) unconfirmed.remove(SendSlot(key, fromDraft = false)) else null
            val clearWarning = (draft != null || action != null) && before.error == text(R.string.send_unconfirmed)
            edit(key) { it.copy(draft = after.draft, images = after.images, mode = after.mode,
                error = if (clearWarning) null else it.error) }
        }
    }
    internal fun currentDraft(target: String?): String? = target?.let { state().workflow.chats[it]?.draft }

    private fun currentComposer(target: String?, expectedGeneration: Long): String? =
        target?.takeIf { generation == expectedGeneration && it == state().composerKey() }

    // Bind once when rendering. Even a delayed IME event must use the editor that produced it.
    internal inner class Composer(private val targetKey: String?, private val expectedGeneration: Long) {
        private val selection = state().workflow.selectionRevision
        private fun current() = currentComposer(targetKey, expectedGeneration)?.takeIf { state().workflow.selectionRevision == selection }

        fun draft(text: String) {
            val key = current() ?: return
            editComposer(key) { it.copy(draft = text) }
        }

        fun complete(source: String, replacement: String): Boolean {
            val key = current() ?: return false
            if (chat(key).draft != source) return false
            editComposer(key) { it.copy(draft = replacement) }
            return true
        }

        fun removeImage(id: String) {
            val key = current() ?: return
            editComposer(key) { it.copy(images = it.images.filterNot { image -> image.id == id }) }
        }

        fun mode(mode: FollowUpMode) {
            val key = current() ?: return
            editComposer(key) { it.copy(mode = mode) }
        }

        fun send(override: String? = null): Job? = current()?.let { sendTo(it, override) }
        fun stop(): Job? = current()?.let { this@WorkflowStore.stop() }
    }

    internal fun composer(targetKey: String? = state().composerKey()) = Composer(targetKey, generation)

    private fun resolveComposerTarget(target: String): String {
        val promoted = promotedDrafts[target] ?: return target
        val current = state()
        // A workspace can become empty again before the user starts another send.
        return if (target in current.workflow.chats || current.composerKey() == target) target else promoted
    }

    internal fun dictationTarget(target: String, startedAtGeneration: Long, visibleTarget: String?): String? {
        if (generation != startedAtGeneration) return null
        val key = resolveComposerTarget(target)
        // Compose may still display the draft for one frame after the store selects its session.
        if (visibleTarget != target && visibleTarget != key) return null
        return currentComposer(key, startedAtGeneration)
    }

    internal fun fillQuickCommand(target: String?, expectedGeneration: Long, prompt: String) {
        val key = currentComposer(target, expectedGeneration) ?: return
        if (prompt.isBlank()) return
        editComposer(key) { chat ->
            if (!chat.canUseQuickCommands() || chat.draft.substringAfterLast('\n') == prompt) chat
            else chat.copy(draft = if (chat.draft.isBlank()) prompt else "${chat.draft}\n$prompt")
        }
    }

    // Recognition may return after switching accounts or conversations. Never submit a transcript.
    internal fun appendDictation(
        target: String, startedAtGeneration: Long, transcript: String, visibleTarget: String? = state().composerKey(),
    ): Boolean {
        val words = transcript.trim()
        if (words.isEmpty()) return false
        val key = dictationTarget(target, startedAtGeneration, visibleTarget) ?: return false
        return appendTranscript(key, words)
    }

    private fun appendTranscript(key: String, words: String): Boolean {
        if (key in retiredSessions || words.isBlank()) return false
        editComposer(key) { it.copy(draft = if (it.draft.isBlank()) words else "${it.draft} $words") }
        return true
    }

    internal suspend fun savePendingDictation(file: java.io.File, target: String, expectedGeneration: Long): Boolean {
        if (generation != expectedGeneration || isDemo || isAudioTranscribeUnsupported) return false
        return pendingDictations?.enqueue(file, resolveComposerTarget(target)) == true
    }

    // A queued recording may belong to a live composer that is no longer on screen.
    // Never use cached chats alone as evidence that a session still exists.
    internal fun pendingDictationOrigins(): Set<String> {
        val data = state().data
        return data.sessionsByWorkspace.sessionKeys() + promotedDrafts.keys +
            data.workspaces.filter { data.sessionsByWorkspace[it.jid].isNullOrEmpty() }.map { "${it.jid}#draft" }
    }

    internal fun appendPendingDictation(origin: String, expectedGeneration: Long, transcript: String): Boolean {
        if (generation != expectedGeneration) return false
        val key = resolveComposerTarget(origin)
        val data = state().data
        val (ws, sid) = SessionAddress.split(key)
        if (sid != null) {
            if (data.sessionsByWorkspace[ws]?.any { it.id == sid } != true) return false
        } else {
            val workspace = key.removeSuffix("#draft")
            if (data.workspaces.none { it.jid == workspace } || !data.sessionsByWorkspace[workspace].isNullOrEmpty()) return false
        }
        return appendTranscript(key, transcript.trim())
    }

    internal val isDemo: Boolean
        get() = state().isDemo

    internal val isOffline: Boolean
        get() = state().offline || (!state().isDemo && service() == null)

    internal val dictationServer: String
        get() = state().serverURL.toHttpUrlOrNull()?.newBuilder()?.username("")?.password("")
            ?.query(null)?.fragment(null)?.build()?.toString()?.trimEnd('/').orEmpty()
    internal var dictationUploadConfirmed = false
    internal var transcriptionCapability = TranscriptionCapability.Unknown
        private set
    private var statusLock = Mutex()
    private var statusCheckedAt: Long? = null
    private var statusRevision = 0L
    private val freshStatus: Boolean
        get() = statusCheckedAt?.let { clockMs() - it in 0L until 60_000L } == true
    internal val isAudioTranscribeUnsupported: Boolean
        get() = ServerCapability.audioTranscribe in state().workflow.unsupported ||
            (freshStatus && transcriptionCapability == TranscriptionCapability.Unsupported)

    private fun rememberCapability(value: TranscriptionCapability) {
        statusRevision++
        transcriptionCapability = value
        statusCheckedAt = if (value == TranscriptionCapability.TemporarilyUnavailable) null else clockMs()
    }

    // Serialize composer warm-up and a quick tap. An absent GET leaves POST eligible.
    internal suspend fun checkTranscriptionCapability(): TranscriptionCapability {
        val api = service() ?: return TranscriptionCapability.Unknown
        if (isDemo || isOffline) return TranscriptionCapability.Unknown
        val epoch = generation
        val identity = state().identity
        fun checkAccount() {
            if (epoch != generation || identity != state().identity || service() !== api) {
                throw CancellationException("Dictation account changed")
            }
        }
        val revision = statusRevision
        return statusLock.withLock {
            checkAccount()
            if (isAudioTranscribeUnsupported) return@withLock TranscriptionCapability.Unsupported
            // Share a result published while waiting, even when it isn't cached for the next tap.
            if (revision != statusRevision || freshStatus) return@withLock transcriptionCapability
            val result = try {
                withTimeoutOrNull(5_000L) {
                    when (api.audioTranscribeStatus()?.configured) {
                        true -> TranscriptionCapability.Available
                        false -> TranscriptionCapability.Unsupported
                        null -> TranscriptionCapability.Unknown
                    }
                } ?: TranscriptionCapability.TemporarilyUnavailable
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                currentCoroutineContext().ensureActive()
                checkAccount()
                if (e is HappyClawApiError.Unauthorized) {
                    unauthorized()
                    throw CancellationException("Dictation login expired")
                }
                if (e is HappyClawApiError.UnsupportedEndpoint && e.capability == ServerCapability.audioTranscribe) {
                    unsupported(e)
                    TranscriptionCapability.Unsupported
                } else TranscriptionCapability.TemporarilyUnavailable
            }
            currentCoroutineContext().ensureActive()
            checkAccount()
            if (revision == statusRevision) rememberCapability(result)
            transcriptionCapability
        }
    }

    internal suspend fun transcribeDictationAudio(
        audioBytes: ByteArray,
        fileName: String = "dictation.wav",
        mimeType: String = "audio/wav",
        language: String? = null,
        expectedGeneration: Long = generation,
    ): AudioTranscribeResponse {
        if (generation != expectedGeneration) throw CancellationException("Dictation session changed")
        val requestGeneration = expectedGeneration
        val requestIdentity = state().identity
        val api = service() ?: throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.audioTranscribe)
        fun isCurrentRequest(): Boolean =
            generation == requestGeneration && state().identity == requestIdentity && service() === api
        val deferred = scope().async(start = CoroutineStart.UNDISPATCHED) {
            api.transcribeAudio(audioBytes, fileName, mimeType, language)
        }
        return try {
            val response = deferred.await()
            currentCoroutineContext().ensureActive()
            if (!isCurrentRequest()) throw CancellationException("Dictation session changed")
            rememberCapability(TranscriptionCapability.Available)
            response
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (e: HappyClawApiError.UnsupportedEndpoint) {
            currentCoroutineContext().ensureActive()
            if (isCurrentRequest()) {
                rememberCapability(TranscriptionCapability.Unsupported)
                unsupported(e)
                throw e
            }
            throw CancellationException("Dictation session changed")
        } catch (e: HappyClawApiError.Unauthorized) {
            currentCoroutineContext().ensureActive()
            if (isCurrentRequest()) {
                unauthorized()
                throw e
            }
            throw CancellationException("Dictation session changed")
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            currentCoroutineContext().ensureActive()
            if (!isCurrentRequest()) throw CancellationException("Dictation session changed")
            rememberCapability(TranscriptionCapability.TemporarilyUnavailable)
            throw e
        }
    }
    private val imageImports = Mutex()

    private fun remainingImageBytes(key: String): Int {
        val images = chat(resolveComposerTarget(key)).images
        if (images.size >= AttachmentLimits.IMAGE_COUNT) return 0
        return AttachmentLimits.DRAFT_BYTES - images.sumOf { it.data.length }
    }

    fun addImage(image: OutgoingImageAttachment, key: String? = state().composerKey()): Boolean {
        if (key == null || image.data.isEmpty()) return false
        val targetKey = resolveComposerTarget(key)
        if (image.data.length > remainingImageBytes(targetKey)) return false
        editComposer(targetKey) { it.copy(images = it.images + image) }
        return true
    }

    /** Serialize picker results and recheck the live draft after each suspension, including at commit. */
    internal suspend fun <T> importImages(
        key: String,
        expectedGeneration: Long,
        items: List<T>,
        load: suspend (T, Int) -> OutgoingImageAttachment?,
    ): Int? = imageImports.withLock {
        var warning: Int? = null
        for (item in items.take(AttachmentLimits.IMAGE_COUNT)) {
            currentCoroutineContext().ensureActive()
            if (generation != expectedGeneration) return@withLock null
            val remaining = remainingImageBytes(key)
            if (remaining < 4) return@withLock R.string.image_budget_full
            try {
                val image = load(item, remaining)
                currentCoroutineContext().ensureActive()
                if (generation != expectedGeneration) return@withLock null
                if (image == null || image.data.isEmpty()) warning = R.string.image_failed
                else if (!addImage(image, key) || remainingImageBytes(key) < 4) return@withLock R.string.image_budget_full
            } catch (e: CancellationException) {
                throw e
            } catch (_: ImageBudgetExceeded) {
                return@withLock R.string.image_budget_full
            } catch (_: ImageDimensionsExceeded) {
                warning = R.string.image_dimensions_exceeded
            } catch (_: InputTooLarge) {
                warning = R.string.image_too_large
            } catch (_: OutOfMemoryError) {
                return@withLock R.string.image_memory_low
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                warning = R.string.image_failed
            }
        }
        warning
    }

    private fun cancelSend(key: String) {
        unconfirmed.remove(SendSlot(key, fromDraft = true))
        unconfirmed.remove(SendSlot(key, fromDraft = false))
        val job = sendingJobs.remove(key) ?: return
        job.cancel()
        edit(key) { it.copy(sending = false) }
    }

    private fun confirmEcho(key: String, message: ChatMessage) {
        val id = message.clientMessageId?.takeIf { it.isNotBlank() } ?: return
        if (message.isFromMe || message.id.isBlank() || message.sender != state().currentUser?.id) return
        if (message.chatJid != key && message.chatJid != SessionAddress.split(key).first) return
        val (slot, send) = unconfirmed.entries.firstOrNull { (slot, send) ->
            slot.key == key && send.identity == state().identity && send.clientId == id
        } ?: return
        confirmSend(slot, send)
    }

    private fun confirmSend(slot: SendSlot, send: PendingSend) {
        // A late acknowledgment cannot consume an edited draft or a new send.
        if (!unconfirmed.remove(slot, send)) return
        val otherPending = unconfirmed.containsKey(slot.copy(fromDraft = !slot.fromDraft))
        edit(slot.key) { current ->
            send.payload.confirmed(current, slot.fromDraft, keepMode = otherPending)
                .copy(error = if (otherPending) current.error else null)
        }
    }

    private fun sendFailed(slot: SendSlot, send: PendingSend, rejected: Boolean, detail: String? = null) {
        // An echo can confirm the send while the HTTP request is still waiting.
        if (unconfirmed[slot] !== send) return
        if (rejected) unconfirmed.remove(slot)
        val message = if (rejected) detail ?: text(R.string.request_failed) else text(R.string.send_unconfirmed)
        edit(slot.key) { it.copy(error = message) }
    }

    // Timeouts, rate limits, 5xx (including a failure after storage) and unreadable replies
    // cannot rule out acceptance. Keep the ID until a user retry, an edit or confirmation.
    private fun definitelyRejected(error: Exception) = when (error) {
        is HappyClawApiError.ServerError -> error.status in 400..499 && error.status !in setOf(408, 429)
        is HappyClawApiError.Unauthorized, is HappyClawApiError.UnsupportedEndpoint,
        is HappyClawApiError.InvalidBaseUrl, is HappyClawApiError.MissingSessionToken -> true
        else -> false
    }

    private suspend fun createForSend(ws: String, draftKey: String, submittedDraft: String?): SessionInfo? {
        val job = currentCoroutineContext().job
        promotedDrafts.remove(draftKey)
        sendingJobs[draftKey] = job
        edit(draftKey) { it.copy(sending = true, error = null) }
        try {
            val session = createSessionNow(ws, "", draftKey, submittedDraft)
            onMutation()
            return session
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            e.rethrowIfCancellation()
            currentCoroutineContext().ensureActive()
            if (e is HappyClawApiError.Unauthorized) unauthorized() else {
                if (e is HappyClawApiError.UnsupportedEndpoint) unsupported(e)
                edit(draftKey) { it.copy(error = e.message ?: text(R.string.request_failed)) }
            }
            return null
        } finally {
            if (sendingJobs.remove(draftKey, job) && chat(draftKey).sending) edit(draftKey) { it.copy(sending = false) }
        }
    }

    // Main-thread snapshot for the intercom timer. A rendered Compose frame can lag a
    // session switch, a manual send or a stop by one frame.
    internal val voiceState get() = state()
    internal var sendRevision = 0L
        private set

    internal fun sendVoice(target: String, words: String, accepted: (MessageCreateResponse) -> Unit): Job? {
        if (isOffline || isDemo || target != state().composerKey() || target in retiredSessions) return null
        return sendTo(target, words, accepted)
    }

    private fun sendTo(targetKey: String, override: String?, accepted: ((MessageCreateResponse) -> Unit)? = null): Job? {
        val current = state()
        val ws = current.data.selectedWorkspaceJid ?: return null
        val draftKey = "$ws#draft"
        // A socket announcement can populate the list without changing the visible workspace draft.
        val sid = current.data.selectedSessionId
        val composer = chat(targetKey)
        val demo = current.isDemo
        if (composer.sending && (!demo || sid == null)) return null
        val fromDraft = override == null
        val payload = SendPayload(override ?: composer.draft, if (fromDraft) composer.images else emptyList(), composer.mode)
        if (payload.text.isEmpty() && payload.images.isEmpty()) return null
        val api = if (demo) null else (service() ?: return null)
        sendRevision++
        val identity = current.identity
        val requestGeneration = generation
        return scope().launch(start = CoroutineStart.UNDISPATCHED) {
            ensureActive()
            val targetSid = sid ?: createForSend(ws, draftKey, composer.draft.takeIf { fromDraft })?.id ?: return@launch
            val key = SessionAddress.runtimeJid(ws, targetSid)
            if (api == null) {
                edit(key) { payload.confirmed(it, fromDraft).copy(sending = true, error = null) }
                try {
                    if (composer.streaming) {
                        val id = "demo-q-${UUID.randomUUID()}"
                        edit(key) { it.copy(followUps = it.followUps + QueuedFollowUp(id, key, "demo", text(R.string.demo_self), payload.text, now(key), "queued", payload.mode.rawValue, attachments = payload.images.map { a -> a.asMessageAttachment() })) }
                    } else simulate(key, payload.text, payload.images)
                } finally {
                    if (state().identity == identity && generation == requestGeneration) edit(key) { it.copy(sending = false) }
                }
                return@launch
            }
            val slot = SendSlot(key, fromDraft)
            val send = unconfirmed[slot]?.takeIf { it.identity == identity && it.payload == payload }
                ?: PendingSend(identity, payload).also { unconfirmed[slot] = it }
            sendingJobs[key] = coroutineContext.job
            // Keep the last start even after RunFinished clears the active run ID.
            val runAtSend = started[key]?.lastOrNull()
            edit(key) { it.copy(sending = true, error = null) }
            try {
                val response = guarded { api.send(ws, targetSid, payload.text, payload.images, payload.mode, send.clientId) }
                if (state().identity != identity || generation != requestGeneration) return@launch
                when {
                    response.success == false -> sendFailed(slot, send, rejected = true)
                    response.success == true || response.cleared == true || response.deduplicated == true || !response.messageId.isNullOrBlank() -> {
                        confirmSend(slot, send)
                        applySendResponse(key, send, response, runAtSend)
                        accepted?.invoke(response)
                    }
                    else -> sendFailed(slot, send, rejected = false)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                e.rethrowIfCancellation()
                ensureActive()
                if (state().identity != identity || generation != requestGeneration) return@launch
                if (e is HappyClawApiError.Unauthorized) {
                    unconfirmed.remove(slot, send)
                    unauthorized()
                } else sendFailed(slot, send, definitelyRejected(e), e.message)
            } finally {
                if (sendingJobs.remove(key, coroutineContext.job) && state().identity == identity && generation == requestGeneration) {
                    edit(key) { it.copy(sending = false) }
                }
            }
        }
    }

    private fun applySendResponse(key: String, send: PendingSend, response: MessageCreateResponse, runAtSend: String?) {
        if (response.cleared == true) {
            if (started[key]?.lastOrNull() != runAtSend) return
            discardPendingDeltas(key)
            stoppedRuns.remove(key)
            val stream = reducer(key).also { it.reset() }
            edit(key) {
                it.withStream(stream, clearRunId = true).copy(
                    messages = emptyList(), followUps = emptyList(), hasMore = false, olderPageLoaded = false,
                )
            }
            return
        }
        // Never invent a server ID. A later WS echo or history row would create a second bubble.
        val id = response.messageId?.takeIf { it.isNotBlank() } ?: return refreshHistory(key)
        val queued = response.disposition in setOf("queued", "steered")
        val msg = ChatMessage(id, key, state().currentUser?.id ?: "me", state().currentUser?.displayName ?: text(R.string.demo_self),
            send.payload.text, response.timestamp ?: now(key), clientMessageId = send.clientId,
            attachments = send.payload.images.map { it.asMessageAttachment() }, deliveryStatus = if (queued) "queued" else null,
            deliveryMode = when (response.disposition) { "queued" -> "queue"; "steered" -> "steer"; else -> null })
        // The WS delivery may already have advanced past the stored response.
        if (chat(key).messages.none { it.id == id || it.sameUserSend(msg) }) insert(key, msg)
        if (response.deduplicated == true) {
            refreshHistory(key)
        } else if (response.disposition == "started") {
            if (started[key]?.lastOrNull() == runAtSend) start(key, response.runId)
        } else if (queued && chat(key).messages.any { it.id == id && it.deliveryStatus in setOf("queued", "promoting") } && chat(key).followUps.none { it.id == id }) {
            edit(key) { it.copy(followUps = it.followUps + QueuedFollowUp(id, key, msg.sender, msg.senderName, msg.content, msg.timestamp, "queued", msg.deliveryMode, attachments = msg.attachments)) }
        }
    }
    private suspend fun simulate(key: String, prompt: String, images: List<OutgoingImageAttachment>) {
        insert(key, ChatMessage("demo-u-${UUID.randomUUID()}", key, "demo", text(R.string.demo_self), prompt, now(key), attachments = images.map { it.asMessageAttachment() }))
        val r = reducer(key); r.reset(); r.start(); r.apply(StreamEventPayload("thinking_delta", text = text(R.string.demo_thinking))); publish(key)
        val job = currentCoroutineContext()[Job]!!; demoJobs[key] = job
        delay(380); r.apply(StreamEventPayload("tool_use_start", toolUseId = "demo-tool-1", toolName = "workspace_memory_search")); publish(key)
        delay(420); r.apply(StreamEventPayload("tool_use_end", toolUseId = "demo-tool-1"))
        val chunks = listOf(java.lang.String.format(text(R.string.demo_reply_request), prompt), text(R.string.demo_reply_intro), text(R.string.demo_reply_tabs), text(R.string.demo_reply_appearance), text(R.string.demo_reply_inspector))
        chunks.forEach { r.apply(StreamEventPayload("text_delta", text = it)); publish(key); delay(220) }
        commitReply(key, r.partialText, "demo-${UUID.randomUUID()}"); demoJobs.remove(key)
    }
    fun stop(): Job? {
        val key = state().activeKey() ?: return null
        val run = chat(key).runId
        val requestGeneration = generation
        sendRevision++
        return command("stop:$key", key) {
            if (state().isDemo) {
                demoJobs.remove(key)?.cancel()
                edit(key) { it.copy(sending = false) }
                flushDeltas()
                commitReply(key, reducer(key).partialText, run)
                return@command
            }
            val (ws, sid) = SessionAddress.split(key)
            guarded { service()!!.stop(ws, sid!!) }
            if (generation != requestGeneration || chat(key).runId != run) return@command
            // The HTTP stop can win the race with RunFinished and the delta timer.
            flushDeltas()
            commitStoppedReply(key, run)
        }
    }
    fun followUp(id: String, action: FollowUpQueueAction, content: String? = null): Job? {
        val key = state().activeKey() ?: return null
        return command("follow:$id", key) {
            if (state().isDemo) {
                val items = chat(key).followUps.toMutableList(); val i = items.indexOfFirst { it.id == id }; if (i < 0) return@command
                when (action) {
                    FollowUpQueueAction.edit -> { require(!content.isNullOrBlank()); items[i] = items[i].copy(content = content.trim()) }
                    FollowUpQueueAction.moveUp -> if (i > 0) java.util.Collections.swap(items, i, i - 1)
                    FollowUpQueueAction.moveDown -> if (i < items.lastIndex) java.util.Collections.swap(items, i, i + 1)
                    else -> { val item = items.removeAt(i); if (action != FollowUpQueueAction.cancel) insert(key, ChatMessage(item.id, key, item.sender, item.senderName, item.content, now(key), deliveryStatus = "released", attachments = item.attachments)) }
                }
                handle(HappyClawSocketEvent.FollowUpUpdate(key, items, null))
            } else {
                val api = service()!!
                var response: FollowUpActionResponse? = null
                var failure: Exception? = null
                try {
                    response = guarded { api.followUp(key, id, action, if (action in listOf(FollowUpQueueAction.steer, FollowUpQueueAction.interruptAndRun)) chat(key).runId else null, content) }
                } catch (e: CancellationException) { throw e }
                catch (e: HappyClawApiError.Unauthorized) { throw e }
                catch (e: Exception) { e.rethrowIfCancellation(); failure = e }
                try {
                    currentCoroutineContext().ensureActive()
                    val revision = state().workflow.deletionRevision
                    val items = guarded { api.followUps(key) }.filterNot { state().workflow.deletedSince(key, it.id, revision) }
                    handle(HappyClawSocketEvent.FollowUpUpdate(key, items, null))
                } catch (e: CancellationException) { throw e }
                catch (e: HappyClawApiError.Unauthorized) { throw e }
                catch (e: Exception) { e.rethrowIfCancellation(); if (failure == null) failure = e }
                failure?.let { throw it }
                check(response?.ok == true) { response?.message ?: response?.error.orEmpty() }
            }
        }
    }
    fun trace(message: ChatMessage, force: Boolean = false): Job? {
        if (ServerCapability.turnTraces in state().workflow.unsupported) return null
        val turn = message.turnId ?: return null; val key = "${message.chatJid}:$turn"
        if (!force && key in state().workflow.traces || key in state().workflow.loadingTraces) return null
        return command("trace:$key", message.chatJid) {
            val owner = currentCoroutineContext().job
            val revision = state().workflow.deletionRevision
            work { it.copy(loadingTraces = it.loadingTraces + key, traceErrors = it.traceErrors - key) }
            try {
                val result = if (state().isDemo) TurnTraceData(turn, steps = message.steps) else guarded { service()!!.trace(message.chatJid, turn) }
                work { if (it.deletedSince(message.chatJid, message.id, revision)) it else it.copy(traces = it.traces + (key to result)) }
            } catch (e: CancellationException) { throw e }
            catch (e: HappyClawApiError.UnsupportedEndpoint) { currentCoroutineContext().ensureActive(); unsupported(e) }
            catch (e: Exception) { e.rethrowIfCancellation(); currentCoroutineContext().ensureActive(); work { it.copy(traceErrors = it.traceErrors + key) }; throw e }
            finally {
                if (sessionCommands[message.chatJid]?.get("trace:$key") === owner) {
                    work { it.copy(loadingTraces = it.loadingTraces - key) }
                }
            }
        }
    }
    fun toggleFavorite(option: ModelOptionItem) {
        val key = favoriteModelKey(option)
        update { current ->
            val favorites = current.data.favoriteModelKeys
            current.copy(data = current.data.copy(favoriteModelKeys = if (key in favorites) favorites - key else listOf(key) + favorites))
        }
        onMutation()
    }

    fun setModel(config: String?, model: String?, effort: String?): Job? { val key = state().activeKey() ?: return null
        return command("model:$key", key) {
            val (ws, sid) = SessionAddress.split(key)
            val result = if (state().isDemo) (chat(key).model ?: HappyClawFixtures.demoModelSelectionState).copy(selectedModelConfigId = config, selectedModel = model, selectedEffort = effort)
            else guarded { service()!!.setModel(ws, sid!!, config, model, effort) }
            edit(key) { it.copy(model = result) }
        }
    }

    private val fileRevisions = mutableMapOf<String, Any>()
    // A metadata request can start during an upload. Invalidate it when the new root is published,
    // independently of navigation so fresh root completions still work inside a subdirectory.
    private val rootRevisions = mutableMapOf<String, Any>()
    private val fileLoads = mutableMapOf<String, Pair<Directory, Job>>()

    private fun WorkflowState.withFiles(key: String, path: String, entries: List<WorkspaceFileEntry>) = copy(
        files = files + (key to entries), filePaths = filePaths + (key to path),
        autocompleteFiles = if (path.isEmpty()) autocompleteFiles + (key to entries) else autocompleteFiles,
    )

    // The browser can target a different workspace from chat. Track the actual sheet destination
    // and invalidate work on selection changes, including a quick switch away and back.
    private inner class Directory(val ws: String, val sid: String) {
        val key = SessionAddress.runtimeJid(ws, sid)
        val path = state().workflow.filePaths[key].orEmpty()
        private val selection = state().workflow.selectionRevision
        private val started = generation
        private val previous = fileRevisions.getOrPut(key) { Any() }
        private val revision = Any()

        private fun selected() = key !in retiredSessions && generation == started && state().workflow.selectionRevision == selection &&
            state().fileSessionId(ws) == sid && state().workflow.filePaths[key].orEmpty() == path

        fun unchanged() = selected() && fileRevisions[key] === previous

        fun begin(): Boolean {
            if (!unchanged()) return false
            fileRevisions[key] = revision
            return true
        }

        fun current() = selected() && fileRevisions[key] === revision

        fun publish(destination: String, entries: List<WorkspaceFileEntry>) {
            if (!current()) return
            if (destination.isEmpty()) rootRevisions[key] = Any()
            work { it.withFiles(key, destination, entries) }
        }
    }

    fun files(
        ws: String,
        sid: String,
        path: String = "",
        expectedPath: String? = null,
        expectedGeneration: Long = generation,
        expectedSelection: Long = state().workflow.selectionRevision,
    ): Job? {
        if (expectedGeneration != generation || expectedSelection != state().workflow.selectionRevision) return null
        val source = Directory(ws, sid)
        if ((expectedPath != null && source.path != expectedPath) || !source.unchanged()) return null
        val key = source.key
        val busyId = "files:$key"
        val active = fileLoads[key]?.takeIf { it.second.isActive }
        if (active != null) {
            if (active.first.current()) return null
            active.second.cancel()
        } else if (busyId in state().workflow.busy) {
            return null
        }
        val identity = state().identity
        val requestGeneration = generation
        fun current() = state().identity == identity && generation == requestGeneration
        return scope().launch(start = CoroutineStart.UNDISPATCHED) {
            ensureActive()
            val job = coroutineContext.job
            fileLoads[key] = source to job
            work { it.copy(busy = it.busy + busyId, error = null) }
            try {
                if (!source.begin()) return@launch
                val entries = if (state().isDemo) HappyClawFixtures.files.filter { path.isEmpty() || it.path.startsWith(path) }
                    else guarded { service()!!.files(ws, sid, path) }
                source.publish(path, entries)
                ensureActive()
                if (current() && source.current()) onMutation()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                ensureActive()
                if (current() && source.current()) when (e) {
                    is HappyClawApiError.UnsupportedEndpoint -> unsupported(e)
                    is HappyClawApiError.Unauthorized -> unauthorized()
                    else -> work { it.copy(error = e.message ?: "") }
                }
            } finally {
                if (fileLoads[key]?.second === job) {
                    fileLoads.remove(key)
                    if (current()) work { it.copy(busy = it.busy - busyId) }
                }
            }
        }
    }

    internal fun uploadTarget(
        ws: String, sid: String, path: String? = null,
        expectedGeneration: Long = generation, selection: Long = state().workflow.selectionRevision,
    ): UploadTarget? {
        if (expectedGeneration != generation || selection != state().workflow.selectionRevision) return null
        return UploadTarget(ws, sid).takeIf { (path == null || path == it.path) && it.current() }
    }

    // Keep this exact destination from the picker launch through the asynchronous document read.
    internal inner class UploadTarget(ws: String, sid: String) {
        private val directory = Directory(ws, sid)
        val path = directory.path

        fun current() = directory.unchanged() &&
            "files:${directory.key}" !in state().workflow.busy && "upload:${directory.key}" !in state().workflow.busy

        suspend fun readAndUpload(read: suspend () -> PickedFile): Job? {
            if (!current()) return null
            return upload(guarded(read))
        }

        fun upload(file: PickedFile): Job? = if (current()) upload(directory, file) else null
    }

    fun upload(ws: String, sid: String, name: String, bytes: ByteArray, mime: String, targetPath: String? = null): Job? {
        return uploadTarget(ws, sid, targetPath)?.upload(PickedFile(name, bytes, mime))
    }

    private fun upload(target: Directory, file: PickedFile): Job? {
        val (name, bytes, mime) = file
        val key = target.key
        val path = target.path
        return command("upload:$key", key, target::current) {
            if (!target.begin()) return@command
            require(bytes.size <= AttachmentLimits.FILE_BYTES) { text(R.string.file_too_large) }
            val entries = if (state().isDemo) {
                val file = WorkspaceFileEntry(name, listOf(path, name).filter { it.isNotEmpty() }.joinToString("/"), "file", bytes.size)
                state().workflow.files[key].orEmpty() + file
            } else {
                val api = service()!!
                try {
                    guarded { api.upload(target.ws, name, bytes, mime, path, target.sid) }
                } catch (_: OutOfMemoryError) {
                    error(text(R.string.file_memory_low))
                }
                if (!target.current()) return@command
                guarded { api.files(target.ws, target.sid, path) }
            }
            target.publish(path, entries)
        }
    }

    fun original(
        message: ChatMessage,
        index: Int,
        expectedGeneration: Long = generation,
        expectedSelection: Long = state().workflow.selectionRevision,
    ): Job? {
        val image = message.attachments?.getOrNull(index) ?: return null
        val key = message.chatJid
        if (expectedGeneration != generation || expectedSelection != state().workflow.selectionRevision || state().activeKey() != key) return null
        val request = state().workflow.originalRequest + 1
        work { it.copy(originalRequest = request, original = null) }
        fun current() = expectedGeneration == generation && state().workflow.selectionRevision == expectedSelection &&
            state().activeKey() == key && state().workflow.originalRequest == request
        return command("original:$request", key, ::current) {
            val bytes = if (image.hasOriginal == true && !state().isDemo) guarded { service()!!.original(key, message.id, index) }
                else image.decodedData
            if (bytes != null && current()) work { it.copy(original = OriginalPreview(key, request, bytes)) }
        }
    }

    fun dismissOriginal(request: Long = state().workflow.originalRequest) {
        work { if (it.originalRequest == request) it.copy(originalRequest = request + 1, original = null) else it }
    }
    fun pin(ws: WorkspaceGroup) = command("pin:${ws.jid}") {
        val at = if (state().isDemo) if (ws.isPinned) null else Instant.now().toString() else guarded { service()!!.pinWorkspace(ws.jid, !ws.isPinned) }
        update { it.copy(data = it.data.copy(workspaces = it.data.workspaces.map { w -> if (w.jid == ws.jid) w.copy(pinnedAt = at) else w }.sortedWith(compareByDescending<WorkspaceGroup> { w -> w.isMyHome == true }.thenByDescending { w -> w.isPinned }.thenByDescending { w -> w.pinnedAt.orEmpty() }.thenByDescending { w -> w.lastMessageTime.orEmpty() }))) }
    }
    fun pin(ws: String, session: SessionInfo) = command("pin:$ws:${session.id}", SessionAddress.runtimeJid(ws, session.id)) {
        val at = if (state().isDemo) if (session.isPinned) null else Instant.now().toString() else guarded { service()!!.pinSession(ws, session.id, !session.isPinned) }
        update { it.copy(data = it.data.copy(sessionsByWorkspace = it.data.sessionsByWorkspace + (ws to SessionOrdering.sort(it.data.sessionsByWorkspace[ws].orEmpty().map { s -> if (s.id == session.id) s.copy(pinnedAt = at) else s })))) }
    }
    fun renameSession(ws: String, session: SessionInfo, name: String): Job? {
        val trimmed = name.trim().take(40)
        if (trimmed.isEmpty() || !session.canRename) return null
        return command("rename:$ws:${session.id}", SessionAddress.runtimeJid(ws, session.id)) {
            if (!state().isDemo) guarded { service()!!.renameSession(ws, session.id, trimmed) }
            update { current -> current.copy(data = current.data.copy(sessionsByWorkspace = current.data.sessionsByWorkspace +
                (ws to current.data.sessionsByWorkspace[ws].orEmpty().map { if (it.id == session.id) it.copy(name = trimmed) else it }))) }
        }
    }
    private suspend fun createSessionNow(
        ws: String, name: String, draftKey: String? = null, submittedDraft: String? = null,
    ): SessionInfo {
        val revision = state().workflow.deletionRevision
        val session = if (state().isDemo) SessionInfo(UUID.randomUUID().toString(), name.trim(), createdAt = Instant.now().toString()) else guarded { service()!!.createSession(ws, name) }
        check(session.id.isNotBlank()) { text(R.string.request_failed) }
        val key = SessionAddress.runtimeJid(ws, session.id)
        if (draftKey != null) {
            // A send in the socket-announced session can be replaced before join resumes.
            while (true) {
                val active = sendingJobs[key] ?: break
                active.join()
                currentCoroutineContext().ensureActive()
            }
        }
        if ((retiredSessions[key] ?: 0L) > revision) throw CancellationException("Session retired during creation")
        retiredSessions.remove(key)
        if (draftKey != null) promotedDrafts[draftKey] = key
        update { current ->
            val data = current.data
            val select = draftKey == null || current.composerKey() == draftKey
            val sessions = (data.sessionsByWorkspace[ws].orEmpty() + session).distinctBy { it.id }
            // Publish the selection and the live composer together. Only the request uses the click-time payload.
            val workflow = current.workflow
            val chats = workflow.chats
            val moved = if (draftKey == null) workflow else {
                val source = chats.getValue(draftKey)
                val target = chats[key] ?: ChatSessionState()
                // The user can already be editing this session if its socket event arrived first.
                val draft = when {
                    target.draft.isEmpty() -> source.draft
                    source.draft.isEmpty() || source.draft == submittedDraft -> target.draft
                    else -> "${source.draft}\n${target.draft}"
                }
                val composer = target.copy(
                    sending = true,
                    draft = draft,
                    images = (source.images + target.images).distinctBy { it.id },
                    mode = if (target.mode == FollowUpMode.queue) source.mode else target.mode,
                )
                workflow.copy(chats = chats - draftKey + (key to composer))
            }
            current.copy(workflow = moved).withSessionData(data.copy(
                sessionsByWorkspace = data.sessionsByWorkspace + (ws to SessionOrdering.sort(sessions)),
                selectedWorkspaceJid = if (select) ws else data.selectedWorkspaceJid,
                selectedSessionId = if (select) session.id else data.selectedSessionId,
            ))
        }
        if (state().activeKey() == key) loadSession(key)
        return session
    }
    fun createSession(ws: String, name: String) = command("create:$ws") { createSessionNow(ws, name) }
    fun toggle(item: AutomationItem) = command("automation:${item.id}") {
        val updated = if (state().isDemo) item.copy(status = if (item.isActive) "paused" else "active")
            else guarded { service()!!.toggleAutomation(item.id, !item.isActive) } ?: item
        update { it.copy(data = it.data.copy(automations = it.data.automations.map { a -> if (a.id == item.id) updated else a })) }
    }
    fun run(item: AutomationItem) = command("automation:${item.id}") {
        if (!state().isDemo) {
            val api = service()!!
            guarded { api.runAutomation(item.id) }
            val automations = guarded { api.automations() }
            update { it.copy(data = it.data.copy(automations = automations)) }
            val items = guarded { api.workItems() }
            work { it.copy(workItems = items) }
        } else work { it.copy(workItems = it.workItems + WorkItem(UUID.randomUUID().toString(), item.name, "running", summary = item.prompt)) }
    }
    fun save(item: AutomationItem, create: Boolean) = command("automation:save") {
        require(item.name.isNotBlank()); require(item.schedule != null)
        val result = if (state().isDemo) item.copy(id = if (create) UUID.randomUUID().toString() else item.id) else guarded { service()!!.saveAutomation(item, create) }
        update { it.copy(data = it.data.copy(automations = it.data.automations.filterNot { a -> a.id == result.id } + result)) }
    }
    fun delete(item: AutomationItem) = command("automation:${item.id}") {
        if (!state().isDemo) guarded { service()!!.deleteAutomation(item.id) }
        update { it.copy(data = it.data.copy(automations = it.data.automations.filterNot { a -> a.id == item.id })) }
    }
    fun seedDemo() {
        state().data.sessionsByWorkspace.forEach { (ws, sessions) -> sessions.forEach { session ->
            val key = SessionAddress.runtimeJid(ws, session.id)
            val messages = when (session.id) {
                "main" -> HappyClawFixtures.initialMessages
                "sess-auto" -> HappyClawFixtures.initialMessages.drop(2)
                else -> listOf(ChatMessage("demo-${session.id}", key, "happyclaw-agent", "HappyClaw",
                    session.lastMessagePreview.orEmpty(), session.lastActiveAt ?: session.createdAt, isFromMe = true))
            }.map { it.copy(chatJid = key) }
            edit(key) { it.copy(messages = messages, context = ContextUsage(48200, 200000, 24.1), model = HappyClawFixtures.demoModelSelectionState) }
        } }
        val roots = state().workflow.chats.keys.associateWith { HappyClawFixtures.files }
        work { it.copy(files = roots, filePaths = roots.keys.associateWith { "" }, autocompleteFiles = roots,
            skills = HappyClawFixtures.skills, workItems = HappyClawFixtures.workItems) }
    }
}
