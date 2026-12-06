package io.happyclaw.kit

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** Contracts from c30fa04a, plus current main's optional model-options route. */
class DeployedServerContractTest {
    private fun run(block: suspend (HappyClawApiClient, MockWebServer) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/happyclaw").toString(), "cookie:happyclaw_session=test", enableResponseCache = false).use {
                block(it, server)
            }
        }
    }
    private fun MockWebServer.reply(body: String) = enqueue(MockResponse().setBody(body))
    private fun MockWebServer.missing() = enqueue(MockResponse().setResponseCode(404).setBody("404 Not Found"))

    @Test fun formalSessionListExcludesSpawnAndPreservesNativeTitleAndAutomationMetadata() = run { api, server ->
        server.reply("""{"sessions":[{"id":"s","name":"Native","kind":"conversation","source_kind":"native_thread","title_source":"native_root","thread_id":"thread","root_message_id":"root","automation_id":"a","automation_name":"Daily"},{"id":"task","name":"Spawn","kind":"spawn"}]}""")
        val session = api.fetchSessions("web:w").single()
        assertFalse(session.canRename)
        assertEquals("thread", session.threadId)
        assertEquals("root", session.rootMessageId)
        assertEquals("Daily", session.automationName)
        assertEquals(session, HappyClawJson.decodeFromString<SessionInfo>(HappyClawJson.encodeToString(session)))
        assertEquals("/happyclaw/api/groups/web%3Aw/sessions", server.takeRequest().path)
        assertTrue(session.copy(sourceKind = "manual", titleSource = "auto").canRename)
        assertFalse(session.copy(sourceKind = "feishu_thread", titleSource = null).canRename)
    }

    @Test fun olderServerFallsBackToAgentsOnceAndFiltersSpawn() = run { api, server ->
        server.missing()
        repeat(2) { server.reply("""{"agents":[{"id":"s","name":"Chat","kind":"conversation"},{"id":"task","name":"Task","kind":"spawn"}]}""") }
        repeat(2) { assertEquals("s", api.fetchSessions("web:w").single().id) }
        assertTrue(api.isUnsupported(ServerCapability.sessions))
        assertEquals(3, server.requestCount)
    }

    @Test fun missingModelOptionsUsesSessionChoicesAndCachesOnlyMissingRoute() = run { api, server ->
        server.missing()
        repeat(2) { server.reply("""{"options":[{"id":"relay","name":"Relay","kind":"third_party","model":"model","models":[{"id":"model","label":"Model","efforts":["low","high"]}]}]}""") }
        repeat(2) { assertEquals("model", api.fetchModelOptions("web:w", "s").single().model) }
        assertTrue(api.isUnsupported(ServerCapability.modelOptions))
        assertFalse(api.isUnsupported(ServerCapability.modelSelection))
        assertEquals(3, server.requestCount)
        assertEquals("/happyclaw/api/groups/web%3Aw/model-options", server.takeRequest().path)
        repeat(2) { assertEquals("s", server.takeRequest().requestUrl!!.queryParameter("agentId")) }
    }

    @Test fun newerModelOptionsDoesNotNeedAnExistingSession() = run { api, server ->
        server.reply("""{"options":[{"id":"relay","kind":"third_party","model":"model","models":[{"id":"model"}]}]}""")
        assertEquals("model", api.fetchModelOptions("web:w").single().model)
        assertFalse(api.isUnsupported(ServerCapability.modelOptions))
        assertEquals(1, server.requestCount)
    }

    @Test fun resource404DoesNotPoisonCapabilitiesAndCannotFallBackAcrossAcl() = run { api, server ->
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"Group not found"}"""))
        try { api.fetchSessions("hidden"); fail() } catch (e: HappyClawApiError.ServerError) { assertEquals(404, e.status) }
        assertFalse(api.isUnsupported(ServerCapability.sessions))
        server.reply("""{"sessions":[]}""")
        assertTrue(api.fetchSessions("visible").isEmpty())
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"Item not found"}"""))
        try { api.fetchWorkItem("deleted"); fail() } catch (e: HappyClawApiError.ServerError) { assertEquals(404, e.status) }
        assertFalse(api.isUnsupported(ServerCapability.workItemDetails))
        assertEquals(3, server.requestCount)
    }

    @Test fun uploadsDecodeActualStringNamesAndKeepMultipartTargetPath() = run { api, server ->
        server.reply("""{"success":true,"files":["报告.txt"]}""")
        val uploaded = api.uploadWorkspaceFile("web:w", "报告.txt", byteArrayOf(1, 2), subpath = "docs", sessionId = "s").single()
        assertEquals(UploadedFileResult("报告.txt", "docs/报告.txt", 2), uploaded)
        val request = server.takeRequest()
        assertEquals("cookie:happyclaw_session=test".removePrefix("cookie:"), request.getHeader("Cookie"))
        assertNull(request.getHeader("Authorization"))
        assertEquals("s", request.requestUrl!!.queryParameter("agentId"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("name=\"path\""))
        assertTrue(body.contains("\r\n\r\ndocs\r\n"))
    }

    @Test fun pluginsFlattenMarketplaceCatalogAndKeepFullIds() = run { api, server ->
        server.reply("""{"marketplaces":[{"name":"official","plugins":[{"fullId":"tool@official","name":"tool","enabled":false,"description":"Tool"}]},{"name":"local","plugins":[{"fullId":"tool@local","name":"tool","enabled":true}]}]}""")
        val plugins = api.fetchPlugins()
        assertEquals(listOf("tool@official", "tool@local"), plugins.map { it.id })
        assertEquals(listOf("official", "local"), plugins.map { it.marketplace })
        assertFalse(plugins.first().enabled)
    }

    @Test fun mcpSourcesRemainDistinctAndSystemToggleTargetsSystem() = run { api, server ->
        server.reply("""{"servers":[{"id":"same","source":"system","sourceKey":"system:same","readonly":true,"type":"http","enabled":true},{"id":"same","source":"user","sourceKey":"user:same","readonly":false,"command":"npx","enabled":true}]}""")
        val servers = api.fetchMcpServers()
        assertEquals(listOf("system:same", "user:same"), servers.map { it.id })
        assertTrue(servers.first().readOnly)
        assertFalse(servers.last().readOnly)
        server.takeRequest()
        server.reply("{}")
        api.toggleMcpServer("system:same", false)
        assertEquals("/happyclaw/api/mcp-servers/same?source=system", server.takeRequest().path)
    }

    @Test fun messageSequenceCursorKeepsEqualTimestampRowsAndClockSkewOrder() = run { api, server ->
        fun row(id: String, seq: Long, time: String = "same") = """{"id":"$id","chat_jid":"web:w#agent:s","sender":"u","sender_name":"User","timestamp":"$time","ingest_sequence":$seq}"""
        server.reply("""{"messages":[${row("newer", 9007199254740991L, "earlier")},${row("older", 20, "later")}],"hasMore":true}""")
        val page = api.fetchMessagesPage("web:w", "s")
        assertEquals(listOf("older", "newer"), page.messages.map { it.id })
        server.takeRequest()
        server.reply("""{"messages":[${row("oldest", 19, "later")}],"hasMore":false}""")
        val older = api.fetchMessagesPage("web:w", "s", before = "later", beforeSequence = page.messages.first().ingestSequence)
        assertEquals(19L, older.messages.single().ingestSequence)
        val request = server.takeRequest()
        assertEquals("20", request.requestUrl!!.queryParameter("beforeSequence"))
        assertEquals("later", request.requestUrl!!.queryParameter("before"))
    }

    @Test fun hydrationFallsBackToSeparateReadsWithoutRepeatingMissingProbe() = run { api, server ->
        server.missing()
        repeat(2) {
            server.reply("""{"messages":[],"hasMore":false}""")
            server.reply("""{"options":[]}""")
            server.reply("""{"items":[]}""")
            server.reply("""{"usedTokens":12}""")
        }
        repeat(2) { assertEquals(12, api.fetchSessionHydration("web:w", "s").contextUsage!!.usedTokens) }
        assertTrue(api.isUnsupported(ServerCapability.sessionHydration))
        assertEquals(9, server.requestCount)
    }

    @Test fun memoryListFollowsOpaqueCursorAndDeduplicatesRows() = run { api, server ->
        fun item(id: String) = """{"id":"$id","kind":"fact","title":"Title","content":"Text"}"""
        server.reply("""{"items":[${item("one")}],"nextCursor":"opaque+/="}""")
        server.reply("""{"items":[${item("one")},${item("two")}],"nextCursor":null}""")
        assertEquals(listOf("one", "two"), api.fetchMemoryItems("web:w").map { it.id })
        server.takeRequest()
        assertEquals("opaque+/=", server.takeRequest().requestUrl!!.queryParameter("cursor"))
    }

    @Test fun socketContextAndSessionEventsUseSessionScope() {
        val context = HappyClawWebSocketClient.parseFrame("""{"type":"context_usage","chatJid":"web:w","agentId":"s","usedTokens":500,"contextWindow":1000,"percentage":50}""") as HappyClawSocketEvent.ContextUpdated
        assertEquals("web:w#agent:s", context.chatJid)
        assertEquals(500, context.usage.usedTokens)
        val session = HappyClawWebSocketClient.parseFrame("""{"type":"agent_status","chatJid":"web:w","agentId":"s","name":"Auto title","status":"idle","kind":"conversation","resultSummary":"__removed__"}""") as HappyClawSocketEvent.SessionUpdated
        assertEquals("web:w", session.workspaceJid)
        assertEquals("s", session.sessionId)
        assertTrue(session.removed)
    }
}
