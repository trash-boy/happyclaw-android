package io.happyclaw.android

import io.happyclaw.domain.*
import io.happyclaw.kit.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** Ports Apple's initial-load/count/failure isolation and demo memory AppStore cases. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlatformStoreTest {
    internal class Fake : AppService {
        val calls = mutableMapOf<String, Int>()
        val failures = mutableMapOf<String, Exception>()
        var gate: suspend (String) -> Unit = {}
        var memoryItem = WorkspaceMemoryItem("m", MemoryKind.fact, "Title", "Body", 4)
        val work = WorkItem("w", "Approval", "waiting_human", workspaceJid = "ws", agentId = "s", stage = "approval", attention = "Write?")
        var savedRevision: Int? = null
        var savedTitle: String? = null
        var savedContent: String? = null
        var messageLists = emptyMap<String, List<ChatMessage>>()
        var cursor: String? = null
        var toggle: Pair<String, Boolean>? = null
        var workList: List<WorkItem>? = null
        var runList = listOf(AutomationRunRecord("r", "failed", failure = "Error", sessionJid = "ws#agent:s"))
        suspend fun hit(key: String) { calls[key] = (calls[key] ?: 0) + 1; gate(key); failures[key]?.let { throw it } }
        override suspend fun login(username: String, password: String) = LoginOutcome.Authenticated(UserPublic("u", "alice"), "token")
        override suspend fun verifyTwoFactor(challenge: String, code: String) = LoginOutcome.Authenticated(UserPublic("u", "alice"), "token")
        override suspend fun pair(code: String) = verifyTwoFactor("", "")
        override suspend fun me() = UserPublic("u", "alice")
        override suspend fun logout() {}
        override suspend fun workspaces() = HappyClawApiClient.WorkspacesWithSessions(listOf(WorkspaceGroup("ws", "workspace", "folder")), mapOf("ws" to listOf(SessionInfo("s", "session"))))
        override suspend fun agents() = emptyList<AgentProfile>()
        var automationList = emptyList<AutomationItem>()
        override suspend fun automations(): List<AutomationItem> { hit("automations"); return automationList }
        override fun close() {}
        override suspend fun messages(ws: String, sid: String, before: String?, beforeSequence: Long?): HappyClawApiClient.MessagesPage { hit("messages:$ws"); return HappyClawApiClient.MessagesPage(messageLists[ws].orEmpty(), false) }
        override suspend fun trace(key: String, turn: String): TurnTraceData { hit("trace"); return TurnTraceData(turn, steps = listOf(StreamingStep("question", StepKind.tool, toolName = "AskUserQuestion", questions = listOf(StepQuestion("Choose?", options = listOf("A", "B")))))) }
        override suspend fun memories(ws: String, query: String?): List<WorkspaceMemoryItem> { hit("memory:$ws:${query.orEmpty()}"); return listOf(memoryItem.copy(title = query ?: ws)) }
        override suspend fun memory(ws: String, id: String): WorkspaceMemoryItem { hit("detail"); return memoryItem }
        override suspend fun versions(ws: String, id: String, cursor: String?): MemoryVersionPage { hit("versions"); this.cursor = cursor; return MemoryVersionPage(listOf(memoryItem.copy(revision = if (cursor == null) 4 else 3)), if (cursor == null) "next" else null) }
        override suspend fun createMemory(ws: String, kind: MemoryKind, title: String, content: String): WorkspaceMemoryItem { hit("create"); savedTitle = title; savedContent = content; return WorkspaceMemoryItem("new", kind, title, content) }
        override suspend fun saveMemory(ws: String, item: WorkspaceMemoryItem, title: String, content: String): WorkspaceMemoryItem { hit("save"); savedRevision = item.revision; return item.copy(title = title, content = content, revision = item.revision + 1) }
        override suspend fun forgetMemory(ws: String, item: WorkspaceMemoryItem) { hit("forget"); savedRevision = item.revision }
        override suspend fun workItems(): List<WorkItem> { hit("workItems"); return workList ?: listOf(work) }
        override suspend fun workItem(id: String): WorkItem { hit("workDetail"); return work.copy(summary = "latest") }
        override suspend fun workItemAction(id: String, approve: Boolean): WorkItem { hit(if (approve) "approve" else "stop"); return work.copy(status = if (approve) "open" else "ended", stage = if (approve) "working" else "ended") }
        override suspend fun skills(): List<SkillItem> { hit("skills"); return listOf(SkillItem("s", "skill")) }
        override suspend fun mcpServers(): List<McpServerItem> { hit("mcpServers"); return listOf(McpServerItem("mcp", "MCP")) }
        override suspend fun plugins(): List<PluginItem> { hit("plugins"); return listOf(PluginItem("p@market", "plugin")) }
        override suspend fun channels(): List<ChannelAccountItem> { hit("channelAccounts"); return listOf(ChannelAccountItem("ch", "feishu", "channel")) }
        override suspend fun usage(): UsageSummary { hit("usage"); return HappyClawFixtures.usageSummary }
        override suspend fun billing(): BillingBalance { hit("billing"); return HappyClawFixtures.billingBalance }
        override suspend fun monitor(): MonitorSystemStatus { hit("monitor"); return HappyClawFixtures.monitorStatus }
        override suspend fun runs(id: String): List<AutomationRunRecord> { hit("runs"); return runList }
        override suspend fun cancelRun(id: String, runId: String) { hit("cancelRun"); runList = runList.map { if (it.id == runId) it.copy(status = "cancelled") else it } }
        override suspend fun readRuns(id: String, runIds: List<String>) { hit("readRuns") }
        override suspend fun toggleSkill(id: String, enabled: Boolean) { hit("toggleSkill"); toggle = id to enabled }
        override suspend fun toggleMcp(id: String, enabled: Boolean) { hit("toggleMcp"); toggle = id to enabled }
        override suspend fun togglePlugin(id: String, enabled: Boolean) { hit("togglePlugin"); toggle = id to enabled }
    }
    private class Harness(test: TestScope, demo: Boolean = false) {
        val api = Fake()
        var value = AppState(isDemo = demo, workspaceSync = WorkspaceSync.ready, data = StateSnapshot(selectedWorkspaceJid = "ws"))
        var expired = false
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val store = PlatformStore({ api }, { scope }, { value }, { value = it(value) }, { expired = true }, { test.testScheduler.currentTime })
        val workflows = WorkflowStore({ api }, { scope }, { value }, { value = it(value) }, { expired = true },
            onSessionRetired = store::retireSession)
    }

    private fun report(ws: String, content: String, id: String = "report") = ChatMessage(id, "$ws#agent:s", "bot", "Bot",
        content, "2026-12-06T00:01:00Z", true, sourceKind = "scheduled_task_result")

    @Test fun deckWaitsForVerificationAndCoalescesWithRadioEvenForEmptyResults() = runTest {
        val h = Harness(this)
        val user = UserPublic("u", "alice")
        h.store.loadCockpitDeck(0, false)
        h.value = h.value.copy(connection = ConnectionState.connected)
        h.store.loadCockpitDeck(0, false)
        h.value = h.value.copy(currentUser = user, offline = true)
        h.store.loadCockpitDeck(0, false)
        h.value = h.value.copy(offline = false)
        h.store.loadCockpitDeck(1, false)
        h.store.loadCockpitDeck(0, true)
        runCurrent()
        assertTrue(h.api.calls.isEmpty() && h.value.platform.completed.isEmpty())

        h.api.automationList = listOf(AutomationItem("a", "日报"))
        h.api.runList = emptyList()
        h.api.workList = emptyList()
        val gate = CompletableDeferred<Unit>()
        h.api.gate = { if (it == "runs") gate.await() }
        repeat(3) { h.store.loadCockpitDeck(0, false) }
        runCurrent()
        val radio = async { h.store.commuteBriefing() }
        runCurrent()
        assertFalse(radio.isCompleted)
        gate.complete(Unit)
        assertTrue(radio.await().isEmpty())
        assertTrue(h.value.briefingSourcesReady)
        advanceTimeBy(90_000)
        h.store.loadCockpitDeck(0, false); advanceUntilIdle()
        assertEquals(mapOf("workItems" to 1, "automations" to 1, "runs" to 1), h.api.calls)
        assertTrue(h.value.platform.busy.isEmpty())
        h.scope.cancel()
    }

    @Test fun deckMergesRunEventsDuringTaskListingAndHistoryWithoutLosingReports() = runTest {
        for (duringListing in listOf(true, false)) {
            val h = Harness(this)
            h.value = h.value.copy(connection = ConnectionState.connected, currentUser = UserPublic("u", "alice"))
            val listing = CompletableDeferred<Unit>()
            val history = CompletableDeferred<Unit>()
            val now = java.time.Instant.now()
            h.api.workList = emptyList()
            h.api.automationList = listOf(AutomationItem("a", "今日晨报"))
            h.api.runList = listOf(
                AutomationRunRecord("active", "queued"),
                AutomationRunRecord("ok", "success", summary = "天气晴朗", finishedAt = now.toString()),
                AutomationRunRecord("err", "failed", failure = "未读失败"),
            )
            h.api.gate = { key ->
                if (key == "automations") listing.await()
                if (key == "runs") history.await()
            }
            fun push() {
                h.store.handle(HappyClawSocketEvent.AutomationRunUpdated("a", AutomationRunRecord("active", "running")))
                h.store.handle(HappyClawSocketEvent.AutomationRunUpdated("a", AutomationRunRecord("extra", "running")))
            }
            h.store.loadCockpitDeck(0, false); runCurrent()
            assertEquals(1, h.api.calls["automations"])
            if (duringListing) push()
            listing.complete(Unit); runCurrent()
            assertEquals(1, h.api.calls["runs"])
            if (!duringListing) push()
            assertFalse(h.value.briefingSourcesReady)
            history.complete(Unit); advanceUntilIdle()
            assertTrue(h.value.briefingSourcesReady)
            assertEquals(2, h.value.briefingItems(now).size)
            assertEquals(InboxKind.failure, h.value.inboxItems().single().kind)
            val runs = h.value.platform.runs.getValue("a")
            assertEquals(4, runs.size)
            assertEquals("running", runs.single { it.id == "active" }.status)
            assertTrue(runs.any { it.id == "extra" })
            h.store.loadCockpitDeck(0, false); advanceUntilIdle()
            assertEquals(h.value.briefingItems(now), h.store.commuteBriefing())
            assertEquals(1, h.api.calls["runs"])
            assertTrue(h.value.platform.busy.isEmpty() && h.value.platform.errors.isEmpty())
            h.scope.cancel()
        }
    }

    @Test fun deckRetriesIncompleteHistoryAndDeletionInvalidatesEvenLateResults() = runTest {
        val h = Harness(this)
        h.value = h.value.copy(connection = ConnectionState.connected, currentUser = UserPublic("u", "alice"))
        h.api.automationList = listOf(AutomationItem("a", "晨报"))
        h.api.failures["runs"] = IOException()
        val event = HappyClawSocketEvent.AutomationRunUpdated("a", AutomationRunRecord("r", "running"))
        h.store.handle(event)
        h.store.loadCockpitDeck(0, false); advanceUntilIdle()
        assertFalse(h.value.briefingSourcesReady)
        assertTrue("runs:a" in h.value.platform.errors)
        h.api.failures.clear()
        h.store.loadCockpitDeck(0, false); advanceUntilIdle()
        assertTrue(h.value.briefingSourcesReady)
        assertTrue(h.value.platform.runs.getValue("a").single().isFailure)
        assertEquals(2, h.api.calls["runs"])
        val gate = CompletableDeferred<Unit>()
        h.api.gate = { if (it == "runs") withContext(NonCancellable) { gate.await() } }
        h.store.runs("a"); runCurrent()
        h.store.handle(HappyClawSocketEvent.AutomationChanged("a", true))
        h.store.handle(event)
        gate.complete(Unit); advanceUntilIdle()
        assertTrue(h.value.data.automations.isEmpty() && h.value.platform.runs.isEmpty())
        assertTrue(h.value.platform.loadedRunHistories.isEmpty())
        assertTrue(h.value.platform.busy.isEmpty() && h.value.platform.errors.isEmpty())
        h.scope.cancel()
    }

    @Test fun deckDoesNotResurrectDeletedAutomationOrOverwriteNewerWorkWhileLoading() = runTest {
        val h = Harness(this)
        h.value = h.value.copy(connection = ConnectionState.connected, currentUser = UserPublic("u", "alice"))
        h.api.automationList = listOf(AutomationItem("a", "已删除"), AutomationItem("b", "保留"))
        val gate = CompletableDeferred<Unit>()
        h.api.gate = { gate.await() }
        h.store.loadCockpitDeck(0, false); runCurrent()
        h.store.handle(HappyClawSocketEvent.AutomationChanged("a", true))
        h.store.handle(HappyClawSocketEvent.WorkItemUpdated(h.api.work.copy(status = "ended")))
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(setOf("b"), h.value.platform.runs.keys)
        assertEquals("ended", h.value.workflow.workItems.single().status)
        assertEquals("保留", h.value.inboxItems().single().title)
        assertTrue(h.value.briefingSourcesReady)
        h.scope.cancel()
    }

    @Test fun deckSkipsUnsupportedSourcesAndRetriesOnlyMissingInputsAfterFailure() = runTest {
        val h = Harness(this)
        h.value = h.value.copy(connection = ConnectionState.connected, currentUser = UserPublic("u", "alice"),
            workflow = WorkflowState(unsupported = setOf(ServerCapability.cockpitSnapshot)))
        h.api.automationList = listOf(AutomationItem("a", "日报"), AutomationItem("b", "周报"))
        h.api.failures["runs"] = HappyClawApiError.UnsupportedEndpoint(ServerCapability.automationRuns)
        h.api.failures["workItems"] = IOException("offline")
        h.store.loadCockpitDeck(0, false); advanceUntilIdle()
        assertTrue(ServerCapability.automationRuns in h.value.workflow.unsupported)
        assertTrue("workItems" in h.value.platform.errors)
        assertFalse(h.value.briefingSourcesReady)
        assertTrue(h.value.platform.busy.isEmpty())
        h.api.failures.clear()
        repeat(2) { h.store.loadCockpitDeck(0, false); advanceUntilIdle() }
        assertEquals(mapOf("workItems" to 2, "automations" to 1, "runs" to 1), h.api.calls)
        assertTrue(h.value.platform.errors.isEmpty() && h.value.briefingSourcesReady)
        assertEquals(h.api.work.title, h.value.briefingItems().single().title)
        assertEquals(InboxKind.approval, h.value.inboxItems().single().kind)
        h.scope.cancel()
    }

    @Test fun sessionsAddedDuringDeckOrInboxReadsAreDrainedOnceWithoutLoopingOnFailure() = runTest {
        for (inboxFirst in listOf(false, true)) {
            val h = Harness(this)
            val gate = CompletableDeferred<Unit>()
            val session = listOf(SessionInfo("s", "会话"))
            h.value = h.value.copy(connection = ConnectionState.connected, currentUser = UserPublic("u", "alice"),
                data = StateSnapshot(sessionsByWorkspace = mapOf("ws" to session)))
            h.api.workList = emptyList()
            h.api.gate = { if (it == "messages:ws") gate.await() }
            h.api.failures["messages:ws"] = IOException()
            h.api.messageLists = mapOf("new" to listOf(report("new", "新增简报").copy(turnId = "t", hasTrace = true)))
            if (inboxFirst) h.store.inbox() else h.store.loadCockpitDeck(0, false)
            runCurrent()
            assertEquals(1, h.api.calls["messages:ws"])
            h.value = h.value.copy(data = h.value.data.copy(sessionsByWorkspace = mapOf("ws" to session, "new" to session)))
            repeat(2) { h.store.loadCockpitDeck(0, false) }
            gate.complete(Unit); advanceUntilIdle()
            assertEquals(setOf("new#agent:s"), h.value.platform.loadedInboxSessions)
            assertEquals("Choose?", h.value.inboxItems().single().title)
            assertFalse(h.value.briefingSourcesReady)
            assertTrue(h.value.platform.busy.isEmpty())
            assertEquals(mapOf("automations" to 1, "workItems" to 1, "messages:ws" to 1,
                "messages:new" to 1, "trace" to 1), h.api.calls)
            h.api.failures.clear()
            h.store.loadCockpitDeck(0, false); advanceUntilIdle()
            assertTrue(h.value.briefingSourcesReady)
            assertEquals(2, h.api.calls["messages:ws"])
            assertEquals(1, h.api.calls["messages:new"])
            h.scope.cancel()
        }
    }

    @Test fun deckBoundsSessionReadsAndRetriesOnlyFailedPagesWithUnsupportedAutomations() = runTest {
        val h = Harness(this)
        val gate = CompletableDeferred<Unit>()
        val sessions = (1..6).associate { "ws$it" to listOf(SessionInfo("s", "会话")) }
        h.value = h.value.copy(connection = ConnectionState.connected, currentUser = UserPublic("u", "alice"),
            data = StateSnapshot(sessionsByWorkspace = sessions),
            workflow = WorkflowState(unsupported = setOf(ServerCapability.automations, ServerCapability.workItems)))
        h.api.failures["messages:ws1"] = IOException()
        h.api.failures["trace"] = HappyClawApiError.UnsupportedEndpoint(ServerCapability.turnTraces)
        h.api.messageLists = mapOf("ws2" to listOf(report("ws2", "最新摘要").copy(hasTrace = true, turnId = "t")))
        h.api.gate = { if (it.startsWith("messages:")) gate.await() }
        repeat(2) { h.store.loadCockpitDeck(0, false) }; runCurrent()
        assertFalse(h.value.briefingSourcesReady)
        assertEquals(4, h.api.calls.values.sum())
        gate.complete(Unit); advanceUntilIdle()
        assertFalse(h.value.briefingSourcesReady)
        assertTrue(DECK_SOURCES in h.value.platform.errors && h.value.platform.busy.isEmpty())
        assertTrue("最新摘要" in h.value.briefingItems().single().speech)
        assertTrue(ServerCapability.turnTraces in h.value.workflow.unsupported)
        h.api.failures.clear()
        h.api.messageLists = mapOf("ws1" to listOf(report("ws1", "恢复摘要").copy(hasTrace = true, turnId = "t")))
        h.store.loadCockpitDeck(0, false); advanceUntilIdle()
        assertTrue(h.value.briefingSourcesReady && h.value.platform.errors.isEmpty())
        assertEquals(2, h.value.briefingItems().size)
        assertEquals(1, h.api.calls["trace"])
        assertEquals(2, h.api.calls["messages:ws1"])
        assertEquals(8, h.api.calls.values.sum())
        h.scope.cancel()
    }

    @Test fun offlineBriefingAndInboxExcludeOrphanQuestionsReportsAndRunningSessions() = runTest {
        val h = Harness(this)
        val visible = report("other", "公开摘要")
        val orphan = report("ws", "已失权摘要")
        val question = StreamingStep("q", StepKind.tool, toolName = "AskUserQuestion", status = StepStatus.running,
            questions = listOf(StepQuestion("已失权问题", options = listOf("A", "B"))))
        h.value = h.value.copy(offline = true,
            data = StateSnapshot(sessionsByWorkspace = mapOf("other" to listOf(SessionInfo("s", "Live")))),
            workflow = WorkflowState(chats = mapOf(
                visible.chatJid to ChatSessionState(messages = listOf(visible)),
                orphan.chatJid to ChatSessionState(messages = listOf(orphan), streaming = true, steps = listOf(question))),
                runnerStates = mapOf("ws#agent:gone" to "running")))
        assertTrue(h.value.inboxItems().isEmpty())
        assertTrue("公开摘要" in h.store.commuteBriefing().single().speech)
        h.value = h.value.copy(data = StateSnapshot())
        assertTrue(h.store.commuteBriefing().isEmpty())
        assertTrue(h.api.calls.isEmpty())
        h.scope.cancel()
    }

    @Test fun retiredInboxReadCannotPublishOrCancelSiblingEvenAfterTheKeyReturns() = runTest {
        for (blocked in listOf("messages:ws", "trace")) {
            val h = Harness(this)
            val gate = CompletableDeferred<Unit>()
            val old = report("ws", "已删除摘要").copy(turnId = "t", hasTrace = true)
            val live = report("other", "保留摘要")
            h.api.workList = emptyList()
            h.api.messageLists = mapOf("ws" to listOf(old), "other" to listOf(live))
            h.value = h.value.copy(data = StateSnapshot(sessionsByWorkspace = listOf("ws", "other").associateWith {
                listOf(SessionInfo("s", it))
            }), workflow = WorkflowState(chats = mapOf(old.chatJid to ChatSessionState(messages = listOf(old)))))
            h.api.gate = { if (it == blocked) withContext(NonCancellable) { gate.await() } }
            val inbox = h.store.inbox()!!
            val queue = async { h.store.commuteBriefing() }
            runCurrent()
            assertEquals(1, h.api.calls[blocked])
            assertFalse(queue.isCompleted)
            h.workflows.handle(HappyClawSocketEvent.SessionUpdated("ws", "s", "Old", "idle", "conversation", true))
            assertFalse(old.chatJid in h.value.workflow.chats)
            h.workflows.handle(HappyClawSocketEvent.SessionUpdated("ws", "s", "New", "idle", "conversation", false))
            gate.complete(Unit); inbox.join()
            assertFalse(inbox.isCancelled)
            assertTrue("保留摘要" in queue.await().single().speech)
            assertEquals(setOf(live.chatJid), h.value.workflow.chats.keys)
            assertTrue(h.value.workflow.traces.isEmpty())
            assertTrue(h.value.inboxItems().isEmpty())
            assertTrue(h.value.platform.busy.isEmpty() && h.value.platform.errors.isEmpty())
            h.scope.cancel()
        }
    }

    @Test fun deletionDuringInboxPageOrTraceSkipsOnlyDeletedMessageAndItsQuestion() = runTest {
        for (blocked in listOf("messages:ws", "trace")) {
            val h = Harness(this)
            val gate = CompletableDeferred<Unit>()
            val old = report("ws", "不能朗读").copy(turnId = "t", hasTrace = true)
            val keep = report("ws", "有效摘要", "keep")
            h.api.workList = emptyList()
            h.api.messageLists = mapOf("ws" to listOf(keep, old))
            h.value = h.value.copy(data = StateSnapshot(sessionsByWorkspace = mapOf("ws" to listOf(SessionInfo("s", "Main")))))
            h.api.gate = { if (it == blocked) gate.await() }
            val inbox = h.store.inbox()!!
            runCurrent()
            assertEquals(1, h.api.calls[blocked])
            h.workflows.handle(HappyClawSocketEvent.MessageDeleted(old.chatJid, old.id))
            gate.complete(Unit); inbox.join()
            assertEquals(listOf(keep), h.value.workflow.chats.getValue(old.chatJid).messages)
            assertTrue(h.value.workflow.traces.isEmpty())
            assertTrue(h.value.inboxItems().isEmpty())
            assertTrue("有效摘要" in h.store.commuteBriefing().single().speech)
            assertEquals(if (blocked == "trace") 1 else 0, h.api.calls["trace"] ?: 0)
            h.store.inbox(force = true)!!.join()
            assertEquals("Choose?", h.value.inboxItems().single().title)
            h.scope.cancel()
        }
    }
    @Test fun chatAndInboxReadsShareDeletionUntilBothOldPagesFinishInEitherOrder() = runTest {
        for (chatFirst in listOf(true, false)) {
            val h = Harness(this)
            val chatGate = CompletableDeferred<Unit>()
            val inboxGate = CompletableDeferred<Unit>()
            val removed = report("ws", "已删除摘要").copy(turnId = "old", hasTrace = true)
            val kept = report("ws", "保留摘要", "keep")
            h.value = h.value.copy(data = StateSnapshot(sessionsByWorkspace = mapOf("ws" to listOf(SessionInfo("s", "Live")))))
            h.api.workList = emptyList()
            h.api.messageLists = mapOf("ws" to listOf(removed, kept))
            h.api.gate = { request ->
                if (request == "messages:ws") {
                    if (h.api.calls[request] == 1) chatGate.await() else inboxGate.await()
                }
            }
            val chat = h.workflows.loadSession(removed.chatJid)!!
            val inbox = h.store.inbox()!!
            runCurrent()
            assertEquals(2, h.api.calls["messages:ws"])
            h.workflows.handle(HappyClawSocketEvent.MessageDeleted(removed.chatJid, removed.id))
            val reads = listOf(chatGate to chat, inboxGate to inbox)
            for ((gate, job) in if (chatFirst) reads else reads.reversed()) {
                gate.complete(Unit); job.join()
                assertEquals(listOf(kept), h.value.workflow.chats.getValue(removed.chatJid).messages)
            }
            assertNull(h.api.calls["trace"])
            assertTrue(h.value.inboxItems().isEmpty())
            assertTrue("保留摘要" in h.store.commuteBriefing().single().speech)
            assertFalse(h.value.workflow.chats.getValue(removed.chatJid).loading)
            assertTrue(h.value.platform.busy.isEmpty())
            h.scope.cancel()
        }
    }

    @Test fun commuteBriefingUsesDemoFixturesWithoutNetworkAndDoesNotReadFailuresAloudTwice() = runTest {
        val h = Harness(this, demo = true)
        h.value = h.value.copy(data = StateSnapshot(automations = HappyClawFixtures.automations))
        val queue = h.store.commuteBriefing()
        assertTrue(h.api.calls.isEmpty())
        assertTrue(queue.any { "检查完成" in it.speech })
        assertEquals(1, queue.count { it.title == HappyClawFixtures.workItems.first().title })
        assertEquals(1, queue.count { it.title == HappyClawFixtures.workItems[1].title })
        assertFalse(queue.any { it.title == HappyClawFixtures.workItems.last().title })
        assertEquals(HappyClawFixtures.automations.size, queue.count { "外部服务暂不可用" in it.speech })
        h.scope.cancel()
    }

    @Test fun commuteBriefingJoinsHubRefreshDoesNotMarkReadAndIgnoresSettledOrRunningItems() = runTest {
        val h = Harness(this)
        h.api.automationList = listOf(AutomationItem("a", "晨报"))
        h.api.runList = listOf(AutomationRunRecord("1", "success", summary = "**已签到**"),
            AutomationRunRecord("2", "failed", failure = "未读"), AutomationRunRecord("3", "failed", failure = "已读", readAt = "today"))
        h.value = h.value.copy(data = StateSnapshot(sessionsByWorkspace = mapOf("ws" to listOf(SessionInfo("s", "运行中", status = "running")))))
        h.store.inbox()
        val queue = h.store.commuteBriefing()
        assertEquals(listOf("晨报", "Approval", "晨报"), queue.map { it.title })
        assertTrue("已签到" in queue.first().speech)
        assertTrue("未读" in queue.last().speech)
        assertEquals(1, h.api.calls["runs"])
        assertNull(h.api.calls["readRuns"])
        h.store.handle(HappyClawSocketEvent.WorkItemUpdated(h.api.work.copy(status = "ended")))
        assertEquals(2, h.store.commuteBriefing().size)
        assertEquals(3, queue.size)
        h.scope.cancel()
    }

    @Test fun platformBusyAndRefreshResetAfterSuccessFailureAndCancellation() = runTest {
        for (outcome in listOf("success", "failure", "cancel", "cancel-before-dispatch")) {
            val h = Harness(this)
            val gate = CompletableDeferred<Unit>()
            h.api.gate = { gate.await() }
            if (outcome == "failure") h.api.failures["plugins"] = IOException()
            val job = h.store.load(PlatformDestination.plugins)!!
            if (outcome == "cancel-before-dispatch") job.cancel()
            else {
                runCurrent(); assertEquals(setOf("plugins"), h.value.platform.busy)
                assertEquals(BadgeAvailability.loading, h.value.badgeAvailability(PlatformDestination.plugins))
                if (outcome == "cancel") job.cancel() else gate.complete(Unit)
            }
            advanceUntilIdle()
            assertTrue(outcome, h.value.platform.busy.isEmpty())
            assertEquals(if (outcome == "success") BadgeAvailability.ready else BadgeAvailability.hidden,
                h.value.badgeAvailability(PlatformDestination.plugins))
            h.scope.cancel()
        }
        val api = Fake()
        val app = AppStore(MemoryCredentials(), MemoryAppearance(), { _, _ -> api }, MemorySnapshots(),
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), autoRestore = false)
        app.signIn("https://claw.example", "alice", "pw"); advanceUntilIdle()
        for (outcome in listOf("success", "failure", "cancel")) {
            val gate = CompletableDeferred<Unit>(); api.gate = { gate.await() }
            if (outcome == "failure") api.failures["plugins"] = IOException() else api.failures.clear()
            val job = app.refresh(AppTab.platform, userInitiated = true)!!; runCurrent()
            assertEquals(setOf(AppTab.platform), app.state.value.refreshingTabs)
            if (outcome == "cancel") {
                job.cancel(); runCurrent()
                assertTrue(app.state.value.platform.busy.isEmpty())
                assertTrue(app.state.value.refreshingTabs.isEmpty())
            }
            gate.complete(Unit); advanceUntilIdle()
            assertTrue(app.state.value.refreshingTabs.isEmpty()); assertTrue(app.state.value.loadingTabs.isEmpty())
            assertTrue(app.state.value.platform.busy.isEmpty())
        }
        app.close()
    }

    @Test fun overviewStartsAllCountReadsInParallelAndHidesFailedOrUnsupportedBadges() = runTest {
        val h = Harness(this); val gate = CompletableDeferred<Unit>()
        h.api.gate = { gate.await() }
        h.api.failures["mcpServers"] = HappyClawApiError.UnsupportedEndpoint(ServerCapability.mcpServers)
        h.api.failures["plugins"] = IOException()
        h.store.overview(); runCurrent()
        val destinations = listOf(PlatformDestination.memory, PlatformDestination.workItems, PlatformDestination.mcpServers,
            PlatformDestination.plugins, PlatformDestination.channels)
        assertTrue(h.api.calls.keys.containsAll(listOf("memory:ws:", "workItems", "mcpServers", "plugins", "channelAccounts")))
        destinations.forEach { assertEquals(BadgeAvailability.loading, h.value.badgeAvailability(it)) }
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(BadgeAvailability.hidden, h.value.badgeAvailability(PlatformDestination.mcpServers))
        assertEquals(BadgeAvailability.hidden, h.value.badgeAvailability(PlatformDestination.plugins))
        for (destination in listOf(PlatformDestination.memory, PlatformDestination.workItems, PlatformDestination.channels))
            assertEquals(BadgeAvailability.ready, h.value.badgeAvailability(destination))
        // A failed refresh also hides a previously successful badge.
        h.api.failures["channelAccounts"] = IOException(); h.store.load(PlatformDestination.channels, true); advanceUntilIdle()
        assertEquals(BadgeAvailability.hidden, h.value.badgeAvailability(PlatformDestination.channels))
        assertTrue(h.value.platform.busy.isEmpty()); h.scope.cancel()
    }

    @Test fun openingPlatformTabPrefetchesCountsWithoutUserRefreshIndicator() = runTest {
        val api = Fake()
        val app = AppStore(MemoryCredentials(), MemoryAppearance(), { _, _ -> api }, MemorySnapshots(),
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), autoRestore = false)
        app.signIn("https://claw.example", "alice", "pw"); advanceUntilIdle()
        app.selectTab(AppTab.platform); advanceUntilIdle()
        assertTrue(api.calls.keys.containsAll(listOf("memory:ws:", "workItems", "mcpServers", "plugins", "channelAccounts")))
        assertTrue(app.state.value.refreshingTabs.isEmpty()); assertTrue(app.state.value.loadingTabs.isEmpty())
        app.close()
    }

    @Test fun workspaceChangeDuringOverviewStartsNewMemoryCountAndOldCleanupCannotClearIt() = runTest {
        val h = Harness(this); val oldGate = CompletableDeferred<Unit>(); val newGate = CompletableDeferred<Unit>()
        h.api.gate = { key -> when (key) {
            "memory:ws:" -> withContext(NonCancellable) { oldGate.await() }
            "memory:other:" -> newGate.await()
        } }
        h.store.overview(); runCurrent()
        h.value = h.value.copy(data = h.value.data.copy(selectedWorkspaceJid = "other"))
        h.store.overview(); runCurrent()
        assertEquals(1, h.api.calls["memory:other:"])
        oldGate.complete(Unit); runCurrent()
        assertTrue("memory" in h.value.platform.busy)
        assertEquals(BadgeAvailability.loading, h.value.badgeAvailability(PlatformDestination.memory))
        newGate.complete(Unit); advanceUntilIdle()
        assertEquals("other", h.value.platform.memoryWorkspace)
        assertEquals("other", h.value.platform.memories.single().title)
        assertTrue(h.value.platform.busy.isEmpty()); h.scope.cancel()
    }

    @Test fun initialLoadsCoalesceTrackEmptyAndFailedCountsAndShareTTL() = runTest {
        val h = Harness(this)
        h.api.failures["plugins"] = IOException()
        h.store.overview(); h.store.overview(); advanceUntilIdle()
        h.store.overview(); h.store.load(PlatformDestination.skills); advanceUntilIdle()
        for (key in listOf("skills", "mcpServers", "channelAccounts", "workItems", "usage", "billing", "monitor", "memory:ws:")) assertEquals(key, 1, h.api.calls[key])
        assertEquals(2, h.api.calls["plugins"])
        assertFalse(ServerCapability.plugins in h.value.platform.loaded)
        assertTrue(h.value.platform.errors.containsKey("plugins"))
        assertEquals("ws", h.value.platform.memoryWorkspace)
        assertTrue(h.value.platform.loaded.containsAll(setOf(ServerCapability.skills, ServerCapability.mcpServers, ServerCapability.channelAccounts, ServerCapability.workItems)))
        assertEquals(HappyClawFixtures.usageSummary, h.value.platform.usage)
        assertEquals(HappyClawFixtures.billingBalance, h.value.platform.billing)
        assertEquals(HappyClawFixtures.monitorStatus, h.value.platform.monitor)
        h.api.failures.clear(); h.store.load(PlatformDestination.plugins); advanceUntilIdle()
        assertFalse(h.value.platform.errors.containsKey("plugins")); assertEquals(1, h.value.platform.plugins.size)
        advanceTimeBy(45_001); h.store.load(PlatformDestination.skills); advanceUntilIdle(); assertEquals(2, h.api.calls["skills"])
        h.scope.cancel()
    }
    @Test fun emptyIsLoadedAndForceRefreshKeepsSiblingError() = runTest {
        val h = Harness(this)
        h.api.failures["usage"] = IOException()
        h.store.overview(); advanceUntilIdle(); h.store.load(PlatformDestination.monitor, true); advanceUntilIdle()
        assertTrue(h.value.platform.errors.containsKey("usage")); assertFalse(h.value.platform.errors.containsKey("monitor"))
        assertEquals(2, h.api.calls["monitor"]); assertEquals(1, h.api.calls["skills"])
        h.scope.cancel()
    }
    @Test fun usageRetryCoalescesAndRecoversAfterCancellationWithoutLosingBilling() = runTest {
        val h = Harness(this)
        val gate = CompletableDeferred<Unit>()
        h.api.gate = { if (it == "usage") gate.await() }
        val job = checkNotNull(h.store.load(PlatformDestination.usage, true))
        assertSame(job, h.store.load(PlatformDestination.usage, true))
        runCurrent()
        assertEquals(1, h.api.calls["usage"])
        assertEquals(1, h.api.calls["billing"])
        assertEquals(HappyClawFixtures.billingBalance, h.value.platform.billing)
        assertTrue(h.value.platform.loadingUsage)

        job.cancel()
        runCurrent()
        assertFalse(h.value.platform.loadingUsage)
        assertNull(h.value.platform.usage)
        assertTrue(h.value.platform.errors.isEmpty())

        gate.complete(Unit)
        h.api.failures["usage"] = IOException()
        h.store.load(PlatformDestination.usage, true)
        advanceUntilIdle()
        assertNotNull(h.value.platform.errors["usage"])
        assertFalse(h.value.platform.loadingUsage)
        assertEquals(HappyClawFixtures.billingBalance, h.value.platform.billing)

        h.api.failures.clear()
        h.store.load(PlatformDestination.usage, true)
        advanceUntilIdle()
        assertTrue(h.value.platform.errors.isEmpty())
        assertEquals(HappyClawFixtures.usageSummary, h.value.platform.usage)
        h.scope.cancel()
    }
    @Test fun unsupportedDomainsHaveNoErrorAndAreNotProbedAgain() = runTest {
        val h = Harness(this)
        val domains = mapOf(PlatformDestination.memory to "memory:ws:", PlatformDestination.workItems to "workItems", PlatformDestination.skills to "skills", PlatformDestination.mcpServers to "mcpServers", PlatformDestination.plugins to "plugins", PlatformDestination.channels to "channelAccounts", PlatformDestination.usage to "usage", PlatformDestination.monitor to "monitor")
        domains.forEach { (destination, key) -> h.api.failures[key] = HappyClawApiError.UnsupportedEndpoint(destination.capability()!!) }
        h.store.overview(); advanceUntilIdle(); h.store.overview(true); advanceUntilIdle()
        domains.forEach { (destination, key) -> assertTrue(destination.capability() in h.value.workflow.unsupported); assertEquals(key, 1, h.api.calls[key]) }
        assertTrue(h.value.platform.errors.isEmpty()); h.scope.cancel()
    }
    @Test fun memoryCreateValidationTrimEditRevisionDeleteAndVersionPagination() = runTest {
        val h = Harness(this)
        h.store.saveMemory("ws", null, MemoryKind.fact, " ", "body"); advanceUntilIdle()
        assertEquals(R.string.memory_required, h.value.platform.errors["memoryAction"]?.resource); assertNull(h.api.calls["create"])
        h.store.saveMemory("ws", null, MemoryKind.lesson, " New ", " Body "); advanceUntilIdle()
        assertEquals("New", h.api.savedTitle); assertEquals("Body", h.api.savedContent); assertNull(h.value.platform.errors["memoryAction"])
        h.store.memories(); advanceUntilIdle()
        val item = h.value.platform.memories.single()
        h.store.memoryDetails(item, "ws"); h.store.versions(item, "ws"); advanceUntilIdle()
        assertTrue(item.id in h.value.platform.readyMemories)
        h.store.versions(item, "ws", "next"); advanceUntilIdle()
        assertEquals("next", h.api.cursor); assertEquals(listOf(4, 3), h.value.platform.versions[item.id]!!.versions.map { it.revision })
        h.store.saveMemory("ws", item, item.kind, "edited", "full"); advanceUntilIdle()
        assertEquals(4, h.api.savedRevision); assertEquals(5, h.value.platform.memories.single().revision)
        h.store.forget(h.value.platform.memories.single(), "ws"); advanceUntilIdle()
        assertEquals(5, h.api.savedRevision); assertTrue(h.value.platform.memories.isEmpty()); h.scope.cancel()
    }
    @Test fun failedMemoryEditDeleteAndVersionsKeepExistingContent() = runTest {
        val h = Harness(this); h.store.memories(); advanceUntilIdle(); val item = h.value.platform.memories.single()
        for (key in listOf("save", "forget", "versions")) h.api.failures[key] = IOException()
        h.store.saveMemory("ws", item, item.kind, "edited", "body"); advanceUntilIdle(); assertEquals(item, h.value.platform.memories.single())
        h.store.forget(item, "ws"); h.store.versions(item, "ws"); advanceUntilIdle()
        assertEquals(item, h.value.platform.memories.single()); assertNotNull(h.value.platform.errors["memoryAction"]); assertNotNull(h.value.platform.errors["versions:${item.id}"]); h.scope.cancel()
    }
    @Test fun workItemLoadApproveStopAndFailureRetainAuthoritativeState() = runTest {
        val h = Harness(this); h.store.load(PlatformDestination.workItems); advanceUntilIdle()
        assertTrue(h.value.workflow.workItems.single().needsApproval)
        h.store.workItem(h.api.work); advanceUntilIdle(); assertEquals("latest", h.value.workflow.workItems.single().summary)
        h.store.workItem(h.api.work, true); advanceUntilIdle(); assertEquals("working", h.value.workflow.workItems.single().stage)
        h.api.failures["stop"] = IOException(); h.store.workItem(h.api.work, false); advanceUntilIdle(); assertEquals("working", h.value.workflow.workItems.single().stage)
        h.api.failures.clear(); h.store.workItem(h.api.work, false); advanceUntilIdle(); assertTrue(h.value.workflow.workItems.single().isEnded); h.scope.cancel()
    }
    @Test fun capabilityTogglesCommitOnlyAfterSuccessAndRetainErrors() = runTest {
        val h = Harness(this); h.store.overview(); advanceUntilIdle()
        h.store.toggle(h.value.workflow.skills.single()); advanceUntilIdle(); assertEquals("s" to false, h.api.toggle); assertFalse(h.value.workflow.skills.single().enabled)
        h.store.toggle(h.value.platform.mcp.single()); advanceUntilIdle(); assertEquals("mcp" to false, h.api.toggle); assertFalse(h.value.platform.mcp.single().enabled)
        h.store.toggle(h.value.platform.plugins.single()); advanceUntilIdle(); assertEquals("p@market" to false, h.api.toggle); assertFalse(h.value.platform.plugins.single().enabled)
        for (key in listOf("toggleSkill", "toggleMcp", "togglePlugin")) h.api.failures[key] = IOException()
        h.store.toggle(h.value.workflow.skills.single()); h.store.toggle(h.value.platform.mcp.single()); h.store.toggle(h.value.platform.plugins.single()); advanceUntilIdle()
        assertFalse(h.value.workflow.skills.single().enabled); assertFalse(h.value.platform.mcp.single().enabled); assertFalse(h.value.platform.plugins.single().enabled)
        assertEquals(3, h.value.platform.errors.size); h.scope.cancel()
    }
    @Test fun newerSearchAndWorkspaceWinEvenIfOldTransportIgnoresCancellation() = runTest {
        val h = Harness(this); val gate = CompletableDeferred<Unit>()
        h.api.gate = { key -> if (key == "memory:ws:old") withContext(NonCancellable) { gate.await() } }
        h.store.memories("old"); runCurrent(); h.store.memories("new"); runCurrent()
        assertEquals("new", h.value.platform.memories.single().title)
        gate.complete(Unit); advanceUntilIdle(); assertEquals("new", h.value.platform.memories.single().title)
        val switch = CompletableDeferred<Unit>(); h.api.gate = { withContext(NonCancellable) { switch.await() } }
        h.store.memories(); runCurrent(); h.value = h.value.copy(data = h.value.data.copy(selectedWorkspaceJid = "other")); switch.complete(Unit); advanceUntilIdle()
        assertEquals("new", h.value.platform.memories.single().title); h.scope.cancel()
    }
    @Test fun demoEveryPageIsOfflineAndMemoryEditsSurviveSearchAndRefresh() = runTest {
        val h = Harness(this, demo = true); h.store.overview(); advanceUntilIdle()
        assertTrue(h.api.calls.isEmpty()); assertTrue(h.value.platform.memories.isNotEmpty()); assertTrue(h.value.platform.plugins.isNotEmpty()); assertNotNull(h.value.platform.usage); assertNotNull(h.value.platform.monitor)
        val item = h.value.platform.memories.first()
        h.store.saveMemory("ws", item, item.kind, "unique edited", "unique body"); advanceUntilIdle(); h.store.memories("unique"); advanceUntilIdle(); assertEquals("unique edited", h.value.platform.memories.single().title)
        h.store.forget(h.value.platform.memories.single(), "ws"); advanceUntilIdle(); h.store.memories(); advanceUntilIdle(); assertFalse(h.value.platform.memories.any { it.id == item.id })
        h.store.toggle(h.value.workflow.skills.first()); h.store.toggle(h.value.platform.mcp.first()); h.store.toggle(h.value.platform.plugins.first()); h.store.workItem(h.value.workflow.workItems.first(), false); advanceUntilIdle()
        assertTrue(h.api.calls.isEmpty()); h.scope.cancel()
    }
    @Test fun unauthorizedExpiresIdentity() = runTest {
        val h = Harness(this); h.api.failures["skills"] = HappyClawApiError.Unauthorized(); h.store.load(PlatformDestination.skills); advanceUntilIdle(); assertTrue(h.expired); h.scope.cancel()
    }
    @Test fun retiringAccountCancelsEvenNonCancellablePlatformFetch() = runTest {
        val api = Fake(); val gate = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val app = AppStore(MemoryCredentials(), MemoryAppearance(), { _, _ -> api }, MemorySnapshots(), scope = scope, autoRestore = false)
        app.signIn("https://claw.example", "alice", "password"); advanceUntilIdle()
        api.gate = { withContext(NonCancellable) { gate.await() } }
        app.platforms.overview(); runCurrent(); app.enterDemoMode(); runCurrent(); gate.complete(Unit); advanceUntilIdle()
        assertTrue(app.state.value.isDemo); assertEquals(HappyClawFixtures.mcpServers, app.state.value.platform.mcp); assertTrue(app.state.value.platform.errors.isEmpty())
        app.signOut(); advanceUntilIdle(); assertTrue(app.state.value.platform.loaded.isEmpty()); assertNull(app.state.value.platform.memoryWorkspace); app.close()
    }
    @Test fun approvedDetailSurvivesPendingListRefreshAndLiveUpdateWinsOldReads() = runTest {
        val h = Harness(this); h.store.workItem(h.api.work, true); advanceUntilIdle()
        h.api.workList = emptyList(); h.store.load(PlatformDestination.workItems, true); advanceUntilIdle()
        assertTrue(h.value.workflow.workItems.isEmpty()); assertEquals("working", h.value.platform.workDetails["w"]?.stage)
        val gate = CompletableDeferred<Unit>(); h.api.gate = { if (it == "workDetail") withContext(NonCancellable) { gate.await() } }
        h.store.workItem(h.api.work); runCurrent()
        h.store.handle(HappyClawSocketEvent.WorkItemUpdated(h.api.work.copy(status = "ended", stage = "ended")))
        gate.complete(Unit); advanceUntilIdle(); assertTrue(h.value.platform.workDetails["w"]!!.isEnded)
        h.scope.cancel()
    }
    @Test fun memoryWriteCannotReplaceOtherWorkspaceAndConflictIsActionable() = runTest {
        val h = Harness(this); h.store.memories(); advanceUntilIdle(); val original = h.value.platform.memories.single()
        h.value = h.value.copy(data = h.value.data.copy(selectedWorkspaceJid = "other"), platform = h.value.platform.copy(memories = listOf(original.copy(title = "Other"))))
        h.store.saveMemory("ws", original, original.kind, "edited", "body"); advanceUntilIdle(); assertEquals("Other", h.value.platform.memories.single().title)
        h.api.failures["save"] = HappyClawApiError.ServerError(409, "conflict")
        h.store.saveMemory("other", original, original.kind, "draft", "body"); advanceUntilIdle()
        assertEquals(R.string.memory_conflict, h.value.platform.errors["memoryAction"]?.resource); assertEquals("Other", h.value.platform.memories.single().title); h.scope.cancel()
    }
    @Test fun automationLedgerReadCancelFailureReadAndRealtimeVersionGuard() = runTest {
        val h = Harness(this); h.store.runs("a"); advanceUntilIdle(); assertTrue(h.value.platform.runs["a"]!!.single().isFailure)
        h.store.markRunsRead("a"); advanceUntilIdle(); assertNotNull(h.value.platform.runs["a"]!!.single().readAt); assertEquals(1, h.api.calls["readRuns"])
        h.api.runList = listOf(AutomationRunRecord("r", "running")); h.store.runs("a"); advanceUntilIdle()
        h.store.cancelRun("a", h.value.platform.runs["a"]!!.single()); advanceUntilIdle(); assertEquals("cancelled", h.value.platform.runs["a"]!!.single().status)
        val gate = CompletableDeferred<Unit>(); h.api.gate = { if (it == "runs") withContext(NonCancellable) { gate.await() } }
        h.store.runs("a"); runCurrent(); h.store.handle(HappyClawSocketEvent.AutomationRunUpdated("a", AutomationRunRecord("r", "failed", failure = "Latest"))); gate.complete(Unit); advanceUntilIdle()
        assertEquals("Latest", h.value.platform.runs["a"]!!.single().failure)
        h.store.handle(HappyClawSocketEvent.AutomationChanged("a", true)); assertNull(h.value.platform.runs["a"]); h.scope.cancel()
    }
    @Test fun oldIdentityMutationsVersionsAndDetailsCannotLeakIntoDemo() = runTest {
        for (action in listOf("save", "versions", "approve", "toggleSkill", "toggleMcp", "togglePlugin", "runs")) {
            val api = Fake(); val gate = CompletableDeferred<Unit>()
            val app = AppStore(MemoryCredentials(), MemoryAppearance(), { _, _ -> api }, MemorySnapshots(), scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)), autoRestore = false)
            app.signIn("https://claw.example", "alice", "password"); advanceUntilIdle()
            api.gate = { if (it == action) withContext(NonCancellable) { gate.await() } }
            when (action) {
                "save" -> app.platforms.saveMemory("ws", api.memoryItem, MemoryKind.fact, "Old", "Old")
                "versions" -> app.platforms.versions(api.memoryItem, "ws")
                "approve" -> app.platforms.workItem(api.work, true)
                "toggleSkill" -> app.platforms.toggle(SkillItem("s", "Old"))
                "toggleMcp" -> app.platforms.toggle(McpServerItem("m", "Old"))
                "togglePlugin" -> app.platforms.toggle(PluginItem("p", "Old"))
                else -> app.platforms.runs("a")
            }
            runCurrent(); app.enterDemoMode(); runCurrent(); gate.complete(Unit); advanceUntilIdle()
            assertEquals(action, HappyClawFixtures.memories, app.state.value.platform.memories)
            assertEquals(action, HappyClawFixtures.mcpServers, app.state.value.platform.mcp)
            assertEquals(action, HappyClawFixtures.plugins, app.state.value.platform.plugins)
            assertTrue(action, app.state.value.platform.errors.isEmpty()); assertTrue(action, app.state.value.platform.runs.isEmpty()); app.close()
        }
    }

    @Test fun inboxRestoresSettledQuestionsAcrossWorkspacesAndKeepsSuccessfulSiblings() = runTest {
        val h = Harness(this)
        h.value = h.value.copy(data = h.value.data.copy(sessionsByWorkspace = mapOf("ws" to listOf(SessionInfo("s", "Main")), "other" to listOf(SessionInfo("o", "Other")))))
        h.api.messageLists = mapOf("other" to listOf(ChatMessage("a", "other#agent:o", "bot", "Bot", "Answer", "2026-12-06", true, turnId = "t", hasTrace = true)))
        h.api.failures["messages:ws"] = IOException()
        h.store.inbox(); advanceUntilIdle()
        assertEquals("Choose?", h.value.inboxItems().first { it.target == InboxTarget.session }.title)
        assertEquals("other#agent:o", h.value.inboxItems().first { it.target == InboxTarget.session }.key)
        assertNotNull(h.value.platform.errors["inbox"]); assertEquals(1, h.api.calls["trace"]); h.scope.cancel()
    }
    @Test fun cancellingMemorySearchAfterSuccessfulWriteClearsBusyAndCannotResurrectForgottenItem() = runTest {
        val h = Harness(this); h.store.memories(); advanceUntilIdle(); val item = h.value.platform.memories.single()
        val gate = CompletableDeferred<Unit>(); h.api.gate = { if (it.startsWith("memory:")) withContext(NonCancellable) { gate.await() } }
        h.store.memories(); runCurrent(); h.store.forget(item, "ws"); runCurrent()
        assertTrue(h.value.platform.memories.isEmpty()); assertFalse("memory" in h.value.platform.busy)
        gate.complete(Unit); advanceUntilIdle(); assertTrue(h.value.platform.memories.isEmpty()); assertTrue(h.value.platform.busy.isEmpty()); h.scope.cancel()
    }

    @Test fun switchingBackToFreshWorkspaceCannotDisplayOtherWorkspacesMemories() = runTest {
        val h = Harness(this); h.store.memories(force = false); advanceUntilIdle(); assertEquals("ws", h.value.platform.memories.single().title)
        h.value = h.value.copy(data = h.value.data.copy(selectedWorkspaceJid = "other")); h.store.memories(force = false); advanceUntilIdle(); assertEquals("other", h.value.platform.memories.single().title)
        h.value = h.value.copy(data = h.value.data.copy(selectedWorkspaceJid = "ws")); h.store.memories(force = false); advanceUntilIdle(); assertEquals("ws", h.value.platform.memories.single().title); assertEquals(2, h.api.calls["memory:ws:"])
        h.api.failures["skills"] = IOException(); h.store.load(PlatformDestination.skills); advanceUntilIdle(); h.api.failures.clear(); h.store.load(PlatformDestination.skills); advanceUntilIdle(); assertFalse(h.value.platform.errors.containsKey("skills"))
        h.api.failures["skills"] = IOException(); h.store.load(PlatformDestination.skills, true); advanceUntilIdle(); h.api.failures.clear(); h.store.load(PlatformDestination.skills); advanceUntilIdle(); assertEquals(4, h.api.calls["skills"]); h.scope.cancel()
    }

}
