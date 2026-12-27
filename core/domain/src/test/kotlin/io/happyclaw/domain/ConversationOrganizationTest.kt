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

    @Test fun sessionBucketHeaderOmitsWorkspacePrefixInsideWorkspaceSection() {
        assertEquals("置顶", sessionBucketHeader("置顶", "HappyClaw Home"))
        assertEquals("今天", sessionBucketHeader("今天", "HappyClaw Home", crossWorkspaceMixed = false))
        assertEquals("HappyClaw Home · 今天", sessionBucketHeader("今天", "HappyClaw Home", crossWorkspaceMixed = true))
        assertEquals("今天", sessionBucketHeader("今天", "   ", crossWorkspaceMixed = true))
        assertEquals("今天", sessionBucketHeader("今天", null, crossWorkspaceMixed = true))
    }

    @Test fun sessionAvatarAndTitleAvoidsDuplicateLeadingEmoji() {
        assertEquals(SessionAvatarAndTitle("📋", "今日计划"), sessionAvatarAndTitle("📋 今日计划"))
        assertEquals(SessionAvatarAndTitle("📋", "今日计划"), sessionAvatarAndTitle("📋今日计划"))
        assertEquals(SessionAvatarAndTitle("👩‍💻", "开发"), sessionAvatarAndTitle("👩‍💻 开发"))
        assertEquals(SessionAvatarAndTitle("🇺🇸", "市场"), sessionAvatarAndTitle("🇺🇸 市场"))
        assertEquals(SessionAvatarAndTitle("1️⃣", "第一步"), sessionAvatarAndTitle("1️⃣ 第一步"))
        assertEquals(SessionAvatarAndTitle("#️⃣", "标签"), sessionAvatarAndTitle("#️⃣ 标签"))
        assertEquals(SessionAvatarAndTitle("☀️", "晨报"), sessionAvatarAndTitle("☀️ 晨报"))
        assertEquals(SessionAvatarAndTitle("❤️", "收藏"), sessionAvatarAndTitle("❤️ 收藏"))
        assertEquals(SessionAvatarAndTitle("©️", "版权"), sessionAvatarAndTitle("©️ 版权"))
        assertEquals(SessionAvatarAndTitle("👍🏻", "好评"), sessionAvatarAndTitle("👍🏻 好评"))
        assertEquals(SessionAvatarAndTitle("☝🏻", "提示"), sessionAvatarAndTitle("☝🏻 提示"))
        assertEquals(SessionAvatarAndTitle("❤️‍🔥", "热情"), sessionAvatarAndTitle("❤️‍🔥 热情"))
        val englandFlag = String(intArrayOf(0x1F3F4, 0xE0067, 0xE0062, 0xE0065, 0xE006E, 0xE0067, 0xE007F), 0, 7)
        assertEquals(SessionAvatarAndTitle(englandFlag, "英格兰"), sessionAvatarAndTitle("$englandFlag 英格兰"))
        assertEquals(SessionAvatarAndTitle("📋", "今日计划 🎯"), sessionAvatarAndTitle("📋 今日计划 🎯"))
        // Default Emoji_Presentation characters across BMP blocks (e.g. U+2B1B/U+2B1C, U+231A, U+2615, U+2705).
        assertEquals(SessionAvatarAndTitle("⬛", "项目"), sessionAvatarAndTitle("⬛ 项目"))
        assertEquals(SessionAvatarAndTitle("⬜", "清单"), sessionAvatarAndTitle("⬜ 清单"))
        assertEquals(SessionAvatarAndTitle("⭐", "收藏"), sessionAvatarAndTitle("⭐ 收藏"))
        assertEquals(SessionAvatarAndTitle("⌚", "日程"), sessionAvatarAndTitle("⌚ 日程"))
        assertEquals(SessionAvatarAndTitle("⏰", "提醒"), sessionAvatarAndTitle("⏰ 提醒"))
        assertEquals(SessionAvatarAndTitle("☕", "休息"), sessionAvatarAndTitle("☕ 休息"))
        assertEquals(SessionAvatarAndTitle("⚡", "提速"), sessionAvatarAndTitle("⚡ 提速"))
        assertEquals(SessionAvatarAndTitle("✅", "完成"), sessionAvatarAndTitle("✅ 完成"))
        // Unicode 16.0 Emoji_Presentation addition U+1FABE (leafless tree) between U+1FABD and U+1FABF.
        assertEquals(SessionAvatarAndTitle("🪾", "冬季计划"), sessionAvatarAndTitle("🪾 冬季计划"))
        // Emoji-only titles stay visible in the title without duplicating the emoji in the avatar.
        assertEquals(SessionAvatarAndTitle("✦", "📋"), sessionAvatarAndTitle("📋"))
        assertEquals(SessionAvatarAndTitle("✦", "📋"), sessionAvatarAndTitle("  📋  "))
        assertEquals(SessionAvatarAndTitle("✦", "⬛"), sessionAvatarAndTitle("⬛"))
        assertEquals(SessionAvatarAndTitle("✦", "🪾"), sessionAvatarAndTitle("🪾"))
        // Automation rows show a bolt icon instead of the monogram, so the title keeps its emoji.
        assertEquals(SessionAvatarAndTitle("📋", "📋 今日计划"), sessionAvatarAndTitle("📋 今日计划", avatarShowsMonogram = false))
        // Non-emoji titles preserve their full title and take the leading monogram.
        assertEquals(SessionAvatarAndTitle("主", "主对话 · 架构设计与联调"), sessionAvatarAndTitle("主对话 · 架构设计与联调"))
        assertEquals(SessionAvatarAndTitle("上", "上周接口整理"), sessionAvatarAndTitle("上周接口整理"))
        assertEquals(SessionAvatarAndTitle("H", "hello world"), sessionAvatarAndTitle("hello world"))
        assertEquals(SessionAvatarAndTitle("1", "123 测试"), sessionAvatarAndTitle("123 测试"))
        assertEquals(SessionAvatarAndTitle("✦", ""), sessionAvatarAndTitle("   "))
    }

    @Test fun sessionAvatarAndTitleRecognizesUnicode17EmojiWithoutStrippingUnassignedNeighbors() {
        for (cp in listOf(0x1F6D8, 0x1FA8A, 0x1FA8E, 0x1FAC8, 0x1FACD, 0x1FAEA, 0x1FAEF)) {
            val emoji = String(Character.toChars(cp))
            assertEquals("U+${cp.toString(16)}", SessionAvatarAndTitle(emoji, "计划"), sessionAvatarAndTitle("$emoji 计划"))
            assertEquals(SessionAvatarAndTitle("✦", emoji), sessionAvatarAndTitle(emoji))
        }
        for (cp in listOf(0x1F6D9, 0x1FA8B, 0x1FA8D, 0x1FAC7, 0x1FAC9, 0x1FACC, 0x1FAEB, 0x1FAEE)) {
            val title = String(Character.toChars(cp)) + " 计划"
            assertEquals("U+${cp.toString(16)}", title, sessionAvatarAndTitle(title).displayTitle)
        }
    }

    @Test fun sessionAvatarAndTitlePreservesNonEmojiSymbolsAndInvalidSequences() {
        // Non-emoji Dingbats / Misc Symbols / supplementary symbols must never be stripped.
        assertEquals(SessionAvatarAndTitle("❶", "❶ 方案"), sessionAvatarAndTitle("❶ 方案"))
        assertEquals(SessionAvatarAndTitle("★", "★ 重点"), sessionAvatarAndTitle("★ 重点"))
        assertEquals(SessionAvatarAndTitle("✓", "✓ 完成"), sessionAvatarAndTitle("✓ 完成"))
        assertEquals(SessionAvatarAndTitle("🂡", "🂡 扑克"), sessionAvatarAndTitle("🂡 扑克"))
        assertEquals(SessionAvatarAndTitle("🄐", "🄐 编号"), sessionAvatarAndTitle("🄐 编号"))
        // Text-presentation emoji without U+FE0F and explicit VS15 text presentation keep full title.
        assertEquals(SessionAvatarAndTitle("\u2600", "\u2600 晨报"), sessionAvatarAndTitle("\u2600 晨报"))
        assertEquals(SessionAvatarAndTitle("\u2764", "\u2764 收藏"), sessionAvatarAndTitle("\u2764 收藏"))
        assertEquals(SessionAvatarAndTitle("\u2B1B\uFE0E", "\u2B1B\uFE0E 项目"), sessionAvatarAndTitle("\u2B1B\uFE0E 项目"))
        // Invalid modifier / variation / keycap / ZWJ sequences are not treated as emoji.
        assertEquals(SessionAvatarAndTitle("A\uFE0F", "A\uFE0F 方案"), sessionAvatarAndTitle("A\uFE0F 方案"))
        assertEquals(SessionAvatarAndTitle("❶\uFE0F", "❶\uFE0F 方案"), sessionAvatarAndTitle("❶\uFE0F 方案"))
        assertEquals(SessionAvatarAndTitle("1\uFE0F", "1\uFE0F 方案"), sessionAvatarAndTitle("1\uFE0F 方案"))
        assertEquals(SessionAvatarAndTitle("A\u20E3", "A\u20E3 方案"), sessionAvatarAndTitle("A\u20E3 方案"))
        assertEquals(SessionAvatarAndTitle("A\u200DB", "A\u200DB 方案"), sessionAvatarAndTitle("A\u200DB 方案"))
        assertEquals(SessionAvatarAndTitle("👩\u200D", "👩\u200D 开发"), sessionAvatarAndTitle("👩\u200D 开发"))
        assertEquals(SessionAvatarAndTitle("👩\u200DB", "👩\u200DB 方案"), sessionAvatarAndTitle("👩\u200DB 方案"))
        assertEquals(SessionAvatarAndTitle("A", "A\uD83C\uDFFB 方案"), sessionAvatarAndTitle("A\uD83C\uDFFB 方案"))
    }
}
