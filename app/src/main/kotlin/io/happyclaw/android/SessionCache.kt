package io.happyclaw.android

import io.happyclaw.domain.*
import io.happyclaw.kit.*

/** Never retain message bodies, tool steps or attachments through a sidebar row. */
data class SessionSummary(
    val messageId: String? = null,
    val timestamp: String? = null,
    val preview: String = "",
    val role: PreviewRole = PreviewRole.Assistant,
    val streaming: Boolean = false,
) {
    internal fun appliesTo(session: SessionInfo) = timestamp != null && session.acceptsActivity(timestamp)
}

private val emptySession = SessionInfo("", "")

internal fun ChatSessionState.summary(): SessionSummary {
    val latest = emptySession.latestActivityMessage(messages) ?: return SessionSummary(streaming = streaming)
    val role = when {
        conversationRows(messages).any { it.automation && it.contains(latest.id) } -> PreviewRole.Automation
        latest.messageKind() == MessageKind.Human -> PreviewRole.Human
        latest.messageKind() == MessageKind.Assistant -> PreviewRole.Assistant
        else -> PreviewRole.Other
    }
    return SessionSummary(latest.id, latest.displayTimestamp, latest.content.take(512), role, streaming)
}

internal fun SessionInfo.project(summary: SessionSummary?, runner: String?): SessionInfo {
    val latest = summary?.takeIf { it.appliesTo(this) }
    return copy(lastActiveAt = latest?.timestamp ?: lastActiveAt, lastMessagePreview = latest?.preview ?: lastMessagePreview,
        status = runner ?: if (summary?.streaming == true) "running" else status)
}

internal fun SessionInfo.rowRole(summary: SessionSummary?) =
    summary?.takeIf { it.appliesTo(this) }?.role ?: previewRole(emptyList())

// Estimate retained UTF-16 storage without allocating encoded copies of large payloads.
private fun String?.bytes() = 2L * orEmpty().length
private fun List<StreamingStep>?.stepBytes() = orEmpty().sumOf { step ->
    192L + step.text.bytes() + step.title.bytes() + step.summary.bytes() + step.resultPreview.bytes() +
        step.questions.orEmpty().sumOf { it.question.bytes() + it.options.sumOf { s -> s.bytes() } + it.descriptions.sumOf { s -> s.bytes() } }
}
private fun List<MessageAttachment>?.attachmentBytes() = orEmpty().sumOf { 96L + it.data.bytes() }
internal fun ChatSessionState.estimateBytes() = 256L + messages.sumOf {
    256L + it.content.bytes() + it.attachments.attachmentBytes() + it.steps.stepBytes() +
        it.workflowRuns.orEmpty().sumOf { run -> run.summary.bytes() }
} + followUps.sumOf { 128L + it.content.bytes() + it.attachments.attachmentBytes() } +
    partial.bytes() + steps.stepBytes() + images.sumOf { it.data.bytes() } + draft.bytes()

private fun TurnTraceData.estimateBytes() = 128L + thinking.bytes() + steps.stepBytes() + trace.orEmpty().sumOf {
    160L + it.text.bytes() + it.title.bytes() + it.summary.bytes() + it.detail.bytes() + it.resultPreview.bytes()
}

internal data class SessionBudget(val sessions: Int = 16, val traces: Int = 48, val bytes: Long = 16L * 1024 * 1024)

private val ChatSessionState.pinnedInMemory get() = sending || streaming || runId != null || draft.isNotEmpty() || images.isNotEmpty()

internal fun AppState.protectSession(key: String): Boolean {
    if (key == composerKey() || workflow.chats[key]?.pinnedInMemory == true) return true
    workflow.runnerStates[key]?.let { return it == "running" }
    val (ws, sid) = SessionAddress.split(key)
    return data.sessionsByWorkspace[ws]?.firstOrNull { it.id == sid }?.isRunning == true
}

