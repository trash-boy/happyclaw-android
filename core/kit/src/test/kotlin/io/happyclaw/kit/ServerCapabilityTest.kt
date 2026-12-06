package io.happyclaw.kit

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ServerCapabilityTest {
    private fun MockWebServer.missing() = enqueue(MockResponse().setResponseCode(404).setHeader("Content-Type", "text/plain").setBody("404 Not Found"))

    private suspend fun unsupported(capability: ServerCapability, action: suspend () -> Any?) {
        try {
            action()
            fail("Expected unsupported $capability")
        } catch (e: HappyClawApiError.UnsupportedEndpoint) {
            assertEquals(capability, e.capability)
        }
    }

    @Test fun plainText404OnEveryOptionalReadIsCachedWithoutDecoding() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/happyclaw").toString(), "token").use { api ->
                val reads: List<Pair<ServerCapability, suspend () -> Any?>> = listOf(
                    ServerCapability.modelOptions to { api.fetchModelOptions("web:w") },
                    ServerCapability.modelSelection to { api.fetchModelSelection("web:w", "s") },
                    ServerCapability.contextUsage to { api.fetchContextUsage("web:w", "s") },
                    ServerCapability.turnTraces to { api.fetchTurnTrace("web:w#agent:s", "t") },
                    ServerCapability.followUps to { api.fetchFollowUps("web:w#agent:s") },
                    ServerCapability.agentProfiles to { api.fetchAgentProfiles() },
                    ServerCapability.automations to { api.fetchAutomations() },
                    ServerCapability.automationRuns to { api.fetchAutomationRuns("a") },
                    ServerCapability.workItems to { api.fetchWorkItems() },
                    ServerCapability.memory to { api.fetchMemoryItems("web:w") },
                    ServerCapability.skills to { api.fetchSkills() },
                    ServerCapability.mcpServers to { api.fetchMcpServers() },
                    ServerCapability.plugins to { api.fetchPlugins() },
                    ServerCapability.channelAccounts to { api.fetchChannelAccounts() },
                    ServerCapability.usage to { api.fetchUsageSummary() },
                    ServerCapability.monitor to { api.fetchMonitorStatus() },
                    ServerCapability.billing to { api.fetchBillingBalance() },
                    ServerCapability.workItemDetails to { api.fetchWorkItem("w") },
                    ServerCapability.workItemActions to { api.actOnWorkItem("w", true) },
                    ServerCapability.memoryDetails to { api.fetchMemoryItem("web:w", "m") },
                    ServerCapability.memoryVersions to { api.fetchMemoryVersions("web:w", "m") },
                    ServerCapability.pluginToggle to { api.togglePlugin("p@m", false) },
                    ServerCapability.skillToggle to { api.toggleSkill("s", false) },
                    ServerCapability.mcpToggle to { api.toggleMcpServer("m", false) },
                    ServerCapability.memoryActions to { api.forgetMemoryItem("web:w", "m", 1) },
                    ServerCapability.automationRunActions to { api.cancelAutomationRun("a", "r") },
                )
                reads.forEachIndexed { index, (capability, read) ->
                    server.missing()
                    unsupported(capability, read)
                    assertTrue(api.isUnsupported(capability))
                    api.clearResponseCache() // Refreshes must not reprobe unsupported routes.
                    unsupported(capability, read)
                    assertEquals(index + 1, server.requestCount)
                }
                assertTrue(server.takeRequest().path!!.startsWith("/happyclaw/api/"))
                // A different session/workspace uses the same server route capability.
                unsupported(ServerCapability.modelSelection) { api.fetchModelSelection("web:other", "other") }
                unsupported(ServerCapability.modelSelection) { api.updateModelSelection("web:w", "s", null, null) }
                assertEquals(reads.size, server.requestCount)
            }
        }
    }

    @Test fun only404IsUnsupportedAndChangingCredentialsResetsCapabilities() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/").toString(), "token").use { api ->
                for (status in listOf(400, 403, 500)) {
                    server.enqueue(MockResponse().setResponseCode(status).setBody("Not Found"))
                    try { api.fetchModelSelection("w", "s"); fail() }
                    catch (e: HappyClawApiError.ServerError) { assertEquals(status, e.status) }
                    assertFalse(api.isUnsupported(ServerCapability.modelSelection))
                }
                server.enqueue(MockResponse().setResponseCode(401))
                try { api.fetchModelSelection("w", "s"); fail() }
                catch (_: HappyClawApiError.Unauthorized) { }
                assertFalse(api.isUnsupported(ServerCapability.modelSelection))
                server.missing()
                unsupported(ServerCapability.modelSelection) { api.fetchModelSelection("w", "s") }
                api.setSessionToken("different-account")
                assertFalse(api.isUnsupported(ServerCapability.modelSelection))
                server.enqueue(MockResponse().setBody("{}"))
                api.fetchModelSelection("w", "s")
                assertEquals(6, server.requestCount)
                repeat(6) {
                    val request = server.takeRequest()
                    assertEquals("s", request.requestUrl!!.queryParameter("agentId"))
                }
            }
        }
    }

    @Test fun core404StillFailsAndMissingSessionsBundleRetainsFallbackSignal() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/").toString(), "token").use { api ->
                server.enqueue(MockResponse().setBody("""{"groups":{"web:w":{"name":"Main","folder":"main"}}}"""))
                val bundle = api.fetchWorkspacesWithSessions()
                assertNull(bundle.sessionsByWorkspace)
                assertEquals("/api/groups?include_sessions=1", server.takeRequest().path)
                server.missing()
                server.enqueue(MockResponse().setBody("""{"agents":[{"id":"s","name":"Session"}]}"""))
                assertEquals("s", api.fetchSessions(bundle.workspaces.single().jid).single().id)
                assertEquals("/api/groups/web%3Aw/sessions", server.takeRequest().path)
                assertEquals("/api/groups/web%3Aw/agents", server.takeRequest().path)
                server.missing()
                try { api.fetchSessions("missing"); fail() }
                catch (e: HappyClawApiError.ServerError) { assertEquals(404, e.status) }
                server.missing()
                try { api.fetchFiles("w", "s"); fail() }
                catch (e: HappyClawApiError.ServerError) { assertEquals(404, e.status) }
            }
        }
    }
}
