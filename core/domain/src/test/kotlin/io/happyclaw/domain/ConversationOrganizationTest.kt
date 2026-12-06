package io.happyclaw.domain

import io.happyclaw.kit.*
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class ConversationOrganizationTest {
    private fun message(id: String = "human", source: String? = null) = ChatMessage(id, "web:home#agent:main", "u1", "我", "正文", "2026-12-05T11:00:00Z", sourceKind = source)
    private fun prompt(run: String) = message("automation-run-$run", "automation_prompt").copy(sender = "automation", automationRunId = run)
    private fun reply(run: String, id: String = "reply-$run") = message(id, "sdk_final").copy(isFromMe = true, turnId = "automation-run-$run")

    @Test fun allServerSourceKindsHaveAnIntentionalPresentation() {
        for (source in listOf(null, "legacy", "user_command")) assertEquals(MessageKind.Human, message(source = source).messageKind())
        for (source in listOf("sdk_final", "sdk_send_message", "proactive_sdk_fallback", "interrupt_partial", "overflow_partial", "compact_partial"))
            assertEquals(MessageKind.Assistant, message(source = source).messageKind())
        for (source in listOf("automation_prompt", "scheduled_task_prompt", "scheduled_task_result"))
            assertEquals(MessageKind.Automation, message(source = source).messageKind())
        for (source in listOf("input_rejection_warning", "provider_fallback_notice"))
            assertEquals(MessageKind.Notice, message(source = source).copy(isFromMe = true).messageKind())
        for (source in listOf("work_item_input", "auto_continue", "truncation_continue")) assertEquals(MessageKind.System, message(source = source).messageKind())
        assertEquals(MessageKind.System, message().copy(sender = "system").messageKind())
        assertEquals(MessageKind.System, message(source = "future_host_input").messageKind())
        assertEquals(MessageKind.FollowUp, message().copy(deliveryStatus = "awaiting_companion").messageKind())
        assertEquals(MessageKind.Channel, message().copy(sourceJid = "feishu:group").messageKind())
        for (provider in listOf("telegram", "qq", "wecom", "wechat", "dingtalk", "discord", "whatsapp"))
            assertEquals(provider, MessageKind.Channel, message().copy(sourceJid = "$provider:group").messageKind())
        assertEquals(MessageKind.Channel, message().copy(channelContext = buildJsonObject { put("provider", "telegram") }).messageKind())
        assertEquals(MessageKind.Assistant, message().copy(sourceJid = "feishu:group", isFromMe = true).messageKind())
    }

    @Test fun followUpPresentationRequiresPendingDeliveryRatherThanSendMode() {
        for (mode in listOf(null, "queue", "steer")) {
            for (status in listOf("queued", "promoting", "awaiting_companion")) {
                val pending = message().copy(deliveryMode = mode, deliveryStatus = status)
                assertEquals("$mode/$status", MessageKind.FollowUp, pending.messageKind())
                assertEquals(MessageKind.Assistant, pending.copy(isFromMe = true).messageKind())
            }
            for (status in listOf(null, "released", "delivered", "cancelled", "subsumed", "sending", "failed")) {
                assertEquals("$mode/$status", MessageKind.Human, message().copy(deliveryMode = mode, deliveryStatus = status).messageKind())
            }
        }
    }

    @Test fun interleavedAutomationsMatchOnlyTheirOwnRepliesAndFilterAsOneTurn() {
        val messages = listOf(prompt("a"), prompt("b"), message(), reply("b"), reply("a"), reply("a", "second-reply"), message("human-answer", "sdk_final").copy(isFromMe = true, turnId = "human"))
        val rows = conversationRows(messages)
        assertEquals(listOf("automation-run-a", "automation-run-b", "human", "human-answer"), rows.map { it.id })
        assertEquals(listOf("reply-a", "second-reply"), rows[0].replies.map { it.id })
        assertEquals(listOf("reply-b"), rows[1].replies.map { it.id })
        assertEquals(2, conversationRows(messages, ConversationFilter.Automation).size)
        assertEquals(listOf("human", "human-answer"), conversationRows(messages, ConversationFilter.Conversation).map { it.id })
        assertEquals(7, rows.sumOf { 1 + it.replies.size })
    }

    @Test fun paginationOrphansAndHiddenQueueDoNotLoseMessages() {
        assertTrue(conversationRows(listOf(reply("a"))).single().automation)
        assertEquals(1, conversationRows(listOf(prompt("a"), message().copy(deliveryStatus = "queued"))).size)
        val crossSession = reply("a").copy(chatJid = "web:other#agent:main")
        assertEquals(2, conversationRows(listOf(prompt("a"), crossSession)).size)
        val rawTurn = reply("a").copy(turnId = "a")
        assertEquals(listOf(rawTurn), conversationRows(listOf(prompt("a"), rawTurn)).single().replies)
        val metadataOnly = prompt("a").copy(id = "different-id", automationRunId = null, automation = AutomationOrigin(runId = "a"))
        assertEquals(1, conversationRows(listOf(metadataOnly, reply("a"))).size)
    }

    @Test fun sessionLatestActivityPrefersMessagesButDoesNotUseStaleHistory() {
        val session = SessionInfo("s", "s", lastActiveAt = "2026-12-05T11:00:00Z")
        assertTrue(session.latestIsAutomation(listOf(prompt("a"), reply("a"))))
        assertFalse(session.latestIsAutomation(listOf(prompt("a"), reply("a"), message().copy(timestamp = "2026-12-05T11:01:00Z"))))
        assertFalse(session.copy(lastActiveAt = "2026-12-06T00:00:00Z").latestIsAutomation(listOf(prompt("a"))))
        assertTrue(session.copy(latestMessage = SessionLatestMessage(sender = "automation")).latestIsAutomation())
        assertEquals(PreviewRole.Human, session.copy(latestMessage = SessionLatestMessage(isFromMe = false)).previewRole(emptyList()))
        assertFalse(session.copy(sourceKind = "automation", latestMessage = SessionLatestMessage(sender = "u1", isFromMe = false)).latestIsAutomation())
        assertTrue(session.containsAutomations(listOf(prompt("a"), message())))
        val incoming = message().copy(timestamp = "2026-12-06T00:01:00+08:00")
        val refreshed = session.withLatestActivity(listOf(incoming, message("queued").copy(timestamp = "2026-12-07T00:00:00Z", deliveryStatus = "queued")))
        assertEquals(incoming.timestamp, refreshed.lastActiveAt)
        assertEquals(RecencyBucket.Today, sessionBucket(refreshed, Instant.parse("2026-12-05T16:02:00Z"), ZoneId.of("Asia/Shanghai")))
    }

    private fun bucket(activity: String, now: String, zone: String = "Asia/Shanghai", pinned: Boolean = false) = sessionBucket(
        SessionInfo("s", "s", lastActiveAt = activity, pinnedAt = if (pinned) "pin" else null), Instant.parse(now), ZoneId.of(zone))

    @Test fun localCalendarBoundariesAndSevenDayCutoff() {
        val now = "2026-12-05T16:01:00Z" // Dec 6, 00:01 Shanghai; still Dec 5 UTC
        assertEquals(RecencyBucket.Today, bucket("2026-12-05T16:00:00Z", now))
        assertEquals(RecencyBucket.Yesterday, bucket("2026-12-05T15:59:59Z", now))
        assertEquals(RecencyBucket.LastSevenDays, bucket("2026-11-29T16:00:00Z", now))
        assertEquals(RecencyBucket.Earlier, bucket("2026-11-29T15:59:59Z", now))
        assertEquals(RecencyBucket.Pinned, bucket("bad-date", now, pinned = true))
        assertEquals(RecencyBucket.Earlier, bucket("bad-date", now))
        assertEquals(RecencyBucket.Today, bucket("2026-12-07T00:00:00Z", now))
    }

    @Test fun springAndFallDstUseDaysInsteadOfTwentyFourHours() {
        assertEquals(RecencyBucket.Yesterday, bucket("2026-03-08T05:30:00Z", "2026-03-09T04:01:00Z", "America/New_York")) // 22.5 hours
        assertEquals(RecencyBucket.Today, bucket("2026-11-01T04:01:00Z", "2026-11-02T04:59:00Z", "America/New_York")) // 24h58 on the same day
        assertEquals(RecencyBucket.Yesterday, bucket("2026-11-01T04:01:00Z", "2026-11-02T05:01:00Z", "America/New_York"))
    }

    @Test fun groupsStayInRecencyOrderAndPinsAreNotDuplicated() {
        val sessions = listOf(SessionInfo("old", "old", createdAt = "2026-11-01T00:00:00Z"), SessionInfo("pin", "pin", pinnedAt = "yes"), SessionInfo("new", "new", createdAt = "2026-12-05T00:00:00Z"))
        val groups = groupedSessions(sessions, Instant.parse("2026-12-05T10:00:00Z"), ZoneId.of("UTC"))
        assertEquals(listOf(RecencyBucket.Pinned, RecencyBucket.Today, RecencyBucket.Earlier), groups.keys.toList())
        assertEquals(3, groups.values.flatten().size)
        assertEquals("📋", sessionMonogram("📋 今日计划"))
        assertEquals("👩‍💻", sessionMonogram("👩‍💻 开发"))
        assertEquals("会", sessionMonogram(" 会话"))
    }
}
