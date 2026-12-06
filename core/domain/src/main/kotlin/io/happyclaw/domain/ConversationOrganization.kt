package io.happyclaw.domain

import io.happyclaw.kit.*
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

enum class MessageKind { Human, Assistant, Automation, Channel, Notice, FollowUp, System }

/** is_from_me means bot output in the server protocol, not the signed-in human. */
fun ChatMessage.messageKind(): MessageKind = when {
    sourceKind in setOf("automation_prompt", "scheduled_task_prompt", "scheduled_task_result") || sender == "automation" -> MessageKind.Automation
    sourceKind in setOf("input_rejection_warning", "provider_fallback_notice") -> MessageKind.Notice
    sourceKind in setOf("work_item_input", "auto_continue", "truncation_continue") || sender in setOf("system", "notice") -> MessageKind.System
    isFromMe || sourceKind in setOf("sdk_final", "sdk_send_message", "proactive_sdk_fallback", "interrupt_partial", "overflow_partial", "compact_partial") || sender in setOf("happyclaw-agent", "happyclaw", "assistant") -> MessageKind.Assistant
    // Mode records how an input was sent; only pending delivery makes it a follow-up.
    deliveryStatus in setOf("queued", "promoting", "awaiting_companion") -> MessageKind.FollowUp
    channelProvider() != null -> MessageKind.Channel
    sourceKind == null || sourceKind in setOf("legacy", "user_command") -> MessageKind.Human
    else -> MessageKind.System
}

fun ChatMessage.channelProvider(): String? = (channelContext?.get("provider") as? JsonPrimitive)?.contentOrNull
    ?: listOfNotNull(sourceJid, chatJid, sender).firstNotNullOfOrNull { value ->
        value.substringBefore(':').takeIf { it in setOf("feishu", "telegram", "discord", "wecom", "qq", "slack", "whatsapp", "dingtalk", "wechat") }
    }

fun ChatMessage.automationTurnKeys(): Set<String> = buildSet {
    automationRunId?.takeIf { it.isNotBlank() }?.let { add(it); add("automation-run-$it") }
    automation?.runId?.takeIf { it.isNotBlank() }?.let { add(it); add("automation-run-$it") }
    if (messageKind() == MessageKind.Automation) { add(id); turnId?.let(::add) }
}

data class ConversationRow(val message: ChatMessage, val replies: List<ChatMessage> = emptyList(), val automation: Boolean = false) {
    val id get() = message.id
    fun contains(id: String) = message.id == id || replies.any { it.id == id }
}

enum class ConversationFilter { All, Conversation, Automation }

/** Match explicit turn/run identifiers only: unrelated interleaved human turns stay separate. */
fun conversationRows(messages: List<ChatMessage>, filter: ConversationFilter = ConversationFilter.All): List<ConversationRow> {
    val visible = messages.filterNot { it.isHiddenFollowUpInTimeline }
    val prompts = visible.filter { it.messageKind() == MessageKind.Automation && !it.isFromMe && it.sourceKind != "scheduled_task_result" }
    val owners = prompts.flatMap { prompt -> prompt.automationTurnKeys().map { (prompt.chatJid to it) to prompt.id } }.toMap()
    val replies = visible.filter { it.messageKind() == MessageKind.Assistant && it.turnId != null }
        .groupBy { owners[it.chatJid to it.turnId] }
    val consumed = replies.filterKeys { it != null }.values.flatten().map { it.id }.toSet()
    return visible.filterNot { it.id in consumed }.map { message ->
        ConversationRow(message, replies[message.id].orEmpty(), message.messageKind() == MessageKind.Automation ||
            (message.messageKind() == MessageKind.Assistant && message.turnId?.startsWith("automation-run-") == true))
    }.filter { filter == ConversationFilter.All || it.automation == (filter == ConversationFilter.Automation) }
}

enum class RecencyBucket { Pinned, Today, Yesterday, LastSevenDays, Earlier }

fun sessionBucket(session: SessionInfo, now: Instant, zone: ZoneId): RecencyBucket {
    if (session.isPinned) return RecencyBucket.Pinned
    val date = runCatching { Instant.parse(session.lastActiveAt ?: session.createdAt).atZone(zone).toLocalDate() }.getOrNull()
        ?: return RecencyBucket.Earlier
    val today = now.atZone(zone).toLocalDate()
    return when {
        date >= today -> RecencyBucket.Today
        date == today.minusDays(1) -> RecencyBucket.Yesterday
        date >= today.minusDays(6) -> RecencyBucket.LastSevenDays
        else -> RecencyBucket.Earlier
    }
}