/** Shared by WS/REST, trace reads and the platform inbox. A delta only replaces its chat. */
internal fun AppState.cacheSession(
    key: String,
    chat: ChatSessionState,
    traces: Map<String, TurnTraceData> = emptyMap(),
): AppState {
    val old = workflow.chats[key]
    val messagesChanged = old?.messages !== chat.messages
    val previous = workflow.sessionSummaries[key]
    val summary = when {
        messagesChanged && (chat.messages.isNotEmpty() || !old?.messages.isNullOrEmpty()) -> chat.summary()
        (previous?.streaming == true) != chat.streaming -> (previous ?: SessionSummary()).copy(streaming = chat.streaming)
        else -> previous
    }
    val next = workflow.copy(
        chats = if (old === chat) workflow.chats else workflow.chats + (key to chat),
        sessionSummaries = if (summary == null || summary == previous) workflow.sessionSummaries
            else workflow.sessionSummaries + (key to summary),
        traces = if (traces.isEmpty()) workflow.traces else workflow.traces + traces,
        evictedQuestions = if (messagesChanged && chat.messages.isNotEmpty()) workflow.evictedQuestions - key else workflow.evictedQuestions,
    )
    val updated = copy(workflow = next)
    if (!messagesChanged && traces.isEmpty() && old.followUps === chat.followUps &&
        old.pinnedInMemory == chat.pinnedInMemory && old.loading == chat.loading) return updated
    return updated.limitSessions(touched = key)
}

private fun traceSessionKey(traceKey: String, turnId: String): String {
    val suffix = ":$turnId"
    return if (turnId.isNotEmpty() && traceKey.endsWith(suffix)) traceKey.removeSuffix(suffix)
    else traceKey.substringBeforeLast(':')
}

/** LRU is by session, so a trace access also keeps its timeline hot. Protected entries are
 * outside the inactive budget. Loading pages are checked again when their loading flag clears. */
internal fun AppState.limitSessions(
    touched: String? = null,
    budget: SessionBudget = SessionBudget(),
    trim: Boolean = false,
    removed: String? = null,
): AppState {
    val w = workflow
    val traceGroups = w.traces.entries.groupBy { traceSessionKey(it.key, it.value.turnId) }
    val order = (w.sessionOrder + w.chats.keys + traceGroups.keys).toMutableSet()
    if (touched != null && touched in order) { order.remove(touched); order.add(touched) }
    order.retainAll(w.chats.keys + traceGroups.keys)
    val evicted = mutableSetOf<String>()
    if (removed != null) evicted += removed
    var bytes = 0L
    var chats = 0
    var traces = 0
    for (key in order.reversed()) {
        if (key == removed) continue
        val chat = w.chats[key]
        if (isDemo || protectSession(key) || (!trim && chat?.loading == true)) continue
        val records = traceGroups[key].orEmpty()
        val cost = (chat?.retainedBytes ?: 0L) + records.sumOf { it.value.estimateBytes() }
        if (trim || chats >= budget.sessions || traces + records.size > budget.traces || bytes + cost > budget.bytes) {
            evicted += key
        } else {
            bytes += cost
            chats++
            traces += records.size
        }
    }
    order.removeAll(evicted)
    if (evicted.isEmpty() && !trim) return copy(workflow = w.copy(sessionOrder = order.toList()))
    val questions = w.evictedQuestions.toMutableMap()
    for (key in evicted) {
        val messages = w.chats[key]?.messages ?: continue
        pendingQuestion(messages, w.traces, key)?.let { questions[key] = it.copy(text = it.text.take(512)) }
    }
    if (removed != null) questions.remove(removed)
    return copy(workflow = w.copy(
        sessionOrder = order.toList(), chats = w.chats - evicted,
        traces = w.traces - evicted.flatMap { traceGroups[it].orEmpty().map { entry -> entry.key } }.toSet(),
        autocompleteFiles = w.autocompleteFiles - evicted,
        traceErrors = w.traceErrors.filterNot { id -> evicted.any { id.startsWith("$it:") } }.toSet(),
        sessionSummaries = if (removed == null) w.sessionSummaries else w.sessionSummaries - removed,
        runnerStates = if (removed == null) w.runnerStates else w.runnerStates - removed,
        evictedQuestions = questions,
        cacheEpoch = if (trim || removed != null) w.cacheEpoch + 1 else w.cacheEpoch,
    ))
}
