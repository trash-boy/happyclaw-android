package io.happyclaw.android

import io.happyclaw.domain.AppTab
import io.happyclaw.domain.HappyClawFixtures
import io.happyclaw.kit.*
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarHandoffStoreTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-30T04:00:00Z"), ZoneOffset.UTC)
    private val workspaces = HappyClawFixtures.workspaces.take(2)
    private val home = workspaces.first().jid
    private val other = workspaces.last().jid
    private val first = SessionInfo("main", "首页")
    private var recent = SessionInfo("next", "研究", lastActiveAt = clock.instant().minusSeconds(60).toString(), lastMessagePreview = "用户问题")
    private val answer = ChatMessage("reply", SessionAddress.runtimeJid(other, recent.id), "assistant", "AI", "**结论**", recent.lastActiveAt!!, true)
    private var syncs = 0
    private var beforeSync: suspend () -> Unit = {}
    private val requests = mutableListOf<Pair<String, String>>()
    private var page: suspend (String?) -> HappyClawApiClient.MessagesPage = { HappyClawApiClient.MessagesPage(listOf(answer), false) }
    private val stores = mutableListOf<AppStore>()
    private val api = object : AppService {
        override suspend fun login(username: String, password: String) = LoginOutcome.Authenticated(me(), "token")
        override suspend fun me() = UserPublic("id", "demo")
        override suspend fun logout() = Unit
        override suspend fun pair(code: String) = error("unexpected")
        override suspend fun verifyTwoFactor(challenge: String, code: String) = error("unexpected")
        override suspend fun agents() = emptyList<AgentProfile>()
        override suspend fun automations() = emptyList<AutomationItem>()
        override fun close() = Unit
        override suspend fun workspaces(): HappyClawApiClient.WorkspacesWithSessions {
            syncs++
            val snapshot = recent
            beforeSync()
            return HappyClawApiClient.WorkspacesWithSessions(workspaces, mapOf(home to listOf(first), other to listOf(snapshot)))
        }
        override suspend fun messages(ws: String, sid: String, before: String?, beforeSequence: Long?): HappyClawApiClient.MessagesPage {
            requests += ws to sid
            return if (ws == home) HappyClawApiClient.MessagesPage(emptyList(), false) else page(before)
        }
    }

    private fun TestScope.store(jituo: Boolean = true, demo: Boolean = false): AppStore {
        val store = AppStore(MemoryCredentials(), MemoryAppearance(), { _, _ -> api }, MemorySnapshots(),
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
            autoRestore = false, jituo = jituo, handoffClock = clock)
        stores += store
        if (demo) store.enterDemoMode() else store.signIn("https://example.org", "demo", "test")
        runCurrent()
        return store
    }

    @After fun close() = stores.forEach { it.close() }

    @Test fun startupResumeBoundaryAndNewRevisionOnlyAfterSuccessfulRefresh() = runTest {
        val app = store()
        val handoff = app.handoff!!
        val initial = handoff.offer.value!!
        assertEquals(other, initial.revision.workspace)
        assertTrue(handoff.consume(initial))
        assertFalse(app.continueHandoff(initial))
        handoff.pause(1)
        app.resumeHandoff(300_000)
        runCurrent()
        assertEquals(1, syncs)
        handoff.pause(400_000)
        app.resumeHandoff(700_000)
        runCurrent()
        assertEquals(2, syncs)
        assertNull(handoff.offer.value)
        recent = recent.copy(lastActiveAt = clock.instant().toString())
        app.refresh(AppTab.workspaces)
        runCurrent()
        assertNull(handoff.offer.value)
        beforeSync = { throw IOException("offline") }
        handoff.pause(800_000)
        app.resumeHandoff(1_100_000)
        runCurrent()
        assertTrue(app.state.value.loadingTabs.isEmpty())
        assertNull(handoff.offer.value)
        beforeSync = {}
        app.refresh(AppTab.workspaces)
        runCurrent()
        assertEquals(clock.instant(), handoff.offer.value!!.messageAt)
    }

    @Test fun resumedSyncWaitsForEarlierRequestAndDoesNotSurfaceItsRevision() = runTest {
        val gate = CompletableDeferred<Unit>()
        beforeSync = { gate.await() }
        val app = store()
        val handoff = app.handoff!!
        assertNull(handoff.offer.value)
        handoff.pause(0)
        app.resumeHandoff(300_000)
        recent = recent.copy(lastActiveAt = clock.instant().toString())
        beforeSync = { assertNull(handoff.offer.value) }
        gate.complete(Unit)
        runCurrent()
        assertEquals(2, syncs)
        assertEquals(clock.instant(), handoff.offer.value!!.messageAt)
    }

    @Test fun continueSwitchesBothKeysAndRequestsFreshPageEvenDuringExistingLoad() = runTest {
        val app = store()
        val offer = app.handoff!!.offer.value!!
        val gate = CompletableDeferred<Unit>()
        page = { gate.await(); HappyClawApiClient.MessagesPage(emptyList(), false) }
        app.workflows.loadSession(offer.revision.key)
        page = { HappyClawApiClient.MessagesPage(listOf(answer), false) }
        assertTrue(app.continueHandoff(offer))
        assertFalse(app.continueHandoff(offer))
        gate.complete(Unit)
        runCurrent()
        assertEquals(AppTab.chat, app.state.value.selectedTab)
        assertEquals(other, app.state.value.data.selectedWorkspaceJid)
        assertEquals(recent.id, app.state.value.data.selectedSessionId)
        assertEquals(2, requests.count { it == other to recent.id })
        assertEquals(answer.content, app.state.value.activeChat().messages.single().content)
        assertFalse(app.state.value.activeChat().loading)
        assertNull(app.handoff.offer.value)
    }

    @Test fun onlyActualViewsSuppressAndDemoNeverAccessesNetwork() = runTest {
        val app = store(demo = true)
        val handoff = app.handoff!!
        val item = handoff.offer.value!!
        assertEquals(item.summary, handoff.reply(item))
        handoff.viewed(item.revision.key, item.messageAt)
        assertEquals(item, handoff.offer.value)
        app.selectSession(item.revision.workspace, item.revision.session)
        handoff.viewed(item.revision.key, item.messageAt.minusSeconds(1))
        assertEquals(item, handoff.offer.value)
        handoff.viewed(item.revision.key, item.messageAt)
        handoff.pause(1)
        app.resumeHandoff(300_001)
        assertNull(handoff.offer.value)
        app.enterDemoMode()
        assertNotNull(handoff.offer.value)
        assertEquals(0, syncs)
        assertTrue(requests.isEmpty())
        val phone = store(jituo = false, demo = true)
        assertNull(phone.handoff)
        assertEquals(HappyClawFixtures.sessions, phone.state.value.data.sessionsByWorkspace[other])
        val normal = store(jituo = false)
        normal.resumeHandoff(400_000)
        runCurrent()
        assertEquals(1, syncs)
        assertNull(normal.handoff)
    }

    @Test fun onlyViewingTheLatestRowHandlesItsRevisionEvenWhenItsClockRunsBehind() = runTest {
        recent = recent.copy(latestMessage = SessionLatestMessage(answer.content, answer.timestamp))
        val app = store()
        val handoff = app.handoff!!
        val item = handoff.offer.value!!
        app.selectSession(other, recent.id)
        handoff.viewed(item.revision.key, item.messageAt.plusSeconds(5))
        assertEquals(item, handoff.offer.value)
        handoff.pause(0)
        handoff.viewed(item.revision.key, item.messageAt)
        app.resumeHandoff(300_000)
        runCurrent()
        assertEquals(item, handoff.offer.value)
        handoff.viewed(item.revision.key, item.messageAt)
        assertNull(handoff.offer.value)
        handoff.pause(400_000)
        app.resumeHandoff(700_000)
        runCurrent()
        assertNull(handoff.offer.value)
    }

    @Test fun speechRejectsRowsFromAnotherSessionAndAcceptsLegacyWorkspaceRows() = runTest {
        val handoff = store().handoff!!
        val item = handoff.offer.value!!
        val unrelated = answer.copy(chatJid = SessionAddress.runtimeJid(other, "different"), content = "其他会话")
        page = { HappyClawApiClient.MessagesPage(listOf(unrelated), false) }
        assertNull(handoff.reply(item))
        page = { HappyClawApiClient.MessagesPage(listOf(answer.copy(chatJid = other), unrelated), false) }
        assertEquals("结论", handoff.reply(item))
    }

    @Test fun speechSearchesPastPromptsNeverSelectsTargetAndRecoversFromErrors() = runTest {
        val app = store()
        val handoff = app.handoff!!
        val item = handoff.offer.value!!
        val question = answer.copy(isFromMe = false, sender = "person", content = "不要朗读我")
        page = { before -> if (before == null) HappyClawApiClient.MessagesPage(listOf(question), true)
            else HappyClawApiClient.MessagesPage(listOf(answer), false) }
        assertEquals("结论", handoff.reply(item))
        assertEquals(home, app.state.value.data.selectedWorkspaceJid)
        assertEquals(2, requests.count { it.first == other })
        page = { HappyClawApiClient.MessagesPage(listOf(question), true) }
        assertNull(handoff.reply(item))
        page = { throw IOException("offline") }
        try { handoff.reply(item); fail() } catch (_: IOException) { }
        page = { throw CancellationException() }
        try { handoff.reply(item); fail() } catch (_: CancellationException) { }
        page = { HappyClawApiClient.MessagesPage(listOf(answer), false) }
        assertEquals("结论", handoff.reply(item))
    }

    @Test fun speechMatchesServerPreviewWhenNewerSequenceHasEarlierTimestamp() = runBlocking {
        val newer = clock.instant().minusSeconds(70)
        val older = clock.instant().minusSeconds(60)
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{
                "groups":{"web:w":{"name":"Workspace","folder":"w"}},
                "sessions_by_group":{"web:w":[{"id":"s","name":"Research","last_active_at":"$newer",
                  "latest_message":{"content":"newest","timestamp":"$newer","is_from_me":true}}]}
            }"""))
            server.enqueue(MockResponse().setBody("""{"messages":[
                {"id":"21","chat_jid":"web:w#agent:s","sender":"assistant","sender_name":"AI",
                 "content":"newest","timestamp":"$newer","is_from_me":true,"ingest_sequence":21},
                {"id":"20","chat_jid":"web:w#agent:s","sender":"assistant","sender_name":"AI",
                 "content":"previous","timestamp":"$older","is_from_me":true,"ingest_sequence":20}
            ],"hasMore":false}"""))
            ApiAppService(HappyClawApiClient(server.url("/").toString(), "test", enableResponseCache = false)).use { service ->
                val data = service.workspaces()
                val state = AppState(data = StateSnapshot(data.workspaces, data.sessionsByWorkspace!!))
                val handoff = CarHandoffStore(clock, { state }, { service }) { fail() }
                handoff.synced()
                val item = handoff.offer.value!!
                assertEquals("newest", item.summary)
                assertEquals(item.summary, handoff.reply(item))
                assertEquals("/api/groups?include_sessions=1", server.takeRequest().path)
                assertEquals("s", server.takeRequest().requestUrl!!.queryParameter("agentId"))
            }
        }
    }

    @Test fun speechChecksFifthPageButNeverFetchesSixthAndRetryStartsFresh() = runTest {
        val handoff = store().handoff!!
        val item = handoff.offer.value!!
        for (answerAt in listOf(6, 5)) {
            var count = 0
            page = { before ->
                if (++count == 1) assertNull(before)
                val row = if (count == answerAt) answer else answer.copy(
                    sourceKind = "user_command", ingestSequence = 100L - count,
                    timestamp = clock.instant().minusSeconds(count.toLong()).toString(),
                )
                HappyClawApiClient.MessagesPage(listOf(row), true)
            }
            assertEquals(if (answerAt == 5) "结论" else null, handoff.reply(item))
            assertEquals(5, count)
            assertEquals(item, handoff.offer.value)
        }
    }

    @Test fun lateSpeechCannotSurviveReentryPauseRemovalOrSignOut() = runTest {
        val app = store()
        val handoff = app.handoff!!
        val item = handoff.offer.value!!
        suspend fun delayed(action: suspend () -> Unit) {
            val gate = CompletableDeferred<Unit>()
            page = { gate.await(); HappyClawApiClient.MessagesPage(listOf(answer), false) }
            val read = async(start = CoroutineStart.UNDISPATCHED) { handoff.reply(item) }
            action()
            gate.complete(Unit)
            read.join()
            assertTrue(read.isCancelled)
        }
        delayed {
            page = { HappyClawApiClient.MessagesPage(listOf(answer), false) }
            assertEquals("结论", handoff.reply(item))
        }
        delayed { handoff.pause(100); app.resumeHandoff(200) }
        delayed { app.selectTab(AppTab.agents); app.selectTab(AppTab.chat) }
        delayed { app.selectSession(other, recent.id); app.selectSession(home, first.id) }
        delayed { app.selectSession(other, recent.id) }
        delayed { recent = recent.copy(status = "deleted"); app.refresh(AppTab.workspaces)?.join() }
        assertFalse(app.continueHandoff(item))
        app.signOut().join()
        assertNull(handoff.offer.value)
    }
}
