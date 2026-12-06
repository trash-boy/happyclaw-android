package io.happyclaw.kit

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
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
            endpoint("API") {
                HappyClawApiClient(env("HAPPYCLAW_E2E_URL")!!, client = transport, enableResponseCache = false)
            }.use { client ->
                assertTrue("authStatus", endpoint("authStatus") { client.authStatus() }.initialized)
                val login = endpoint("login") {
                    when (val outcome = client.login(env("HAPPYCLAW_E2E_USERNAME")!!, env("HAPPYCLAW_E2E_PASSWORD")!!)) {
                        is LoginOutcome.Authenticated -> outcome
                        is LoginOutcome.MfaRequired -> {
                            val code = env("HAPPYCLAW_E2E_2FA")
                            assertNotNull("login/2fa requires HAPPYCLAW_E2E_2FA", code)
                            endpoint("login/2fa") { client.verifyTwoFactor(outcome.challenge, code!!) }
                        }
                    }
                }
                // Accept either bearer or cookie credentials. Stock servers only send Set-Cookie.
                assertTrue("login", login.sessionToken.isNotEmpty())
                assertTrue("me", endpoint("me") { client.me() }.user.username.isNotEmpty())

                val bundle = endpoint("fetchWorkspacesWithSessions") { client.fetchWorkspacesWithSessions() }
                count("fetchWorkspacesWithSessions", bundle.workspaces.size)
                assertTrue("fetchWorkspacesWithSessions", bundle.workspaces.isNotEmpty())
                val workspaces = endpoint("fetchWorkspaces") { client.fetchWorkspaces() }
                count("fetchWorkspaces", workspaces.size)

                // Exercise the standalone sessions read even when the bundle includes sessions.
                var firstSession: Pair<WorkspaceGroup, SessionInfo>? = null
                for (workspace in bundle.workspaces) {
                    val sessions = endpoint("fetchSessions") { client.fetchSessions(workspace.jid) }
                    count("fetchSessions", sessions.size)
                    if (sessions.isNotEmpty()) {
                        firstSession = workspace to sessions.first()
                        break
                    }
                }
                assertNotNull("fetchSessions count=0", firstSession)
                val (workspace, session) = firstSession!!
                val runtimeJid = SessionAddress.runtimeJid(workspace.jid, session.id)
                val page = endpoint("fetchMessagesPage") {
                    client.fetchMessagesPage(workspace.jid, session.id, limit = 10)
                }
                count("fetchMessagesPage", page.messages.size)
                assertChronological(page.messages)
                if (page.hasMore && page.messages.isNotEmpty()) {
                    val cursor = page.messages.first().timestamp
                    val older = endpoint("fetchMessagesPage/before") {
                        client.fetchMessagesPage(workspace.jid, session.id, limit = 3, before = cursor)
                    }
                    count("fetchMessagesPage/before", older.messages.size)
                    assertChronological(older.messages)
                    assertTrue("fetchMessagesPage/before", older.messages.all { it.timestamp <= cursor })
                }
                val messages = endpoint("fetchMessages") { client.fetchMessages(workspace.jid, session.id, limit = 20) }
                count("fetchMessages", messages.size)
                assertChronological(messages)
                messages.lastOrNull { it.isFromMe && it.turnId != null }?.turnId?.let { turnId ->
                    val trace = endpoint("fetchTurnTrace") { client.fetchTurnTrace(runtimeJid, turnId) }
                    assertTrue("fetchTurnTrace", trace.turnId == turnId)
                }
                count("fetchFollowUps", endpoint("fetchFollowUps") { client.fetchFollowUps(runtimeJid) }.size)
                // Swift permits context usage to be unavailable for an idle/uninitialized session.
                endpoint("fetchContextUsage") {
                    try {
                        client.fetchContextUsage(workspace.jid, session.id)
                    } catch (_: HappyClawApiError.ServerError) {
                        null
                    }
                }
                count("fetchFiles", endpoint("fetchFiles") { client.fetchFiles(workspace.jid, session.id) }.size)
                val options = endpoint("fetchModelOptions") { client.fetchModelOptions(workspace.jid) }
                count("fetchModelOptions", options.size)
                assertTrue("fetchModelOptions", options.isNotEmpty())
                endpoint("fetchModelSelection") { client.fetchModelSelection(workspace.jid, session.id) }
                count("fetchMemoryItems", endpoint("fetchMemoryItems") { client.fetchMemoryItems(workspace.jid) }.size)
                count("fetchMemoryItems/search", endpoint("fetchMemoryItems/search") {
                    client.fetchMemoryItems(workspace.jid, query = "e2e_mem")
                }.size)

                val profiles = endpoint("fetchAgentProfiles") { client.fetchAgentProfiles() }
                count("fetchAgentProfiles", profiles.size)
                assertTrue("fetchAgentProfiles", profiles.isNotEmpty())
                assertTrue("fetchAgentProfiles", profiles.any { it.isBuiltIn })
                val automations = endpoint("fetchAutomations") { client.fetchAutomations() }
                count("fetchAutomations", automations.size)
                automations.firstOrNull()?.let { automation ->
                    val runs = endpoint("fetchAutomationRuns") { client.fetchAutomationRuns(automation.id) }
                    count("fetchAutomationRuns", runs.size)
                    assertTrue("fetchAutomationRuns", runs.firstOrNull()?.let { it.startedAt != null } ?: true)
                }
                count("fetchWorkItems", endpoint("fetchWorkItems") { client.fetchWorkItems() }.size)
                count("fetchSkills", endpoint("fetchSkills") { client.fetchSkills() }.size)
                val mcps = endpoint("fetchMcpServers") { client.fetchMcpServers() }
                count("fetchMcpServers", mcps.size)
                assertTrue("fetchMcpServers", mcps.firstOrNull()?.let { it.transport != null } ?: true)
                count("fetchPlugins", endpoint("fetchPlugins") { client.fetchPlugins() }.size)
                count("fetchChannelAccounts", endpoint("fetchChannelAccounts") { client.fetchChannelAccounts() }.size)
                val usage = endpoint("fetchUsageSummary") { client.fetchUsageSummary() }
                count("fetchUsageSummary", usage.totalTokens)
                count("fetchUsageSummary/byModel", usage.byModel.size)
                val monitor = endpoint("fetchMonitorStatus") { client.fetchMonitorStatus() }
                assertTrue("fetchMonitorStatus", monitor.healthy)
                assertTrue("fetchMonitorStatus", monitor.uptimeDisplay.isNotEmpty())

                endpoint("ws") {
                    HappyClawWebSocketClient(env("HAPPYCLAW_E2E_URL")!!, login.sessionToken, client = transport).use { socket ->
                        var connected = false
                        var snapshots = 0
                        try {
                            // One total wall-clock deadline. Older servers may omit the snapshot.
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
                            assertTrue("ws/Connected count=0", connected)
                        } finally {
                            socket.disconnect()
                        }
                    }
                }
            }
        } finally {
            transport.dispatcher.cancelAll()
            transport.connectionPool.evictAll()
            transport.dispatcher.executorService.shutdown()
        }
    }

    private fun assertChronological(messages: List<ChatMessage>) {
        assertTrue("fetchMessagesPage", messages.zipWithNext().all { (a, b) -> a.timestamp <= b.timestamp })
    }

    private fun count(endpoint: String, count: Int) = println("[E2E] $endpoint count=$count")

    private suspend fun <T> endpoint(name: String, action: suspend () -> T): T {
        println("[E2E] $name")
        return try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Server/decoder/transport exceptions can contain response bodies or credential URLs.
            // Do not attach their message or cause to JUnit/Gradle reports.
            val status = when (e) {
                is HappyClawApiError.ServerError -> " HTTP ${e.status}"
                is HappyClawApiError.Unauthorized -> " HTTP 401"
                else -> ""
            }
            throw AssertionError("$name$status")
        }
    }
}
