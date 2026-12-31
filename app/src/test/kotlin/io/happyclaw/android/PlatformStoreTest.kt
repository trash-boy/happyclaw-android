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
    private class Fake : AppService {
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
        override suspend fun me(): UserPublic { hit("me"); return UserPublic("u", "alice") }
        override suspend fun logout() {}
        var workspaceResponse: (() -> HappyClawApiClient.WorkspacesWithSessions)? = null
        var sessionLists = emptyMap<String, List<SessionInfo>>()
        val requestedSessions = mutableListOf<String>()
        var traceByTurn = emptyMap<String, TurnTraceData>()
        val requestedTraces = mutableListOf<String>()
        override suspend fun workspaces(): HappyClawApiClient.WorkspacesWithSessions {
            hit("workspaces")
            return workspaceResponse?.invoke()
                ?: HappyClawApiClient.WorkspacesWithSessions(listOf(WorkspaceGroup("ws", "workspace", "folder")), mapOf("ws" to listOf(SessionInfo("s", "session"))))
        }
        override suspend fun sessions(ws: String): List<SessionInfo> {
            requestedSessions += ws
            hit("sessions:$ws")
            return sessionLists[ws].orEmpty()
        }
        override suspend fun agents() = emptyList<AgentProfile>()
        var automationList = emptyList<AutomationItem>()
        override suspend fun automations(): List<AutomationItem> { hit("automations"); return automationList }
        val requestedRuns = mutableListOf<String>()
        override fun close() {}
        override suspend fun messages(ws: String, sid: String, before: String?, beforeSequence: Long?): HappyClawApiClient.MessagesPage { hit("messages:$ws"); return HappyClawApiClient.MessagesPage(messageLists[ws].orEmpty(), false) }
        override suspend fun trace(key: String, turn: String): TurnTraceData {
            requestedTraces += turn
            hit("trace")
            return traceByTurn[turn] ?: TurnTraceData(turn, steps = listOf(StreamingStep("question", StepKind.tool, toolName = "AskUserQuestion", questions = listOf(StepQuestion("Choose?", options = listOf("A", "B"))))))
        }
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
        override suspend fun runs(id: String): List<AutomationRunRecord> { requestedRuns += id; hit("runs"); return runList }
        override suspend fun cancelRun(id: String, runId: String) { hit("cancelRun"); runList = runList.map { if (it.id == runId) it.copy(status = "cancelled") else it } }
        override suspend fun readRuns(id: String, runIds: List<String>) { hit("readRuns") }
        override suspend fun toggleSkill(id: String, enabled: Boolean) { hit("toggleSkill"); toggle = id to enabled }
        override suspend fun toggleMcp(id: String, enabled: Boolean) { hit("toggleMcp"); toggle = id to enabled }
        override suspend fun togglePlugin(id: String, enabled: Boolean) { hit("togglePlugin"); toggle = id to enabled }
    }
    private class Harness(test: TestScope, demo: Boolean = false) {
        val api = Fake()
        var value = AppState(isDemo = demo, data = StateSnapshot(selectedWorkspaceJid = "ws"))
        var expired = false
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val store = PlatformStore({ api }, { scope }, { value }, { value = it(value) }, { expired = true }, { test.testScheduler.currentTime })
    }
    @Test fun commuteBriefingUsesDemoFixturesWithoutNetworkAndDoesNotReadFailuresAloudTwice() = runTest {
        val h = Harness(this, demo = true)
        h.value = h.value.copy(data = StateSnapshot(automations = HappyClawFixtures.automations))
        val result = h.store.commuteBriefing()
        assertNull(result.error)
        assertFalse(result.partial)
        val queue = result.items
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
        h.api.runList = listOf(AutomationRunRecord("1", "success", startedAt = java.time.Instant.now().toString(), summary = "**已签到**"),
            AutomationRunRecord("2", "failed", failure = "未读"), AutomationRunRecord("3", "failed", failure = "已读", readAt = "today"))
        h.value = h.value.copy(data = StateSnapshot(sessionsByWorkspace = mapOf("ws" to listOf(SessionInfo("s", "运行中", status = "running")))))
        h.store.inbox()
        val result = h.store.commuteBriefing()
        assertNull(result.error)
        assertFalse(result.partial)
        val queue = result.items
        assertEquals(listOf("晨报", "Approval", "晨报"), queue.map { it.title })
        assertTrue("已签到" in queue.first().speech)
        assertTrue("未读" in queue.last().speech)
        assertEquals(1, h.api.calls["runs"])
        assertNull(h.api.calls["readRuns"])
        h.store.handle(HappyClawSocketEvent.WorkItemUpdated(h.api.work.copy(status = "ended")))
        assertEquals(2, h.store.commuteBriefing().items.size)
        assertEquals(3, queue.size)
        h.scope.cancel()
    }

    @Test fun largeInboxCapsRecentReadsGloballyAndSharesFourPermitsAcrossRunsAndSessions() = runTest {
        val h = Harness(this)
        fun time(i: Int) = java.time.Instant.ofEpochSecond(1_700_000_000L + i).toString()
        h.api.automationList = List(50) { AutomationItem("a$it", "晨报", lastRunAt = time(it)) }
        h.value = h.value.copy(data = StateSnapshot(sessionsByWorkspace = (0 until 200).associate {
            "ws$it" to listOf(SessionInfo("s", "会话", lastActiveAt = time(it)))
        }))
        h.api.messageLists = mapOf("ws199" to List(30) {
            ChatMessage("$it", "ws199#agent:s", "bot", "Bot", "Answer", time(it), true, turnId = "t$it", hasTrace = true)
        })
        var inFlight = 0
        var peak = 0
        var concurrentRuns = 0
        var peakRuns = 0
        h.api.gate = { key ->
            if (key == "runs" || key.startsWith("messages:") || key == "trace") {
                peak = maxOf(peak, ++inFlight)
                if (key == "runs") peakRuns = maxOf(peakRuns, ++concurrentRuns)
                delay(50)
                if (key == "runs") concurrentRuns--
                inFlight--
            }
        }
        val result = h.store.commuteBriefing()
        assertTrue(result.partial)
        assertNull(result.error)
        assertEquals(4, peak)
        assertTrue(peakRuns in 2..4)
        assertEquals((49 downTo 42).map { "a$it" }, h.api.requestedRuns)
        assertEquals((188..199).map { "messages:ws$it" }.toSet(), h.api.calls.keys.filter { it.startsWith("messages:") }.toSet())
        assertEquals(2, h.api.calls["trace"])
        assertTrue(h.value.platform.busy.isEmpty())
        h.scope.cancel()
    }

    @Test fun failedOfflineCachedAndSuccessfulEmptyResultsStayDistinctAndForceRetryRecovers() = runTest {
        val h = Harness(this)
        h.value = h.value.copy(offline = true)
        assertEquals(R.string.briefing_failed, h.store.commuteBriefing().error?.resource)
        assertTrue(h.api.calls.isEmpty())
        h.value = h.value.copy(offline = false)
        h.api.failures["automations"] = IOException()
        h.api.failures["workItems"] = IOException()
        val failed = h.store.commuteBriefing()
        assertEquals(R.string.briefing_failed, failed.error?.resource)
        assertTrue(failed.items.isEmpty())
        assertFalse(failed.partial)
        h.api.failures.clear()
        h.api.workList = emptyList()
        assertEquals(BriefingResult(emptyList()), h.store.commuteBriefing(force = true))
        assertEquals(2, h.api.calls["automations"])
        assertTrue(h.value.platform.errors.isEmpty())
        h.api.automationList = listOf(AutomationItem("a", "检查"))
        h.api.failures["runs"] = IOException()
        assertEquals(R.string.briefing_failed, h.store.commuteBriefing(force = true).error?.resource)
        h.store.handle(HappyClawSocketEvent.WorkItemUpdated(h.api.work))
        h.api.failures["workItems"] = IOException()
        val cached = h.store.commuteBriefing(force = true)
        assertEquals("Approval", cached.items.single().title)
        assertTrue(cached.partial)
        assertNull(cached.error)
        assertTrue(h.value.platform.busy.isEmpty())
        h.scope.cancel()
    }

    private fun TestScope.offlineApp(api: Fake): AppStore {
        val credentials = MemoryCredentials().apply { value = ServerCredentials("https://claw.example", "alice", "token") }
        api.failures["me"] = IOException("offline")
        val app = AppStore(credentials, MemoryAppearance(), { _, _ -> api }, MemorySnapshots(),
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)))
        advanceUntilIdle()
        assertTrue(app.state.value.offline)
        api.failures.remove("me")
        return app
    }

    @Test fun briefingRetryReusesCompletedWorkspaceSyncAndOnlineRetryStillRefreshes() = runTest {
        val api = Fake()
        offlineApp(api).use { app ->
            val recovered = app.platforms.commuteBriefing(force = true)
            assertFalse(app.state.value.offline)
            assertEquals(1, api.calls["workspaces"])
            assertEquals(1, api.calls["messages:ws"])
            assertNull(api.calls["skills"])
            assertEquals("Approval", recovered.items.single().title)
            assertFalse(recovered.partial)
            assertNull(recovered.error)
            app.platforms.commuteBriefing(force = true)
            assertEquals(2, api.calls["workspaces"])
        }
    }

    @Test fun offlineBriefingRetryKeepsTheSelectedPageWithinTheScanBudget() = runTest {
        val api = Fake().apply { workList = emptyList() }
        offlineApp(api).use { app ->
            api.gate = { if (it == "messages:ws") awaitCancellation() }
            val start = testScheduler.currentTime
            val result = app.platforms.commuteBriefing(force = true)
            assertFalse(app.state.value.offline)
            assertEquals(R.string.briefing_failed, result.error?.resource)
            assertEquals(8_000L, testScheduler.currentTime - start)
            assertEquals(1, api.calls["messages:ws"])
            assertFalse(app.state.value.workflow.chats.values.any { it.loading })
        }
    }

    @Test fun chatJoiningOfflineBriefingValidationStillLoadsSessionMetadata() = runTest {
        val api = Fake()
        offlineApp(api).use { app ->
            val gate = CompletableDeferred<Unit>()
            api.gate = { if (it == "me") gate.await() }
            val retry = async { app.platforms.commuteBriefing(force = true) }
            runCurrent()
            assertEquals(2, api.calls["me"]) // Initial offline restore and one pending retry.
            app.refresh(AppTab.chat, userInitiated = true)
            gate.complete(Unit)
            assertNull(retry.await().error)
            advanceUntilIdle()
            assertEquals(2, api.calls["me"])
            assertEquals(1, api.calls["workspaces"])
            assertEquals(1, api.calls["skills"])
        }
    }

    @Test fun onlineBriefingReadsSelectedSessionOnceAndCancelsItWithinBudget() = runTest {
        val api = Fake().apply { workList = emptyList() }
        offlineApp(api).use { app ->
            app.refresh(AppTab.workspaces)
            advanceUntilIdle()
            assertFalse(app.state.value.offline)
            api.calls.clear()
            var active = 0
            api.gate = { key ->
                if (key == "messages:ws") {
                    active++
                    try { awaitCancellation() } finally { active-- }
                }
            }
            val start = testScheduler.currentTime
            val result = app.platforms.commuteBriefing(force = true)
            assertEquals(R.string.briefing_failed, result.error?.resource)
            assertEquals(8_000L, testScheduler.currentTime - start)
            assertEquals(1, api.calls["messages:ws"])
            assertEquals(0, active)
            assertFalse(app.state.value.workflow.chats.values.any { it.loading })

            api.gate = {}
            assertEquals(BriefingResult(emptyList()), app.platforms.commuteBriefing(force = true))
            assertEquals(2, api.calls["messages:ws"])
            assertNull(api.calls["skills"])
        }
    }

    @Test fun chatJoiningAnInboxWorkspaceRefreshStillLoadsSessionMetadata() = runTest {
        val api = Fake()
        offlineApp(api).use { app ->
            app.refresh(AppTab.workspaces)
            advanceUntilIdle()
            api.calls.clear()
            val gate = CompletableDeferred<Unit>()
            api.gate = { if (it == "workspaces") gate.await() }
            val inbox = app.platforms.inbox(force = true)!!
            runCurrent()
            assertEquals(1, api.calls["workspaces"])
            val chat = app.refresh(AppTab.chat, userInitiated = true)!!
            gate.complete(Unit)
            joinAll(chat, inbox)
            assertEquals(1, api.calls["workspaces"])
            assertEquals(1, api.calls["skills"])
            assertTrue(app.state.value.refreshingTabs.isEmpty())
        }
    }

    @Test fun inboxTimeoutPreservesSharedWorkspaceRefreshWhenChatJoinsBeforeBudgetExpires() = runTest {
        val api = Fake()
        offlineApp(api).use { app ->
            app.refresh(AppTab.workspaces)
            advanceUntilIdle()
            api.calls.clear()
            val gate = CompletableDeferred<Unit>()
            api.workspaceResponse = {
                HappyClawApiClient.WorkspacesWithSessions(
                    listOf(WorkspaceGroup("ws", "Updated", "folder")),
                    mapOf("ws" to listOf(SessionInfo("s2", "Updated session"))),
                )
            }
            api.gate = { if (it == "workspaces") gate.await() }
            val briefing = async { app.platforms.commuteBriefing(force = true) }
            runCurrent()
            assertEquals(1, api.calls["workspaces"])
            val chat = app.refresh(AppTab.chat, userInitiated = true)!!
            runCurrent()
            advanceTimeBy(8_001)
            runCurrent()
            val partial = briefing.await()
            assertTrue(partial.partial)
            assertTrue(chat.isActive)
            assertTrue(AppTab.workspaces in app.state.value.loadingTabs)
            assertTrue(AppTab.workspaces in app.state.value.refreshingTabs)

            gate.complete(Unit)
            chat.join()
            advanceUntilIdle()
            assertEquals(1, api.calls["workspaces"])
            assertEquals(1, api.calls["skills"])
            assertEquals("Updated", app.state.value.data.workspaces.single().name)
            assertEquals("s2", app.state.value.data.selectedSessionId)
            assertTrue(app.state.value.loadingTabs.isEmpty())
            assertTrue(app.state.value.refreshingTabs.isEmpty())
        }
    }

    @Test fun inboxTimeoutStillCancelsUnsharedOnlineWorkspaceRefresh() = runTest {
        val api = Fake().apply { workList = emptyList() }
        offlineApp(api).use { app ->
            app.refresh(AppTab.workspaces)
            advanceUntilIdle()
            api.calls.clear()
            var cancelled = false
            api.gate = {
                if (it == "workspaces") try { awaitCancellation() } finally { cancelled = true }
            }
            val result = app.platforms.commuteBriefing(force = true)
            assertEquals(R.string.briefing_failed, result.error?.resource)
            assertTrue(cancelled)
            assertTrue(app.state.value.loadingTabs.isEmpty())
        }
    }

    @Test fun inboxWorkspaceFallbackCapsSessionDirectoryRequestsPreservesCacheAndMarksPartial() = runTest {
        fun time(i: Int) = java.time.Instant.ofEpochSecond(1_700_000_000L + i).toString()
        val workspaces = List(30) { i -> WorkspaceGroup("ws$i", "WS $i", "f$i", lastMessageTime = time(i)) }
        val api = Fake().apply {
            workList = emptyList()
            workspaceResponse = { HappyClawApiClient.WorkspacesWithSessions(workspaces, null) }
            sessionLists = mapOf(
                "ws0" to listOf(SessionInfo("s-ws0", "Session ws0")),
                "ws29" to listOf(SessionInfo("s-ws29", "Session ws29")),
            )
        }
        val snapshots = MemorySnapshots().apply {
            val saved = ServerCredentials("https://claw.example", "alice", "token")
            save(saved, StateSnapshot(
                workspaces = workspaces,
                sessionsByWorkspace = mapOf("ws0" to listOf(SessionInfo("cached-0", "Cached 0", lastActiveAt = time(0)))),
                selectedWorkspaceJid = "ws0",
                selectedSessionId = "cached-0",
            ))
        }
        val credentials = MemoryCredentials().apply { value = ServerCredentials("https://claw.example", "alice", "token") }
        api.failures["me"] = IOException("offline")
        AppStore(credentials, MemoryAppearance(), { _, _ -> api }, snapshots,
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))).use { app ->
            advanceUntilIdle()
            assertTrue(app.state.value.offline)
            api.failures.remove("me")

            val result = app.platforms.commuteBriefing(force = true)
            assertNull(result.error)
            assertTrue(result.items.isEmpty())
            assertTrue(result.partial)
            assertTrue(app.state.value.platform.inboxLimited)
            assertEquals(12, api.requestedSessions.size)
            assertEquals((18..29).map { "ws$it" }.toSet(), api.requestedSessions.toSet())
            // Cached sessions for skipped workspaces must not be wiped out by the bounded fallback.
            assertEquals("cached-0", app.state.value.data.sessionsByWorkspace["ws0"]?.single()?.id)
            assertEquals("cached-0", app.state.value.data.selectedSessionId)

            // A regular workspace refresh fetches the full directory and clears the directory-limited state.
            api.requestedSessions.clear()
            app.refresh(AppTab.workspaces)
            advanceUntilIdle()
            assertEquals(30, api.requestedSessions.size)
            assertEquals("s-ws0", app.state.value.data.sessionsByWorkspace["ws0"]?.single()?.id)
        }
    }

    @Test fun inboxTraceCapSkipsCachedTracesMarksPartialWhenUncheckedAndFindsOlderQuestionOnRetry() = runTest {
        val h = Harness(this)
        h.api.workList = emptyList()
        h.value = h.value.copy(data = StateSnapshot(sessionsByWorkspace = mapOf("ws" to listOf(SessionInfo("s", "Main")))))
        val key = "ws#agent:s"
        val questionStep = StreamingStep("q", StepKind.tool, toolName = "AskUserQuestion", questions = listOf(StepQuestion("Pick one?", options = listOf("A", "B"))))
        h.api.messageLists = mapOf("ws" to listOf(
            ChatMessage("m1", key, "bot", "Bot", "First", "2026-12-06T01:00:00Z", true, turnId = "t1", hasTrace = true),
            ChatMessage("m2", key, "bot", "Bot", "Second", "2026-12-06T01:01:00Z", true, turnId = "t2", hasTrace = true),
            ChatMessage("m3", key, "bot", "Bot", "Third", "2026-12-06T01:02:00Z", true, turnId = "t3", hasTrace = true),
        ))
        h.api.traceByTurn = mapOf(
            "t1" to TurnTraceData("t1", steps = listOf(questionStep)),
            "t2" to TurnTraceData("t2", steps = emptyList()),
            "t3" to TurnTraceData("t3", steps = emptyList()),
        )

        val first = h.store.commuteBriefing()
        assertNull(first.error)
        assertTrue(first.items.isEmpty())
        assertTrue(first.partial)
        assertTrue(h.value.platform.inboxLimited)
        assertEquals(listOf("t3", "t2"), h.api.requestedTraces)

        val second = h.store.commuteBriefing(force = true)
        assertNull(second.error)
        assertFalse(second.partial)
        assertFalse(h.value.platform.inboxLimited)
        assertEquals(listOf("t3", "t2", "t1"), h.api.requestedTraces)
        assertEquals("Pick one?", second.items.single().title)

        // When the newest trace is already cached before scanning, it does not consume the 2-trace network cap.
        h.api.requestedTraces.clear()
        h.value = h.value.copy(workflow = h.value.workflow.copy(traces = mapOf("$key:t3" to TurnTraceData("t3", steps = emptyList()))))
        val withCachedNewest = h.store.commuteBriefing(force = true)
        assertNull(withCachedNewest.error)
        assertFalse(withCachedNewest.partial)
        assertFalse(h.value.platform.inboxLimited)
        assertEquals(listOf("t2", "t1"), h.api.requestedTraces)
        assertEquals("Pick one?", withCachedNewest.items.single().title)
        h.scope.cancel()
    }

    @Test fun briefingRetryAwaitsPendingWorkspaceSyncAndReportsFailureWithoutImplicitRetry() = runTest {
        val api = Fake().apply { workList = emptyList() }
        offlineApp(api).use { app ->
            val gate = CompletableDeferred<Unit>()
            api.gate = { if (it == "workspaces") gate.await() }
            api.failures["workspaces"] = IOException("unavailable")
            val retry = async { app.platforms.commuteBriefing(force = true) }
            runCurrent()
            assertTrue(retry.isActive)
            assertTrue("inbox" in app.state.value.platform.busy)
            assertEquals(1, api.calls["workItems"])
            gate.complete(Unit)
            assertEquals(R.string.briefing_failed, retry.await().error?.resource)
            assertEquals(1, api.calls["workspaces"])
            assertTrue(app.state.value.platform.busy.isEmpty())
            assertTrue(app.state.value.loadingTabs.isEmpty())
        }
    }

    @Test fun briefingTimeoutLeavesSharedRecoverySyncRunning() = runTest {
        val api = Fake()
        offlineApp(api).use { app ->
            val gate = CompletableDeferred<Unit>()
            api.gate = { if (it == "workspaces") gate.await() }
            val partial = app.platforms.commuteBriefing(force = true)
            assertTrue(partial.partial)
            assertEquals("Approval", partial.items.single().title)
            assertTrue(app.state.value.platform.busy.isEmpty())
            assertTrue(AppTab.workspaces in app.state.value.loadingTabs)
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(1, api.calls["workspaces"])
            assertEquals("s", app.state.value.data.selectedSessionId)
            assertTrue(app.state.value.loadingTabs.isEmpty())
        }
    }

    @Test fun budgetCancelsStalledChildrenRetainsSuccessAndAllowsImmediateRetry() = runTest {
        val h = Harness(this)
        h.api.automationList = List(10) { AutomationItem("a$it", "检查") }
        var cancelled = 0
        h.api.gate = { if (it == "runs") try { awaitCancellation() } finally { cancelled++ } }
        val partial = h.store.commuteBriefing()
        assertEquals(8_000L, testScheduler.currentTime)
        assertTrue(partial.partial)
        assertEquals("Approval", partial.items.single().title)
        assertEquals(4, cancelled)
        assertTrue(h.value.platform.runs.isEmpty())
        assertTrue(h.value.platform.busy.isEmpty())
        h.api.gate = { if (it == "workItems" || it == "automations") awaitCancellation() }
        h.value = AppState()
        val failed = h.store.commuteBriefing(force = true)
        assertEquals(R.string.briefing_failed, failed.error?.resource)
        assertEquals(16_000L, testScheduler.currentTime)
        assertTrue(h.value.platform.busy.isEmpty())
        h.api.gate = {}
        h.api.automationList = emptyList()
        assertNull(h.store.commuteBriefing(force = true).error)
        assertTrue(h.value.platform.errors.isEmpty())
        h.scope.cancel()
    }

    @Test fun cancelledScanCannotWriteLateResultsAndCancellingAJoinerKeepsTheHubAlive() = runTest {
        val h = Harness(this)
        val gate = CompletableDeferred<Unit>()
        h.api.automationList = listOf(AutomationItem("a", "检查"))
        h.api.gate = { if (it == "runs") withContext(NonCancellable) { gate.await() } }
        val owner = h.store.inbox()!!
        val joiner = async { h.store.commuteBriefing() }
        runCurrent()
        joiner.cancelAndJoin()
        assertTrue(owner.isActive)
        owner.cancelAndJoin()
        h.api.gate = {}
        h.api.runList = listOf(AutomationRunRecord("new", "failed", failure = "最新"))
        h.store.inbox(true)!!.join()
        h.api.runList = listOf(AutomationRunRecord("stale", "failed", failure = "过时"))
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("new", h.value.platform.runs["a"]?.single()?.id)
        assertTrue(h.value.platform.busy.isEmpty())
        assertTrue(h.value.platform.errors.isEmpty())
        h.api.failures["automations"] = IOException("cancelled")
        val cancelled = async { h.store.commuteBriefing(force = true) }
        advanceUntilIdle()
        assertTrue(cancelled.isCancelled)
        assertTrue(h.value.platform.busy.isEmpty())
        assertTrue(h.value.platform.errors.isEmpty())
        h.scope.cancel()
    }

    @Test fun inboxDoesNotReviveDeletedAutomationOrSessionAfterDirectoryAndPageReads() = runTest {
        val h = Harness(this)
        val gate = CompletableDeferred<Unit>()
        h.api.automationList = listOf(AutomationItem("a", "检查"))
        h.value = h.value.copy(data = StateSnapshot(automations = h.api.automationList,
            sessionsByWorkspace = mapOf("ws" to listOf(SessionInfo("s", "session")))))
        h.api.gate = { if (it == "automations" || it == "messages:ws") gate.await() }
        h.store.inbox(); runCurrent()
        h.store.handle(HappyClawSocketEvent.AutomationChanged("a", deleted = true))
        h.value = h.value.copy(data = h.value.data.copy(sessionsByWorkspace = emptyMap()))
        gate.complete(Unit); advanceUntilIdle()
        assertTrue(h.value.data.automations.isEmpty())
        assertTrue(h.api.requestedRuns.isEmpty())
        assertTrue(h.value.workflow.chats.isEmpty())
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
