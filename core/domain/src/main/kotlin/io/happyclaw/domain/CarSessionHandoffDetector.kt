package io.happyclaw.domain

import io.happyclaw.kit.ChatMessage
import io.happyclaw.kit.SessionAddress
import io.happyclaw.kit.SessionInfo
import io.happyclaw.kit.WorkspaceGroup
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

data class HandoffRevision(val workspace: String, val session: String, val lastActiveAt: Instant) {
    val key get() = SessionAddress.runtimeJid(workspace, session)
}

data class CarSessionHandoff(
    val revision: HandoffRevision,
    val messageAt: Instant,
    val workspaceName: String,
    val title: String,
    val summary: String,
) {
    fun ageMinutes(now: Instant) = Duration.between(messageAt, now).toMinutes().coerceAtLeast(0)
    fun recent(now: Instant) = messageAt <= now && messageAt >= now.minusSeconds(30 * 60)
}

data class HandoffFocus(val typing: Boolean = false, val recording: Boolean = false, val inVault: Boolean = false) {
    val blocked get() = typing || recording || inVault
}

/** Message time controls freshness. Activity time identifies an already handled server revision. */
class CarSessionHandoffDetector(private val clock: Clock = Clock.systemUTC()) {
    private data class Entry(val revision: HandoffRevision, val at: Instant, val workspace: WorkspaceGroup, val session: SessionInfo)

    fun detect(
        workspaces: List<WorkspaceGroup>,
        sessions: Map<String, List<SessionInfo>>,
        handled: Set<HandoffRevision> = emptySet(),
        displayedThrough: Map<String, Instant> = emptyMap(),
        focus: HandoffFocus = HandoffFocus(),
    ): CarSessionHandoff? {
        if (focus.blocked) return null
        val now = clock.instant()
        val oldest = now.minusSeconds(30 * 60)
        // Parse markdown only for finalists. A workspace may have years of history.
        return workspaces.asSequence().flatMap { workspace ->
            sessions[workspace.jid].orEmpty().asSequence().mapNotNull { session ->
                val revision = revision(workspace.jid, session) ?: return@mapNotNull null
                val at = messageTime(session) ?: return@mapNotNull null
                if (revision in handled || at < oldest || at > now || at <= (displayedThrough[revision.key] ?: Instant.MIN)) return@mapNotNull null
                Entry(revision, at, workspace, session)
            }
        }.sortedByDescending { it.at }.firstNotNullOfOrNull { entry ->
            val session = entry.session
            val summary = CarCommuteBriefingBuilder.clean(session.latestMessage?.content, 36)
                .ifBlank { CarCommuteBriefingBuilder.clean(session.lastMessagePreview, 36) }
            if (summary.isBlank()) return@firstNotNullOfOrNull null
            CarSessionHandoff(entry.revision, entry.at,
                CarCommuteBriefingBuilder.clean(entry.workspace.name, 14).ifBlank { entry.workspace.jid.take(14) },
                CarCommuteBriefingBuilder.clean(session.name, 18).ifBlank { CarCommuteBriefingBuilder.clean(summary, 18) }, summary)
        }
    }

    companion object {
        fun parse(value: String?): Instant? = try {
            value?.trim()?.let { OffsetDateTime.parse(it).toInstant() }
        } catch (_: DateTimeParseException) { null }

        fun messageTime(session: SessionInfo) = parse(session.latestMessage?.timestamp) ?: parse(session.lastActiveAt)

        fun revision(workspace: String, session: SessionInfo): HandoffRevision? {
            if (workspace.isBlank() || session.id.isBlank() || session.status?.lowercase() in
                setOf("archived", "deleted", "closed", "inactive", "disabled", "ended")) return null
            val activity = parse(session.lastActiveAt) ?: parse(session.latestMessage?.timestamp) ?: return null
            return HandoffRevision(workspace, session.id, activity)
        }

        fun latestReply(messages: List<ChatMessage>): ChatMessage? = messages.asReversed().asSequence()
            .filter { !it.isHiddenFollowUpInTimeline && it.messageKind() == MessageKind.Assistant }
            .maxByOrNull { parse(it.displayTimestamp) ?: Instant.MIN }

        fun speechText(reply: ChatMessage): String? = if (reply.messageKind() == MessageKind.Assistant)
            CarCommuteBriefingBuilder.clean(reply.content, Int.MAX_VALUE).ifBlank { null } else null
    }
}
