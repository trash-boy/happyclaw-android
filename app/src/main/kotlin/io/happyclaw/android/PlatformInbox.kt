package io.happyclaw.android

import io.happyclaw.domain.BriefingInboxItem
import io.happyclaw.domain.CarCommuteBriefingBuilder
import io.happyclaw.kit.*

internal enum class InboxKind { question, approval, failure, running }
internal enum class InboxTarget { session, workItem, automation }
internal data class PlatformInboxItem(val id: String, val kind: InboxKind, val title: String?, val subtitle: String, val target: InboxTarget, val key: String)

internal fun AppState.briefingItems(now: java.time.Instant? = null) = briefingItems(
    live = data.sessionsByWorkspace.sessionKeys(),
    now = if (isDemo) null else now,
)

private fun AppState.briefingItems(live: Set<String>, now: java.time.Instant? = null) = CarCommuteBriefingBuilder.build(
    automations = data.automations,
    runs = platform.runs,
    messages = live.asSequence().flatMap { key -> workflow.chats[key]?.messages.orEmpty() }.asIterable(),
    inbox = inboxItems(live).mapNotNull { item ->
        val kind = when (item.kind) {
            InboxKind.question -> BriefingInboxItem.Kind.Question
            InboxKind.approval -> BriefingInboxItem.Kind.Approval
            InboxKind.failure -> BriefingInboxItem.Kind.Failure
            InboxKind.running -> return@mapNotNull null
        }
        BriefingInboxItem(kind, item.title, item.subtitle, item.key.takeIf { item.target == InboxTarget.workItem })
    },
    workItems = workflow.workItems,
    now = now,
)

/** Apple PendingInbox ordering, deduplication, settled questions and unread failures. */
internal fun AppState.inboxItems(): List<PlatformInboxItem> = inboxItems(data.sessionsByWorkspace.sessionKeys())

private fun AppState.inboxItems(live: Set<String>): List<PlatformInboxItem> {
    val result = mutableListOf<PlatformInboxItem>()
    val questions = mutableSetOf<String>()
    fun sessionName(key: String): String {
        val (ws, sid) = SessionAddress.split(key)
        return listOfNotNull(data.workspaces.firstOrNull { it.jid == ws }?.name ?: ws, data.sessionsByWorkspace[ws]?.firstOrNull { it.id == sid }?.name).joinToString(" · ")
    }
    for (key in live) {
        val chat = workflow.chats[key] ?: continue
        val active = if (chat.streaming) chat.steps.lastOrNull { it.toolName == "AskUserQuestion" && it.status == StepStatus.running }?.questions?.firstOrNull()?.question else null
        val settled = unansweredQuestion(chat.messages, workflow.traces, key)
        (active ?: settled)?.let { question -> questions += key; result += PlatformInboxItem("question:$key", InboxKind.question, question, sessionName(key), InboxTarget.session, key) }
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
    val running = live.filterTo(mutableSetOf()) { workflow.chats[it]?.streaming == true || workflow.runnerStates[it] == "running" }
    for ((ws, sessions) in data.sessionsByWorkspace) for (session in sessions.filter { it.status == "running" }) {
        val key = SessionAddress.runtimeJid(ws, session.id)
        if (workflow.runnerStates[key] != "idle") running += key
    }
    for (key in running - questions) result += PlatformInboxItem("running:$key", InboxKind.running, null, sessionName(key), InboxTarget.session, key)
    return result.sortedWith(compareBy<PlatformInboxItem> { it.kind.ordinal }.thenBy { it.id })
}
internal fun unansweredQuestion(messages: List<ChatMessage>, traces: Map<String, TurnTraceData>, key: String): String? {
    for (message in messages.asReversed().filterNot { it.isHiddenFollowUpInTimeline }) {
        if (!message.isFromMe) return null
        val steps = message.turnId?.let { traces["$key:$it"]?.resolvedSteps } ?: message.steps.orEmpty()
        steps.lastOrNull { it.toolName == "AskUserQuestion" && !it.questions.isNullOrEmpty() }?.questions?.firstOrNull()?.question?.let { return it }
    }
    return null
}
