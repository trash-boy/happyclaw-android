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
    ?.takeIf { acceptsActivity(it.displayTimestamp) }

fun SessionInfo.acceptsActivity(timestamp: String): Boolean =
    parsedTime(timestamp) >= parsedTime(lastActiveAt ?: latestMessage?.timestamp)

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

/**
 * Within a single workspace section, the workspace header already establishes context,
 * so recency sticky headers omit the workspace name. Only include the workspace prefix
 * when sessions from multiple workspaces are mixed into a single list.
 */
fun sessionBucketHeader(
    recencyLabel: String,
    workspaceName: String? = null,
    crossWorkspaceMixed: Boolean = false,
): String = if (crossWorkspaceMixed && !workspaceName.isNullOrBlank()) {
    "$workspaceName · $recencyLabel"
} else {
    recencyLabel
}

private const val VARIATION_SELECTOR_TEXT = 0xFE0E
private const val VARIATION_SELECTOR_EMOJI = 0xFE0F
private const val ZERO_WIDTH_JOINER = 0x200D
private const val COMBINING_ENCLOSING_KEYCAP = 0x20E3
private const val TAG_START = 0xE0020
private const val TAG_END = 0xE007E
private const val CANCEL_TAG = 0xE007F
private const val BLACK_FLAG = 0x1F3F4

private fun isRegionalIndicator(cp: Int): Boolean = cp in 0x1F1E6..0x1F1FF

private fun isKeycapBase(cp: Int): Boolean = cp == 0x0023 || cp == 0x002A || cp in 0x0030..0x0039

private fun isSkinToneModifier(cp: Int): Boolean = cp in 0x1F3FB..0x1F3FF

/** Unicode 17.0 emoji-data.txt, Emoji_Presentation=Yes (Regional Indicators require a pair). */
private fun isEmojiPresentation(cp: Int): Boolean = when (cp) {
    in 0x231A..0x231B,
    in 0x23E9..0x23EC,
    0x23F0,
    0x23F3,
    in 0x25FD..0x25FE,
    in 0x2614..0x2615,
    in 0x2648..0x2653,
    0x267F,
    0x2693,
    0x26A1,
    in 0x26AA..0x26AB,
    in 0x26BD..0x26BE,
    in 0x26C4..0x26C5,
    0x26CE,
    0x26D4,
    0x26EA,
    in 0x26F2..0x26F3,
    0x26F5,
    0x26FA,
    0x26FD,
    0x2705,
    in 0x270A..0x270B,
    0x2728,
    0x274C,
    0x274E,
    in 0x2753..0x2755,
    0x2757,
    in 0x2795..0x2797,
    0x27B0,
    0x27BF,
    in 0x2B1B..0x2B1C,
    0x2B50,
    0x2B55,
    0x1F004,
    0x1F0CF,
    0x1F18E,
    in 0x1F191..0x1F19A,
    0x1F201,
    0x1F21A,
    0x1F22F,
    in 0x1F232..0x1F236,
    in 0x1F238..0x1F23A,
    in 0x1F250..0x1F251,
    in 0x1F300..0x1F320,
    in 0x1F32D..0x1F335,
    in 0x1F337..0x1F37C,
    in 0x1F37E..0x1F393,
    in 0x1F3A0..0x1F3CA,
    in 0x1F3CF..0x1F3D3,
    in 0x1F3E0..0x1F3F0,
    0x1F3F4,
    in 0x1F3F8..0x1F43E,
    0x1F440,
    in 0x1F442..0x1F4FC,
    in 0x1F4FF..0x1F53D,
    in 0x1F54B..0x1F54E,
    in 0x1F550..0x1F567,
    0x1F57A,
    in 0x1F595..0x1F596,
    0x1F5A4,
    in 0x1F5FB..0x1F64F,
    in 0x1F680..0x1F6C5,
    0x1F6CC,
    in 0x1F6D0..0x1F6D2,
    in 0x1F6D5..0x1F6D8,
    in 0x1F6DC..0x1F6DF,
    in 0x1F6EB..0x1F6EC,
    in 0x1F6F4..0x1F6FC,
    in 0x1F7E0..0x1F7EB,
    0x1F7F0,
    in 0x1F90C..0x1F93A,
    in 0x1F93C..0x1F945,
    in 0x1F947..0x1F9FF,
    in 0x1FA70..0x1FA7C,
    in 0x1FA80..0x1FA8A,
    in 0x1FA8E..0x1FAC6,
    0x1FAC8,
    in 0x1FACD..0x1FADC,
    in 0x1FADF..0x1FAEA,
    in 0x1FAEF..0x1FAF8 -> true
    else -> false
}

