package io.happyclaw.kit

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Read-only counterpart of Apple's LiveE2ETests; login is the only write request. */
class LiveE2ETest {
    companion object {
        private fun env(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }

    }

    @Before
    fun requireLiveCredentials() {
        // Apply to every test in this class. A BeforeClass assumption makes Gradle's
        // --tests filter report "No tests found" instead of recording a skipped test.
        assumeTrue(
            "Live E2E requires HAPPYCLAW_E2E_URL, HAPPYCLAW_E2E_USERNAME and HAPPYCLAW_E2E_PASSWORD",
            listOf("HAPPYCLAW_E2E_URL", "HAPPYCLAW_E2E_USERNAME", "HAPPYCLAW_E2E_PASSWORD")
                .all { env(it) != null },
        )
    }

    @Test
    fun liveServerReadEndpointsAndWebSocket() = runBlocking {
        // Do not use runTest's virtual clock for real HTTP/WS deadlines.
        val transport = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                // Never log URLs, headers, bodies, credentials or server error descriptions.
                chain.proceed(chain.request()).also { println("[E2E] HTTP ${it.code}") }
            }
            .build()
        try {
            val checks = LiveEndpointChecks()
            checks.endpoint("API") {
                HappyClawApiClient(env("HAPPYCLAW_E2E_URL")!!, client = transport, enableResponseCache = false)
            }?.use { client ->
                checks.endpoint("authStatus") { assertTrue(client.authStatus().initialized) }
                val login = checks.endpoint("login") {
                    val outcome = client.login(env("HAPPYCLAW_E2E_USERNAME")!!, env("HAPPYCLAW_E2E_PASSWORD")!!)
                    val authenticated = when (outcome) {
                        is LoginOutcome.Authenticated -> outcome
                        is LoginOutcome.MfaRequired -> {
                            val code = env("HAPPYCLAW_E2E_2FA")
                            assertNotNull("login/2fa requires HAPPYCLAW_E2E_2FA", code)
                            client.verifyTwoFactor(outcome.challenge, code!!)
                        }
                    }
                    // Accept bearer or cookie credentials. Stock servers only send Set-Cookie.
                    assertTrue(authenticated.sessionToken.isNotEmpty())
                    authenticated
                }
                checks.endpoint("me") { assertTrue(client.me().user.username.isNotEmpty()) }
                val bundle = checks.endpoint("fetchWorkspacesWithSessions") {
                    client.fetchWorkspacesWithSessions().also {
                        count("fetchWorkspacesWithSessions", it.workspaces.size)
                        assertTrue(it.workspaces.isNotEmpty())
                    }
                }
                val workspaces = checks.endpoint("fetchWorkspaces") {
                    client.fetchWorkspaces().also { count("fetchWorkspaces", it.size) }
                } ?: bundle?.workspaces.orEmpty()
                // Exercise standalone reads even when bundled sessions are present. A failed
                // workspace must not prevent checking other workspaces or platform endpoints.
                val candidates = mutableListOf<Pair<WorkspaceGroup, SessionInfo>>()
                for (workspace in workspaces) {
                    val sessions = checks.endpoint("fetchSessions") {
                        client.fetchSessions(workspace.jid).also { count("fetchSessions", it.size) }
                    }
                    checks.endpoint("fetchSessions/metadata") {
                        assertTrue(sessions.orEmpty().all { it.kind == null || it.kind == "conversation" })
                        count("fetchSessions/nativeTitles", sessions.orEmpty().count { !it.canRename })
                        count("fetchSessions/automationOrigins", sessions.orEmpty().count { it.automationId != null })
                    }
                    (sessions ?: bundle?.sessionsByWorkspace?.get(workspace.jid).orEmpty())
                        .forEach { candidates += workspace to it }
                }
                checks.endpoint("fetchSessions/nonempty") { assertTrue(candidates.isNotEmpty()) }
                val populated = firstPopulatedSession(candidates, checks) { (workspace, session) ->
                    client.fetchMessagesPage(workspace.jid, session.id, limit = 10).also {
                        count("fetchMessagesPage", it.messages.size)
                        assertChronological(it.messages)
                    }
                }
                if (populated == null) println("[E2E] fetchMessagesPage/before skipped (no messages in first 5 sessions)")
                // Other session endpoints still run when all five sampled sessions are empty.
                val selected = populated?.first ?: candidates.firstOrNull()
                selected?.let { (workspace, session) ->
                    val runtimeJid = SessionAddress.runtimeJid(workspace.jid, session.id)
                    val page = populated?.second
                    if (page != null) {
                        // Exercise the cursor even if this session fits in the first page.
                        val cursor = page.messages.first().timestamp
                        checks.endpoint("fetchMessagesPage/before") {
                            val older = client.fetchMessagesPage(workspace.jid, session.id, limit = 3, before = cursor)
                            count("fetchMessagesPage/before", older.messages.size)
                            assertChronological(older.messages)
                            assertTrue(older.messages.all { it.timestamp <= cursor })
                        }
                        page.messages.mapNotNull { it.ingestSequence }.minOrNull()?.let { sequence ->
                            checks.endpoint("fetchMessagesPage/beforeSequence") {
                                val older = client.fetchMessagesPage(workspace.jid, session.id, limit = 3, beforeSequence = sequence)
                                assertTrue(older.messages.all { it.ingestSequence != null && it.ingestSequence < sequence })
                                assertTrue(older.messages.none { m -> page.messages.any { it.id == m.id } })
                                count("fetchMessagesPage/beforeSequence", older.messages.size)
                            }
                        }
                    }
                    val messages = checks.endpoint("fetchMessages") {
                        client.fetchMessages(workspace.jid, session.id, limit = 20).also {
                            count("fetchMessages", it.size)
                            assertChronological(it)
                        }
                    }
                    (messages ?: page?.messages.orEmpty()).lastOrNull { it.isFromMe && it.turnId != null }?.turnId?.let { turnId ->
                        checks.endpoint("fetchTurnTrace", optional = true) { assertEquals(turnId, client.fetchTurnTrace(runtimeJid, turnId).turnId) }
                    }
                    (messages ?: page?.messages.orEmpty()).firstOrNull { m -> m.attachments.orEmpty().any { it.hasOriginal == true } }?.let { message ->
                        checks.endpoint("fetchOriginalAttachment") {
                            val index = message.attachments!!.indexOfFirst { it.hasOriginal == true }
                            assertTrue(client.fetchOriginalAttachment(runtimeJid, message.id, index).isNotEmpty())
                        }
                    }
                    checks.endpoint("fetchFollowUps", optional = true) { count("fetchFollowUps", client.fetchFollowUps(runtimeJid).size) }
                    checks.endpoint("fetchContextUsage", optional = true) { client.fetchContextUsage(workspace.jid, session.id) }
                    checks.endpoint("fetchFiles") { count("fetchFiles", client.fetchFiles(workspace.jid, session.id).size) }
                    checks.endpoint("fetchModelOptions", optional = true) {
                        val options = client.fetchModelOptions(workspace.jid)
                        count("fetchModelOptions", options.size)
                        assertTrue(options.isNotEmpty())
                    }
                    checks.endpoint("fetchModelSelection", optional = true) {
                        assertTrue(client.fetchModelSelection(workspace.jid, session.id).options.isNotEmpty())
                    }
                    // A missing workspace-only catalog must still offer the session's choices.
                    checks.endpoint("fetchModelOptions/sessionFallback", optional = true) {
                        assertTrue(client.fetchModelOptions(workspace.jid, session.id).isNotEmpty())
                    }
                    checks.endpoint("fetchSessionHydration") {
                        val hydrated = client.fetchSessionHydration(workspace.jid, session.id, limit = 10)
                        assertChronological(hydrated.messages)
                        assertNotNull(hydrated.modelSelection)
                        count("fetchSessionHydration", hydrated.messages.size)
                    }
                    val memories = checks.endpoint("fetchMemoryItems", optional = true) {
                        client.fetchMemoryItems(workspace.jid).also { count("fetchMemoryItems", it.size) }
                    }
                    memories?.firstOrNull()?.let { item ->
                        checks.endpoint("fetchMemoryItem", optional = true) {
                            assertEquals(item.id, client.fetchMemoryItem(workspace.jid, item.id).id)
                        }
                        checks.endpoint("fetchMemoryVersions", optional = true) {
                            val versions = client.fetchMemoryVersions(workspace.jid, item.id)
                            count("fetchMemoryVersions", versions.versions.size)
                            versions.nextCursor?.let { cursor -> client.fetchMemoryVersions(workspace.jid, item.id, cursor) }
                        }
                    }
                    checks.endpoint("fetchMemoryItems/search", optional = true) { count("fetchMemoryItems/search", client.fetchMemoryItems(workspace.jid, query = "e2e_mem").size) }
                }
                checks.endpoint("fetchAgentProfiles", optional = true) {
                    val profiles = client.fetchAgentProfiles()
                    count("fetchAgentProfiles", profiles.size)
                    assertTrue(profiles.isNotEmpty())
                    assertTrue(profiles.any { it.isBuiltIn })
                }
                val automations = checks.endpoint("fetchAutomations", optional = true) {
                    client.fetchAutomations().also { count("fetchAutomations", it.size) }
                }
                automations?.firstOrNull()?.let { automation ->
                    checks.endpoint("fetchAutomationRuns", optional = true) {
                        val runs = client.fetchAutomationRuns(automation.id)
                        count("fetchAutomationRuns", runs.size)
                        assertTrue(runs.firstOrNull()?.let { it.startedAt != null } ?: true)
                    }
                }
                val items = checks.endpoint("fetchWorkItems", optional = true) { client.fetchWorkItems().also { count("fetchWorkItems", it.size) } }
                items?.firstOrNull()?.let { item ->
                    checks.endpoint("fetchWorkItem", optional = true) { assertEquals(item.id, client.fetchWorkItem(item.id).id) }
                }
                checks.endpoint("fetchSkills", optional = true) { count("fetchSkills", client.fetchSkills().size) }
                checks.endpoint("fetchMcpServers", optional = true) {
                    val mcps = client.fetchMcpServers()
                    count("fetchMcpServers", mcps.size)
                    assertEquals(mcps.size, mcps.map { it.id }.distinct().size)
                    assertTrue(mcps.firstOrNull()?.let { it.transport != null } ?: true)
                }
                checks.endpoint("fetchPlugins", optional = true) { count("fetchPlugins", client.fetchPlugins().size) }
                checks.endpoint("fetchChannelAccounts", optional = true) { count("fetchChannelAccounts", client.fetchChannelAccounts().size) }
                checks.endpoint("fetchBillingBalance", optional = true) { assertTrue(client.fetchBillingBalance().balanceDisplay.isNotEmpty()) }
                checks.endpoint("fetchUsageSummary", optional = true) {
                    val usage = client.fetchUsageSummary()
                    count("fetchUsageSummary", usage.totalTokens)
                    count("fetchUsageSummary/byModel", usage.byModel.size)
                }
                checks.endpoint("fetchMonitorStatus", optional = true) {
                    val monitor = client.fetchMonitorStatus()
                    assertTrue(monitor.healthy)
                    assertTrue(monitor.uptimeDisplay.isNotEmpty())
                }
                if (login != null) checks.endpoint("ws") {
                    HappyClawWebSocketClient(env("HAPPYCLAW_E2E_URL")!!, login.sessionToken, client = transport).use { socket ->
                        var connected = false
                        var snapshots = 0
                        try {
                            withTimeoutOrNull(15_000) {
                                socket.events().first { event ->
                                    when (event) {
                                        HappyClawSocketEvent.Connected -> connected = true
                                        is HappyClawSocketEvent.ActiveRunSnapshot -> snapshots++
                                        is HappyClawSocketEvent.Disconnected -> fail("ws Disconnected")
                                        else -> Unit
                                    }
                                    connected && snapshots > 0
                                }
                            }
                            count("ws/Connected", if (connected) 1 else 0)
                            count("ws/active_run_snapshot", snapshots)
                            assertTrue(connected)
                        } finally {
                            socket.disconnect()
                        }
                    }
                }
            }
            checks.assertNoFailures()
        } finally {
            transport.dispatcher.cancelAll()
            transport.connectionPool.evictAll()
            transport.dispatcher.executorService.shutdown()
        }
    }

    private fun assertChronological(messages: List<ChatMessage>) {
        assertTrue("fetchMessagesPage", messages.zipWithNext().all { (a, b) ->
            if (a.ingestSequence != null && b.ingestSequence != null) a.ingestSequence <= b.ingestSequence
            else a.timestamp <= b.timestamp
        })
    }

    private fun count(endpoint: String, count: Int) = println("[E2E] $endpoint count=$count")

}
