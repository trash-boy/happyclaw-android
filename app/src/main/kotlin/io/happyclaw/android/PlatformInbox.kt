package io.happyclaw.android

import io.happyclaw.domain.BriefingInboxItem
import io.happyclaw.domain.CarCommuteBriefingBuilder
import io.happyclaw.kit.*

/** The question may come from a different message than the sidebar preview. */
data class PendingQuestion(val messageId: String, val text: String)

internal enum class InboxKind { question, approval, failure, running }
internal enum class InboxTarget { session, workItem, automation }
internal data class PlatformInboxItem(val id: String, val kind: InboxKind, val title: String?, val subtitle: String, val target: InboxTarget, val key: String)

internal fun AppState.briefingItems() = CarCommuteBriefingBuilder.build(
    automations = data.automations,
    runs = platform.runs,
    messages = workflow.chats.values.asSequence().flatMap { it.messages }.asIterable(),
    inbox = inboxItems().mapNotNull { item ->
        val kind = when (item.kind) {
            InboxKind.question -> BriefingInboxItem.Kind.Question
            InboxKind.approval -> BriefingInboxItem.Kind.Approval
            InboxKind.failure -> BriefingInboxItem.Kind.Failure
            InboxKind.running -> return@mapNotNull null
        }
        BriefingInboxItem(kind, item.title, item.subtitle, item.key.takeIf { item.target == InboxTarget.workItem })
    },
    workItems = workflow.workItems,
)

/** Apple PendingInbox ordering, deduplication, settled questions and unread failures. */
internal fun AppState.inboxItems(): List<PlatformInboxItem> {
    val result = mutableListOf<PlatformInboxItem>()
    val questions = mutableSetOf<String>()
    fun sessionName(key: String): String {
        val (ws, sid) = SessionAddress.split(key)
        return listOfNotNull(data.workspaces.firstOrNull { it.jid == ws }?.name ?: ws, data.sessionsByWorkspace[ws]?.firstOrNull { it.id == sid }?.name).joinToString(" · ")
    }
    for ((key, chat) in workflow.chats) {
        val active = if (chat.streaming) chat.steps.lastOrNull { it.toolName == "AskUserQuestion" && it.status == StepStatus.running }?.questions?.firstOrNull()?.question else null
        val settled = unansweredQuestion(chat.messages, workflow.traces, key)
        (active ?: settled)?.let { question -> questions += key; result += PlatformInboxItem("question:$key", InboxKind.question, question, sessionName(key), InboxTarget.session, key) }
    }
    for ((key, question) in workflow.evictedQuestions) {
        if (questions.add(key)) result += PlatformInboxItem("question:$key", InboxKind.question, question.text, sessionName(key), InboxTarget.session, key)
    }
    for (item in workflow.workItems.filterNot { it.isEnded }) {
        val key = item.workspaceJid?.let { ws -> item.agentId?.let { SessionAddress.runtimeJid(ws, it) } }
        if (item.stage == "answer" && key != null && key !in questions) {
            questions += key; result += PlatformInboxItem("workQuestion:${item.id}", InboxKind.question, item.attention ?: item.title, item.workspaceName.orEmpty(), InboxTarget.workItem, item.id)
        } else if (item.needsApproval) result += PlatformInboxItem("approval:${item.id}", InboxKind.approval, item.title, item.workspaceName.orEmpty(), InboxTarget.workItem, item.id)
    }
    for (automation in data.automations) for (run in platform.runs[automation.id].orEmpty().take(50).filter { it.isFailure && it.readAt == null }) {
        result += PlatformInboxItem("failure:${automation.id}:${run.id}", InboxKind.failure, automation.name, run.failure ?: run.summary.orEmpty(), InboxTarget.automation, automation.id)
    }
    val running = workflow.chats.filter { it.value.streaming }.keys.toMutableSet()
    running += workflow.runnerStates.filterValues { it == "running" }.keys
    for ((ws, sessions) in data.sessionsByWorkspace) for (session in sessions.filter { it.status == "running" }) {
        val key = SessionAddress.runtimeJid(ws, session.id)
        if (workflow.runnerStates[key] != "idle") running += key
    }
    for (key in running - questions) result += PlatformInboxItem("running:$key", InboxKind.running, null, sessionName(key), InboxTarget.session, key)
    return result.sortedWith(compareBy<PlatformInboxItem> { it.kind.ordinal }.thenBy { it.id })
}

internal fun unansweredQuestion(messages: List<ChatMessage>, traces: Map<String, TurnTraceData>, key: String): String? =
    pendingQuestion(messages, traces, key)?.text

internal fun pendingQuestion(messages: List<ChatMessage>, traces: Map<String, TurnTraceData>, key: String): PendingQuestion? {
    for (message in messages.asReversed()) {
        if (message.isHiddenFollowUpInTimeline) continue
        if (!message.isFromMe) return null
        val steps = message.turnId?.let { traces["$key:$it"]?.resolvedSteps } ?: message.steps.orEmpty()
        val question = steps.lastOrNull { it.toolName == "AskUserQuestion" && !it.questions.isNullOrEmpty() }
            ?.questions?.firstOrNull()?.question ?: continue
        return PendingQuestion(message.id, question)
    }
    return null
}
