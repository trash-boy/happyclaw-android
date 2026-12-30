package io.happyclaw.android

import io.happyclaw.domain.*
import io.happyclaw.kit.*
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

// Synchronous test actions simulate a fresh render. Delayed callback tests retain the bound composer.
internal fun WorkflowStore.draft(text: String) = composer().draft(text)
internal fun WorkflowStore.removeImage(id: String) = composer().removeImage(id)
internal fun WorkflowStore.mode(mode: FollowUpMode) = composer().mode(mode)
internal fun WorkflowStore.send(override: String? = null) = composer().send(override)

/** Ports the Apple AppStore chat/follow-up/pagination race cases through the real Android store. */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkflowStoreTest {
    private val stores = mutableListOf<AppStore>()
    private val api by lazy { WorkflowFake() }
    private val events = MutableSharedFlow<HappyClawSocketEvent>()
    private val credentials = MemoryCredentials()
    private val snapshots = MemorySnapshots()
    private val network = MutableStateFlow(false)
    private val ws = "web:main"
    private val key = "$ws#agent:s1"
    private val expectedStreamWindowMs = if (BuildConfig.JITUO) 150L else 50L
    private fun TestScope.store(): AppStore = AppStore(credentials, MemoryAppearance(), { _, _ -> api }, snapshots,
        socketFactory = { object : AppSocket { override val events = this@WorkflowStoreTest.events; override fun close() {} } },
        scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), autoRestore = false,
        networkMonitor = object : NetworkMonitor { override val available = network }, streamClock = { testScheduler.currentTime },
        text = { when (it) {
            R.string.demo_reply_request -> "%s"
            R.string.send_unconfirmed -> "unconfirmed"
            R.string.request_failed -> "failed"
            else -> "Demo"
        } },
    ).also { stores += it }
    private suspend fun TestScope.live(): AppStore { val s = store(); s.signIn("https://claw.example", "alice", "pw"); advanceUntilIdle(); return s }
    private fun AppStore.chat(k: String = key) = state.value.workflow.chats[k] ?: ChatSessionState()
    private fun msg(id: String, minute: Int, content: String = id, assistant: Boolean = false, turn: String? = null, source: String? = null) = ChatMessage(id, key, if (assistant) "assistant" else "u", "name", content, "2026-12-06T00:${minute.toString().padStart(2, '0')}:00Z", assistant, turnId = turn, sourceKind = source)
    private fun AppStore.event(event: HappyClawSocketEvent) = workflows.handle(event)
    private fun AppStore.delta(type: String, text: String? = null, k: String = key) = event(HappyClawSocketEvent.StreamEvent(k, StreamEventPayload(type, text = text)))
    @After fun close() { stores.forEach { it.close() } }

    @Test fun quickCommandsFillNewAndExistingSessionsWithoutSendingOrDiscardingInput() = runTest {
        var state = AppState(data = StateSnapshot(selectedWorkspaceJid = ws), offline = true)
        val store = WorkflowStore({ null }, { backgroundScope }, { state }, { state = it(state) }, {})
        val target = state.composerKey()!!
        store.fillQuickCommand(target, store.generation, "今日晨报")
        store.fillQuickCommand(target, store.generation, "今日晨报")
        assertEquals(ChatSessionState(draft = "今日晨报"), state.activeChat())
        state = state.copy(data = state.data.copy(selectedSessionId = "s1"))
        store.draft("已有草稿")
        store.addImage(OutgoingImageAttachment(data = "data"))
        val before = state.activeChat()
        store.fillQuickCommand(key, store.generation, "查询待办")
        advanceUntilIdle()
        assertEquals(before.copy(draft = "已有草稿\n查询待办"), state.activeChat())
        assertEquals("今日晨报", state.workflow.chats.getValue(target).draft)
    }

    @Test fun quickCommandsIgnoreStaleClicksAndOnlyApplyToIdleEmptyTimelines() = runTest {
        var state = AppState(data = StateSnapshot(selectedWorkspaceJid = ws, selectedSessionId = "s1"))
        val store = WorkflowStore({ null }, { backgroundScope }, { state }, { state = it(state) }, {})
        val generation = store.generation
        store.fillQuickCommand(null, generation, "missing")
        store.fillQuickCommand(key, generation, "  \n")
        store.fillQuickCommand("$ws#draft", generation, "stale session")
        store.reset()
        store.fillQuickCommand(key, generation, "stale account")
        assertTrue(state.workflow.chats.isEmpty())
        val empty = ChatSessionState(draft = "keep")
        assertTrue(empty.canUseQuickCommands())
        for (busy in listOf(empty.copy(loading = true), empty.copy(streaming = true), empty.copy(sending = true),
            empty.copy(partial = "pending"), empty.copy(hasMore = true), empty.copy(messages = listOf(msg("human", 1))))) {
            state = state.copy(workflow = WorkflowState(chats = mapOf(key to busy)))
            assertFalse(busy.canUseQuickCommands())
            store.fillQuickCommand(key, store.generation, "too late")
            assertEquals(busy, state.activeChat())
        }
    }

    @Test fun dictationAppendsToCurrentDraftWithoutSubmitting() = runTest {
        val s = live()
        s.workflows.draft("第一句")
        val before = s.chat()
        assertTrue(s.workflows.appendDictation(key, s.workflows.generation, "  第二句  "))
        advanceUntilIdle()
        assertEquals(before.copy(draft = "第一句 第二句"), s.chat())
    }

    @Test fun dictationRejectsBlankStaleOrMisdirectedResults() = runTest {
        val s = live()
        val generation = s.workflows.generation
        val before = s.chat()
        assertFalse(s.workflows.appendDictation(key, generation, "   "))
        assertFalse(s.workflows.appendDictation("$ws#agent:s2", generation, "别的会话"))
        s.workflows.reset()
        assertFalse(s.workflows.appendDictation(key, generation, "旧账号"))
        assertEquals(before, s.chat())
    }

    @Test fun onlySuccessfulLatestPageMarksCachedTimelineFresh() = runTest {
        var state = AppState(workflow = WorkflowState(chats = mapOf(key to ChatSessionState(
            messages = listOf(msg("cached", 5)), hasMore = true))))
        val workflow = WorkflowStore({ api }, { backgroundScope }, { state }, { state = it(state) }, {})
        fun current() = state.workflow.chats.getValue(key)
        assertFalse(current().latestPageLoaded)
        api.older = HappyClawApiClient.MessagesPage(listOf(msg("older", 1)), true)
        workflow.loadSession(key, older = true)!!.join()
        assertFalse("Pagination cannot complete initial positioning", current().latestPageLoaded)
        api.beforeMessages = { throw IOException("offline") }
        workflow.loadSession(key)!!.join()
        assertFalse("A failed refresh is still cached", current().latestPageLoaded)
        val gate = CompletableDeferred<Unit>()
        api.beforeMessages = { gate.await() }
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("latest", 6)), true)
        val refresh = workflow.loadSession(key)!!
        assertTrue(current().loading)
        assertFalse(current().latestPageLoaded)
        gate.complete(Unit)
        refresh.join()
        assertTrue(current().latestPageLoaded)
        assertEquals("latest", current().messages.last().id)
    }

    @Test fun chatLoadingResetsAfterSuccessFailureAndCancellationAndCanRetry() = runTest {
        val s = live()
        for (outcome in listOf("success", "failure", "cancel", "cancel-before-dispatch")) {
            val gate = CompletableDeferred<Unit>()
            api.beforeMessages = { gate.await(); if (outcome == "failure") throw IOException() }
            val job = s.workflows.loadSession()!!
            assertTrue(s.chat().loading)
            if (outcome == "cancel-before-dispatch") job.cancel()
            else { runCurrent(); if (outcome == "cancel") job.cancel() else gate.complete(Unit) }
            advanceUntilIdle()
            assertFalse(outcome, s.chat().loading)
        }
        api.beforeMessages = {}; s.workflows.loadSession(); advanceUntilIdle()
        assertFalse(s.chat().loading)
    }

    @Test fun slowFilesCoalesceRunFinishedDelayedCheckAndGapsIntoOneLatestPage() = runTest {
        val s = live()
        val before = api.messageCalls
        val files = CompletableDeferred<Unit>()
        var fileCalls = 0
        api.beforeFiles = { fileCalls++; files.await() }
        api.beforeSkills = { throw IOException("skills unavailable") }
        val prompt = msg("prompt", 1)
        api.page = HappyClawApiClient.MessagesPage(listOf(prompt), false)
        s.event(HappyClawSocketEvent.Connected)
        assertEquals(listOf(prompt), s.chat().messages)
        assertTrue(s.chat().loading)
        assertEquals(1, fileCalls)

        s.event(HappyClawSocketEvent.RunStarted(key, "r"))
        s.delta("text_delta", "answer")
        s.event(HappyClawSocketEvent.RunFinished(key, "r"))
        assertEquals("reply-r", s.chat().messages.last().id)
        repeat(12) {
            s.event(HappyClawSocketEvent.Resumed(it, true))
            s.event(HappyClawSocketEvent.RunFinished(key, "r"))
        }
        advanceTimeBy(1_000); runCurrent()
        assertEquals(before + 1, api.messageCalls)
        val reply = msg("db", 2, "answer", true, "r", "sdk_final")
        api.page = HappyClawApiClient.MessagesPage(listOf(prompt, reply), false)
        files.complete(Unit); advanceUntilIdle()

        assertEquals(before + 2, api.messageCalls)
        assertEquals(1, fileCalls)
        assertEquals("skills unavailable", s.chat().error)
        assertEquals(listOf("prompt", "db"), s.chat().messages.map { it.id })
        assertEquals(1, s.chat().messages.count { it.content == "answer" })
        assertFalse(s.chat().loading)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(before + 2, api.messageCalls)
    }

    @Test fun duplicateLoadsAndIdleSnapshotsDoNotEnqueueHistory() = runTest {
        val s = live()
        val before = api.messageCalls
        val gate = CompletableDeferred<Unit>()
        api.beforeMessages = { gate.await() }
        s.workflows.loadSession()
        repeat(5) {
            assertNull(s.workflows.loadSession())
            assertNull(s.workflows.loadSession(older = true))
            s.event(HappyClawSocketEvent.Connected)
            s.event(HappyClawSocketEvent.Resumed(it, false))
            s.event(HappyClawSocketEvent.ActiveRunSnapshot(emptyList(), emptyList()))
        }
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(before + 1, api.messageCalls)
        assertFalse(s.chat().loading)
        s.event(HappyClawSocketEvent.Resumed(0, true)); advanceUntilIdle()
        assertEquals(before + 2, api.messageCalls)
    }

    @Test fun delayedRunCheckStillFindsReplyWhenImmediateRefreshWasTooEarly() = runTest {
        val s = live()
        val before = api.messageCalls
        val skills = CompletableDeferred<Unit>()
        api.beforeSkills = { skills.await() }
        s.event(HappyClawSocketEvent.RunFinished(key, "run"))
        advanceTimeBy(701); runCurrent()
        assertEquals(before + 1, api.messageCalls)
        assertTrue(s.chat().messages.isEmpty())
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("persisted", 2, assistant = true)), false)
        skills.complete(Unit); advanceUntilIdle()
        assertEquals("persisted", s.chat().messages.single().id)
        assertEquals(before + 2, api.messageCalls)
    }

    @Test fun failedLoadDrainsOnceAndGapsDuringThatRequestGetOneMorePage() = runTest {
        val s = live()
        val before = api.messageCalls
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        api.beforeMessages = {
            when (api.messageCalls - before) {
                1 -> { first.await(); throw IOException("first page failed") }
                2 -> second.await()
                else -> Unit
            }
        }
        s.workflows.loadSession()
        repeat(4) { s.event(HappyClawSocketEvent.Resumed(0, true)) }
        first.complete(Unit); runCurrent()
        assertTrue(s.chat().loading)
        assertEquals(before + 2, api.messageCalls)
        repeat(4) { s.event(HappyClawSocketEvent.Resumed(0, true)) }
        second.complete(Unit); advanceUntilIdle()
        assertEquals(before + 3, api.messageCalls)
        assertFalse(s.chat().loading)
        assertNull(s.chat().error)
        assertTrue(s.chat().messages.isEmpty())
    }

    @Test fun renameSessionMirrorsSwiftTrimmingLimitAndOnlyCommitsAfterSuccess() = runTest {
        val s = live()
        val session = s.state.value.data.sessionsByWorkspace[ws]!!.first()
        s.workflows.renameSession(ws, session, "  " + "新".repeat(45) + "  "); advanceUntilIdle()
        assertEquals("新".repeat(40), api.renamed)
        assertEquals("新".repeat(40), s.state.value.data.sessionsByWorkspace[ws]!!.first().name)
        api.mutationError = IOException()
        s.workflows.renameSession(ws, session, "failed"); advanceUntilIdle()
        assertEquals("新".repeat(40), s.state.value.data.sessionsByWorkspace[ws]!!.first().name)
        assertTrue(s.state.value.workflow.busy.isEmpty())
        s.enterDemoMode(); advanceUntilIdle()
        val demoWs = s.state.value.data.workspaces.first().jid
        val demoSession = s.state.value.data.sessionsByWorkspace[demoWs]!!.first()
        s.workflows.renameSession(demoWs, demoSession, " 离线名称 "); advanceUntilIdle()
        assertEquals("离线名称", s.state.value.data.sessionsByWorkspace[demoWs]!!.first().name)
    }

    @Test fun socketEventsActuallyReachReducerAndConnectionState() = runTest {
        val s = live()
        events.emit(HappyClawSocketEvent.Connected); runCurrent()
        events.emit(HappyClawSocketEvent.RunStarted(key, "r1"))
        events.emit(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", "hello"))); runCurrent()
        assertTrue(s.state.value.wsConnected); assertTrue(s.chat().streaming); assertEquals("hello", s.chat().partial)
        events.emit(HappyClawSocketEvent.Disconnected("network")); runCurrent(); assertFalse(s.state.value.wsConnected)
    }
    @Test fun agentReplyThenDatabaseMessageReconcilesWithSteps() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "r1")); s.delta("thinking_delta", "分析中")
        s.event(HappyClawSocketEvent.AgentReply(key, "已完成修复", "r1"))
        s.event(HappyClawSocketEvent.NewMessage(key, msg("db1", 1, "已完成修复", true)))
        assertEquals(listOf("db1"), s.chat().messages.map { it.id }); assertEquals(1, s.chat().messages.single().steps!!.size)
    }
    @Test fun databaseThenReplyAndRepeatedTextAcrossTurnsStayDistinct() = runTest {
        val s = live()
        for (i in 1..2) {
            s.event(HappyClawSocketEvent.NewMessage(key, msg("u$i", i * 2)))
            s.event(HappyClawSocketEvent.RunStarted(key, "r$i")); s.delta("thinking_delta", "分析$i")
            s.event(HappyClawSocketEvent.NewMessage(key, msg("db$i", i * 2 + 1, "同样的回复", true)))
            s.event(HappyClawSocketEvent.AgentReply(key, "同样的回复", "r$i"))
        }
        assertEquals(listOf("u1", "db1", "u2", "db2"), s.chat().messages.map { it.id })
        assertEquals("分析2", s.chat().messages.last().steps!!.single().text)
        val older = msg("old", 1, "same", true, "old-turn").copy(steps = listOf(StreamingStep("step", StepKind.thinking, text = "old reasoning")))
        val newer = msg("new", 2, "same", true, "new-turn")
        assertNull(mergeMessageLists(listOf(newer), listOf(older)).last().steps)
    }
    @Test fun automationOriginSurvivesTailRefreshAndNoticesStaySeparateFromReplies() {
        val prompt = msg("automation-run-r1", 1, source = "automation_prompt").copy(sender = "automation", automationRunId = "r1", automation = AutomationOrigin("a", "每日签到", "r1"))
        val sparse = prompt.copy(automation = null, automationRunId = null, sourceKind = null)
        assertEquals(prompt.automation, mergeMessage(sparse, prompt).automation)
        assertEquals("r1", mergeMessage(sparse, prompt).automationRunId)
        val answer = msg("reply-r1", 2, "answer", true, "automation-run-r1")
        val notice = msg("notice", 3, "notice", true, "automation-run-r1", "provider_fallback_notice")
        assertFalse(sameReply(answer, notice))
        val merged = mergeMessageLists(listOf(notice, answer.copy(id = "db-r1", sourceKind = "sdk_final")), listOf(prompt, answer))
        assertEquals(listOf("automation-run-r1", "db-r1", "notice"), merged.map { it.id })
        assertEquals(2, conversationRows(merged).size)
        assertEquals("db-r1", conversationRows(merged).first().replies.single().id)
    }

    @Test fun liveDeliveryAndRestReloadForTheSameMessageClassifyIdentically() = runTest {
        val s = live()
        api.queue = emptyList()
        for (mode in listOf("queue", "steer")) {
            for (status in listOf(null, "released", "delivered")) {
                val rest = msg("$mode-$status", 1)
                s.event(HappyClawSocketEvent.NewMessage(key, rest.copy(deliveryMode = mode, deliveryStatus = "queued")))
                s.event(HappyClawSocketEvent.FollowUpUpdate(key, listOf(QueuedFollowUp(rest.id, key, rest.sender, rest.senderName, rest.content, rest.timestamp, deliveryMode = mode)), null))
                assertTrue(conversationRows(s.chat().messages).none { it.id == rest.id })
                val live = rest.copy(deliveryMode = mode, deliveryStatus = status)
                s.event(HappyClawSocketEvent.NewMessage(key, live))
                assertEquals(MessageKind.Human, s.chat().messages.single { it.id == rest.id }.messageKind())
                assertEquals(rest.messageKind(), s.chat().messages.single { it.id == rest.id }.messageKind())
                assertTrue(conversationRows(s.chat().messages).any { it.id == rest.id })
                assertTrue(s.chat().followUps.isEmpty())
                api.page = HappyClawApiClient.MessagesPage(listOf(rest), false)
                s.workflows.loadSession()!!.join()
                val reloaded = s.chat().messages.single { it.id == rest.id }
                assertEquals(live.messageKind(), reloaded.messageKind())
                assertNull(reloaded.deliveryMode)
                assertNull(reloaded.deliveryStatus)
            }
        }
    }

    @Test fun restNullDeliveryClearsCachedPendingStateWithoutAReleaseEvent() {
        val rest = msg("sent", 1)
        val pending = rest.copy(deliveryMode = "queue", deliveryStatus = "queued", deliveryUpdatedAt = "old", deliveryRunId = "old-run")
        val refreshed = mergeMessageLists(listOf(rest), listOf(pending)).single()
        assertEquals(rest, refreshed)
        assertEquals(MessageKind.Human, refreshed.messageKind())
        assertEquals(listOf(rest.id), conversationRows(listOf(refreshed)).map { it.id })
    }

    @Test fun idleComposerSendUsesAnOrdinaryHumanBubble() = runTest {
        api.queue = emptyList()
        val s = live()
        s.workflows.draft("普通消息"); s.workflows.send()!!.join()
        val sent = s.chat().messages.single()
        assertEquals(MessageKind.Human, sent.messageKind())
        assertNull(sent.deliveryMode)
        assertNull(sent.deliveryStatus)
        assertTrue(s.chat().followUps.isEmpty())
    }

    @Test fun sendAcknowledgmentCannotRequeueAReleasedWebSocketMessage() = runTest {
        api.queue = emptyList()
        val s = live()
        val gate = CompletableDeferred<Unit>()
        api.beforeSend = { gate.await() }
        api.sendDisposition = "queued"
        s.workflows.draft("追加内容")
        val send = s.workflows.send()!!
        val released = msg("sent", 1, "已消费的内容").copy(deliveryMode = "queue", deliveryStatus = "released", deliveryRunId = "consuming-run")
        s.event(HappyClawSocketEvent.NewMessage(key, released))
        gate.complete(Unit); send.join()
        assertEquals(released, s.chat().messages.single())
        assertEquals(MessageKind.Human, s.chat().messages.single().messageKind())
        assertTrue(s.chat().followUps.isEmpty())
    }

    @Test fun queuedAndSteeredSendsStayPendingUntilConsumed() = runTest {
        api.queue = emptyList()
        val s = live()
        for (disposition in listOf("queued", "steered")) {
            api.sendDisposition = disposition
            s.workflows.draft("追加内容"); s.workflows.send()!!.join()
            val pending = s.chat().messages.single()
            assertEquals(MessageKind.FollowUp, pending.messageKind())
            assertEquals(if (disposition == "steered") "steer" else "queue", pending.deliveryMode)
            assertEquals(pending.deliveryMode, s.chat().followUps.single().deliveryMode)
            assertTrue(conversationRows(s.chat().messages).isEmpty())
            s.event(HappyClawSocketEvent.FollowUpUpdate(key, emptyList(), FollowUpTransition("sent", "released", "2026-12-06T01:00:00Z", "run")))
            assertEquals(MessageKind.Human, s.chat().messages.single().messageKind())
            assertEquals(1, conversationRows(s.chat().messages).size)
            s.event(HappyClawSocketEvent.MessageDeleted(key, "sent"))
        }
    }

    @Test fun runFinishedBeforePersistedReplyNeverBlanksAndProgressDoesNotReset() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "r99")); s.delta("thinking_delta", "检查中"); s.delta("text_delta", "完整回复")
        s.event(HappyClawSocketEvent.NewMessage(key, msg("progress", 1, "阶段进展", true, source = "proactive_progress")))
        assertTrue(s.chat().streaming); assertEquals("完整回复", s.chat().partial)
        s.event(HappyClawSocketEvent.RunFinished(key, "r99"))
        assertFalse(s.chat().streaming); assertEquals("", s.chat().partial); assertTrue(s.chat().steps.isEmpty()); assertNull(s.chat().runId)
        assertEquals("完整回复", s.chat().messages.last().content)
        s.event(HappyClawSocketEvent.NewMessage(key, msg("db", 2, "完整回复", true, "turn99", "sdk_final")))
        assertEquals(listOf("progress", "db"), s.chat().messages.map { it.id }); assertEquals(1, s.chat().messages.last().steps!!.size)
        s.event(HappyClawSocketEvent.MessageTrace(key, "progress", "trace")); assertTrue(s.chat().messages.first().hasTrace!!)
        s.event(HappyClawSocketEvent.MessageDeleted(key, "progress")); assertEquals(listOf("db"), s.chat().messages.map { it.id })
    }
    @Test fun duplicateRunStartAndRestAcknowledgementDoNotResetStreaming() = runTest {
        val s = live()
        api.beforeSend = { s.event(HappyClawSocketEvent.RunStarted(key, "r1")); s.delta("text_delta", "still here") }
        s.workflows.draft("question"); s.workflows.send(); advanceUntilIdle()
        s.event(HappyClawSocketEvent.RunStarted(key, "r1")); assertEquals("still here", s.chat().partial)
    }
    @Test fun staleTerminalEventsCannotFinishNewRun() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "new")); s.delta("text_delta", "new text")
        s.event(HappyClawSocketEvent.AgentReply(key, "old text", "old")); s.event(HappyClawSocketEvent.RunFinished(key, "old"))
        assertTrue(s.chat().streaming); assertEquals("new text", s.chat().partial); assertTrue(s.chat().messages.isEmpty())
    }
    @Test fun reconnectSnapshotRestoresTextThinkingToolsAndActiveRuns() = runTest {
        val s = live()
        s.delta("text_delta", "stale")
        s.event(HappyClawSocketEvent.ActiveRunSnapshot(listOf(ActiveRunEntry(key, "run")), emptyList()))
        s.event(HappyClawSocketEvent.StreamSnapshot(key, "run", StreamSnapshotPayload(partialText = "snapshot", thinkingText = "thinking", isThinking = true, activeTools = listOf(StreamSnapshotActiveTool("tool", "Read")))))
        assertEquals("snapshot", s.chat().partial); assertTrue(s.chat().streaming); assertTrue(s.chat().steps.any { it.toolName == "Read" })
        val loadsBefore = api.messageCalls
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("db-final", 2, "完整落库回复", true, "run", "sdk_final")), false)
        s.event(HappyClawSocketEvent.ActiveRunSnapshot(emptyList(), emptyList()))
        advanceUntilIdle()
        assertFalse(s.chat().streaming)
        assertEquals("", s.chat().partial)
        assertTrue(s.chat().steps.isEmpty())
        assertNull(s.chat().runId)
        assertEquals(loadsBefore + 1, api.messageCalls)
        assertEquals(listOf("db-final"), s.chat().messages.map { it.id })
    }
    @Test fun reconnectInactiveSnapshotClearsGhostStreamAndRefreshesHistory() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "r-offline"))
        s.delta("thinking_delta", "分析中")
        s.delta("text_delta", "断网前的半截回复")
        advanceTimeBy(expectedStreamWindowMs); runCurrent()
        assertTrue(s.chat().streaming)
        assertEquals("断网前的半截回复", s.chat().partial)
        assertTrue(s.chat().steps.isNotEmpty())
        assertEquals("r-offline", s.chat().runId)

        s.event(HappyClawSocketEvent.Disconnected("tunnel"))
        val loadsBefore = api.messageCalls
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("db-done", 2, "完整回复内容", true, "r-offline", "sdk_final")), false)

        s.event(HappyClawSocketEvent.ActiveRunSnapshot(emptyList(), emptyList()))
        advanceUntilIdle()

        assertFalse(s.chat().streaming)
        assertEquals("", s.chat().partial)
        assertTrue(s.chat().steps.isEmpty())
        assertNull(s.chat().runId)
        assertEquals("idle", s.state.value.workflow.runnerStates[key])
        assertEquals(loadsBefore + 1, api.messageCalls)
        assertEquals(listOf("db-done"), s.chat().messages.map { it.id })

        // Subsequent idle snapshots for an already-cleared session should not trigger redundant history reloads.
        s.event(HappyClawSocketEvent.ActiveRunSnapshot(emptyList(), emptyList()))
        advanceUntilIdle()
        assertEquals(loadsBefore + 1, api.messageCalls)
    }
    @Test fun blankRunFinishedClearsWhitespacePartialAndStreamingState() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "r-blank"))
        s.delta("thinking_delta", "短暂思考")
        s.delta("text_delta", "  \n\t ")
        advanceTimeBy(expectedStreamWindowMs); runCurrent()
        assertTrue(s.chat().streaming)
        assertEquals("  \n\t ", s.chat().partial)
        assertTrue(s.chat().steps.isNotEmpty())

        s.event(HappyClawSocketEvent.RunFinished(key, "r-blank"))
        assertFalse(s.chat().streaming)
        assertEquals("", s.chat().partial)
        assertTrue(s.chat().steps.isEmpty())
        assertNull(s.chat().runId)
        assertTrue(s.chat().messages.isEmpty())
        advanceUntilIdle()
        assertFalse(s.chat().streaming)
        assertEquals("", s.chat().partial)
    }
    @Test fun streamingTasksQuestionsAndErrorsAreRetained() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "run"))
        s.delta("text_delta", "partial")
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("tool_use_start", toolUseId = "ask", toolName = "AskUserQuestion", questions = listOf(StepQuestion("选择？", true, listOf("A", "B"))))))
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("task_start", taskId = "task", taskDescription = "work")))
        assertEquals("选择？", s.chat().steps.first { it.toolName == "AskUserQuestion" }.questions!!.single().question)
        s.event(HappyClawSocketEvent.AgentError(key, "Upstream reset"))
        assertFalse(s.chat().streaming); assertEquals("Upstream reset", s.chat().error); assertEquals("partial", s.chat().messages.single().content)
        assertTrue(s.chat().messages.single().steps!!.isNotEmpty())
    }
    @Test fun paginationUsesOldestTimestampAndStopsOnEmptyPage() = runTest {
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("m3", 3), msg("m4", 4)), true)
        api.older = HappyClawApiClient.MessagesPage(listOf(msg("m1", 1), msg("m2", 2), msg("m3", 3)), true)
        val s = live(); s.workflows.loadSession(older = true); advanceUntilIdle()
        assertEquals(msg("m3", 3).timestamp, api.before); assertEquals(listOf("m1", "m2", "m3", "m4"), s.chat().messages.map { it.id })
        api.older = HappyClawApiClient.MessagesPage(emptyList(), true)
        s.workflows.loadSession(older = true); advanceUntilIdle(); assertFalse(s.chat().hasMore)
        assertNull(s.chat().model)
    }
    @Test fun lateStreamFrameFromPreviousRunCannotChangeActiveTurn() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "current"))
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "wrong"), "previous"))
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "right"), "current"))
        advanceUntilIdle()
        assertEquals("right", s.chat().partial)
    }

    @Test fun paginationUsesPersistedSequenceEvenWithEqualTimestamps() = runTest {
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("a", 3).copy(ingestSequence = 100), msg("z", 3).copy(ingestSequence = 101)), true)
        api.older = HappyClawApiClient.MessagesPage(listOf(msg("older", 3).copy(ingestSequence = 99)), false)
        val s = live()
        s.workflows.loadSession(older = true); advanceUntilIdle()
        assertEquals(100L, api.beforeSequence)
        assertEquals(setOf("a", "z", "older"), s.chat().messages.map { it.id }.toSet())
    }

    @Test fun nativeTitlesCannotBeRenamedAndSocketMetadataStaysSessionScoped() = runTest {
        val s = live()
        val session = s.state.value.data.sessionsByWorkspace.getValue(ws).first()
        assertNull(s.workflows.renameSession(ws, session.copy(titleSource = "native_root"), "New"))
        assertNull(api.renamed)
        s.event(HappyClawSocketEvent.ContextUpdated(key, ContextUsage(60, 100, 60.0)))
        assertEquals(60, s.chat().context!!.usedTokens)
        s.event(HappyClawSocketEvent.SessionUpdated(ws, session.id, "Automatic title", "running", "conversation", false))
        assertEquals("Automatic title", s.state.value.data.sessionsByWorkspace.getValue(ws).first { it.id == session.id }.name)
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "spawn-task", "Task", "running", "spawn", false))
        assertFalse(s.state.value.data.sessionsByWorkspace.getValue(ws).any { it.id == "spawn-task" })
        s.event(HappyClawSocketEvent.SessionUpdated(ws, session.id, "Automatic title", "error", "conversation", true))
        assertFalse(s.state.value.data.sessionsByWorkspace.getValue(ws).any { it.id == session.id })
        assertNotEquals(session.id, s.state.value.data.selectedSessionId)
    }

    @Test fun compensationDuringPaginationKeepsTheAnchorAndOldestPageCursor() = runTest {
        val anchor = msg("anchor", 3).copy(ingestSequence = 100)
        val tail = msg("tail", 3).copy(ingestSequence = 101)
        val older = msg("older", 1).copy(ingestSequence = 99)
        val reply = msg("final", 4, assistant = true, turn = "run").copy(ingestSequence = 102)
        for (event in listOf(HappyClawSocketEvent.Resumed(1, true), HappyClawSocketEvent.RunFinished(key, "run"),
            HappyClawSocketEvent.ActiveRunSnapshot(emptyList(), emptyList()))) {
            api.page = HappyClawApiClient.MessagesPage(listOf(anchor, tail), true)
            api.older = HappyClawApiClient.MessagesPage(listOf(older, anchor), false)
            val s = live()
            val before = api.messageCalls
            val gate = CompletableDeferred<Unit>()
            api.beforeMessages = { gate.await() }
            s.workflows.loadSession(older = true)
            assertEquals(anchor.timestamp, api.before)
            assertEquals(100L, api.beforeSequence)
            if (event is HappyClawSocketEvent.ActiveRunSnapshot) {
                s.event(HappyClawSocketEvent.RunStarted(key, "run"))
                s.delta("text_delta", "unfinished")
            }
            s.event(event)
            advanceTimeBy(750); runCurrent()
            assertEquals(before + 1, api.messageCalls)
            api.page = HappyClawApiClient.MessagesPage(listOf(tail, reply), true)
            gate.complete(Unit); advanceUntilIdle()
            assertEquals(before + 2, api.messageCalls)
            assertNull(api.before); assertNull(api.beforeSequence)
            assertEquals(listOf(older, anchor, tail, reply), s.chat().messages)
            assertEquals(1, conversationRows(s.chat().messages).indexOfFirst { it.contains(anchor.id) })
            assertFalse(s.chat().hasMore)
            assertNull(s.workflows.loadSession(older = true))
            assertFalse(s.chat().loading)
            assertFalse(s.chat().streaming)
            assertTrue(s.chat().latestPageLoaded)
        }
    }

    @Test fun onlyPaginatedHistoryPreservesAnAmbiguousTimestampBoundary() {
        val anchor = msg("anchor", 1)
        val tail = msg("tail", 1)
        assertEquals(listOf(tail), mergeMessageLists(listOf(tail), listOf(anchor)))
        assertEquals(listOf(anchor, tail), mergeMessageLists(listOf(tail), listOf(anchor), paginated = true))
        val first = tail.copy(ingestSequence = 100)
        val missingInsidePage = anchor.copy(ingestSequence = 101)
        val last = msg("last", 2).copy(ingestSequence = 102)
        assertEquals(listOf(first, last), mergeMessageLists(listOf(first, last), listOf(missingInsidePage), paginated = true))
    }

    @Test fun pendingHydrationFollowsItsSessionAcrossSelectionChanges() = runTest {
        val s = live()
        val gate = CompletableDeferred<Unit>()
        api.hydrationRequests.clear()
        api.hydration = SessionHydrationPayload(listOf(msg("old", 1)), false, null, emptyList(), null)
        api.beforeFiles = { gate.await(); throw IOException("files unavailable") }
        s.workflows.loadSession()
        s.event(HappyClawSocketEvent.Resumed(1, true))
        s.selectSession(ws, "s2")
        assertEquals(listOf("s1", "s2"), api.hydrationRequests)
        api.hydration = SessionHydrationPayload(listOf(msg("new", 2)), false, null, emptyList(), null)
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("s1", "s2", "s1"), api.hydrationRequests)
        assertEquals(listOf("old", "new"), s.chat().messages.map { it.id })
        assertEquals("old", s.chat("$ws#agent:s2").messages.single().id)
        assertEquals("s2", s.state.value.data.selectedSessionId)
    }

    @Test fun reconnectTailPreservesPaginatedHistoryAndRacingWebsocketMessages() = runTest {
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("m2", 2), msg("m3", 3)), true)
        api.older = HappyClawApiClient.MessagesPage(listOf(msg("m1", 1)), false)
        val s = live(); s.workflows.loadSession(older = true); advanceUntilIdle()
        val gate = CompletableDeferred<Unit>(); api.beforeMessages = { gate.await() }
        s.event(HappyClawSocketEvent.Resumed(12, true)); runCurrent()
        s.event(HappyClawSocketEvent.NewMessage(key, msg("m4", 4)))
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("m1", "m2", "m3", "m4"), s.chat().messages.map { it.id })
    }
    @Test fun sendFailureKeepsDraftAndImagesAndAllowsRetry() = runTest {
        val s = live(); val image = OutgoingImageAttachment(data = "YWJj")
        s.workflows.draft("不要丢失"); s.workflows.addImage(image); api.sendError = IOException("offline")
        s.workflows.send(); advanceUntilIdle(); assertEquals("不要丢失", s.chat().draft); assertEquals(listOf(image), s.chat().images); assertFalse(s.chat().sending)
        api.sendError = null; s.workflows.send(); advanceUntilIdle(); assertEquals("", s.chat().draft); assertTrue(s.chat().images.isEmpty()); assertEquals("不要丢失", s.chat().messages.single().content)
        assertEquals(2, api.clientIds.size)
        assertEquals(api.clientIds.first(), api.clientIds.last())
    }

    @Test fun lostStoredResponseAndAutomaticRetryThenManualRetryUseOneWireId() = runTest {
        val s = live()
        val stored = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        val responses = AtomicInteger()
        MockWebServer().use { server ->
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body.readUtf8()
                    bodies += body
                    val id = HappyClawJson.parseToJsonElement(body).jsonObject.getValue("clientMessageId").jsonPrimitive.content
                    val duplicate = !stored.add(id)
                    return MockResponse().setBody("""{"success":true,"messageId":"stored","disposition":"started","deduplicated":$duplicate}""")
                }
            }
            server.start()
            val http = HappyClawApiClient.defaultClient.newBuilder().addInterceptor { chain ->
                val response = chain.proceed(chain.request()) // Lose the response only after storage.
                if (responses.incrementAndGet() <= 2) {
                    response.close()
                    throw SocketTimeoutException("response lost")
                }
                response
            }.build()
            HappyClawApiClient(server.url("/").toString(), "test", http).use { client ->
                api.sendService = ApiWorkflowService(client)
                s.workflows.draft("  执行一次  ")
                s.workflows.addImage(OutgoingImageAttachment(data = "YWJj"))
                s.workflows.mode(FollowUpMode.steer)
                s.workflows.send()!!.join()
                assertEquals(2, server.requestCount)
                assertEquals("  执行一次  ", s.chat().draft)
                assertEquals(FollowUpMode.steer, s.chat().mode)
                assertFalse(s.chat().sending)
                assertTrue(s.chat().messages.isEmpty())
                s.event(HappyClawSocketEvent.Connected)
                advanceUntilIdle()
                assertEquals(2, server.requestCount)
                s.workflows.send()!!.join()
                advanceUntilIdle()
                assertEquals(3, server.requestCount)
                assertEquals(3, bodies.size)
                assertEquals(1, bodies.distinct().size)
                assertTrue(stored.single().isNotBlank())
                assertEquals(listOf(stored.single(), stored.single()), api.clientIds)
                assertEquals("stored", s.chat().messages.single().id)
                assertEquals("执行一次", s.chat().messages.single().content)
                assertEquals("", s.chat().draft)
                assertTrue(s.chat().images.isEmpty())
                assertEquals(FollowUpMode.queue, s.chat().mode)
                assertFalse(s.chat().streaming)
            }
        }
    }
    @Test fun unknownOutcomesKeepIdButRejectionAndIntentionalRepeatsGetNewIds() = runTest {
        val s = live()
        s.workflows.draft("repeat")
        for (error in listOf(IOException("reset"), HappyClawApiError.DecodingError("broken"),
            HappyClawApiError.ServerError(408, "timeout"), HappyClawApiError.ServerError(429, "busy"),
            HappyClawApiError.ServerError(500, "possibly stored"), HappyClawApiError.ServerError(504, "gateway"))) {
            api.sendError = error
            s.workflows.send()!!.join()
            assertEquals("repeat", s.chat().draft)
            assertNotNull(s.chat().error)
            assertEquals("unconfirmed", s.chat().error)
        }
        api.sendError = null
        api.sendResponse = MessageCreateResponse(messageId = " ")
        s.workflows.send()!!.join()
        assertTrue(s.chat().messages.isEmpty())
        assertEquals("repeat", s.chat().draft)
        assertEquals("unconfirmed", s.chat().error)
        api.sendResponse = MessageCreateResponse(success = false, messageId = "ignored")
        s.workflows.send()!!.join()
        assertEquals("failed", s.chat().error)
        assertEquals(1, api.clientIds.distinct().size)
        assertTrue(s.chat().messages.isEmpty())
        assertEquals("repeat", s.chat().draft)
        val rejected = api.clientIds.last()
        api.sendError = HappyClawApiError.ServerError(422, "invalid")
        s.workflows.send()!!.join()
        assertNotEquals(rejected, api.clientIds.last())
        assertEquals("invalid", s.chat().error)
        val invalid = api.clientIds.last()
        api.sendError = null
        for (id in listOf("first", "repeat")) {
            s.workflows.draft("repeat")
            api.sendResponse = MessageCreateResponse(messageId = id)
            s.workflows.send()!!.join()
            assertEquals("", s.chat().draft)
            assertNull(s.chat().error)
        }
        assertEquals(3, (api.clientIds.takeLast(2) + invalid).distinct().size)
        assertEquals(setOf("first", "repeat"), s.chat().messages.map { it.id }.toSet())
    }

    @Test fun changesAndRevertsInvalidateRetriesButNoOpEditsDoNot() = runTest {
        val s = live()
        val image = OutgoingImageAttachment(data = "AA==")
        api.sendError = IOException("lost")
        suspend fun attempt(): String {
            s.workflows.send()!!.join()
            return api.clientIds.last()
        }
        assertNull(s.workflows.send())
        s.workflows.draft("one")
        val initial = attempt()
        s.workflows.draft("one")
        s.workflows.mode(FollowUpMode.queue)
        s.workflows.removeImage("missing")
        assertEquals(initial, attempt())
        s.workflows.draft("two")
        val edited = attempt()
        s.workflows.addImage(image)
        val added = attempt()
        s.workflows.removeImage(image.id)
        val removed = attempt()
        s.workflows.mode(FollowUpMode.steer)
        val steered = attempt()
        assertEquals(FollowUpMode.steer, s.chat().mode)
        assertEquals(steered, attempt())
        s.workflows.mode(FollowUpMode.queue)
        val queued = attempt()
        s.workflows.draft("temporary"); s.workflows.draft("two")
        val reverted = attempt()
        s.workflows.addImage(image); s.workflows.removeImage(image.id)
        val revertedImage = attempt()
        s.workflows.mode(FollowUpMode.steer); s.workflows.mode(FollowUpMode.queue)
        val revertedMode = attempt()
        assertTrue(s.workflows.appendDictation(key, s.workflows.generation, "voice"))
        val dictated = attempt()
        assertEquals(10, setOf(initial, edited, added, removed, steered, queued, reverted, revertedImage, revertedMode, dictated).size)
    }

    @Test fun imageOnlyRetryAndStepActionAreIndependent() = runTest {
        val s = live()
        val image = OutgoingImageAttachment(data = "YWJj")
        s.workflows.addImage(image)
        s.workflows.mode(FollowUpMode.steer)
        api.sendError = SocketTimeoutException()
        s.workflows.send()!!.join()
        s.workflows.send("step")!!.join()
        val (draftId, stepId) = api.clientIds
        assertNotEquals(draftId, stepId)
        api.sendError = null
        api.sendResponse = MessageCreateResponse(messageId = "step")
        s.workflows.send("step")!!.join()
        assertEquals(stepId, api.clientIds.last())
        assertEquals(listOf(image), s.chat().images)
        api.sendResponse = MessageCreateResponse(messageId = "image")
        s.workflows.send()!!.join()
        assertEquals(draftId, api.clientIds.last())
        assertTrue(s.chat().images.isEmpty())
        assertEquals(2, s.chat().messages.size)
    }

    @Test fun imageOnlySendAndSendingWhileStreamingUseSteerOnce() = runTest {
        val s = live(); s.event(HappyClawSocketEvent.RunStarted(key, "r1"))
        s.workflows.addImage(OutgoingImageAttachment(data = "YWJj")); s.workflows.mode(FollowUpMode.steer)
        s.workflows.send(); advanceUntilIdle()
        assertEquals(FollowUpMode.steer, api.sentMode); assertEquals("", api.sentText); assertEquals(1, api.sentImages.size); assertEquals(FollowUpMode.queue, s.chat().mode)
    }
    @Test fun onlyMatchingHumanEchoAcknowledgesTimeoutAndRepeatedEchoDoesNotClearNewDraft() = runTest {
        val s = live()
        s.workflows.draft("same")
        s.workflows.addImage(OutgoingImageAttachment(data = "AA=="))
        s.workflows.mode(FollowUpMode.steer)
        api.sendError = IOException("lost")
        s.workflows.send()!!.join()
        val id = api.clientIds.single()
        val confirmed = msg("stored", 1, "same").copy(clientMessageId = id)
        s.event(HappyClawSocketEvent.NewMessage("$ws#agent:s2", confirmed.copy(chatJid = "$ws#agent:s2")))
        for (unrelated in listOf(confirmed.copy(id = "other", clientMessageId = "other"),
            confirmed.copy(id = "missing", clientMessageId = null), confirmed.copy(id = "other-user", sender = "other"),
            confirmed.copy(id = "assistant", isFromMe = true))) {
            s.event(HappyClawSocketEvent.NewMessage(key, unrelated))
        }
        assertEquals("same", s.chat().draft)
        assertEquals(1, s.chat().images.size)
        s.workflows.send()!!.join()
        assertEquals(id, api.clientIds.last())
        s.event(HappyClawSocketEvent.NewMessage(key, confirmed))
        assertEquals("", s.chat().draft)
        assertTrue(s.chat().images.isEmpty())
        assertNull(s.chat().error)
        assertEquals(FollowUpMode.queue, s.chat().mode)
        s.workflows.draft("same")
        s.event(HappyClawSocketEvent.NewMessage(key, confirmed))
        assertEquals("same", s.chat().draft)
        assertEquals(1, s.chat().messages.count { it.id == "stored" })
        s.workflows.send()!!.join()
        assertNotEquals(id, api.clientIds.last())
    }

    @Test fun responseThenEchoAndHistoryMatchOnlySameSenderAndClientId() = runTest {
        val s = live()
        s.workflows.draft("same"); s.workflows.send()!!.join()
        val clientId = api.clientIds.single()
        val echo = msg("echo", 1, "same").copy(clientMessageId = clientId)
        s.event(HappyClawSocketEvent.NewMessage(key, echo))
        assertEquals("echo", s.chat().messages.single().id)
        val history = echo.copy(id = "history", timestamp = msg("time", 2).timestamp)
        val row = mergeMessageLists(listOf(history), s.chat().messages).single()
        assertEquals("history", row.id)
        assertEquals(clientId, mergeMessage(row.copy(clientMessageId = null), row).clientMessageId)
        for (different in listOf(echo.copy(sender = "other"), echo.copy(chatJid = "$ws#agent:s2"),
            echo.copy(clientMessageId = null), echo.copy(clientMessageId = ""), echo.copy(clientMessageId = "another"))) {
            assertEquals(2, mergeMessageLists(listOf(history), listOf(different)).size)
        }
    }

    @Test fun echoDuringSendBeatsLateTimeoutAndCannotConsumeNextDraft() = runTest {
        val s = live()
        val gate = CompletableDeferred<Unit>()
        api.beforeSend = { gate.await() }
        api.sendError = SocketTimeoutException("lost")
        s.workflows.draft("same")
        val sending = s.workflows.send()!!
        assertNull(s.workflows.send())
        val id = api.clientIds.single()
        val echo = msg("stored", 1, "same").copy(clientMessageId = id)
        s.event(HappyClawSocketEvent.NewMessage(key, echo))
        assertEquals("", s.chat().draft)
        s.workflows.draft("same")
        gate.complete(Unit); sending.join()
        assertFalse(s.chat().sending)
        assertNull(s.chat().error)
        assertEquals("same", s.chat().draft)
        assertEquals(echo, s.chat().messages.single())
        s.workflows.send()!!.join()
        assertNotEquals(id, api.clientIds.last())
    }

    @Test fun cancellationKeepsRetryIdAndHistoryConfirmsWithoutASecondBubble() = runTest {
        val s = live()
        s.workflows.draft("cancelled")
        api.beforeSend = { awaitCancellation() }
        val sending = s.workflows.send()!!
        assertNull(s.workflows.send("step"))
        sending.cancelAndJoin()
        assertFalse(s.chat().sending)
        assertNull(s.chat().error)
        val id = api.clientIds.single()
        val gate = CompletableDeferred<Unit>()
        api.beforeSend = { gate.await() }
        val retry = s.workflows.send()!!
        assertEquals(id, api.clientIds.last())
        val stored = msg("sent", 1, "cancelled").copy(clientMessageId = id)
        api.page = HappyClawApiClient.MessagesPage(listOf(stored), false)
        s.workflows.loadSession()!!.join()
        assertEquals("", s.chat().draft)
        s.workflows.draft("new")
        gate.complete(Unit); retry.join()
        assertEquals("new", s.chat().draft)
        assertEquals(stored, s.chat().messages.single())
    }

    @Test fun lateSuccessAfterEditsDoesNotClearNewComposerOrReviveOldRetry() = runTest {
        val s = live()
        val gate = CompletableDeferred<Unit>()
        api.beforeSend = { gate.await() }
        s.workflows.draft("old")
        val sending = s.workflows.send()!!
        val id = api.clientIds.single()
        s.workflows.draft("new")
        val image = OutgoingImageAttachment(data = "AA==")
        s.workflows.addImage(image)
        s.workflows.mode(FollowUpMode.steer)
        s.event(HappyClawSocketEvent.NewMessage(key, msg("sent", 1, "old").copy(clientMessageId = id)))
        gate.complete(Unit); sending.join()
        assertEquals("new", s.chat().draft)
        assertEquals(listOf(image), s.chat().images)
        assertEquals(FollowUpMode.steer, s.chat().mode)
        assertEquals("old", s.chat().messages.single().content)
        s.workflows.send()!!.join()
        assertNotEquals(id, api.clientIds.last())
    }

    @Test fun successWithoutServerIdWaitsForEchoAndClearResetsRetry() = runTest {
        val s = live()
        s.workflows.draft("hello")
        api.sendResponse = MessageCreateResponse(success = true)
        s.workflows.send()!!.join()
        advanceUntilIdle()
        assertEquals("", s.chat().draft)
        assertTrue(s.chat().messages.isEmpty())
        val echo = msg("server", 1).copy(clientMessageId = api.clientIds.single())
        s.event(HappyClawSocketEvent.NewMessage(key, echo))
        assertEquals(echo, s.chat().messages.single())
        api.sendResponse = MessageCreateResponse(cleared = true)
        repeat(2) {
            s.workflows.draft("/clear")
            s.workflows.send()!!.join()
            assertTrue(s.chat().messages.isEmpty())
            assertEquals("", s.chat().draft)
        }
        assertEquals(3, api.clientIds.distinct().size)
    }

    @Test fun sameDraftInTwoSessionsAndAfterLogoutNeverSharesAnId() = runTest {
        val s = live()
        api.sendError = IOException("lost")
        s.workflows.draft("same"); s.workflows.send()!!.join()
        val first = api.clientIds.single()
        s.selectSession(ws, "s2"); advanceUntilIdle()
        s.workflows.draft("same"); s.workflows.send()!!.join()
        val second = api.clientIds.last()
        assertNotEquals(first, second)
        s.selectSession(ws, "s1"); advanceUntilIdle()
        s.workflows.send()!!.join()
        assertEquals(first, api.clientIds.last())
        s.selectSession(ws, "s2"); advanceUntilIdle()
        s.workflows.send()!!.join()
        assertEquals(second, api.clientIds.last())
        s.signOut().join()
        assertTrue(s.state.value.workflow.chats.isEmpty())
        s.signIn("https://claw.example", "bob", "pw"); advanceUntilIdle()
        s.workflows.draft("same"); s.workflows.send()!!.join()
        assertEquals(3, api.clientIds.distinct().size)
        s.event(HappyClawSocketEvent.NewMessage(key, msg("late", 1).copy(clientMessageId = first)))
        assertEquals("same", s.chat().draft)
        s.workflows.reset()
        s.workflows.send()!!.join()
        assertEquals(4, api.clientIds.distinct().size)
    }

    @Test fun removedSessionAndExpiredLoginDropUnknownSends() = runTest {
        val s = live()
        api.sendError = IOException("lost")
        s.workflows.draft("same"); s.workflows.send()!!.join()
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true))
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", false))
        s.selectSession(ws, "s1"); advanceUntilIdle()
        s.workflows.draft("same"); s.workflows.send()!!.join()
        assertEquals(2, api.clientIds.distinct().size)
        api.sendError = HappyClawApiError.Unauthorized()
        s.workflows.send()!!.join(); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, s.state.value.connection)
        assertTrue(s.state.value.workflow.chats.isEmpty())
        s.signIn("https://claw.example", "alice", "pw"); advanceUntilIdle()
        api.sendError = null
        s.workflows.draft("same"); s.workflows.send()!!.join()
        assertEquals(3, api.clientIds.distinct().size)
        assertEquals("same", s.chat().messages.single().content)
    }

    @Test fun resetCancelsRetiredSendAndItsCompletionCannotUnlockNewRequest() = runTest {
        val s = live()
        val original = CompletableDeferred<Unit>()
        api.beforeSend = { withContext(NonCancellable) { original.await() } }
        s.workflows.draft("same")
        val old = s.workflows.send()!!
        s.workflows.reset()
        assertTrue(old.isCancelled)
        assertFalse(s.chat().sending)
        val current = CompletableDeferred<Unit>()
        api.beforeSend = { current.await() }
        val fresh = s.workflows.send()!!
        original.complete(Unit); old.join()
        assertTrue(s.chat().sending)
        assertEquals("same", s.chat().draft)
        assertTrue(s.chat().messages.isEmpty())
        assertEquals(2, api.clientIds.distinct().size)
        current.complete(Unit); fresh.join()
        assertFalse(s.chat().sending)
        assertEquals("same", s.chat().messages.single().content)
    }

    @Test fun delayedComposerCallbacksCannotEditRemoveCompleteOrSendInAnotherSession() = runTest {
        val s = live()
        val editor = s.workflows.composer(key)
        val edit = editor::draft
        val remove = editor::removeImage
        val image = OutgoingImageAttachment(data = "YQ==")
        edit("/fr")
        s.workflows.addImage(image)
        val first = s.chat()
        s.selectSession(ws, "s2")
        val other = SessionAddress.runtimeJid(ws, "s2")
        val fresh = s.workflows.composer(other)
        fresh.draft("/fr")
        s.workflows.addImage(image)
        val before = s.chat(other)
        assertFalse(editor.complete("/fr", "/fresh "))
        edit("late")
        remove(image.id)
        editor.mode(FollowUpMode.steer)
        assertNull(editor.send())
        assertNull(editor.send("answer"))
        assertTrue(api.clientIds.isEmpty())
        assertEquals(first, s.chat())
        assertEquals(before, s.chat(other))

        fresh.draft("/fres")
        assertFalse(fresh.complete("/fr", "/fresh "))
        assertTrue(fresh.complete("/fres", "/fresh "))
        fresh.removeImage(image.id)
        fresh.send()!!.join()
        assertEquals("s2", api.sentSid)
        assertEquals("/fresh", api.sentText)
        assertTrue(api.sentImages.isEmpty())
        s.selectSession(ws, "s1")
        edit("late after return")
        assertEquals("/fr", s.chat().draft)
    }

    @Test fun sameKeyAfterResetRejectsOldAndMissingComposerTargets() = runTest {
        val s = live()
        val old = s.workflows.composer(key)
        s.workflows.reset()
        val fresh = s.workflows.composer(key)
        fresh.draft("keep")
        val image = OutgoingImageAttachment(data = "YQ==")
        s.workflows.addImage(image)
        val before = s.chat()
        for (stale in listOf(old, s.workflows.composer(null))) {
            stale.draft("lost")
            assertFalse(stale.complete("keep", "lost"))
            stale.removeImage(image.id)
            assertNull(stale.send())
        }
        assertEquals(before, s.chat())
        assertTrue(api.clientIds.isEmpty())
        fresh.send()!!.join()
        assertEquals(listOf(image), api.sentImages)
    }

    @Test fun switchingSessionsPreservesDraftAndImagesInEachSession() = runTest {
        val s = live(); s.workflows.draft("first"); s.workflows.addImage(OutgoingImageAttachment(data = "a"))
        s.selectSession(ws, "s2"); s.workflows.draft("second"); advanceUntilIdle()
        s.selectSession(ws, "s1"); advanceUntilIdle()
        assertEquals("first", s.chat().draft); assertEquals(1, s.chat().images.size)
        assertEquals("second", s.chat("$ws#agent:s2").draft)
    }
    @Test fun sendingWithoutSessionCreatesSessionAndPreservesDraft() = runTest {
        api.sessionList = emptyList(); val s = live(); s.workflows.draft("create and send")
        s.workflows.send(); advanceUntilIdle()
        assertEquals("created", s.state.value.data.selectedSessionId); assertEquals("create and send", api.sentText); assertEquals("created", api.sentSid)
        assertEquals(ws, api.sentWorkspace)
        assertEquals(ws, s.state.value.data.selectedWorkspaceJid)
        assertEquals("", s.state.value.activeChat().draft)
        assertEquals("create and send", s.state.value.activeChat().messages.single().content)
        assertFalse(s.state.value.activeChat().sending)
    }

    private suspend fun TestScope.emptyWorkspace(gate: CompletableDeferred<Unit>): AppStore {
        api.sessionList = emptyList()
        api.beforeCreate = { gate.await() }
        return live()
    }

    @Test fun firstSendFreezesPayloadAndKeepsEditsWhileCreating() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        val original = OutgoingImageAttachment(data = "YQ==")
        val added = OutgoingImageAttachment(data = "Yg==")
        s.workflows.draft("  first  ")
        s.workflows.addImage(original)
        s.workflows.mode(FollowUpMode.steer)
        val job = s.workflows.send()!!
        assertTrue(s.state.value.activeChat().sending)
        assertNull(s.state.value.data.selectedSessionId)
        assertTrue(api.clientIds.isEmpty())
        s.workflows.draft("next")
        s.workflows.mode(FollowUpMode.queue)
        s.workflows.addImage(added)
        assertNull(s.workflows.send())
        assertNull(s.workflows.send("step"))
        gate.complete(Unit); job.join()
        assertEquals(listOf(ws), api.createRequests)
        assertEquals(1, api.clientIds.size)
        assertEquals("first", api.sentText)
        assertEquals(listOf(original), api.sentImages)
        assertEquals(FollowUpMode.steer, api.sentMode)
        assertEquals("$ws#agent:created", s.state.value.activeKey())
        val chat = s.state.value.activeChat()
        assertEquals("next", chat.draft)
        assertEquals(listOf(added), chat.images)
        assertEquals(FollowUpMode.queue, chat.mode)
        assertFalse(chat.sending)
    }

    @Test fun dictationDuringCreationSurvivesEchoAndDelayedHttpConfirmation() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        val response = CompletableDeferred<Unit>()
        api.beforeSend = { response.await() }
        s.workflows.draft("第一句")
        val job = s.workflows.send()!!
        assertTrue(s.workflows.appendDictation("$ws#draft", s.workflows.generation, "补充"))
        gate.complete(Unit); runCurrent()
        val created = "$ws#agent:created"
        assertEquals(created, s.state.value.activeKey())
        assertTrue(s.chat(created).sending)
        assertNull(s.workflows.send())
        s.event(HappyClawSocketEvent.NewMessage(created, msg("sent", 1, "第一句").copy(
            chatJid = created, clientMessageId = api.clientIds.single())))
        assertEquals("第一句 补充", s.chat(created).draft)
        s.workflows.draft("第三句")
        response.complete(Unit); job.join()
        assertEquals("第一句", api.sentText)
        assertEquals("第三句", s.chat(created).draft)
        assertEquals(1, s.chat(created).messages.size)
    }

    @Test fun pickerAndSpeechResultsFollowTheDraftAfterFirstSendCompletes() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        val sent = OutgoingImageAttachment(data = "YQ==")
        s.workflows.draft("first")
        s.workflows.addImage(sent)
        val job = s.workflows.send()!!
        val target = s.state.value.composerKey()!!
        val generation = s.workflows.generation
        val early = OutgoingImageAttachment(data = "Yg==")
        val late = OutgoingImageAttachment(data = "Yw==")
        s.workflows.addImage(early, target)
        gate.complete(Unit); job.join()

        assertEquals("$ws#draft", target)
        assertEquals("$ws#agent:created", s.state.value.composerKey())
        s.workflows.addImage(late, target)
        s.workflows.addImage(sent, null)
        assertFalse(s.workflows.appendDictation(target, generation, "   "))
        assertFalse(s.workflows.appendDictation(target, generation, "wrong", visibleTarget = key))
        assertTrue(s.workflows.appendDictation(target, generation, " 第二句 ", visibleTarget = target))
        assertTrue(s.workflows.appendDictation(target, generation, "第三句"))
        assertEquals("第二句 第三句", s.state.value.activeChat().draft)
        assertEquals(listOf(early, late), s.state.value.activeChat().images)
        assertFalse(target in s.state.value.workflow.chats)
        assertEquals(listOf(sent), api.sentImages)
        assertEquals("first", api.sentText)
        assertEquals(1, api.clientIds.size)

        s.workflows.reset()
        assertFalse(s.workflows.appendDictation(target, generation, "stale"))
        assertFalse(s.workflows.appendDictation(target, s.workflows.generation, "unrelated"))
        assertEquals("第二句 第三句", s.state.value.activeChat().draft)
    }

    @Test fun aNewWorkspaceDraftDoesNotSendAttachmentsBackToTheRemovedSession() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        s.workflows.draft("first")
        val first = s.workflows.send()!!
        gate.complete(Unit); first.join()
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "created", "", "idle", "conversation", true))
        val target = s.state.value.composerKey()!!
        assertEquals("$ws#draft", target)
        val image = OutgoingImageAttachment(data = "YQ==")
        s.workflows.addImage(image, target)
        assertEquals(listOf(image), s.state.value.activeChat().images)
        api.createdId = "next"
        s.workflows.send()!!.join()
        val late = OutgoingImageAttachment(data = "Yg==")
        s.workflows.addImage(late, target)
        assertEquals("next", api.sentSid)
        assertEquals(listOf(image), api.sentImages)
        assertEquals(listOf(late), s.chat("$ws#agent:next").images)
        assertTrue(s.chat("$ws#agent:created").images.isEmpty())
        assertFalse(target in s.state.value.workflow.chats)
    }

    @Test fun emptyInputDoesNotCreateAndImageOnlySendKeepsReplacementAndNewMode() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        s.workflows.draft("   ")
        assertNull(s.workflows.send())
        assertTrue(api.createRequests.isEmpty())
        val image = OutgoingImageAttachment(data = "YQ==")
        val replacement = OutgoingImageAttachment(data = image.data)
        s.workflows.addImage(image)
        val job = s.workflows.send()!!
        s.workflows.removeImage(image.id)
        s.workflows.addImage(replacement)
        s.workflows.mode(FollowUpMode.steer)
        gate.complete(Unit); job.join()
        assertEquals("", api.sentText)
        assertEquals(listOf(image), api.sentImages)
        assertEquals(FollowUpMode.queue, api.sentMode)
        assertEquals(listOf(replacement), s.state.value.activeChat().images)
        assertEquals(FollowUpMode.steer, s.state.value.activeChat().mode)
        assertEquals("", s.state.value.activeChat().draft)
    }

    @Test fun firstSendStaysWithCreatedSessionAfterSwitchingWithinOrAcrossWorkspaces() = runTest {
        for (other in listOf(ws, "web:other")) {
            val gate = CompletableDeferred<Unit>()
            val s = emptyWorkspace(gate)
            s.workflows.draft("original")
            val job = s.workflows.send()!!
            val target = s.state.value.composerKey()!!
            val generation = s.workflows.generation
            s.workflows.draft("keep in original")
            s.event(HappyClawSocketEvent.SessionUpdated(other, "s2", "Two", "idle", "conversation", false))
            s.selectSession(other, "s2")
            s.workflows.draft("other draft")
            val image = OutgoingImageAttachment(data = "Yg==")
            s.workflows.addImage(image)
            val selected = s.state.value.activeChat()
            assertFalse(selected.sending)
            val loads = api.messageCalls
            gate.complete(Unit); job.join()
            val late = OutgoingImageAttachment(data = "Yw==")
            s.workflows.addImage(late, target)
            assertFalse(s.workflows.appendDictation(target, generation, "wrong session"))
            assertFalse(s.workflows.appendDictation(target, generation, "stale UI", visibleTarget = target))
            assertEquals(listOf(late), s.chat("$ws#agent:created").images)
            assertFalse(target in s.state.value.workflow.chats)
            assertEquals(other, s.state.value.data.selectedWorkspaceJid)
            assertEquals("s2", s.state.value.data.selectedSessionId)
            assertEquals(selected, s.state.value.activeChat())
            assertEquals(loads, api.messageCalls)
            assertEquals(ws, api.sentWorkspace)
            assertEquals("created", api.sentSid)
            assertEquals("original", api.sentText)
            assertTrue(api.sentImages.isEmpty())
            assertEquals("keep in original", s.chat("$ws#agent:created").draft)
            assertEquals("original", s.chat("$ws#agent:created").messages.single().content)
            assertTrue(s.state.value.data.sessionsByWorkspace.getValue(ws).any { it.id == "created" })
        }
    }

    @Test fun earlySessionAnnouncementDoesNotEnableDuplicateSendOrOverwriteTheOpenedComposer() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        s.workflows.draft("original")
        val job = s.workflows.send()!!
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "created", "Title", "idle", "conversation", false))
        assertNull(s.workflows.send("duplicate"))
        s.workflows.draft("workspace edit")
        s.selectSession(ws, "created")
        s.workflows.draft("next message")
        val added = OutgoingImageAttachment(data = "Yg==")
        s.workflows.addImage(added)
        gate.complete(Unit); job.join()
        assertEquals("Title", s.state.value.data.sessionsByWorkspace.getValue(ws).single().name)
        assertEquals(1, api.clientIds.size)
        assertEquals("original", api.sentText)
        assertTrue(api.sentImages.isEmpty())
        assertEquals("workspace edit\nnext message", s.state.value.activeChat().draft)
        assertEquals(listOf(added), s.state.value.activeChat().images)
    }

    @Test fun creationWaitsForAnIndependentSendAlreadyRunningInTheAnnouncedSession() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        s.workflows.draft("first")
        val creating = s.workflows.send()!!
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "created", "Title", "idle", "conversation", false))
        s.selectSession(ws, "created")
        s.workflows.draft("separate draft")
        val response = CompletableDeferred<Unit>()
        api.beforeSend = { response.await() }
        val action = s.workflows.send("step")!!
        gate.complete(Unit); runCurrent()
        assertTrue(creating.isActive)
        assertTrue(s.state.value.activeChat().sending)
        assertEquals(1, api.clientIds.size)
        response.complete(Unit); action.join(); creating.join()
        assertEquals(2, api.clientIds.distinct().size)
        assertEquals("first", api.sentText)
        assertEquals("separate draft", s.state.value.activeChat().draft)
        assertFalse(s.state.value.activeChat().sending)
    }

    @Test fun creationRechecksTheSendSlotWhenAnEarlySendIsImmediatelyReplaced() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        s.workflows.draft("first")
        val creating = s.workflows.send()!!
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "created", "Title", "idle", "conversation", false))
        s.selectSession(ws, "created")
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        api.beforeSend = { first.await() }
        val action = s.workflows.send("step one")!!
        var replacement: Job? = null
        action.invokeOnCompletion {
            api.beforeSend = { second.await() }
            replacement = s.workflows.send("step two")
        }
        gate.complete(Unit); runCurrent()
        assertEquals(1, api.clientIds.size)
        first.complete(Unit); runCurrent()
        assertTrue(replacement?.isActive == true)
        assertTrue(creating.isActive)
        assertTrue(s.chat("$ws#draft").sending)
        assertEquals(2, api.clientIds.size)
        second.complete(Unit); creating.join()
        assertTrue(replacement?.isCompleted == true)
        assertEquals(3, api.clientIds.distinct().size)
        assertEquals("first", api.sentText)
        assertFalse(s.state.value.activeChat().sending)
        assertFalse("$ws#draft" in s.state.value.workflow.chats)
    }

    @Test fun failureAfterCreationRetriesInPlaceWithTheSameClientId() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        val image = OutgoingImageAttachment(data = "YQ==")
        s.workflows.draft("first")
        s.workflows.addImage(image)
        api.sendError = IOException("lost response")
        val job = s.workflows.send()!!
        gate.complete(Unit); job.join()
        val id = api.clientIds.single()
        assertEquals("first", s.state.value.activeChat().draft)
        assertEquals(listOf(image), s.state.value.activeChat().images)
        assertEquals("unconfirmed", s.state.value.activeChat().error)
        api.sendError = null
        s.workflows.send()!!.join()
        assertEquals(listOf(ws), api.createRequests)
        assertEquals(listOf(id, id), api.clientIds)
        assertEquals("", s.state.value.activeChat().draft)
        assertTrue(s.state.value.activeChat().images.isEmpty())
    }

    @Test fun failedOrInvalidCreationLeavesEditableDraftAndRetriesLatestInput() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        val image = OutgoingImageAttachment(data = "YQ==")
        s.workflows.draft("first")
        s.workflows.addImage(image)
        val job = s.workflows.send()!!
        s.workflows.draft("updated")
        gate.completeExceptionally(IOException("creation failed")); job.join()
        assertEquals("creation failed", s.state.value.activeChat().error)
        assertEquals("updated", s.state.value.activeChat().draft)
        assertFalse(s.state.value.activeChat().sending)
        api.beforeCreate = {}
        api.createdId = " "
        s.workflows.send()!!.join()
        assertNull(s.state.value.data.selectedSessionId)
        assertTrue(api.clientIds.isEmpty())
        assertEquals(listOf(image), s.state.value.activeChat().images)
        assertFalse(s.state.value.activeChat().sending)
        api.createdId = "created"
        s.workflows.draft("retry")
        s.workflows.send()!!.join()
        assertEquals("retry", api.sentText)
        assertEquals(listOf(image), api.sentImages)
        assertEquals(1, api.clientIds.size)
        assertNull(s.state.value.activeChat().error)
        assertTrue(s.state.value.activeChat().images.isEmpty())
    }

    @Test fun cancellationAndResetRetireCreationWithoutUnlockingTheNextAttempt() = runTest {
        val gate = CompletableDeferred<Unit>()
        val s = emptyWorkspace(gate)
        s.workflows.draft("first")
        s.workflows.send()!!.cancelAndJoin()
        assertFalse(s.state.value.activeChat().sending)
        api.beforeCreate = { withContext(NonCancellable) { gate.await() } }
        val retired = s.workflows.send()!!
        s.workflows.reset()
        assertTrue(retired.isCancelled)
        val retryGate = CompletableDeferred<Unit>()
        api.beforeCreate = { retryGate.await() }
        val retry = s.workflows.send()!!
        gate.complete(Unit); retired.join()
        assertTrue(s.state.value.activeChat().sending)
        assertEquals("first", s.state.value.activeChat().draft)
        assertNull(s.state.value.data.selectedSessionId)
        assertTrue(api.clientIds.isEmpty())
        retryGate.complete(Unit); retry.join()
        assertEquals("first", api.sentText)
        assertEquals(1, api.clientIds.size)
    }

    @Test fun workspacesFallbackLoadPinAndCreateMutations() = runTest {
        api.bundled = false; val s = live(); assertTrue(api.sessionFetches > 0)
        s.workflows.pin(s.state.value.data.workspaces.first()); advanceUntilIdle(); assertTrue(s.state.value.data.workspaces.first().isPinned)
        s.workflows.pin(ws, s.state.value.data.sessionsByWorkspace[ws]!!.last()); advanceUntilIdle(); assertEquals("s2", s.state.value.data.sessionsByWorkspace[ws]!!.first().id)
        s.workflows.createSession(ws, "new"); advanceUntilIdle(); assertEquals("created", s.state.value.data.selectedSessionId)
    }
    @Test fun worktreesKeepSeparateDirectoriesRootCompletionsAndUploadPaths() = runTest {
        api.listing = { sid, path -> listOf(WorkspaceFileEntry("$sid-$path", "$sid-$path", "file")) }
        val s = live()
        val other = SessionAddress.runtimeJid(ws, "s2")
        s.workflows.files(ws, "s1", "src")!!.join()
        s.selectSession(ws, "s2")
        assertEquals("s2", s.state.value.fileSessionId(ws))
        assertNull(s.workflows.upload(ws, "s1", "stale", byteArrayOf(1), "text/plain", "src"))
        s.workflows.upload(ws, "s2", "root", byteArrayOf(1), "text/plain")!!.join()
        s.workflows.files(ws, "s2", "logs")!!.join()
        s.workflows.upload(ws, "s2", "b", byteArrayOf(2), "text/plain")!!.join()
        s.selectSession(ws, "s1")
        s.workflows.upload(ws, "s1", "a", byteArrayOf(3), "text/plain")!!.join()
        assertEquals(listOf("s2" to "", "s2" to "logs", "s1" to "src"), api.uploadRequests)
        val workflow = s.state.value.workflow
        assertEquals(mapOf(key to "src", other to "logs"), workflow.filePaths)
        assertEquals(mapOf(key to "s1-src", other to "s2-logs"), workflow.files.mapValues { it.value.single().name })
        assertEquals(mapOf(key to "s1-", other to "s2-"), workflow.autocompleteFiles.mapValues { it.value.single().name })
        assertEquals("s1-", autocompleteMatches("@s1", s.state.value)?.second?.single()?.first)
        assertNull(autocompleteMatches("@s2", s.state.value))
    }

    @Test fun busyWorktreeCannotBlockAnotherSessionOrPublishItsLateFiles() = runTest {
        val s = live()
        val other = SessionAddress.runtimeJid(ws, "s2")
        val gate = CompletableDeferred<Unit>()
        api.beforeFiles = { gate.await() }
        val first = s.workflows.files(ws, "s1", "slow")!!
        assertNull(s.workflows.files(ws, "s1", "duplicate"))
        s.selectSession(ws, "s2")
        val second = s.workflows.files(ws, "s2", "current")!!
        assertEquals(setOf("files:$key", "files:$other"), s.state.value.workflow.busy)
        gate.complete(Unit)
        first.join(); second.join(); advanceUntilIdle()
        assertEquals(mapOf(key to "", other to "current"), s.state.value.workflow.filePaths)
        assertTrue(s.state.value.workflow.busy.isEmpty())
        api.beforeFiles = { awaitCancellation() }
        s.workflows.files(ws, "s2", "cancelled")!!.cancelAndJoin()
        assertTrue(s.state.value.workflow.busy.isEmpty())
        api.beforeFiles = { throw IOException("failed listing") }
        s.workflows.files(ws, "s2", "failed")!!.join()
        assertEquals("current", s.state.value.workflow.filePaths[other])
        assertEquals("failed listing", s.state.value.workflow.error)
        assertTrue(s.state.value.workflow.busy.isEmpty())
    }

    @Test fun concurrentUploadsRefreshOnlyTheStillSelectedWorktree() = runTest {
        val s = live()
        val other = SessionAddress.runtimeJid(ws, "s2")
        val gate = CompletableDeferred<Unit>()
        api.beforeUpload = { gate.await() }
        val first = s.workflows.upload(ws, "s1", "a", byteArrayOf(1), "text/plain")!!
        s.selectSession(ws, "s2")
        val second = s.workflows.upload(ws, "s2", "b", byteArrayOf(2), "text/plain")!!
        assertEquals(setOf("upload:$key", "upload:$other"), s.state.value.workflow.busy)
        api.fileRequests.clear()
        gate.complete(Unit)
        first.join(); second.join()
        assertEquals(listOf("s2" to ""), api.fileRequests)
        assertTrue(s.state.value.workflow.busy.isEmpty())
    }

    @Test fun workspaceSwitchDuringDocumentReadRejectsEvenTheFallbackSession() = runTest {
        val other = "web:other"
        api.workspaceList += WorkspaceGroup(other, "Other", "other")
        val s = live()
        val selection = s.state.value.workflow.selectionRevision
        val target = s.workflows.uploadTarget(ws, "s1", "")!!
        val read = CompletableDeferred<PickedFile>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) { target.readAndUpload { read.await() } }
        assertTrue(pending.isActive)
        s.selectSession(other, "s1")
        assertEquals(other, s.state.value.data.selectedWorkspaceJid)
        assertEquals("s1", s.state.value.fileSessionId(ws))
        read.complete(PickedFile("late", byteArrayOf(1), "text/plain"))
        assertNull(pending.await())
        assertNull(s.workflows.uploadTarget(ws, "s1", "", s.workflows.generation, selection))
        s.selectSession(ws, "s1")
        assertNull(target.readAndUpload { error("stale picker must not read the document") })
        assertTrue(api.uploadRequests.isEmpty())
        assertTrue(s.state.value.workflow.busy.isEmpty())
    }

    @Test fun documentReadRetainsItsDirectoryRevisionAcrossNavigationAndReset() = runTest {
        val s = live()
        val file = PickedFile("fresh", byteArrayOf(1), "text/plain")
        for (change in listOf("round trip", "reset")) {
            val target = s.workflows.uploadTarget(ws, "s1", "")!!
            val gate = CompletableDeferred<Unit>()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { target.readAndUpload { gate.await(); file } }
            assertTrue(pending.isActive)
            if (change == "reset") s.workflows.reset() else {
                s.workflows.files(ws, "s1", "src")!!.join()
                s.workflows.files(ws, "s1", "")!!.join()
            }
            gate.complete(Unit)
            assertNull(change, pending.await())
            assertTrue(api.uploadRequests.isEmpty())
            assertTrue(s.state.value.workflow.busy.isEmpty())
        }
        s.workflows.files(ws, "s1", "src")!!.join()
        val fresh = s.workflows.uploadTarget(ws, "s1", "src")!!
        fresh.readAndUpload { yield(); file }!!.join()
        assertEquals(listOf("s1" to "src"), api.uploadRequests)
        assertNull(fresh.readAndUpload { error("consumed target") })
    }

    @Test fun cancelledDocumentReadCannotStartUploadEvenIfProviderReturnsBytes() = runTest {
        val s = live()
        val target = s.workflows.uploadTarget(ws, "s1")!!
        val gate = CompletableDeferred<Unit>()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            target.readAndUpload {
                withContext(NonCancellable) { gate.await() }
                PickedFile("cancelled", byteArrayOf(1), "text/plain")
            }
        }
        pending.cancel()
        gate.complete(Unit)
        pending.join()
        assertTrue(pending.isCancelled)
        assertTrue(api.uploadRequests.isEmpty())
        assertTrue(s.state.value.workflow.busy.isEmpty())
        assertNotNull(s.workflows.uploadTarget(ws, "s1"))
    }

    @Test fun changingDirectoriesInvalidatesPickerAndInFlightUploadRefreshEvenAfterReturn() = runTest {
        val s = live()
        val gate = CompletableDeferred<Unit>()
        api.beforeFiles = { gate.await() }
        val upload = s.workflows.upload(ws, "s1", "new", byteArrayOf(1), "text/plain", "")!!
        assertTrue(upload.isActive)
        api.beforeFiles = {}
        s.workflows.files(ws, "s1", "sub")!!.join()
        assertNull(s.workflows.upload(ws, "s1", "stale", byteArrayOf(1), "text/plain", ""))
        s.workflows.files(ws, "s1", "")!!.join()
        val latest = s.state.value.workflow.files[key]
        api.fileList = emptyList()
        gate.complete(Unit)
        upload.join()
        assertEquals(latest, s.state.value.workflow.files[key])
        assertEquals(latest, s.state.value.workflow.autocompleteFiles[key])
        assertTrue(s.state.value.workflow.busy.isEmpty())
    }

    @Test fun metadataStartedDuringUploadCannotUndoCompletedRootRefresh() = runTest {
        val s = live()
        val write = CompletableDeferred<Unit>()
        api.beforeUpload = { write.await() }
        val upload = s.workflows.upload(ws, "s1", "added.kt", byteArrayOf(1), "text/plain")!!
        val response = CompletableDeferred<Unit>()
        api.listing = { _, _ ->
            val beforeWrite = api.fileList
            response.await()
            beforeWrite
        }
        val metadata = s.workflows.loadSession()!!
        assertTrue(metadata.isActive)
        api.listing = { _, _ -> api.fileList }
        write.complete(Unit)
        upload.join()
        assertTrue(s.state.value.workflow.busy.isEmpty())
        assertEquals("added.kt", api.fileList.last().name)
        response.complete(Unit)
        metadata.join()
        assertEquals(api.fileList, s.state.value.workflow.files[key])
        assertEquals(api.fileList, s.state.value.workflow.autocompleteFiles[key])
        assertEquals("added.kt", autocompleteMatches("@added", s.state.value)?.second?.single()?.first)
    }

    @Test fun metadataStartedDuringRootRefreshCannotReplaceCompletionsAfterNavigation() = runTest {
        val s = live()
        val refresh = CompletableDeferred<List<WorkspaceFileEntry>>()
        api.listing = { _, _ -> refresh.await() }
        val browser = s.workflows.files(ws, "s1")!!
        val stale = CompletableDeferred<List<WorkspaceFileEntry>>()
        api.listing = { _, _ -> stale.await() }
        val metadata = s.workflows.loadSession()!!
        assertTrue(metadata.isActive)
        val root = listOf(WorkspaceFileEntry("root.kt", "root.kt", "file"))
        refresh.complete(root)
        browser.join()
        val inside = listOf(WorkspaceFileEntry("inside.kt", "src/inside.kt", "file"))
        api.listing = { _, _ -> inside }
        s.workflows.files(ws, "s1", "src")!!.join()
        stale.complete(emptyList())
        metadata.join()
        assertEquals("src", s.state.value.workflow.filePaths[key])
        assertEquals(inside, s.state.value.workflow.files[key])
        assertEquals(root, s.state.value.workflow.autocompleteFiles[key])

        // A subsequent root query should still update completions without replacing the subdirectory.
        api.listing = { _, _ -> emptyList() }
        s.workflows.loadSession()!!.join()
        assertEquals(emptyList<WorkspaceFileEntry>(), s.state.value.workflow.autocompleteFiles[key])
        assertEquals(inside, s.state.value.workflow.files[key])
    }

    @Test fun slowMetadataCannotReplaceNewRootAndRemovalRetiresPendingNavigation() = runTest {
        val s = live()
        val gate = CompletableDeferred<Unit>()
        api.beforeFiles = { gate.await() }
        val metadata = s.workflows.loadSession()!!
        api.beforeFiles = {}
        s.workflows.files(ws, "s1")!!.join()
        val fresh = api.fileList
        api.fileList = emptyList()
        gate.complete(Unit)
        metadata.join()
        assertEquals(fresh, s.state.value.workflow.files[key])
        assertEquals(fresh, s.state.value.workflow.autocompleteFiles[key])
        val pending = CompletableDeferred<Unit>()
        api.beforeFiles = { pending.await() }
        val navigation = s.workflows.files(ws, "s1", "deleted")!!
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true))
        pending.complete(Unit)
        navigation.join()
        assertNull(s.state.value.workflow.files[key])
        assertNull(s.state.value.workflow.filePaths[key])
        assertNull(s.state.value.workflow.autocompleteFiles[key])
        assertTrue(s.state.value.workflow.busy.isEmpty())
    }

    @Test fun restoredSessionRejectsRetiredComposerPreviewAndUploadEvenWhenTransportIgnoresCancellation() = runTest {
        val s = live()
        val oldComposer = s.workflows.composer()
        val retired = CompletableDeferred<Unit>()
        api.beforeOriginal = { withContext(NonCancellable) { retired.await() } }
        api.beforeUpload = { withContext(NonCancellable) { retired.await() } }
        val preview = s.workflows.original(photo(), 0)!!
        val upload = s.workflows.upload(ws, "s1", "old", byteArrayOf(1), "text/plain")!!
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true))
        assertTrue(preview.isCancelled && upload.isCancelled)
        assertTrue(s.state.value.workflow.busy.isEmpty())
        assertEquals(SessionAddress.runtimeJid(ws, "s2"), s.state.value.activeKey())

        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", false))
        s.selectSession(ws, "s1")
        s.workflows.composer().draft("new")
        oldComposer.draft("stale")
        assertEquals("new", s.chat().draft)
        val fresh = CompletableDeferred<Unit>()
        api.beforeUpload = { fresh.await() }
        val replacement = s.workflows.upload(ws, "s1", "new", byteArrayOf(2), "text/plain")!!
        val files = s.state.value.workflow.files[key]
        retired.complete(Unit)
        preview.join(); upload.join()
        assertNull(s.state.value.workflow.original)
        assertEquals(files, s.state.value.workflow.files[key])
        assertEquals(setOf("upload:$key"), s.state.value.workflow.busy)
        fresh.complete(Unit)
        replacement.join()
        assertTrue(s.state.value.workflow.busy.isEmpty())
        assertEquals("new", s.state.value.workflow.files.getValue(key).last().name)
    }

    @Test fun returningToSessionSupersedesInvalidatedSlowFileRefresh() = runTest {
        api.listing = { sid, path -> listOf(WorkspaceFileEntry("$sid-$path", "$sid-$path", "file")) }
        val s = live()
        s.workflows.files(ws, "s1", "sub")!!.join()
        val staleGate = CompletableDeferred<Unit>()
        var first = true
        api.beforeFiles = {
            if (first) {
                first = false
                staleGate.await()
            }
        }
        val stale = s.workflows.files(ws, "s1", "sub")!!
        s.selectSession(ws, "s2")
        s.selectSession(ws, "s1")
        val fresh = s.workflows.files(ws, "s1", "fresh")!!
        fresh.join()
        staleGate.complete(Unit)
        stale.join()
        assertEquals("fresh", s.state.value.workflow.filePaths[key])
        assertEquals("s1-fresh", s.state.value.workflow.files[key]!!.single().name)
        assertTrue(s.state.value.workflow.busy.isEmpty())
    }

    @Test fun staleDirectoryNavigationAndOriginalCallbacksAreRejected() = runTest {
        api.listing = { sid, path -> listOf(WorkspaceFileEntry("$sid-$path", "$sid-$path", "file")) }
        val s = live()
        s.workflows.files(ws, "s1", "src")!!.join()
        val renderedGeneration = s.workflows.generation
        val renderedSelection = s.state.value.workflow.selectionRevision
        s.workflows.files(ws, "s1", "src/lib", "src", renderedGeneration, renderedSelection)!!.join()
        assertEquals("src/lib", s.state.value.workflow.filePaths[key])
        api.fileRequests.clear()

        // Delayed parent/subdir callback from the pre-recomposition "src" frame must be rejected.
        assertNull(s.workflows.files(ws, "s1", "", "src", renderedGeneration, renderedSelection))
        assertNull(s.workflows.files(ws, "s1", "src/other", "src", renderedGeneration, renderedSelection))
        assertTrue(api.fileRequests.isEmpty())

        // After switching away and back to s1, callbacks carrying the older selectionRevision are rejected.
        val beforeRoundTrip = s.state.value.workflow.selectionRevision
        s.selectSession(ws, "s2")
        s.selectSession(ws, "s1")
        advanceUntilIdle()
        api.fileRequests.clear()
        assertEquals("src/lib", s.state.value.workflow.filePaths[key])
        assertNull(s.workflows.files(ws, "s1", "src", "src/lib", renderedGeneration, beforeRoundTrip))
        assertNull(s.workflows.original(photo(), 0, renderedGeneration, beforeRoundTrip))
        assertNull(s.state.value.workflow.original)
        assertTrue(api.fileRequests.isEmpty())
    }

    @Test fun originalPreviewUsesByteContentEquality() {
        val a = OriginalPreview(key, 1L, byteArrayOf(1, 2, 3))
        val b = OriginalPreview(key, 1L, byteArrayOf(1, 2, 3))
        val c = OriginalPreview(key, 1L, byteArrayOf(1, 2, 4))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }

    @Test fun filesBrowseAndUploadRefreshAuthoritativeFiles() = runTest {
        val s = live(); s.workflows.files(ws, "s1", "src"); advanceUntilIdle(); assertEquals("src", s.state.value.workflow.filePaths[key])
        s.workflows.upload(ws, "s1", "new.kt", byteArrayOf(1, 2), "text/plain"); advanceUntilIdle()
        assertEquals("src", api.uploadPath); assertTrue(s.state.value.workflow.files[key]!!.any { it.name == "new.kt" })
    }
    @Test fun agentsLoadAllFourPromptSectionsAndFailureCanRetry() = runTest {
        val s = live(); api.agentError = IOException("offline"); s.selectTab(AppTab.agents); advanceUntilIdle(); assertNotNull(s.state.value.banner)
        api.agentError = null; s.refresh(AppTab.agents); advanceUntilIdle()
        val p = s.state.value.data.agents.single(); assertEquals(listOf("identity", "soul", "agents", "tools"), listOf(p.identityPrompt, p.soulPrompt, p.agentsPrompt, p.toolsPrompt))
    }
    @Test fun automationsLoadWorkItemsAndCreateEditToggleRunDelete() = runTest {
        val s = live(); s.selectTab(AppTab.automations); advanceUntilIdle(); assertEquals("work", s.state.value.workflow.workItems.single().id)
        val item = s.state.value.data.automations.single()
        s.workflows.toggle(item); advanceUntilIdle(); assertFalse(s.state.value.data.automations.single().isActive)
        for (kind in listOf("cron", "interval", "once")) {
            s.workflows.save(item.copy(id = kind, schedule = AutomationSchedule(kind)), true); advanceUntilIdle()
        }
        s.workflows.save(item.copy(name = "edited"), false); advanceUntilIdle(); assertEquals("edited", s.state.value.data.automations.find { it.id == item.id }!!.name)
        s.workflows.run(item); advanceUntilIdle(); assertEquals(item.id, api.ran)
        s.workflows.delete(item); advanceUntilIdle(); assertFalse(s.state.value.data.automations.any { it.id == item.id })
    }
    @Test fun mutationFailureIsVisibleAndDoesNotChangeAutomation() = runTest {
        val s = live(); s.selectTab(AppTab.automations); advanceUntilIdle(); api.mutationError = IOException("offline")
        s.workflows.toggle(s.state.value.data.automations.single()); advanceUntilIdle()
        assertTrue(s.state.value.data.automations.single().isActive); assertEquals("offline", s.state.value.workflow.error); assertTrue(s.state.value.workflow.busy.isEmpty())
    }
    @Test fun followUpSteerUsesExpectedRunAndFailureReloadsQueue() = runTest {
        val s = live(); s.event(HappyClawSocketEvent.RunStarted(key, "live-77")); api.followResponse = FollowUpActionResponse(false, message = "当前轮次已结束")
        s.workflows.followUp("q1", FollowUpQueueAction.steer); advanceUntilIdle()
        assertEquals("live-77", api.expectedRun); assertEquals("当前轮次已结束", s.state.value.workflow.error); assertEquals(api.queue, s.chat().followUps)
        api.followError = IOException("offline"); api.queue = emptyList(); s.workflows.followUp("q1", FollowUpQueueAction.cancel); advanceUntilIdle(); assertTrue(s.chat().followUps.isEmpty())
    }
    @Test fun onlyMissingReleasedMessagesQueueHistoryAndAFailedRefreshDoesNotLoop() = runTest {
        val s = live()
        val before = api.messageCalls
        val gate = CompletableDeferred<Unit>()
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("known", 1)), false)
        api.beforeFiles = { gate.await() }
        s.workflows.loadSession()
        fun release(id: String) = s.event(HappyClawSocketEvent.FollowUpUpdate(key, emptyList(),
            FollowUpTransition(id, "released", "2026-12-06T01:00:00Z", "run")))
        release("known")
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(before + 1, api.messageCalls)

        val second = CompletableDeferred<Unit>()
        api.beforeFiles = { second.await() }
        s.workflows.loadSession()
        repeat(3) { release("missing") }
        api.beforeMessages = { throw IOException("history unavailable") }
        second.complete(Unit); advanceUntilIdle()
        assertEquals(before + 3, api.messageCalls)
        assertEquals("history unavailable", s.chat().error)
        assertEquals("known", s.chat().messages.single().id)
        assertFalse(s.chat().loading)
    }

    @Test fun followUpUpdatesContentDeliveryAndDeletionInTimeline() = runTest {
        val s = live(); s.event(HappyClawSocketEvent.NewMessage(key, msg("q1", 1)))
        s.event(HappyClawSocketEvent.FollowUpUpdate(key, listOf(api.queue.single().copy(content = "edited")), FollowUpTransition("q1", "released", "2026-12-06T01:00:00Z", "run")))
        assertEquals("edited", s.chat().messages.single().content); assertEquals("released", s.chat().messages.single().deliveryStatus)
        s.event(HappyClawSocketEvent.MessageDeleted(key, "q1")); assertTrue(s.chat().messages.isEmpty()); assertTrue(s.chat().followUps.isEmpty())
    }
    @Test fun traceCachesSuccessFailsAndRecoversOnForceRetry() = runTest {
        val s = live(); val message = msg("m", 1, assistant = true, turn = "turn")
        api.traceError = IOException("failed"); s.workflows.trace(message); advanceUntilIdle(); assertTrue("$key:turn" in s.state.value.workflow.traceErrors)
        api.traceError = null; s.workflows.trace(message, true); advanceUntilIdle(); assertEquals("thinking", s.state.value.workflow.traces["$key:turn"]!!.thinking)
        val calls = api.traceCalls; s.workflows.trace(message); advanceUntilIdle(); assertEquals(calls, api.traceCalls)
    }
    @Test fun modelUpdateResetAndOriginalImageUseCapturedSession() = runTest {
        val s = live(); api.modelValue = HappyClawFixtures.demoModelSelectionState; s.workflows.loadSession(); advanceUntilIdle()
        s.workflows.setModel("config", "model", "high"); advanceUntilIdle(); assertEquals("model", s.chat().model!!.selectedModel)
        s.workflows.setModel(null, null, null); advanceUntilIdle(); assertNull(s.chat().model!!.selectedModelConfigId)
        s.workflows.original(photo(), 0)!!.join()
        val preview = requireNotNull(s.state.value.workflow.original)
        assertArrayEquals(byteArrayOf(9), preview.bytes)
        assertEquals(key, preview.sessionKey)
        assertEquals(s.state.value.workflow.originalRequest, preview.requestId)
        s.selectSession(ws, "s2")
        assertNull(s.state.value.workflow.original)
        assertNull(s.workflows.original(photo(), 0))
    }

    private fun photo() = msg("m", 1).copy(attachments = listOf(MessageAttachment(data = "YQ==", hasOriginal = true)))

    @Test fun originalCannotReappearAfterSwitchReturnDismissOrReset() = runTest {
        val s = live()
        for (scenario in listOf("switch", "return", "dismiss", "reset")) {
            val gate = CompletableDeferred<Unit>()
            api.beforeOriginal = { gate.await() }
            val request = s.workflows.original(photo(), 0)!!
            assertTrue(request.isActive)
            when (scenario) {
                "switch" -> s.selectSession(ws, "s2")
                "return" -> { s.selectSession(ws, "s2"); s.selectSession(ws, "s1") }
                "dismiss" -> s.workflows.dismissOriginal()
                "reset" -> s.workflows.reset()
            }
            gate.complete(Unit)
            request.join()
            assertNull(scenario, s.state.value.workflow.original)
            assertTrue(s.state.value.workflow.busy.isEmpty())
            s.selectSession(ws, "s1")
        }
    }

    @Test fun originalLatestRequestWinsAndStaleDismissCannotCloseIt() = runTest {
        val s = live()
        val gate = CompletableDeferred<Unit>()
        api.beforeOriginal = { gate.await() }
        val old = s.workflows.original(photo(), 0)!!
        val oldId = s.state.value.workflow.originalRequest
        val inline = photo().copy(attachments = listOf(MessageAttachment(data = "Yg==")))
        s.workflows.original(inline, 0)!!.join()
        s.workflows.dismissOriginal(oldId)
        gate.complete(Unit)
        old.join()
        assertArrayEquals(byteArrayOf(98), s.state.value.workflow.original?.bytes)
        assertNull(s.workflows.original(photo(), 1))
        s.workflows.dismissOriginal()
        assertNull(s.state.value.workflow.original)
    }

    @Test fun cancelledOrFailedOriginalReleasesBusyAndCanRetry() = runTest {
        val s = live()
        api.beforeOriginal = { awaitCancellation() }
        s.workflows.original(photo(), 0)!!.cancelAndJoin()
        assertNull(s.state.value.workflow.error)
        assertTrue(s.state.value.workflow.busy.isEmpty())
        api.beforeOriginal = { throw IOException("image failed") }
        s.workflows.original(photo(), 0)!!.join()
        assertEquals("image failed", s.state.value.workflow.error)
        assertNull(s.state.value.workflow.original)
        assertTrue(s.state.value.workflow.busy.isEmpty())
        api.beforeOriginal = {}
        s.workflows.original(photo(), 0)!!.join()
        assertNotNull(s.state.value.workflow.original)
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true))
        assertNull(s.state.value.workflow.original)
    }
    @Test fun offlineRestoreWithoutCacheKeepsShellAndRetriesWhenNetworkReturns() = runTest {
        credentials.value = ServerCredentials("https://claw.example", "alice", "token"); api.meError = IOException("offline")
        val s = store(); s.restoreSavedSession(); advanceUntilIdle(); assertTrue(s.state.value.offline); assertEquals(ConnectionState.connected, s.state.value.connection); assertNotNull(credentials.value)
        api.meError = null; network.value = true; advanceUntilIdle(); assertFalse(s.state.value.offline); assertEquals("alice", s.state.value.currentUser!!.username)
        api.meError = HappyClawApiError.Unauthorized(); s.restoreSavedSession(); advanceUntilIdle(); assertEquals(ConnectionState.signedOut, s.state.value.connection); assertNull(credentials.value)
    }
    @Test fun removingSelectionLoadsAndPersistsReplacementBeforeItsHistoryReturns() = runTest {
        val s = live()
        val replacement = "$ws#agent:s2"
        val gate = CompletableDeferred<Unit>()
        api.beforeMessages = { gate.await() }
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("replacement", 2)), false)
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true))
        runCurrent()
        assertEquals(replacement, s.state.value.activeKey())
        assertTrue(s.chat(replacement).loading)
        assertFalse(s.chat(replacement).canUseQuickCommands())
        assertEquals("s2", api.hydrationRequests.last())
        assertEquals(s.state.value.data, snapshots.values.getValue(credentials.value!!))
        gate.complete(Unit); advanceUntilIdle()
        assertEquals("replacement", s.chat(replacement).messages.single().id)
        assertEquals(replacement, s.chat(replacement).messages.single().chatJid)
        assertFalse(s.chat(replacement).loading)
        val calls = api.messageCalls
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true))
        assertEquals(replacement, s.state.value.activeKey())
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s2", "two", "idle", "conversation", true))
        advanceUntilIdle()
        assertNull(s.state.value.activeKey())
        assertNull(snapshots.values.getValue(credentials.value!!).selectedSessionId)
        assertEquals(calls, api.messageCalls)
        assertTrue(s.state.value.workflow.chats.isEmpty())
    }

    @Test fun retirementClearsBufferedStreamCachesAndCommandsEvenWhenTransportIgnoresCancellation() = runTest {
        val s = live()
        val other = "$ws#agent:s2"
        val message = msg("a", 1, assistant = true, turn = "t")
        s.workflows.trace(message)!!.join()
        s.workflows.trace(message.copy(chatJid = other))!!.join()
        api.traceError = IOException("unavailable")
        s.workflows.trace(message.copy(turnId = "failed"))!!.join()
        api.traceError = null
        val gate = CompletableDeferred<Unit>()
        api.beforeTrace = { withContext(NonCancellable) { gate.await() } }
        val trace = s.workflows.trace(message.copy(turnId = "late"))!!
        s.workflows.original(message.copy(attachments = listOf(MessageAttachment(data = "YQ==", hasOriginal = true))), 0)!!.join()
        s.event(HappyClawSocketEvent.RunnerState(key, "running"))
        s.event(HappyClawSocketEvent.RunStarted(key, "r"))
        s.delta("text_delta", "private")
        s.delta("text_delta", "buffered")
        assertEquals("private", s.chat().partial)
        assertTrue(key in s.state.value.workflow.autocompleteFiles)
        assertTrue("$key:late" in s.state.value.workflow.loadingTraces)
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true))
        assertTrue(trace.isCancelled)
        assertNull(s.workflows.loadSession(key))
        assertNull(s.workflows.trace(message))
        s.event(HappyClawSocketEvent.NewMessage(key, message))
        s.event(HappyClawSocketEvent.RunnerState(key, "running"))
        s.event(HappyClawSocketEvent.ActiveRunSnapshot(listOf(ActiveRunEntry(key, "late")), emptyList()))
        s.delta("text_delta", "late")
        advanceTimeBy(100); runCurrent()
        with(s.state.value.workflow) {
            assertFalse(key in chats || key in runnerStates || key in autocompleteFiles)
            assertEquals(setOf("$other:t"), traces.keys)
            assertTrue(traceErrors.isEmpty() && loadingTraces.isEmpty() && busy.isEmpty())
            assertNull(original)
        }
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", false))
        s.event(HappyClawSocketEvent.RunStarted(key, "r"))
        s.delta("text_delta", "new")
        gate.complete(Unit); advanceUntilIdle()
        assertEquals("new", s.chat().partial)
        assertTrue(s.chat().messages.isEmpty())
        assertFalse("$key:late" in s.state.value.workflow.traces)
    }

    @Test fun removingStoppedSessionFlushesOnlyLiveStreamsAndForgetsTheStopOnRestore() = runTest {
        val s = live()
        val other = "$ws#agent:s2"
        s.event(HappyClawSocketEvent.RunStarted(key, "old"))
        s.delta("text_delta", "prefix")
        s.workflows.stop()!!.join()
        assertEquals("prefix", s.chat().messages.single().content)
        s.delta("text_delta", "discard")
        s.delta("text_delta", "keep", other)
        assertEquals("", s.chat(other).partial)

        val removal = HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true)
        s.event(removal)
        assertFalse(key in s.state.value.workflow.chats)
        assertEquals("keep", s.chat(other).partial)
        s.delta("text_delta", "late")
        s.event(removal.copy(removed = false))
        // A restored session can receive text before its first RunStarted event.
        s.delta("text_delta", "fresh")
        advanceTimeBy(expectedStreamWindowMs); runCurrent()
        assertEquals("fresh", s.chat().partial)
        assertTrue(s.chat().streaming)
        assertTrue(s.chat().messages.isEmpty())
    }

    @Test fun removingSessionCancelsPendingStopEvenIfRestoredWithTheSameRunId() = runTest {
        val s = live()
        val gate = CompletableDeferred<Unit>()
        api.beforeStop = { withContext(NonCancellable) { gate.await() } }
        s.event(HappyClawSocketEvent.RunStarted(key, "run"))
        s.delta("text_delta", "old")
        val stop = s.workflows.stop()!!
        val removal = HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true)
        try {
            s.event(removal)
            assertTrue(stop.isCancelled)
            assertFalse("stop:$key" in s.state.value.workflow.busy)
            s.event(removal.copy(removed = false))
            s.event(HappyClawSocketEvent.RunStarted(key, "run"))
            s.delta("text_delta", "new")
        } finally { gate.complete(Unit) }
        stop.join()
        advanceTimeBy(expectedStreamWindowMs); runCurrent()
        assertEquals("new", s.chat().partial)
        assertTrue(s.chat().streaming)
        assertTrue(s.chat().messages.isEmpty())
    }

    @Test fun workspaceRefreshCannotUndoSocketDeletionAndCanLaterRestoreAccess() = runTest {
        val s = live()
        val gate = CompletableDeferred<Unit>()
        api.beforeWorkspaces = { gate.await() }
        val pending = s.refresh(AppTab.workspaces)!!
        runCurrent()
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true))
        gate.complete(Unit); pending.join()
        assertEquals(listOf("s2"), s.state.value.data.sessionsByWorkspace.getValue(ws).map { it.id })
        assertFalse(key in s.state.value.workflow.chats)
        s.refresh(AppTab.workspaces)!!.join()
        s.selectSession(ws, "s1")
        s.event(HappyClawSocketEvent.NewMessage(key, msg("visible", 1)))
        assertEquals("visible", s.chat().messages.single().id)
        api.sessionList = api.sessionList.filterNot { it.id == "s1" }
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("other", 2)), false)
        s.refresh(AppTab.workspaces)!!.join(); advanceUntilIdle()
        assertFalse(key in s.state.value.workflow.chats)
        assertFalse(key in s.state.value.workflow.autocompleteFiles)
        assertEquals("other", s.state.value.activeChat().messages.single().id)
        assertEquals("s2", snapshots.values.getValue(credentials.value!!).selectedSessionId)
    }

    @Test fun staleWorkspaceListKeepsNewlyAnnouncedReplacementAndItsPendingHistory() = runTest {
        api.sessionList = listOf(SessionInfo("s1", "one"))
        val s = live()
        val replacement = "$ws#agent:s2"
        val listing = CompletableDeferred<Unit>()
        val history = CompletableDeferred<Unit>()
        api.beforeWorkspaces = { listing.await() }
        api.beforeMessages = { history.await() }
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("replacement", 2)), false)
        val refresh = s.refresh(AppTab.workspaces)!!
        runCurrent()
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s2", "two", "idle", "conversation", false))
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true))
        assertTrue(s.chat(replacement).loading)
        listing.complete(Unit); refresh.join(); runCurrent()
        assertEquals(replacement, s.state.value.activeKey())
        assertEquals(listOf("s2"), s.state.value.data.sessionsByWorkspace.getValue(ws).map { it.id })
        assertEquals("s2", snapshots.values.getValue(credentials.value!!).selectedSessionId)
        assertTrue(s.chat(replacement).loading)
        history.complete(Unit); advanceUntilIdle()
        assertEquals("replacement", s.chat(replacement).messages.single().id)
        assertEquals(1, api.hydrationRequests.count { it == "s2" })
        assertFalse(s.chat(replacement).loading)
        // A subsequent authoritative list can remove the replacement normally.
        api.sessionList = emptyList()
        s.refresh(AppTab.workspaces)!!.join(); advanceUntilIdle()
        assertNull(s.state.value.activeKey())
        assertTrue(s.state.value.workflow.chats.isEmpty())
        assertNull(snapshots.values.getValue(credentials.value!!).selectedSessionId)
    }

    @Test fun deniedSessionListAlsoRetiresSessionsAnnouncedWhileWaiting() = runTest {
        val s = live()
        api.bundled = false
        api.sessionError = ws
        api.sessionFailure = HappyClawApiError.ServerError(404, "gone")
        val gate = CompletableDeferred<Unit>()
        api.beforeSessions = { gate.await() }
        val refresh = s.refresh(AppTab.workspaces)!!
        runCurrent()
        val added = "$ws#agent:new"
        s.event(HappyClawSocketEvent.SessionUpdated(ws, "new", "new", "idle", "conversation", false))
        s.event(HappyClawSocketEvent.NewMessage(added, msg("private", 1, assistant = true, source = "scheduled_task_result")))
        assertEquals("private", s.chat(added).messages.single().id)
        gate.complete(Unit); refresh.join(); advanceUntilIdle()
        assertTrue(s.state.value.data.sessionsByWorkspace.getValue(ws).isEmpty())
        assertTrue(s.state.value.workflow.chats.isEmpty())
        assertTrue(s.state.value.briefingItems().isEmpty())
        assertNull(s.state.value.activeKey())
    }

    @Test fun transientSessionListFailureKeepsCacheButForbiddenWorkspaceRetiresIt() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.NewMessage(key, msg("private", 1)))
        s.workflows.files(ws, "s1", "private")!!.join()
        s.workflows.original(photo(), 0)!!.join()
        api.bundled = false
        api.sessionError = ws
        s.refresh(AppTab.workspaces)!!.join()
        assertEquals("private", s.chat().messages.single().id)
        assertEquals("private", s.state.value.workflow.filePaths[key])
        assertEquals(key, s.state.value.workflow.original?.sessionKey)
        api.sessionFailure = HappyClawApiError.ServerError(403, "forbidden")
        s.refresh(AppTab.workspaces)!!.join()
        assertNull(s.state.value.activeKey())
        assertNull(s.state.value.workflow.original)
        assertFalse(key in s.state.value.workflow.files)
        assertFalse(key in s.state.value.workflow.filePaths)
        assertFalse(key in s.state.value.workflow.autocompleteFiles)
        assertTrue(s.state.value.workflow.chats.isEmpty())
        assertTrue(s.state.value.data.sessionsByWorkspace.getValue(ws).isEmpty())
    }

    @Test fun deletionDuringHydrationLatestAndOlderPagesSuppressesOnlyStaleRowsInThatSession() = runTest {
        val s = live()
        val other = "$ws#agent:s2"
        val rows = listOf(msg("q1", 1), msg("keep", 2))
        api.page = HappyClawApiClient.MessagesPage(rows, true)
        api.older = api.page
        for (mode in listOf("latest", "hydrate", "older")) {
            val gate = CompletableDeferred<Unit>()
            if (mode == "hydrate") {
                api.hydration = SessionHydrationPayload(rows, true, null, api.queue, null)
                api.beforeHydrate = { gate.await() }
            } else api.beforeMessages = { gate.await() }
            val pending = s.workflows.loadSession(key, older = mode == "older")!!
            s.event(HappyClawSocketEvent.MessageDeleted(key, "q1"))
            s.event(HappyClawSocketEvent.MessageDeleted(other, "keep"))
            gate.complete(Unit); pending.join()
            assertEquals(mode, listOf("keep"), s.chat().messages.map { it.id })
            assertTrue(mode, s.chat().followUps.isEmpty())
            assertFalse(s.chat().loading)
            api.hydration = null
        }
        // A newer authoritative request is allowed to reuse the same ID.
        s.workflows.loadSession(key)!!.join()
        assertEquals(listOf("q1", "keep"), s.chat().messages.map { it.id })
        assertEquals("q1", s.chat().followUps.single().id)
    }

    @Test fun workspaceRefreshDroppingTheLastSessionInvalidatesQueuedAndDelayedHistory() = runTest {
        val s = live()
        val before = api.messageCalls
        val gate = CompletableDeferred<Unit>()
        api.beforeFiles = { gate.await() }
        s.workflows.loadSession()
        s.event(HappyClawSocketEvent.RunFinished(key, "run"))
        s.event(HappyClawSocketEvent.Resumed(1, true))
        api.workspaceList = emptyList()
        s.refresh(AppTab.workspaces)!!.join()
        assertNull(s.state.value.activeKey())
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(before + 1, api.messageCalls)
        assertFalse(s.chat().loading)
    }

    @Test fun removalOrResetCancelsPendingAndDelayedHistoryEvenIfTheKeyIsReused() = runTest {
        for (remove in listOf(true, false)) {
            val s = live()
            val before = api.messageCalls
            val retired = CompletableDeferred<Unit>()
            api.beforeMessages = { withContext(NonCancellable) { retired.await() } }
            val job = s.workflows.loadSession()!!
            s.event(HappyClawSocketEvent.RunFinished(key, "run"))
            s.event(HappyClawSocketEvent.Resumed(1, true)); runCurrent()
            if (remove) {
                // The replacement has a bundled page, so the standalone read count still isolates s1.
                api.hydration = SessionHydrationPayload(emptyList(), false, null, emptyList(), null)
                s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", true))
                assertEquals("s2", api.hydrationRequests.last())
                assertTrue(s.chat("$ws#agent:s2").latestPageLoaded)
                api.hydration = null
                s.event(HappyClawSocketEvent.SessionUpdated(ws, "s1", "one", "idle", "conversation", false))
            } else s.workflows.reset()
            assertTrue(job.isCancelled)
            assertFalse(s.chat().loading)

            val current = CompletableDeferred<Unit>()
            api.beforeMessages = { current.await() }
            api.page = HappyClawApiClient.MessagesPage(listOf(msg("retired", 1)), false)
            s.workflows.loadSession(key)
            retired.complete(Unit); advanceTimeBy(1_000); runCurrent()
            assertTrue(s.chat().loading)
            assertTrue(s.chat().messages.isEmpty())
            api.page = HappyClawApiClient.MessagesPage(listOf(msg("current", 2)), false)
            current.complete(Unit); advanceUntilIdle()
            assertEquals(before + 2, api.messageCalls)
            assertEquals("current", s.chat().messages.single().id)
            assertFalse(s.chat().loading)
            api.page = HappyClawApiClient.MessagesPage(emptyList(), false)
        }
    }

    @Test fun logoutAndNewIdentityDiscardBothImmediateAndDelayedCompensation() = runTest {
        val s = live()
        val before = api.messageCalls
        val gate = CompletableDeferred<Unit>()
        api.beforeFiles = { withContext(NonCancellable) { gate.await() } }
        s.workflows.loadSession()
        s.event(HappyClawSocketEvent.Resumed(1, true))
        s.event(HappyClawSocketEvent.RunFinished(key, "old")); runCurrent()
        s.signOut().join()
        assertTrue(s.state.value.workflow.chats.isEmpty())
        api.beforeFiles = {}
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("new-account", 2)), false)
        s.signIn("https://other.example", "bob", "pw"); runCurrent()
        assertEquals("bob", s.state.value.currentUser?.username)
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(before + 2, api.messageCalls)
        assertEquals("new-account", s.chat().messages.single().id)
        assertFalse(s.chat().loading)
    }

    @Test fun logoutCancelsNonCooperativeLoadsAndCannotLeakIntoDemo() = runTest {
        val s = live(); val gate = CompletableDeferred<Unit>(); api.beforeMessages = { withContext(NonCancellable) { gate.await() } }
        s.workflows.loadSession(); runCurrent(); s.enterDemoMode(); gate.complete(Unit); advanceUntilIdle()
        assertTrue(s.state.value.isDemo); assertEquals(HappyClawFixtures.initialMessages, s.state.value.activeChat().messages)
    }
    @Test fun demoStreamingIsOfflineIncrementalAndStopOrLogoutCancelsIt() = runTest {
        val s = store(); s.enterDemoMode(); s.workflows.draft("测试"); s.workflows.send(); runCurrent()
        assertTrue(s.state.value.activeChat().streaming); assertTrue(s.state.value.activeChat().steps.any { it.kind == StepKind.thinking })
        advanceTimeBy(801); runCurrent(); assertTrue(s.state.value.activeChat().partial.contains("测试"))
        advanceUntilIdle(); assertFalse(s.state.value.activeChat().streaming); assertTrue(s.state.value.activeChat().messages.last().content.contains("Demo")); assertEquals(0, api.messageCalls)
        s.workflows.draft("stop"); s.workflows.send(); runCurrent(); s.workflows.stop(); advanceUntilIdle(); assertFalse(s.state.value.activeChat().streaming)
        s.workflows.draft("logout"); s.workflows.send(); runCurrent(); s.signOut(); advanceUntilIdle(); assertTrue(s.state.value.workflow.chats.isEmpty())
    }
    @Test fun demoFollowUpActionMatrix() = runTest {
        val s = store(); s.enterDemoMode(); val k = s.state.value.activeKey()!!
        val q = listOf(QueuedFollowUp("d1", k, "u", "User", "first", "2026-12-06T01:00:00Z"), QueuedFollowUp("d2", k, "u", "User", "second", "2026-12-06T01:01:00Z"))
        s.event(HappyClawSocketEvent.FollowUpUpdate(k, q, null))
        s.workflows.followUp("d1", FollowUpQueueAction.edit, "edited"); advanceUntilIdle(); assertEquals("edited", s.state.value.activeChat().followUps.first().content)
        s.workflows.followUp("d2", FollowUpQueueAction.moveUp); advanceUntilIdle(); assertEquals("d2", s.state.value.activeChat().followUps.first().id)
        s.workflows.followUp("d2", FollowUpQueueAction.moveDown); advanceUntilIdle(); assertEquals("d1", s.state.value.activeChat().followUps.first().id)
        s.workflows.followUp("d1", FollowUpQueueAction.steer); advanceUntilIdle(); assertTrue(s.state.value.activeChat().messages.any { it.id == "d1" })
        s.workflows.followUp("d2", FollowUpQueueAction.cancel); advanceUntilIdle(); assertTrue(s.state.value.activeChat().followUps.isEmpty())
    }
    @Test fun composerAutocompleteMatchesAppleTrailingTokenRules() {
        assertEquals(ComposerTrigger(true, "fr", 0), composerTrigger("/fr")); assertNull(composerTrigger("hello /fr"))
        assertEquals(ComposerTrigger(false, "src", 6), composerTrigger("hello @src")); assertNull(composerTrigger("@\"src/file\" ")); assertNull(composerTrigger(""))
    }

    @Test fun retryKeepsShellDraftsAndCoalescesWhileMeIsPending() = runTest {
        val saved = ServerCredentials("https://claw.example", "alice", "token")
        credentials.value = saved
        snapshots.values[saved] = StateSnapshot(listOf(WorkspaceGroup(ws, "Main", "main")), mapOf(ws to listOf(SessionInfo("s1", "one"))), selectedWorkspaceJid = ws, selectedSessionId = "s1")
        api.meError = IOException("offline"); val s = store(); s.restoreSavedSession(); advanceUntilIdle(); s.workflows.draft("keep draft")
        val gate = CompletableDeferred<Unit>(); api.beforeMe = { gate.await() }; api.meError = null
        network.value = true; runCurrent(); val retry = s.refresh(); runCurrent()
        assertEquals(ConnectionState.connected, s.state.value.connection); assertEquals("keep draft", s.state.value.activeChat().draft)
        assertSame(retry, s.refresh()); gate.complete(Unit); advanceUntilIdle()
        assertFalse(s.state.value.offline); assertEquals("keep draft", s.state.value.activeChat().draft)
    }
    @Test fun missingContextEndpointDoesNotBlockModelsOrFiles() = runTest {
        api.contextError = HappyClawApiError.UnsupportedEndpoint(ServerCapability.contextUsage); api.modelValue = SessionModelSelectionState(options = emptyList())
        val s = live(); assertNotNull(s.chat().model); assertEquals(api.fileList, s.state.value.workflow.files[key]); assertNull(s.chat().error); assertTrue(ServerCapability.contextUsage in s.state.value.workflow.unsupported)
    }
    @Test fun absentSessionBundleFetchesEveryWorkspaceAndLoadsActiveChat() = runTest {
        api.bundled = false
        api.workspaceList = listOf(WorkspaceGroup(ws, "Main", "main"), WorkspaceGroup("web:second", "Second", "second"))
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("history", 1)), false)
        val s = live()
        assertEquals(listOf(ws, "web:second"), api.fetchedWorkspaces)
        assertEquals(setOf(ws, "web:second"), s.state.value.data.sessionsByWorkspace.keys)
        assertEquals("s1", s.state.value.data.selectedSessionId)
        assertEquals("history", s.chat().messages.single().id)
        assertNull(s.state.value.banner)
    }
    @Test fun unsupportedMetadataAndTraceLeaveHistoryAndFilesUsableWithoutBanners() = runTest {
        api.page = HappyClawApiClient.MessagesPage(listOf(msg("history", 1)), false)
        api.contextError = HappyClawApiError.UnsupportedEndpoint(ServerCapability.contextUsage)
        api.modelError = HappyClawApiError.UnsupportedEndpoint(ServerCapability.modelSelection)
        api.queueError = HappyClawApiError.UnsupportedEndpoint(ServerCapability.followUps)
        api.traceError = HappyClawApiError.UnsupportedEndpoint(ServerCapability.turnTraces)
        val s = live()
        s.workflows.trace(msg("history", 1, turn = "turn")); advanceUntilIdle()
        assertEquals(setOf(ServerCapability.contextUsage, ServerCapability.modelSelection, ServerCapability.followUps, ServerCapability.turnTraces), s.state.value.workflow.unsupported)
        assertEquals("history", s.chat().messages.single().id)
        assertEquals(api.fileList, s.state.value.workflow.files[key])
        assertNull(s.chat().error); assertNull(s.state.value.workflow.error); assertNull(s.state.value.banner)
        assertTrue(s.state.value.workflow.traceErrors.isEmpty()); assertTrue(s.state.value.workflow.loadingTraces.isEmpty())
        assertNull(s.workflows.trace(msg("history", 1, turn = "turn"), force = true)); assertEquals(1, api.traceCalls)
    }
    @Test fun unsupportedPlatformReadsDoNotSetErrorBanners() = runTest {
        val s = live()
        api.agentError = HappyClawApiError.UnsupportedEndpoint(ServerCapability.agentProfiles)
        s.selectTab(AppTab.agents); advanceUntilIdle()
        assertNull(s.state.value.banner)
        api.workItemsError = HappyClawApiError.UnsupportedEndpoint(ServerCapability.workItems)
        s.selectTab(AppTab.automations); advanceUntilIdle()
        assertNull(s.state.value.banner)
        assertEquals("auto", s.state.value.data.automations.single().id)
        assertTrue(s.state.value.workflow.unsupported.containsAll(setOf(ServerCapability.agentProfiles, ServerCapability.workItems)))
    }
    @Test fun metadataServerErrorsStillSurfaceAndDoNotDisableFeatures() = runTest {
        api.contextError = HappyClawApiError.ServerError(500, "try again")
        val s = live()
        assertEquals("try again", s.chat().error)
        assertTrue(s.state.value.workflow.unsupported.isEmpty())
    }
    @Test fun favoriteModelsAreAccountScopedAndToggleWithoutLosingOrder() = runTest {
        val s = live(); val one = ModelOptionItem("c1", "m1", "One"); val two = ModelOptionItem("c2", "m2", "Two")
        s.workflows.toggleFavorite(one); s.workflows.toggleFavorite(two); advanceUntilIdle()
        assertEquals(listOf("c2::m2", "c1::m1"), s.state.value.data.favoriteModelKeys)
        s.workflows.toggleFavorite(one); advanceUntilIdle(); assertEquals(listOf("c2::m2"), s.state.value.data.favoriteModelKeys)
        s.enterDemoMode(); assertTrue(s.state.value.data.favoriteModelKeys.isEmpty())
    }
    @Test fun tenImageBatchStopsBeforeOpeningAnEleventhAndPreservesDraft() = runTest {
        val s = live()
        val store = s.workflows
        store.draft("未发草稿")
        val opened = mutableListOf<Int>()
        val result = store.importImages(key, store.generation, (1..10).toList()) { item, remaining ->
            assertEquals(AttachmentLimits.DRAFT_BYTES - opened.size * 4, remaining)
            opened += item
            OutgoingImageAttachment(data = "YQ==")
        }
        assertEquals(R.string.image_budget_full, result)
        assertEquals((1..10).toList(), opened)
        assertEquals(10, s.chat().images.size)
        assertEquals(R.string.image_budget_full, store.importImages(key, store.generation, listOf(11)) { _, _ -> error("Already full") })
        assertEquals("未发草稿", s.chat().draft)
    }

    @Test fun encodedBudgetSpansSelectionsAndRemovalReturnsCapacity() = runTest {
        val s = live()
        val store = s.workflows
        store.draft("keep")
        val seed = OutgoingImageAttachment(data = "A".repeat(AttachmentLimits.DRAFT_BYTES - 4))
        assertTrue(store.addImage(seed))
        assertFalse(store.addImage(OutgoingImageAttachment(data = "YQ==YQ==")))
        val last = OutgoingImageAttachment(data = "YQ==")
        var reads = 0
        val result = store.importImages(key, store.generation, (1..10).toList()) { _, remaining ->
            assertEquals(4, remaining)
            reads++
            last
        }
        assertEquals(R.string.image_budget_full, result)
        assertEquals(1, reads)
        assertEquals(listOf(seed, last), s.chat().images)
        assertFalse(store.addImage(last))
        store.removeImage(seed.id)
        assertNull(store.importImages(key, store.generation, listOf(1)) { _, _ -> seed.copy(data = "AAAA") })
        assertEquals("keep", s.chat().draft)
    }

    @Test fun failedImageReadsRetainSuccessfulAttachmentsAndNeverChangeSession() = runTest {
        val s = live()
        val store = s.workflows
        store.draft("keep me")
        val first = OutgoingImageAttachment(data = "YWJj")
        assertTrue(store.addImage(first))
        val before = s.state.value
        val errors = listOf(R.string.image_failed, R.string.image_failed, R.string.image_too_large,
            R.string.image_memory_low, R.string.image_budget_full, R.string.image_failed, R.string.image_dimensions_exceeded)
        errors.forEachIndexed { index, errorId ->
            val warning = store.importImages(key, store.generation, listOf(index)) { mode, _ ->
                when (mode) {
                    0 -> null
                    1 -> throw IOException("unplugged")
                    2 -> throw InputTooLarge()
                    3 -> throw OutOfMemoryError("simulated decoder failure")
                    4 -> throw ImageBudgetExceeded()
                    6 -> throw ImageDimensionsExceeded()
                    else -> OutgoingImageAttachment(data = "")
                }
            }
            assertEquals(errorId, warning)
            assertEquals(before, s.state.value)
        }
        val second = OutgoingImageAttachment(data = "YQ==")
        assertEquals(R.string.image_failed, store.importImages(key, store.generation, listOf(1, 2)) { item, _ ->
            if (item == 1) null else second
        })
        assertEquals(listOf(first, second), s.chat().images)
        assertEquals("keep me", s.chat().draft)
    }

    @Test fun cancellationAndReentryReleaseImportLockAndRetireStaleSelections() = runTest {
        val s = live()
        val store = s.workflows
        val generation = store.generation
        store.draft("untouched")
        val image = OutgoingImageAttachment(data = "YWJj")
        val reads = mutableListOf<Int>()
        val first = launch {
            store.importImages(key, generation, listOf(1, 2, 3)) { item, _ ->
                reads += item
                if (item == 2) awaitCancellation()
                image
            }
        }
        runCurrent()
        val second = async {
            store.importImages(key, generation, listOf(4)) { item, remaining ->
                reads += item
                assertEquals(AttachmentLimits.DRAFT_BYTES - 4, remaining)
                image.copy(id = "next")
            }
        }
        runCurrent()
        assertEquals(listOf(1, 2), reads)
        first.cancelAndJoin()
        assertNull(second.await())
        assertEquals(listOf(1, 2, 4), reads)
        val before = s.chat()
        assertEquals(2, before.images.size)
        assertEquals("untouched", before.draft)
        assertNull(store.importImages(key, generation, listOf(5, 6)) { item, _ ->
            assertEquals(5, item)
            store.reset()
            image
        })
        assertNull(store.importImages(key, generation, listOf(7)) { _, _ -> error("Stale target") })
        assertEquals(before, s.chat())
    }

    @Test fun cancelledOrFailedUploadRetainsChatAndReleasesBusyState() = runTest {
        val s = live()
        s.workflows.draft("keep")
        s.workflows.addImage(OutgoingImageAttachment(data = "YQ=="))
        val before = s.chat()
        fun upload() = s.workflows.upload(ws, "s1", "trace.log", byteArrayOf(1), "text/plain")
        var released = false
        api.beforeUpload = { try { awaitCancellation() } finally { released = true } }
        val pending = requireNotNull(upload())
        assertNull(upload())
        pending.cancelAndJoin()
        assertTrue(released)
        assertFalse("upload:$key" in s.state.value.workflow.busy)
        assertNull(s.state.value.workflow.error)
        api.beforeUpload = { throw OutOfMemoryError("simulated allocation failure") }
        requireNotNull(upload()).join()
        assertNotNull(s.state.value.workflow.error)
        assertNull(api.uploadPath)
        assertEquals(before, s.chat())
        api.beforeUpload = {}
        requireNotNull(upload()).join()
        assertNotNull(api.uploadPath)
        assertFalse("upload:$key" in s.state.value.workflow.busy)
        assertEquals(before, s.chat())
    }

    @Test fun workspaceRejectsOversizeBeforeServiceAndStillUploadsSmallFiles() = runTest {
        val s = live()
        s.workflows.draft("keep")
        val before = s.chat()
        s.workflows.upload(ws, "s1", "big.log", ByteArray(AttachmentLimits.FILE_BYTES + 1), "text/plain")!!.join()
        assertNull(api.uploadPath)
        assertNotNull(s.state.value.workflow.error)
        assertFalse("upload:$key" in s.state.value.workflow.busy)
        val bytes = readPickedBytes(AttachmentLimits.FILE_BYTES, { null }) { byteArrayOf(1, 2).inputStream() }
        assertNull(s.workflows.upload(ws, "s1", "ok.log", bytes, "text/plain", "logs"))
        assertNull(api.uploadPath)
        s.workflows.files(ws, "s1", "logs")!!.join()
        s.workflows.upload(ws, "s1", "ok.log", bytes, "text/plain", "logs")!!.join()
        assertEquals("logs", api.uploadPath)
        assertEquals(2, api.fileList.last().size)
        assertEquals(before, s.chat())
    }

    @Test fun attachmentLimitIsTenAndIdentityGenerationRetires() = runTest {
        val s = live(); repeat(12) { s.workflows.addImage(OutgoingImageAttachment(data = "$it")) }
        assertEquals(10, s.chat().images.size); val generation = s.workflows.generation
        s.enterDemoMode(); assertTrue(s.workflows.generation > generation); assertTrue(s.state.value.activeChat().images.isEmpty())
    }
    @Test fun approvalSingleAnswerOmitsQuestionPrefixAndSortsChoices() {
        val q = listOf(StepQuestion("choose", true, listOf("A", "B", "C")))
        assertEquals("A、C、custom", formatApprovalAnswers(q, mapOf(0 to setOf(2, 0)), mapOf(0 to " custom ")))
    }
    @Test fun approvalMultipleQuestionsAreNamedAndSkipEmptyAnswers() {
        val q = listOf(StepQuestion("first", options = listOf("A")), StepQuestion("second", options = listOf("B")), StepQuestion("empty"))
        assertEquals("first：A\nsecond：custom", formatApprovalAnswers(q, mapOf(0 to setOf(0, 99)), mapOf(1 to " custom ")))
    }
    @Test fun unauthorizedMutationRetiresIdentityAndCredentials() = runTest {
        val s = live(); s.selectTab(AppTab.automations); advanceUntilIdle(); api.mutationError = HappyClawApiError.Unauthorized()
        s.workflows.toggle(s.state.value.data.automations.single()); advanceUntilIdle()
        assertEquals(ConnectionState.signedOut, s.state.value.connection); assertNull(credentials.value); assertTrue(s.state.value.workflow.chats.isEmpty())
    }

    private fun WorkflowStore.delta(type: String, text: String?, k: String = key) =
        handle(HappyClawSocketEvent.StreamEvent(k, StreamEventPayload(type, text = text)))

    private fun TestScope.streamStore(publications: MutableList<AppState>, interval: Long = 150L): WorkflowStore {
        var current = AppState()
        return WorkflowStore({ null }, { backgroundScope }, { current }, { transform ->
            // Simulate a StateFlow CAS retry. Applying the transform twice must not duplicate text.
            transform(current)
            current = transform(current)
            publications += current
        }, {}, clockMs = { testScheduler.currentTime }, streamDeltaFlushIntervalMs = interval)
    }

    @Test fun defaultStreamWindowMatchesBuildAndZeroIntervalPublishesImmediately() = runTest {
        var state = AppState()
        val store = WorkflowStore({ null }, { backgroundScope }, { state }, { state = it(state) }, {},
            clockMs = { testScheduler.currentTime })
        store.delta("text_delta", "a")
        store.delta("text_delta", "b")
        advanceTimeBy(expectedStreamWindowMs - 1)
        runCurrent()
        assertEquals("a", state.workflow.chats.getValue(key).partial)
        advanceTimeBy(1); runCurrent()
        assertEquals("ab", state.workflow.chats.getValue(key).partial)

        val updates = mutableListOf<AppState>()
        val immediate = streamStore(updates, interval = 0L)
        immediate.delta("text_delta", "1")
        immediate.delta("text_delta", "2")
        assertEquals(listOf("1", "12"), updates.map { it.workflow.chats.getValue(key).partial })
    }

    @Test fun carDeltasShareOneDeadlineEvenWhenBufferingStartsLate() = runTest {
        val updates = mutableListOf<AppState>()
        val store = streamStore(updates)
        store.delta("thinking_delta", "先")
        assertEquals("先", updates.single().workflow.chats.getValue(key).steps.single().text)
        updates.clear()
        advanceTimeBy(80)
        store.delta("thinking_delta", "分")
        store.delta("thinking_delta", "析")
        store.delta("text_delta", null)
        store.delta("text_delta", "答")
        advanceTimeBy(69)
        store.delta("text_delta", "案🚗")
        runCurrent()
        assertTrue(updates.isEmpty())
        advanceTimeBy(1); runCurrent()
        val chat = updates.single().workflow.chats.getValue(key)
        assertEquals("先分析", chat.steps.single().text)
        assertEquals("答案🚗", chat.partial)
        assertTrue(chat.streaming)
        assertEquals("回复中", chat.phase)
    }

    @Test fun concurrentSessionsPublishTogetherIncludingADeltaRacingTheDeadline() = runTest {
        val updates = mutableListOf<AppState>()
        val store = streamStore(updates)
        val other = "$ws#agent:s2"
        store.handle(HappyClawSocketEvent.RunStarted(key, "current"))
        store.delta("text_delta", "A")
        repeat(2) { window ->
            updates.clear()
            store.delta("text_delta", "B")
            store.delta("thinking_delta", "想", other)
            store.handle(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", "old"), "old"))
            advanceTimeBy(150)
            assertTrue(updates.isEmpty())
            if (window == 1) store.delta("text_delta", "C")
            runCurrent()
            val chats = updates.single().workflow.chats
            assertEquals(if (window == 0) "AB" else "ABBC", chats.getValue(key).partial)
            assertEquals("current", chats.getValue(key).runId)
            val second = chats.getValue(other)
            assertEquals("想".repeat(window + 1), second.steps.single().text)
            assertTrue(second.streaming)
            assertEquals("思考中", second.phase)
        }
        advanceTimeBy(300); runCurrent()
        assertEquals(1, updates.size)
    }

    @Test fun carFinishErrorSnapshotAndNonDeltaDrainBeforeReconciliation() = runTest {
        val snapshot = HappyClawSocketEvent.StreamSnapshot(key, "run", StreamSnapshotPayload(partialText = "完整 回复\n同步"))
        val status = HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("status", statusText = "compacting"))
        for (event in listOf(HappyClawSocketEvent.RunFinished(key, "run"), HappyClawSocketEvent.AgentError(key, "失败"), snapshot, status)) {
            val updates = mutableListOf<AppState>()
            val store = streamStore(updates)
            store.handle(HappyClawSocketEvent.RunStarted(key, "run"))
            store.delta("thinking_delta", "推")
            store.delta("thinking_delta", "理")
            store.delta("text_delta", "完整")
            store.delta("text_delta", " 回复\n")
            updates.clear()
            store.handle(event)
            val flushed = updates.first().workflow.chats.getValue(key)
            assertEquals("完整 回复\n", flushed.partial)
            assertEquals("推理", flushed.steps.single().text)
            val result = updates.last().workflow.chats.getValue(key)
            when (event) {
                snapshot -> assertEquals(snapshot.snapshot.partialText, result.partial)
                status -> assertEquals("压缩上下文中", result.phase)
                else -> {
                    assertEquals(flushed.partial, result.messages.single().content)
                    assertEquals("推理", result.messages.single().steps!!.single().text)
                    assertFalse(result.streaming)
                    assertNull(result.runId)
                    assertEquals(if (event is HappyClawSocketEvent.AgentError) "失败" else null, result.error)
                }
            }
            updates.clear()
            advanceTimeBy(151); runCurrent()
            assertTrue(updates.isEmpty())
        }
    }

    @Test fun stopAcknowledgementCommitsDeltasReceivedBeforeAndDuringStopExactlyOnce() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "run"))
        s.delta("thinking_delta", "分")
        s.delta("thinking_delta", "析")
        s.delta("text_delta", "第一行\n")
        val gate = CompletableDeferred<Unit>()
        api.beforeStop = { gate.await() }
        val stop = s.workflows.stop()!!
        assertNull(s.workflows.stop())
        s.delta("text_delta", "末尾🚗")
        gate.complete(Unit)
        runCurrent()
        assertTrue(stop.isCompleted)
        val reply = s.chat().messages.single()
        assertEquals("第一行\n末尾🚗", reply.content)
        assertEquals("分析", reply.steps!!.single().text)
        assertFalse(s.chat().streaming)
        advanceTimeBy(expectedStreamWindowMs); runCurrent()
        assertEquals("", s.chat().partial)
        assertFalse(s.chat().streaming)
        s.event(HappyClawSocketEvent.RunFinished(key, "run"))
        assertEquals(listOf(reply), s.chat().messages)
    }

    @Test fun postStopDeltasMergeIntoCommittedPrefixAndStepsWithoutOverwriting() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "r"))
        s.delta("thinking_delta", "分析")
        s.delta("text_delta", "甲")
        s.workflows.stop()!!.join()
        val committed = s.chat().messages.single()
        assertEquals("reply-r", committed.id)
        assertEquals("甲", committed.content)
        assertEquals("分析", committed.steps!!.single().text)
        assertFalse(s.chat().streaming)
        assertEquals("", s.chat().partial)

        // In-flight deltas arriving after HTTP stop (both flushed by timer and buffered) must append to "甲".
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "乙"), runId = "r"))
        advanceTimeBy(expectedStreamWindowMs); runCurrent()
        assertFalse(s.chat().streaming)
        assertEquals("", s.chat().partial)
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "丙"), runId = "r"))
        s.event(HappyClawSocketEvent.RunFinished(key, "r"))

        val merged = s.chat().messages.single()
        assertEquals("reply-r", merged.id)
        assertEquals(committed.timestamp, merged.timestamp)
        assertEquals("甲乙丙", merged.content)
        assertEquals(listOf("分析"), merged.steps!!.map { it.text })
        assertTrue(merged.steps!!.all { it.status == StepStatus.done })
        assertFalse(s.chat().streaming)
        assertEquals("", s.chat().partial)
        assertNull(s.chat().runId)
    }

    @Test fun postStopStepsAndTailDeltasReconcileAcrossErrorNewMessageAndNextRun() = runTest {
        val s = live()
        // 1. In-flight tool_result + text_delta after stop reconciled by AgentError.
        s.event(HappyClawSocketEvent.RunStarted(key, "r1"))
        s.delta("thinking_delta", "分")
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("tool_use_start", toolUseId = "t1", toolName = "read"), runId = "r1"))
        s.workflows.stop()!!.join()
        assertEquals(2, s.chat().messages.single().steps!!.size)
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("tool_result", toolUseId = "t1", toolResultPreview = "ok"), runId = "r1"))
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "甲"), runId = "r1"))
        s.event(HappyClawSocketEvent.AgentError(key, "aborted"))
        val r1 = s.chat().messages.single { it.id == "reply-r1" }
        assertEquals("甲", r1.content)
        assertEquals("分", r1.steps!![0].text)
        assertEquals("ok", r1.steps!![1].resultPreview)
        assertTrue(r1.steps!!.all { it.status == StepStatus.done })
        assertEquals("aborted", s.chat().error)
        assertNull(s.chat().runId)

        // 2. In-flight text_delta after stop reconciled by terminal NewMessage with different turnId.
        s.event(HappyClawSocketEvent.RunStarted(key, "r2"))
        s.delta("thinking_delta", "思")
        s.delta("text_delta", "前")
        s.workflows.stop()!!.join()
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "后"), runId = "r2"))
        s.event(HappyClawSocketEvent.NewMessage(key, msg("db2", 10, "前后", true, turn = "turn2", source = "interrupt_partial").copy(
            timestamp = java.time.Instant.parse(r1.timestamp).plusSeconds(1).toString(),
        )))
        s.event(HappyClawSocketEvent.RunFinished(key, "r2"))
        assertEquals(listOf("reply-r1", "db2"), s.chat().messages.map { it.id })
        val db2 = s.chat().messages.last()
        assertEquals("前后", db2.content)
        assertEquals(listOf("思"), db2.steps!!.map { it.text })

        // 3. In-flight text_delta after stop reconciled by AgentReply (fallback to accumulated text).
        s.event(HappyClawSocketEvent.RunStarted(key, "r2b"))
        s.delta("thinking_delta", "想")
        s.delta("text_delta", "上")
        s.workflows.stop()!!.join()
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "下"), runId = "r2b"))
        s.event(HappyClawSocketEvent.AgentReply(key, "", "r2b"))
        val r2b = s.chat().messages.single { it.id == "reply-r2b" }
        assertEquals("上下", r2b.content)
        assertEquals(listOf("想"), r2b.steps!!.map { it.text })

        // 4. Replacement run after stop commits dirty tail without leaking previous prefix into new run.
        s.event(HappyClawSocketEvent.RunStarted(key, "r3"))
        s.delta("text_delta", "旧")
        s.workflows.stop()!!.join()
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "尾"), runId = "r3"))
        s.event(HappyClawSocketEvent.RunStarted(key, "r4"))
        assertEquals("旧尾", s.chat().messages.single { it.id == "reply-r3" }.content)
        assertEquals("r4", s.chat().runId)
        assertEquals("", s.chat().partial)
        assertTrue(s.chat().steps.isEmpty())
        assertTrue(s.chat().streaming)
    }

    @Test fun postStopStalePrefixNewMessageAndAgentReplyPreserveFlushedTailText() = runTest {
        val s = live()
        // 1. Flushed tail delta + interrupt_partial NewMessage still carrying only the committed prefix "甲".
        s.event(HappyClawSocketEvent.RunStarted(key, "r-nm"))
        s.delta("thinking_delta", "思")
        s.delta("text_delta", "甲")
        s.workflows.stop()!!.join()
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "乙"), runId = "r-nm"))
        advanceTimeBy(expectedStreamWindowMs); runCurrent()
        s.event(HappyClawSocketEvent.NewMessage(key, msg("srv-nm", 20, "甲", true, turn = "r-nm", source = "interrupt_partial")))
        s.event(HappyClawSocketEvent.RunFinished(key, "r-nm"))
        val nmMsg = s.chat().messages.single()
        assertEquals("srv-nm", nmMsg.id)
        assertEquals("甲乙", nmMsg.content)
        assertEquals(listOf("思"), nmMsg.steps!!.map { it.text })

        // 2. Flushed tail delta + AgentReply still carrying only the committed prefix "丙".
        s.event(HappyClawSocketEvent.RunStarted(key, "r-ar"))
        s.delta("thinking_delta", "想")
        s.delta("text_delta", "丙")
        s.workflows.stop()!!.join()
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "丁"), runId = "r-ar"))
        advanceTimeBy(expectedStreamWindowMs); runCurrent()
        s.event(HappyClawSocketEvent.AgentReply(key, "丙", "r-ar"))
        s.event(HappyClawSocketEvent.RunFinished(key, "r-ar"))
        val arMsg = s.chat().messages.single { it.id == "reply-r-ar" }
        assertEquals("丙丁", arMsg.content)
        assertEquals(listOf("想"), arMsg.steps!!.map { it.text })
    }

    @Test fun finishedThenPersistedInterruptKeepsBufferedTail() = runTest {
        checkFinishedThenPersisted(flushTimer = false)
    }

    @Test fun finishedThenPersistedInterruptKeepsFlushedTail() = runTest {
        checkFinishedThenPersisted(flushTimer = true)
    }

    private suspend fun TestScope.checkFinishedThenPersisted(flushTimer: Boolean) {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "r"))
        s.delta("thinking_delta", "分析")
        s.delta("text_delta", "甲")
        s.workflows.stop()!!.join()
        assertEquals("甲", s.chat().messages.single().content)
        s.event(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", text = "乙"), "r"))
        if (flushTimer) { advanceTimeBy(expectedStreamWindowMs); runCurrent() }
        s.event(HappyClawSocketEvent.RunFinished(key, "r"))
        val finished = s.chat().messages.single()
        assertEquals("甲乙", finished.content)
        assertEquals("分析", finished.steps!!.single().text)
        val row = msg("db", 20, "甲", true, "r", "interrupt_partial").copy(hasTrace = true)
        s.event(HappyClawSocketEvent.NewMessage(key, row))
        val expected = row.copy(content = "甲乙", steps = finished.steps)
        assertEquals(listOf(expected), s.chat().messages)
        // The delayed history refresh and a repeated socket delivery carry the same prefix.
        api.page = HappyClawApiClient.MessagesPage(listOf(row), false)
        advanceUntilIdle()
        assertEquals(listOf(expected), s.chat().messages)
        s.event(HappyClawSocketEvent.NewMessage(key, row))
        assertEquals(listOf(expected), s.chat().messages)
        assertNull(s.chat().runId)
        assertFalse(s.chat().streaming)
        assertEquals("", s.chat().partial)
    }

    @Test fun immediateHistoryAfterStopAdoptsServerIdWithoutTruncatingTheReply() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "r"))
        s.delta("text_delta", "甲")
        s.workflows.stop()!!.join()
        s.delta("text_delta", "乙")
        val row = msg("db", 20, "甲", true, "r", "interrupt_partial")
        api.page = HappyClawApiClient.MessagesPage(listOf(row), false)
        s.event(HappyClawSocketEvent.RunFinished(key, "r"))
        assertEquals("db", s.chat().messages.single().id)
        assertEquals("甲乙", s.chat().messages.single().content)
        val longer = row.copy(content = "甲乙丙")
        s.event(HappyClawSocketEvent.NewMessage(key, longer))
        advanceUntilIdle()
        assertEquals("甲乙丙", s.chat().messages.single().content)
        val corrected = row.copy(content = "甲", sourceKind = "sdk_final")
        s.event(HappyClawSocketEvent.NewMessage(key, corrected))
        assertEquals("甲", s.chat().messages.single().content)
        assertEquals("sdk_final", s.chat().messages.single().sourceKind)
    }

    @Test fun historyBetweenStopAndFinishKeepsOneServerRowAcrossLateAgentReply() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "r"))
        s.delta("text_delta", "甲")
        s.workflows.stop()!!.join()
        val row = msg("db", 20, "甲", true, "r", "interrupt_partial")
        api.page = HappyClawApiClient.MessagesPage(listOf(row), false)
        s.workflows.loadSession()!!.join()
        assertEquals("db", s.chat().messages.single().id)
        s.delta("text_delta", "乙")
        s.event(HappyClawSocketEvent.RunFinished(key, "r"))
        assertEquals("甲乙", s.chat().messages.single().content)
        s.event(HappyClawSocketEvent.AgentReply(key, "甲", "r"))
        assertEquals("db", s.chat().messages.single().id)
        assertEquals("甲乙", s.chat().messages.single().content)
    }

    @Test fun lateStoppedReplyCannotFinishOrBorrowStepsFromReplacementRun() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "old"))
        s.delta("text_delta", "甲")
        s.workflows.stop()!!.join()
        s.delta("text_delta", "乙")
        s.event(HappyClawSocketEvent.RunFinished(key, "old"))
        s.event(HappyClawSocketEvent.AgentReply(key, "甲", "old"))
        assertEquals("甲乙", s.chat().messages.single().content)
        s.event(HappyClawSocketEvent.NewMessage(key, msg("question", 21)))
        s.event(HappyClawSocketEvent.RunStarted(key, "new"))
        s.delta("thinking_delta", "新思考")
        s.delta("text_delta", "甲新")
        s.event(HappyClawSocketEvent.NewMessage(key, msg("db", 20, "甲", true, "old", "interrupt_partial")))
        assertEquals(listOf("db", "question"), s.chat().messages.map { it.id })
        assertEquals("甲乙", s.chat().messages.first().content)
        assertTrue(s.chat().messages.first().steps.isNullOrEmpty())
        assertEquals("new", s.chat().runId)
        assertTrue(s.chat().streaming)
        assertEquals("甲新", s.chat().partial)
        assertEquals("新思考", s.chat().steps.single().text)
        s.event(HappyClawSocketEvent.RunFinished(key, "new"))
        assertEquals("甲新", s.chat().messages.single { it.turnId == "new" }.content)
    }

    @Test fun interruptMergeRequiresMatchingReplyAndAcceptsRewrittenContent() {
        val old = msg("reply-r", 20, "甲乙", true, "r", "interrupt_partial")
        val prefix = old.copy(id = "db", content = "甲")
        assertEquals("甲乙", mergeMessage(prefix.copy(content = " "), old).content)
        assertEquals("甲乙", mergeMessage(prefix.copy(content = ""), old).content)
        assertEquals("重写", mergeMessage(prefix.copy(content = "重写"), old).content)
        assertEquals("甲", mergeMessage(prefix.copy(turnId = "other"), old).content)
        assertEquals("甲", mergeMessage(prefix.copy(turnId = null), old).content)
        assertEquals("甲", mergeMessage(prefix.copy(chatJid = "$ws#agent:s2"), old).content)
        assertEquals("甲", mergeMessage(prefix.copy(isFromMe = false), old).content)
    }

    @Test fun failedOrCancelledStopLeavesPendingFrameIntactAndAllowsRetry() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "run"))
        s.delta("text_delta", "A")
        s.delta("text_delta", "B")
        api.beforeStop = { awaitCancellation() }
        val cancelled = s.workflows.stop()!!
        cancelled.cancelAndJoin()
        assertTrue(cancelled.isCancelled)
        assertFalse("stop:$key" in s.state.value.workflow.busy)
        api.beforeStop = { throw IOException("offline") }
        s.workflows.stop()!!.join()
        assertEquals("offline", s.state.value.workflow.error)
        assertFalse("stop:$key" in s.state.value.workflow.busy)
        assertEquals("A", s.chat().partial)
        advanceTimeBy(expectedStreamWindowMs); runCurrent()
        assertEquals("AB", s.chat().partial)
        assertTrue(s.chat().streaming)
        api.beforeStop = {}
        s.workflows.stop()!!.join()
        assertEquals("AB", s.chat().messages.single().content)
    }

    @Test fun lateStopOrClearCannotFinishAReplacementRun() = runTest {
        for (clear in listOf(false, true)) {
            val s = live()
            s.event(HappyClawSocketEvent.RunStarted(key, "old"))
            s.delta("text_delta", "old")
            val gate = CompletableDeferred<Unit>()
            val request = if (clear) {
                api.beforeSend = { gate.await() }
                api.sendResponse = MessageCreateResponse(cleared = true)
                s.workflows.send("/clear")!!
            } else {
                api.beforeStop = { gate.await() }
                s.workflows.stop()!!
            }
            s.event(HappyClawSocketEvent.RunStarted(key, "new"))
            s.delta("text_delta", "new")
            gate.complete(Unit)
            request.join()
            advanceTimeBy(expectedStreamWindowMs); runCurrent()
            assertEquals("new", s.chat().runId)
            assertEquals("new", s.chat().partial)
            assertTrue(s.chat().streaming)
            assertTrue(s.chat().messages.isEmpty())
        }
    }

    @Test fun delayedSendAcknowledgementCannotReplaceOrEraseANewerCompletedRun() = runTest {
        for (response in listOf(MessageCreateResponse(cleared = true),
            MessageCreateResponse(messageId = "sent", disposition = "started", runId = "old"))) {
            val s = live()
            val gate = CompletableDeferred<Unit>()
            api.beforeSend = { gate.await() }
            api.sendResponse = response
            val send = s.workflows.send(if (response.cleared == true) "/clear" else "question")!!
            s.event(HappyClawSocketEvent.RunStarted(key, "new"))
            s.delta("text_delta", "reply")
            s.delta("text_delta", "!")
            s.event(HappyClawSocketEvent.RunFinished(key, "new"))
            gate.complete(Unit)
            send.join()
            assertEquals("reply!", s.chat().messages.single { it.turnId == "new" }.content)
            assertNull(s.chat().runId)
            assertFalse(s.chat().streaming)
        }
    }

    @Test fun clearDiscardsOnlyItsOwnBufferedDeltasWithoutMovingOtherSessionsDeadline() = runTest {
        val s = live()
        val other = "$ws#agent:s2"
        s.event(HappyClawSocketEvent.RunStarted(key, "old"))
        s.delta("text_delta", "visible")
        s.delta("thinking_delta", "discard")
        s.delta("text_delta", "discard")
        s.delta("text_delta", "keep", other)
        advanceTimeBy(expectedStreamWindowMs - 1)
        api.sendResponse = MessageCreateResponse(cleared = true)
        s.workflows.send("/clear")!!.join()
        assertEquals("", s.chat().partial)
        assertNull(s.chat().runId)
        assertEquals("", s.chat(other).partial)
        advanceTimeBy(1); runCurrent()
        assertEquals("keep", s.chat(other).partial)
        assertEquals("", s.chat().partial)
        assertTrue(s.chat().steps.isEmpty())
        assertFalse(s.chat().streaming)
    }

    @Test fun restRunReplacementDoesNotReplayThePreviousRunsBufferedText() = runTest {
        val s = live()
        s.event(HappyClawSocketEvent.RunStarted(key, "old"))
        s.delta("text_delta", "old")
        s.delta("text_delta", "discard")
        api.sendResponse = MessageCreateResponse(messageId = "sent", disposition = "started", runId = "new")
        s.workflows.send("question")!!.join()
        s.delta("text_delta", "answer")
        advanceTimeBy(expectedStreamWindowMs); runCurrent()
        assertEquals("new", s.chat().runId)
        assertEquals("answer", s.chat().partial)
        assertTrue(s.chat().streaming)
    }

    @Test fun resetCancelsOldFlushWithoutDisturbingNewGeneration() = runTest {
        val updates = mutableListOf<AppState>()
        val store = streamStore(updates)
        store.delta("text_delta", "old")
        store.delta("text_delta", "discard")
        advanceTimeBy(75)
        store.reset()
        updates.clear()
        store.delta("text_delta", "new")
        store.delta("text_delta", "!")
        advanceTimeBy(75); runCurrent()
        assertEquals("new", updates.single().workflow.chats.getValue(key).partial)
        advanceTimeBy(75); runCurrent()
        assertEquals(listOf("new", "new!"), updates.map { it.workflow.chats.getValue(key).partial })
    }

    @Test fun coalescedDeltasFlushBeforeSnapshotsRepliesAndErrors() = runTest {
        val s = live(); s.event(HappyClawSocketEvent.RunStarted(key, "run"))
        s.delta("thinking_delta", "thinking"); s.delta("thinking_delta", " buffered"); s.delta("text_delta", "text")
        assertEquals("", s.chat().partial)
        s.event(HappyClawSocketEvent.RunFinished(key, "run"))
        assertEquals("text", s.chat().messages.single().content); assertEquals("thinking buffered", s.chat().messages.single().steps!!.single().text)
        s.event(HappyClawSocketEvent.RunStarted(key, "run2")); s.delta("text_delta", "a"); s.delta("text_delta", "b")
        advanceTimeBy(expectedStreamWindowMs); runCurrent(); assertEquals("ab", s.chat().partial)
        s.delta("text_delta", "c"); s.event(HappyClawSocketEvent.AgentError(key, "error"))
        assertEquals("abc", s.chat().messages.last().content); assertFalse(s.chat().streaming)
    }

    @Test fun failingWorkItemsDoNotHideHealthyAutomationsAndRetryRecovers() = runTest {
        val s = live(); api.workItemsError = IOException("work items offline")
        s.selectTab(AppTab.automations); advanceUntilIdle()
        assertEquals("auto", s.state.value.data.automations.single().id); assertNotNull(s.state.value.banner)
        api.workItemsError = null; s.refresh(AppTab.automations); advanceUntilIdle()
        assertEquals("work", s.state.value.workflow.workItems.single().id); assertNull(s.state.value.banner)
    }

    @Test fun openingSessionUsesHydrationWithoutRepeatingStandaloneMetadataReads() = runTest {
        var state = AppState()
        val workflow = WorkflowStore({ api }, { backgroundScope }, { state }, { state = it(state) }, {})
        api.hydration = SessionHydrationPayload(listOf(msg("bundled", 1)), true,
            HappyClawFixtures.demoModelSelectionState, listOf(QueuedFollowUp("hydrated-queue")), ContextUsage(10, 100, 10.0))
        api.queueError = IOException("Standalone queue must not be read")
        api.modelError = IOException("Standalone model must not be read")
        api.contextError = IOException("Standalone context must not be read")
        workflow.loadSession(key)!!.join()
        val chat = state.workflow.chats.getValue(key)
        assertEquals("bundled", chat.messages.single().id)
        assertEquals("hydrated-queue", chat.followUps.single().id)
        assertEquals(10, chat.context?.usedTokens)
        assertNotNull(chat.model); assertNull(chat.error); assertEquals(0, api.messageCalls)
        workflow.loadSession(key, older = true)!!.join()
        assertEquals(1, api.messageCalls)
    }

    private inner class WorkflowFake : AppService {
        var hydration: SessionHydrationPayload? = null
        val hydrationRequests = mutableListOf<String>()
        var beforeHydrate: suspend () -> Unit = {}
        var beforeWorkspaces: suspend () -> Unit = {}
        var beforeTrace: suspend () -> Unit = {}
        var sessionFailure: Exception = IOException("session failed")
        override suspend fun hydrate(ws: String, sid: String): SessionHydrationPayload? {
            hydrationRequests += sid
            beforeHydrate()
            return hydration
        }
        var beforeFiles: suspend () -> Unit = {}
        var beforeSkills: suspend () -> Unit = {}
        var sessionList = listOf(SessionInfo("s1", "one"), SessionInfo("s2", "two"))
        var beforeCreate: suspend () -> Unit = {}
        var createdId = "created"
        val createRequests = mutableListOf<String>()
        var sentWorkspace: String? = null
        var bundled = true; var sessionFetches = 0
        var workspaceList = listOf(WorkspaceGroup(ws, "Main", "main"))
        val fetchedWorkspaces = mutableListOf<String>()
        var page = HappyClawApiClient.MessagesPage(emptyList(), false); var older = page
        var beforeMessages: suspend () -> Unit = {}; var before: String? = null; var beforeSequence: Long? = null; var messageCalls = 0
        var beforeStop: suspend () -> Unit = {}
        override suspend fun stop(ws: String, sid: String) = beforeStop()
        var beforeSend: suspend () -> Unit = {}; var sendError: Exception? = null; var sentMode: FollowUpMode? = null; var sentText: String? = null; var sentSid: String? = null; var sentImages = emptyList<OutgoingImageAttachment>()
        val clientIds = mutableListOf<String>()
        var sendService: WorkflowService? = null
        var sendResponse: MessageCreateResponse? = null
        var sendDisposition = "started"
        var beforeMe: suspend () -> Unit = {}; var contextError: Exception? = null; var sessionError: String? = null
        var workItemsError: Exception? = null
        var renamed: String? = null
        var meError: Exception? = null; var agentError: Exception? = null; var mutationError: Exception? = null
        var expectedRun: String? = null; var followResponse = FollowUpActionResponse(true); var followError: Exception? = null
        var queue = listOf(QueuedFollowUp("q1", key, "u", "User", "authoritative", "2026-12-06T01:00:00Z"))
        var modelError: Exception? = null; var queueError: Exception? = null
        var traceError: Exception? = null; var traceCalls = 0; var modelValue: SessionModelSelectionState? = null
        var fileList = listOf(WorkspaceFileEntry("src", "src", "directory")); var uploadPath: String? = null; var ran: String? = null
        override suspend fun login(username: String, password: String) = LoginOutcome.Authenticated(UserPublic("u", username), "token")
        override suspend fun verifyTwoFactor(challenge: String, code: String) = LoginOutcome.Authenticated(UserPublic("u", "alice"), "token")
        override suspend fun pair(code: String) = LoginOutcome.Authenticated(UserPublic("u", "alice"), "token")
        override suspend fun me(): UserPublic { beforeMe(); meError?.let { throw it }; return UserPublic("u", "alice") }
        override suspend fun logout() {}
        override fun close() {}
        override suspend fun workspaces(): HappyClawApiClient.WorkspacesWithSessions {
            val result = HappyClawApiClient.WorkspacesWithSessions(workspaceList, if (bundled) workspaceList.associate { it.jid to sessionList } else null)
            beforeWorkspaces()
            return result
        }
        var beforeSessions: suspend () -> Unit = {}
        override suspend fun sessions(ws: String): List<SessionInfo> {
            sessionFetches++
            fetchedWorkspaces += ws
            beforeSessions()
            if (ws == sessionError) throw sessionFailure
            return sessionList
        }
        override suspend fun messages(ws: String, sid: String, before: String?, beforeSequence: Long?): HappyClawApiClient.MessagesPage { messageCalls++; this.before = before; this.beforeSequence = beforeSequence; beforeMessages(); return if (before == null) page else older }
        override suspend fun send(ws: String, sid: String, text: String, images: List<OutgoingImageAttachment>, mode: FollowUpMode, clientId: String): MessageCreateResponse {
            clientIds += clientId
            beforeSend()
            sendError?.let { throw it }
            sentMode = mode; sentText = text; sentImages = images; sentSid = sid; sentWorkspace = ws
            return sendService?.send(ws, sid, text, images, mode, clientId) ?: sendResponse
                ?: MessageCreateResponse(messageId = "sent", disposition = sendDisposition, runId = "r1")
        }
        override suspend fun followUps(key: String): List<QueuedFollowUp> { queueError?.let { throw it }; return queue }
        override suspend fun followUp(key: String, id: String, action: FollowUpQueueAction, run: String?, content: String?): FollowUpActionResponse { expectedRun = run; followError?.let { throw it }; return followResponse }
        override suspend fun trace(key: String, turn: String): TurnTraceData { traceCalls++; beforeTrace(); traceError?.let { throw it }; return TurnTraceData(turn, thinking = "thinking") }
        override suspend fun context(ws: String, sid: String): ContextUsage { contextError?.let { throw it }; return ContextUsage(1, 100, 1.0) }
        override suspend fun model(ws: String, sid: String): SessionModelSelectionState? { modelError?.let { throw it }; return modelValue }
        override suspend fun setModel(ws: String, sid: String, config: String?, model: String?, effort: String?) = (modelValue ?: SessionModelSelectionState(options = emptyList())).copy(selectedModelConfigId = config, selectedModel = model, selectedEffort = effort)
        override suspend fun pinWorkspace(ws: String, pinned: Boolean) = if (pinned) "2026-12-06T00:00:00Z" else null
        override suspend fun pinSession(ws: String, sid: String, pinned: Boolean) = if (pinned) "2026-12-06T00:00:00Z" else null
        override suspend fun renameSession(ws: String, sid: String, name: String) { mutationError?.let { throw it }; renamed = name }
        override suspend fun createSession(ws: String, name: String): SessionInfo {
            createRequests += ws
            beforeCreate()
            return SessionInfo(createdId, name, createdAt = "2026-12-06T00:00:00Z")
        }
        val fileRequests = mutableListOf<Pair<String, String>>()
        var listing: suspend (String, String) -> List<WorkspaceFileEntry> = { _, _ -> fileList }
        override suspend fun files(ws: String, sid: String, path: String): List<WorkspaceFileEntry> {
            fileRequests += sid to path
            beforeFiles()
            return listing(sid, path)
        }
        override suspend fun skills(): List<SkillItem> {
            beforeSkills()
            return emptyList()
        }
        var beforeUpload: suspend () -> Unit = {}
        val uploadRequests = mutableListOf<Pair<String, String>>()
        override suspend fun upload(ws: String, name: String, data: ByteArray, mime: String, path: String, sid: String): List<UploadedFileResult> {
            uploadRequests += sid to path
            beforeUpload()
            uploadPath = path
            fileList = fileList + WorkspaceFileEntry(name, "$path/$name", "file", data.size)
            return listOf(UploadedFileResult(name, "$path/$name", data.size))
        }
        var beforeOriginal: suspend () -> Unit = {}
        override suspend fun original(key: String, id: String, index: Int): ByteArray {
            beforeOriginal()
            return byteArrayOf(9)
        }
        override suspend fun agents(): List<AgentProfile> { agentError?.let { throw it }; return listOf(AgentProfile("agent", "Agent", identityPrompt = "identity", soulPrompt = "soul", agentsPrompt = "agents", toolsPrompt = "tools")) }
        override suspend fun automations() = listOf(AutomationItem("auto", "Auto", schedule = AutomationSchedule("cron", cronExpr = "0 9 * * *"), workspaceJid = ws))
        override suspend fun workItems(): List<WorkItem> { workItemsError?.let { throw it }; return listOf(WorkItem("work", "Work", "waiting_human")) }
        override suspend fun toggleAutomation(id: String, active: Boolean): AutomationItem { mutationError?.let { throw it }; return automations().first { it.id == id }.copy(status = if (active) "active" else "paused", revision = 2) }
        override suspend fun saveAutomation(item: AutomationItem, create: Boolean): AutomationItem { mutationError?.let { throw it }; return item }
        override suspend fun deleteAutomation(id: String) { mutationError?.let { throw it } }
        override suspend fun runAutomation(id: String) { ran = id }
    }
}