/** Unicode Emoji=Yes with Emoji_Presentation=No (excluding keycap bases 0-9, #, *). */
private fun isTextPresentationEmoji(cp: Int): Boolean = when (cp) {
    0x00A9,
    0x00AE,
    0x203C,
    0x2049,
    0x2122,
    0x2139,
    in 0x2194..0x2199,
    in 0x21A9..0x21AA,
    0x2328,
    0x23CF,
    in 0x23ED..0x23EF,
    in 0x23F1..0x23F2,
    in 0x23F8..0x23FA,
    0x24C2,
    in 0x25AA..0x25AB,
    0x25B6,
    0x25C0,
    in 0x25FB..0x25FC,
    in 0x2600..0x2604,
    0x260E,
    0x2611,
    0x2618,
    0x261D,
    0x2620,
    in 0x2622..0x2623,
    0x2626,
    0x262A,
    in 0x262E..0x262F,
    in 0x2638..0x263A,
    0x2640,
    0x2642,
    in 0x265F..0x2660,
    0x2663,
    in 0x2665..0x2666,
    0x2668,
    0x267B,
    0x267E,
    0x2692,
    in 0x2694..0x2697,
    0x2699,
    in 0x269B..0x269C,
    0x26A0,
    0x26A7,
    in 0x26B0..0x26B1,
    0x26C8,
    0x26CF,
    0x26D1,
    0x26D3,
    0x26E9,
    in 0x26F0..0x26F1,
    0x26F4,
    in 0x26F7..0x26F9,
    0x2702,
    in 0x2708..0x2709,
    in 0x270C..0x270D,
    0x270F,
    0x2712,
    0x2714,
    0x2716,
    0x271D,
    0x2721,
    in 0x2733..0x2734,
    0x2744,
    0x2747,
    in 0x2763..0x2764,
    0x27A1,
    in 0x2934..0x2935,
    in 0x2B05..0x2B07,
    0x3030,
    0x303D,
    0x3297,
    0x3299,
    in 0x1F170..0x1F171,
    in 0x1F17E..0x1F17F,
    0x1F202,
    0x1F237,
    0x1F321,
    in 0x1F324..0x1F32C,
    0x1F336,
    0x1F37D,
    in 0x1F396..0x1F397,
    in 0x1F399..0x1F39B,
    in 0x1F39E..0x1F39F,
    in 0x1F3CB..0x1F3CE,
    in 0x1F3D4..0x1F3DF,
    0x1F3F3,
    0x1F3F5,
    0x1F3F7,
    0x1F43F,
    0x1F441,
    0x1F4FD,
    in 0x1F549..0x1F54A,
    in 0x1F56F..0x1F570,
    in 0x1F573..0x1F579,
    0x1F587,
    in 0x1F58A..0x1F58D,
    0x1F590,
    0x1F5A5,
    0x1F5A8,
    in 0x1F5B1..0x1F5B2,
    0x1F5BC,
    in 0x1F5C2..0x1F5C4,
    in 0x1F5D1..0x1F5D3,
    in 0x1F5DC..0x1F5DE,
    0x1F5E1,
    0x1F5E3,
    0x1F5E8,
    0x1F5EF,
    0x1F5F3,
    0x1F5FA,
    0x1F6CB,
    in 0x1F6CD..0x1F6CF,
    in 0x1F6E0..0x1F6E5,
    0x1F6E9,
    0x1F6F0,
    0x1F6F3 -> true
    else -> false
}

/** Unicode Emoji_Modifier_Base=Yes. */
private fun isEmojiModifierBase(cp: Int): Boolean = when (cp) {
    0x261D,
    0x26F9,
    in 0x270A..0x270D,
    0x1F385,
    in 0x1F3C2..0x1F3C4,
    0x1F3C7,
    in 0x1F3CA..0x1F3CC,
    in 0x1F442..0x1F443,
    in 0x1F446..0x1F450,
    in 0x1F466..0x1F469,
    in 0x1F46B..0x1F46E,
    in 0x1F470..0x1F478,
    0x1F47C,
    in 0x1F481..0x1F483,
    in 0x1F485..0x1F487,
    0x1F48F,
    0x1F491,
    0x1F4AA,
    in 0x1F574..0x1F575,
    0x1F57A,
    0x1F590,
    in 0x1F595..0x1F596,
    in 0x1F645..0x1F647,
    in 0x1F64B..0x1F64F,
    0x1F6A3,
    in 0x1F6B4..0x1F6B6,
    0x1F6C0,
    0x1F6CC,
    0x1F90C,
    0x1F90F,
    in 0x1F918..0x1F91F,
    0x1F926,
    in 0x1F930..0x1F939,
    in 0x1F93D..0x1F93E,
    0x1F977,
    in 0x1F9B5..0x1F9B6,
    in 0x1F9B8..0x1F9B9,
    0x1F9BB,
    in 0x1F9CD..0x1F9CF,
    in 0x1F9D1..0x1F9DD,
    in 0x1FAC3..0x1FAC5,
    in 0x1FAF0..0x1FAF8 -> true
    else -> false
}