fun groupedSessions(sessions: List<SessionInfo>, now: Instant, zone: ZoneId): Map<RecencyBucket, List<SessionInfo>> {
    val groups = SessionOrdering.sort(sessions).groupBy { sessionBucket(it, now, zone) }
    return RecencyBucket.entries.filter { it in groups }.associateWith { groups.getValue(it) }
}

private fun parsedTime(value: String?): Instant = runCatching { Instant.parse(value) }.getOrDefault(Instant.EPOCH)

fun SessionInfo.latestActivityMessage(messages: List<ChatMessage>): ChatMessage? = messages
    .filterNot { it.isHiddenFollowUpInTimeline }
    .maxWithOrNull(compareBy<ChatMessage> { parsedTime(it.displayTimestamp) }.thenBy { it.id })
    ?.takeIf { parsedTime(it.displayTimestamp) >= parsedTime(lastActiveAt ?: latestMessage?.timestamp) }

/** WS deliveries can be newer than the last list refresh, including across local midnight. */
fun SessionInfo.withLatestActivity(messages: List<ChatMessage>): SessionInfo {
    val latest = latestActivityMessage(messages) ?: return this
    return copy(lastActiveAt = latest.displayTimestamp, lastMessagePreview = latest.content)
}

fun SessionInfo.latestIsAutomation(messages: List<ChatMessage> = emptyList()): Boolean {
    val latest = latestActivityMessage(messages)
    if (latest != null) return conversationRows(messages).any { it.automation && it.contains(latest.id) }
    val summary = latestMessage
    if (summary != null) {
        if (summary.sourceKind in setOf("automation_prompt", "scheduled_task_prompt", "scheduled_task_result") ||
            summary.sender == "automation" || summary.automationRunId != null || summary.turnId?.startsWith("automation-run-") == true) return true
        // Explicit human/channel metadata takes precedence over a session's creation source.
        if (summary.isFromMe == false || summary.sender?.let { it !in setOf("happyclaw", "happyclaw-agent", "assistant") } == true) return false
    }
    return sourceKind == "automation"
}

fun SessionInfo.containsAutomations(messages: List<ChatMessage>) = sourceKind == "automation" || latestIsAutomation() || conversationRows(messages).any { it.automation }

enum class PreviewRole { Assistant, Human, Automation, Other }
fun SessionInfo.previewRole(messages: List<ChatMessage>): PreviewRole {
    if (latestIsAutomation(messages)) return PreviewRole.Automation
    val latest = latestActivityMessage(messages)
    if (latest != null) return when (latest.messageKind()) {
        MessageKind.Human -> PreviewRole.Human
        MessageKind.Assistant -> PreviewRole.Assistant
        else -> PreviewRole.Other
    }
    val summary = latestMessage ?: return PreviewRole.Assistant // Older servers return content + timestamp only.
    val kind = ChatMessage("preview", "web:preview", summary.sender.orEmpty(), "", isFromMe = summary.isFromMe == true,
        timestamp = "", sourceKind = summary.sourceKind).messageKind()
    return when (kind) {
        MessageKind.Human -> if (summary.isFromMe == false || summary.sender != null) PreviewRole.Human else PreviewRole.Assistant
        MessageKind.Assistant -> PreviewRole.Assistant
        else -> PreviewRole.Other
    }
}

fun sessionMonogram(title: String): String = title.trim().takeIf { it.isNotEmpty() }?.let {
    // A code point preserves supplementary emoji; variation selectors and ZWJ are included.
    val points = it.codePoints().toArray()
    var count = if (points.size > 1 && points[0] in 0x1F1E6..0x1F1FF && points[1] in 0x1F1E6..0x1F1FF) 2 else 1
    while (count < points.size && (points[count] == 0xFE0F || points[count] == 0x200D || points[count - 1] == 0x200D || points[count] in 0x1F3FB..0x1F3FF)) count++
    String(points, 0, count).uppercase()
} ?: "✦"
