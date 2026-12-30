package io.happyclaw.android

import io.happyclaw.domain.PreviewRole
import io.happyclaw.kit.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SessionCacheTest {
    private val key = "ws#agent:s"
    private val message = ChatMessage("m", key, "u", "user", "committed", "2026-12-06T00:01:00Z")
    private val chat = ChatSessionState(messages = listOf(message))

    @Test fun deltasStepsDraftAndContextReuseTheSameSidebarProjection() = runTest {
        var state = AppState(data = StateSnapshot(selectedWorkspaceJid = "ws", selectedSessionId = "s"))
        val store = WorkflowStore({ null }, { backgroundScope }, { state }, { state = it(state) }, {})
        store.handle(HappyClawSocketEvent.NewMessage(key, message))
        val committed = state.workflow.sessionSummaries
        store.handle(HappyClawSocketEvent.RunStarted(key, "r"))
        val running = state.workflow.sessionSummaries
        assertNotSame(committed, running)
        assertTrue(running.getValue(key).streaming)
        val lru = state.workflow.sessionOrder
        store.draft("draft")
        store.handle(HappyClawSocketEvent.ContextUpdated(key, ContextUsage(1, 2, 50.0)))
        store.handle(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "stream")))
        store.handle(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("tool_use_start", toolName = "tool", toolUseId = "id")))
        assertEquals("stream", state.activeChat().partial)
        assertTrue(state.activeChat().steps.isNotEmpty())
        assertSame(running, state.workflow.sessionSummaries)
        assertSame(lru, state.workflow.sessionOrder)
        assertEquals("committed", running.getValue(key).preview)
        store.handle(HappyClawSocketEvent.RunFinished(key, "r"))
        assertNotSame(running, state.workflow.sessionSummaries)
        assertFalse(state.workflow.sessionSummaries.getValue(key).streaming)
        assertEquals("stream", state.workflow.sessionSummaries.getValue(key).preview)
    }

    @Test fun projectionRespectsHiddenMessagesGroupedAutomationAndNewerServerMetadata() {
        val prompt = message.copy(sender = "automation", turnId = "turn")
        val answer = message.copy(id = "reply", isFromMe = true, turnId = "turn", content = "x".repeat(4096))
        val hidden = message.copy(id = "z", deliveryStatus = "queued")
        val summary = ChatSessionState(messages = listOf(prompt, answer, hidden)).summary()
        val session = SessionInfo("s", "renamed", pinnedAt = "now")
        val projected = session.project(summary, "running")
        assertEquals("reply", summary.messageId)
        assertEquals(512, projected.lastMessagePreview!!.length)
        assertEquals(PreviewRole.Automation, projected.rowRole(summary))
        assertTrue(projected.isPinned && projected.isRunning)
        assertEquals("renamed", projected.name)
        val newer = session.copy(lastActiveAt = "2026-12-07T00:00:00Z", lastMessagePreview = "server")
        assertEquals(newer, newer.project(summary, null))
        assertFalse(newer.rowRole(summary) == PreviewRole.Automation)
        assertNull(ChatSessionState(messages = listOf(hidden)).summary().timestamp)
    }

    @Test fun traceHitRefreshesSessionLruAndEvictionKeepsOnlyThePreview() {
        val keys = listOf("ws#agent:a", "ws#agent:b", "ws#agent:c")
        var state = AppState()
        for (id in keys) state = state.cacheSession(id, chat, mapOf("$id:t" to TurnTraceData("t")))
        state = state.limitSessions(touched = keys.first(), budget = SessionBudget(sessions = 2))
        assertEquals(listOf(keys.last(), keys.first()), state.workflow.sessionOrder)
        assertFalse(keys[1] in state.workflow.chats)
        assertFalse("${keys[1]}:t" in state.workflow.traces)
        assertEquals("committed", state.workflow.sessionSummaries[keys[1]]?.preview)
        val limited = state.limitSessions(budget = SessionBudget(traces = 1))
        assertEquals(setOf("${keys.first()}:t"), limited.workflow.traces.keys)
    }

    @Test fun metadataCannotOverwriteAnEvictedPreviewAndDeletionStillInvalidatesIt() = runTest {
        var state = AppState().cacheSession(key, chat).limitSessions(trim = true)
        val store = WorkflowStore({ null }, { backgroundScope }, { state }, { state = it(state) }, {})
        val summaries = state.workflow.sessionSummaries
        store.handle(HappyClawSocketEvent.ContextUpdated(key, ContextUsage(1, 2, 50.0)))
        store.handle(HappyClawSocketEvent.MessageTrace(key, "m", "turn"))
        store.handle(HappyClawSocketEvent.MessageDeleted(key, "unrelated"))
        assertSame(summaries, state.workflow.sessionSummaries)
        store.trimMemory()
        store.handle(HappyClawSocketEvent.MessageDeleted(key, "m"))
        assertFalse(key in state.workflow.sessionSummaries)
        assertTrue(state.workflow.chats.isEmpty())
    }

    @Test fun deletingQuestionAndPreviewIsIndependentBeforeAndAfterEviction() = runTest {
        val ask = StreamingStep("q", StepKind.tool, toolName = "AskUserQuestion",
            questions = listOf(StepQuestion("Which?", options = listOf("A", "B"))))
        val source = message.copy(id = "first", isFromMe = true, turnId = "t", hasTrace = true)
        val preview = message.copy(id = "last", isFromMe = true, timestamp = "2026-12-06T00:02:00Z")
        val initial = AppState().cacheSession(key, ChatSessionState(messages = listOf(source, preview)),
            mapOf("$key:t" to TurnTraceData("t", steps = listOf(ask))))
        val lru = initial.cacheSession("other", chat).limitSessions(budget = SessionBudget(sessions = 1))
        for (start in listOf(initial, lru, initial.limitSessions(trim = true))) {
            for (deleted in listOf(source, preview)) {
                var state = start
                val store = WorkflowStore({ null }, { backgroundScope }, { state }, { state = it(state) }, {})
                fun questions() = state.inboxItems().filter { it.kind == InboxKind.question }.map { it.title }
                assertEquals(start === initial, key in state.workflow.chats)
                assertEquals("last", state.workflow.sessionSummaries[key]?.messageId)
                assertEquals(listOf("Which?"), questions())
                repeat(2) { store.handle(HappyClawSocketEvent.MessageDeleted(key, deleted.id)) }
                assertEquals(if (deleted == source) emptyList() else listOf("Which?"), questions())
                assertEquals(deleted != preview, state.workflow.sessionSummaries[key]?.messageId == "last")
                store.handle(HappyClawSocketEvent.MessageDeleted(key, if (deleted == source) preview.id else source.id))
                assertTrue(questions().isEmpty())
                assertNull(state.workflow.sessionSummaries[key]?.messageId)
                assertEquals(start === initial, key in state.workflow.chats)
            }
        }
    }

    @Test fun evictedInlineQuestionKeepsBoundedTextAndSharesDeletionWithItsOwnPreview() = runTest {
        val text = "q".repeat(2048)
        val ask = StreamingStep("q", StepKind.tool, toolName = "AskUserQuestion",
            questions = listOf(StepQuestion(text, options = listOf("A", "B"))))
        val source = message.copy(isFromMe = true, steps = listOf(ask))
        var state = AppState().cacheSession(key, ChatSessionState(messages = listOf(source))).limitSessions(trim = true)
        val store = WorkflowStore({ null }, { backgroundScope }, { state }, { state = it(state) }, {})
        assertEquals(text.take(512), state.inboxItems().single().title)
        store.handle(HappyClawSocketEvent.ContextUpdated(key, ContextUsage(1, 2, 50.0)))
        store.handle(HappyClawSocketEvent.MessageDeleted(key, "unrelated"))
        assertEquals(text.take(512), state.inboxItems().single().title)
        store.handle(HappyClawSocketEvent.MessageDeleted(key, source.id))
        assertTrue(state.inboxItems().isEmpty())
        assertFalse(key in state.workflow.sessionSummaries)
    }

    @Test fun delayedTraceDoesNotReinsertAnEvictedChatOrDisplaceAnotherTimeline() = runTest {
        var state = AppState().cacheSession(key, chat)
        repeat(SessionBudget().sessions) { state = state.cacheSession("other$it", chat) }
        assertFalse(key in state.workflow.chats)
        val before = state.workflow
        val store = WorkflowStore({ null }, { backgroundScope }, { state }, { state = it(state) }, {})
        store.handle(HappyClawSocketEvent.MessageTrace(key, message.id, "late"))
        assertSame(before.chats, state.workflow.chats)
        assertSame(before.sessionOrder, state.workflow.sessionOrder)
    }

    @Test fun byteBudgetIncludesBase64QueuedImagesAndTracePayloadsAtTheBoundary() {
        val attachment = MessageAttachment(data = "a".repeat(1000))
        val withImage = chat.copy(messages = listOf(message.copy(attachments = listOf(attachment))))
        val withQueue = chat.copy(followUps = listOf(QueuedFollowUp("q", attachments = listOf(attachment))))
        for (entry in listOf(withImage, withQueue)) {
            assertTrue(entry.retainedBytes >= chat.retainedBytes + 2000)
            val state = AppState().cacheSession(key, entry)
            assertTrue(key in state.limitSessions(budget = SessionBudget(bytes = entry.retainedBytes)).workflow.chats)
            assertTrue(state.limitSessions(budget = SessionBudget(bytes = entry.retainedBytes - 1)).workflow.chats.isEmpty())
        }
        val trace = TurnTraceData("t", trace = listOf(TurnTraceEventRecord(detail = "d".repeat(3000))))
        val state = AppState().cacheSession(key, chat, mapOf("$key:t" to trace))
        assertTrue(state.limitSessions(budget = SessionBudget(bytes = 5000)).workflow.traces.isEmpty())
    }

    @Test fun trimProtectsActiveDraftImageSendAndRunningSessionsAndReleasesIdleHistory() {
        val protected = mapOf(key to chat, "draft" to chat.copy(draft = " "),
            "image" to chat.copy(images = listOf(OutgoingImageAttachment(data = "abc"))),
            "sending" to chat.copy(sending = true), "stream" to chat.copy(streaming = true),
            "run" to chat.copy(runId = "r"), "runner" to chat, "ws#agent:busy" to chat)
        val chats = protected + ("idle" to chat)
        val state = AppState(data = StateSnapshot(selectedWorkspaceJid = "ws", selectedSessionId = "s",
            sessionsByWorkspace = mapOf("ws" to listOf(SessionInfo("busy", "Busy", status = "running")))),
            workflow = WorkflowState(chats = chats, runnerStates = mapOf("runner" to "running"),
                traces = chats.keys.associate { "$it:t" to TurnTraceData("t") }))
        val trimmed = state.limitSessions(trim = true)
        assertEquals(protected, trimmed.workflow.chats)
        assertEquals(protected.keys.map { "$it:t" }.toSet(), trimmed.workflow.traces.keys)
        assertEquals(trimmed.workflow.chats, trimmed.limitSessions(trim = true).workflow.chats)
        assertEquals(chats, state.copy(isDemo = true).limitSessions(trim = true).workflow.chats)
    }

    @Test fun tracesWithEmptyOrMismatchedTurnIdEvictWithSessionAndRemovedSessionDoesNotConsumeBudget() {
        val a = "ws#agent:a"
        val b = "ws#agent:b"
        val state = AppState()
            .cacheSession(a, chat, mapOf("$a:req-1" to TurnTraceData(""), "$a:req-2" to TurnTraceData("server-turn")))
            .cacheSession(b, chat, mapOf("$b:t" to TurnTraceData("t")))
        val evictedByLru = state.limitSessions(budget = SessionBudget(sessions = 1))
        assertEquals(setOf(b), evictedByLru.workflow.chats.keys)
        assertEquals(setOf("$b:t"), evictedByLru.workflow.traces.keys)
        val afterRemove = state.limitSessions(budget = SessionBudget(sessions = 1), removed = b)
        assertEquals(setOf(a), afterRemove.workflow.chats.keys)
        assertEquals(setOf("$a:req-1", "$a:req-2"), afterRemove.workflow.traces.keys)
        val afterRemoveA = state.limitSessions(budget = SessionBudget(sessions = 1), removed = a)
        assertEquals(setOf(b), afterRemoveA.workflow.chats.keys)
        assertEquals(setOf("$b:t"), afterRemoveA.workflow.traces.keys)
    }
}