private fun leadingClusterLength(points: IntArray): Int {
    if (points.isEmpty()) return 0
    var count = if (points.size > 1 && isRegionalIndicator(points[0]) && isRegionalIndicator(points[1])) 2 else 1
    while (count < points.size) {
        val cp = points[count]
        val prev = points[count - 1]
        if (cp == VARIATION_SELECTOR_EMOJI ||
            cp == VARIATION_SELECTOR_TEXT ||
            cp == ZERO_WIDTH_JOINER ||
            (prev == ZERO_WIDTH_JOINER && !Character.isWhitespace(cp)) ||
            (isSkinToneModifier(cp) && isEmojiModifierBase(prev)) ||
            cp == COMBINING_ENCLOSING_KEYCAP ||
            cp in TAG_START..CANCEL_TAG
        ) {
            count++
        } else {
            break
        }
    }
    return count
}

private fun isValidEmojiElement(points: IntArray, start: Int, end: Int, inZwjSequence: Boolean): Boolean {
    val length = end - start
    if (length !in 1..2) return false
    val base = points[start]
    if (length == 1) {
        return isEmojiPresentation(base) || (inZwjSequence && isTextPresentationEmoji(base))
    }
    return when (points[start + 1]) {
        VARIATION_SELECTOR_EMOJI -> isEmojiPresentation(base) || isTextPresentationEmoji(base)
        in 0x1F3FB..0x1F3FF -> isEmojiModifierBase(base)
        else -> false
    }
}

private fun isEmojiCluster(points: IntArray, count: Int): Boolean {
    if (count <= 0 || count > points.size) return false
    // Flag sequence: exactly two Regional Indicator symbols (UTS #51 ED-14).
    if (count == 2 && isRegionalIndicator(points[0]) && isRegionalIndicator(points[1])) return true
    // Keycap sequence: [0-9#*] + optional U+FE0F + U+20E3 (UTS #51 ED-14c / unqualified).
    if (isKeycapBase(points[0])) {
        return (count == 3 && points[1] == VARIATION_SELECTOR_EMOJI && points[2] == COMBINING_ENCLOSING_KEYCAP) ||
            (count == 2 && points[1] == COMBINING_ENCLOSING_KEYCAP)
    }
    // Tag sequence: U+1F3F4 + tag_spec+ + U+E007F (UTS #51 ED-14a, e.g. subdivision flags).
    if (count >= 3 && points[0] == BLACK_FLAG && points[count - 1] == CANCEL_TAG) {
        return (1 until count - 1).all { points[it] in TAG_START..TAG_END }
    }
    // ZWJ sequence: two or more valid emoji elements joined by U+200D (UTS #51 ED-16).
    var hasZwj = false
    for (i in 0 until count) {
        if (points[i] == ZERO_WIDTH_JOINER) {
            hasZwj = true
            break
        }
    }
    if (hasZwj) {
        var segmentStart = 0
        var segments = 0
        for (i in 0..count) {
            if (i == count || points[i] == ZERO_WIDTH_JOINER) {
                if (!isValidEmojiElement(points, segmentStart, i, inZwjSequence = true)) return false
                segments++
                segmentStart = i + 1
            }
        }
        return segments >= 2
    }
    // Single emoji character, emoji presentation sequence (base + U+FE0F), or emoji modifier sequence.
    return isValidEmojiElement(points, 0, count, inZwjSequence = false)
}

fun sessionMonogram(title: String): String = title.trim().takeIf { it.isNotEmpty() }?.let {
    // A code point preserves supplementary emoji; variation selectors, keycaps and ZWJ are included.
    val points = it.codePoints().toArray()
    val count = leadingClusterLength(points)
    String(points, 0, count).uppercase()
} ?: "✦"

data class SessionAvatarAndTitle(
    val avatarText: String,
    val displayTitle: String,
)

/**
 * Splits a session title into its avatar text and row display title.
 * When the avatar renders a leading emoji, omit that same emoji from the row title so it is not
 * duplicated side-by-side. If the title contains only an emoji, keep it in the title and fall back
 * to the default mark in the avatar.
 */
fun sessionAvatarAndTitle(title: String, avatarShowsMonogram: Boolean = true): SessionAvatarAndTitle {
    val trimmed = title.trim()
    if (trimmed.isEmpty()) return SessionAvatarAndTitle("✦", "")
    val points = trimmed.codePoints().toArray()
    val count = leadingClusterLength(points)
    val cluster = String(points, 0, count)
    if (!avatarShowsMonogram || !isEmojiCluster(points, count)) {
        return SessionAvatarAndTitle(cluster.uppercase(), title)
    }
    val remainder = if (count < points.size) String(points, count, points.size - count).trimStart() else ""
    return if (remainder.isNotEmpty()) {
        SessionAvatarAndTitle(cluster, remainder)
    } else {
        SessionAvatarAndTitle("✦", trimmed)
    }
}
