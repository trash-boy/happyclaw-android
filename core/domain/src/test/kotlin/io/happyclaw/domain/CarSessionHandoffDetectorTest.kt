package io.happyclaw.domain

import io.happyclaw.kit.ChatMessage
import io.happyclaw.kit.SessionInfo
import io.happyclaw.kit.SessionLatestMessage
import io.happyclaw.kit.WorkspaceGroup
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class CarSessionHandoffDetectorTest {
    private val now = Instant.parse("2026-12-30T04:00:00Z")
    private val detector = CarSessionHandoffDetector(Clock.fixed(now, ZoneOffset.ofHours(8)))
    private val spaces = listOf(WorkspaceGroup("a", "计划", "a"), WorkspaceGroup("b", "**研究**", "b"))
    private val message = SessionLatestMessage("# 结论\n**查看** [报告](https://example.org)\n```\nprivate\n```", "2026-12-30T11:58:00+08:00")
    private val session = SessionInfo("s", "**新进展**", lastActiveAt = now.toString(), latestMessage = message)
    private fun detect(row: SessionInfo) = detector.detect(spaces, mapOf("a" to listOf(row)))

    @Test fun messageTimeWinsOverActivityAndIncludesExactlyThirtyMinutes() {
        fun at(time: Instant) = detect(session.copy(latestMessage = message.copy(timestamp = time.toString())))
        assertEquals(30L, at(now.minusSeconds(1800))!!.ageMinutes(now))
        assertNull(at(now.minusSeconds(1800).minusNanos(1)))
        assertEquals(0L, at(now)!!.ageMinutes(now))
        assertNull(at(now.plusNanos(1)))
    }

    @Test fun ranksAcrossWorkspacesAndCleansTitlesAndContent() {
        val sessions = mapOf("a" to listOf(session.copy(latestMessage = message.copy(timestamp = now.minusSeconds(160).toString()))),
            "b" to listOf(session, session.copy(id = "gone", status = "archived", latestMessage = message.copy(timestamp = now.toString()))))
        val result = detector.detect(spaces, sessions)!!
        assertEquals("b", result.revision.workspace)
        assertEquals("研究", result.workspaceName)
        assertEquals("新进展", result.title)
        assertEquals(2L, result.ageMinutes(now))
        assertTrue(result.summary.contains("查看 报告"))
        assertFalse(result.summary.contains("private"))
        assertFalse(result.summary.contains("https"))
        assertEquals("a", detector.detect(spaces, sessions, handled = setOf(result.revision))!!.revision.workspace)
        assertEquals("a", detector.detect(spaces, sessions, displayedThrough = mapOf(result.revision.key to result.messageAt))!!.revision.workspace)
        assertEquals(result, detector.detect(spaces, sessions, displayedThrough = mapOf(result.revision.key to result.messageAt.minusSeconds(1))))
    }

    @Test fun anOlderRowWithALaterClockDoesNotHideANewlyIngestedMessage() {
        val item = detect(session)!!
        fun afterView(row: SessionInfo, time: Instant) = detector.detect(spaces, mapOf("a" to listOf(row)),
            displayedThrough = mapOf(item.revision.key to time))
        assertEquals(item, afterView(session, now.minusSeconds(10)))
        assertNull(afterView(session, item.messageAt))
        val legacy = session.copy(latestMessage = null, lastActiveAt = item.messageAt.toString(), lastMessagePreview = "旧版")
        assertNull(afterView(legacy, now.minusSeconds(10)))
        assertNotNull(afterView(legacy, item.messageAt.minusSeconds(1)))
    }

    @Test fun equivalentOffsetsDeduplicateAndNewActivityCanBeOffered() {
        val revision = detect(session)!!.revision
        fun ignored(activity: String) = detector.detect(spaces, mapOf("a" to listOf(session.copy(lastActiveAt = activity))), setOf(revision))
        assertNull(ignored(" 2026-12-30T12:00:00.000+0800 "))
        assertNull(ignored("2026-12-29T23:00:00-05:00"))
        assertNotNull(ignored(now.minusSeconds(1).toString()))
        assertEquals(now.minusSeconds(120), detect(session.copy(lastActiveAt = "invalid"))!!.revision.lastActiveAt)
        val legacy = session.copy(name = "", latestMessage = null, lastMessagePreview = "**旧版** 摘要")
        assertEquals("旧版 摘要", detect(legacy)!!.title)
        assertNull(detect(legacy.copy(lastActiveAt = "not iso")))
        assertNull(detect(legacy.copy(lastActiveAt = null)))
    }

    @Test fun emptyInactiveAndUnsafeFocusDoNotInterrupt() {
        val sessions = mapOf("a" to listOf(session))
        assertNull(detector.detect(emptyList(), sessions))
        assertNull(detector.detect(spaces, emptyMap()))
        assertNull(detect(session.copy(latestMessage = null)))
        assertNull(detect(session.copy(status = "DELETED")))
        assertNull(detect(session.copy(id = "")))
        for (focus in listOf(HandoffFocus(typing = true), HandoffFocus(recording = true), HandoffFocus(inVault = true))) {
            assertNull(detector.detect(spaces, sessions, focus = focus))
        }
        assertNotNull(detector.detect(spaces, sessions))
    }

    @Test fun replyUsesIngestionOrderAcrossClockSkewAndFallsBackForLegacyReplies() {
        val previous = ChatMessage("20", "a", "assistant", "AI", "旧", now.toString(), true, ingestSequence = 20)
        val newest = previous.copy(id = "21", content = "新", timestamp = now.minusSeconds(10).toString(), ingestSequence = 21)
        val queued = previous.copy(id = "22", isFromMe = false, sender = "person", deliveryStatus = "queued", ingestSequence = 22)
        assertEquals(newest, CarSessionHandoffDetector.latestTimelineMessage(listOf(newest, previous, queued)))
        assertEquals(queued.copy(deliveryStatus = null), CarSessionHandoffDetector.latestTimelineMessage(
            listOf(newest, previous, queued.copy(deliveryStatus = null))))
        assertNull(CarSessionHandoffDetector.latestTimelineMessage(listOf(queued)))
        val notice = previous.copy(sourceKind = "provider_fallback_notice", ingestSequence = 22)
        val prompt = previous.copy(sourceKind = "user_command", ingestSequence = null)
        assertEquals(newest, CarSessionHandoffDetector.latestReply(listOf(previous, newest, notice, prompt)))
        assertEquals(newest, CarSessionHandoffDetector.latestReply(listOf(newest, previous)))
        val tied = newest.copy(timestamp = previous.timestamp)
        assertEquals(tied, CarSessionHandoffDetector.latestReply(listOf(tied, previous)))

        val legacy = previous.copy(ingestSequence = null)
        assertEquals(legacy, CarSessionHandoffDetector.latestReply(listOf(legacy, newest)))
        assertEquals(previous, CarSessionHandoffDetector.latestReply(listOf(previous, newest.copy(ingestSequence = null))))
        val last = tied.copy(ingestSequence = null)
        assertEquals(last, CarSessionHandoffDetector.latestReply(listOf(legacy, last)))
    }

    @Test fun onlyLatestAssistantReplyIsReadableEvenIfUserOrNoticeIsLast() {
        val reply = ChatMessage("1", "a", "assistant", "AI", "**结果**\n```\nsecret\n```", now.minusSeconds(1).toString(), true)
        val excluded = listOf(reply.copy(sender = "user", isFromMe = false), reply.copy(sender = "system"),
            reply.copy(sourceKind = "provider_fallback_notice"), reply.copy(sourceKind = "scheduled_task_prompt"),
            reply.copy(sourceKind = "user_command"))
        assertNull(CarSessionHandoffDetector.latestReply(excluded))
        excluded.forEach { assertNull(CarSessionHandoffDetector.speechText(it)) }
        val earlier = reply.copy(timestamp = now.minusSeconds(60).toString())
        assertEquals(reply, CarSessionHandoffDetector.latestReply(listOf(reply, earlier) + excluded))
        assertEquals("结果", CarSessionHandoffDetector.speechText(reply))
        assertNull(CarSessionHandoffDetector.speechText(reply.copy(content = "```\nsecret\n```")))
    }
}
