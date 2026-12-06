package io.happyclaw.kit

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class PlatformApiTest {
    private fun run(block: suspend (HappyClawApiClient, MockWebServer) -> Unit) = runBlocking {
        MockWebServer().use { s ->
            s.start()
            HappyClawApiClient(s.url("/").toString(), "token", enableResponseCache = false).use { c
                ->
                block(c, s)
            }
        }
    }

    private fun MockWebServer.reply(body: String = "{}") {
        enqueue(MockResponse().setBody(body))
    }

    private fun MockWebServer.path() = takeRequest(2, TimeUnit.SECONDS)!!.path

    @Test
    fun agentProfilesAndAutomationEnvelopes() = run { c, s ->
        s.reply("""{"items":[{"id":"a","name":"Agent","is_default":true}]}""")
        assertTrue(c.fetchAgentProfiles().single().isBuiltIn)
        assertEquals("/api/agent-profiles", s.path())
        s.reply("""{"items":[{"id":"auto","name":"Auto"}]}""")
        assertTrue(c.fetchAutomations().single().isActive)
        assertEquals("/api/automations", s.path())
        s.reply("""{"runs":[{"id":"r","status":"success","error":"summary"}]}""")
        assertEquals("summary", c.fetchAutomationRuns("auto/id").single().summary)
        assertEquals("/api/automations/auto%2Fid/runs", s.path())
    }

    @Test
    fun automationActionsArePosts() = run { c, s ->
        for (action in listOf("pause", "resume", "run")) {
            s.reply()
            when (action) {
                "pause" -> c.pauseAutomation("id")
                "resume" -> c.resumeAutomation("id")
                else -> c.runAutomationNow("id")
            }
            val req = s.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", req.method)
            assertEquals("/api/automations/id/$action", req.path)
        }
    }

    @Test
    fun workItemsAliasesAndNeedsFilter() = run { c, s ->
        s.reply("""{"workItems":[{"id":"w","subject":"Subject"}]}""")
        val item = c.fetchWorkItems().single()
        assertEquals("Subject", item.title)
        assertEquals("open", item.status)
        assertEquals("/api/work-items?needs=me", s.path())
    }

    @Test
    fun memoryListSearchAndMutations() = run { c, s ->
        val item =
            """{"id":"m","kind":"decision","title":"Title","content":"Content","revision":2}"""
        s.reply("""{"items":[$item]}""")
        assertEquals(2, c.fetchMemoryItems("web:w").single().revision)
        assertEquals("/api/memory/workspaces/web%3Aw/items", s.path())
        s.reply("""{"hits":[{"item":$item}]}""")
        assertEquals("m", c.fetchMemoryItems("web:w", "query").single().id)
        assertEquals("/api/memory/workspaces/web%3Aw/items/search?q=query", s.path())
        s.reply("""{"item":$item}""")
        c.createMemoryItem("web:w", MemoryKind.decision, "Title", "Content")
        val created = s.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", created.method)
        assertTrue(created.body.readUtf8().contains("decision"))
        s.reply("""{"item":$item}""")
        c.updateMemoryItem("web:w", "m", 2, content = "Changed")
        val update = s.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("PATCH", update.method)
        val b = HappyClawJson.parseToJsonElement(update.body.readUtf8()).jsonObject
        assertEquals(2, b.int("expectedRevision"))
        assertNull(b["title"])
        s.reply()
        c.forgetMemoryItem("web:w", "m", 2, "Done")
        val delete = s.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("DELETE", delete.method)
        assertEquals(
            "Done",
            HappyClawJson.parseToJsonElement(delete.body.readUtf8()).jsonObject.str("reason"),
        )
    }

    @Test
    fun skillsMcpPluginsAndChannelsDecodeRealShapes() = run { c, s ->
        s.reply("""{"skills":[{"id":"s"}]}""")
        val skill = c.fetchSkills().single()
        assertEquals("s", skill.name)
        assertTrue(skill.enabled)
        assertEquals("/api/skills", s.path())
        s.reply()
        c.toggleSkill("s", false)
        assertEquals("PATCH", s.takeRequest(2, TimeUnit.SECONDS)!!.method)
        s.reply(
            """{"items":[{"id":"a","type":"stdio","runtimeAvailable":false},{"id":"b","enabled":false},{"id":"c","enabled":false,"status":"custom"},{"id":"d","command":"npx","args":[]},{"id":"e","url":"https://x"}]}"""
        )
        val mcp = c.fetchMcpServers()
        assertEquals(listOf("unavailable", "disabled", "custom", "connected", "connected"), mcp.map { it.status })
        assertEquals(listOf("stdio", null, null, "stdio", "http"), mcp.map { it.transport })
        assertEquals("/api/mcp-servers", s.path())
        s.reply()
        c.toggleMcpServer("a", true)
        assertEquals("/api/mcp-servers/a", s.path())
        s.reply("""{"plugins":[{"id":"short","fullId":"official/plugin"},{}]}""")
        val plugin = c.fetchPlugins().single()
        assertEquals("official/plugin", plugin.id)
        assertTrue(plugin.enabled)
        assertEquals("/api/plugins", s.path())
        s.reply("""{"items":[{"id":"channel","channelType":"feishu"}]}""")
        assertEquals("feishu", c.fetchChannelAccounts().single().provider)
        assertEquals("/api/channel-accounts", s.path())
    }

    @Test
    fun usageAggregatesRowsByModelAndComputesCacheRate() = run { c, s ->
        s.reply(
            """{"summary":{"totalInputTokens":100,"totalOutputTokens":20,"cacheReadTokens":60,"cacheCreationTokens":40,"runCount":3,"providerEstimatedCostUSD":0.5},"breakdown":[{"model":"a","input_tokens":40,"output_tokens":10,"cost_usd":0.1},{"model":"a","input_tokens":60,"output_tokens":10,"provider_estimated_cost_usd":0.2},{"model":"b","input_tokens":1}]}"""
        )
        val usage = c.fetchUsageSummary()
        assertEquals(120, usage.totalTokens)
        assertEquals(3, usage.totalRequests)
        assertEquals(0.3, usage.cacheHitRate!!, 0.0001)
        assertEquals(0.5, usage.estimatedCostUSD!!, 0.0)
        assertEquals(100, usage.byModel.first().inputTokens)
        assertEquals(0.3, usage.byModel.first().costUSD!!, 0.0001)
        assertEquals("/api/usage/stats", s.path())
    }

    @Test
    fun usageFlatFallbackAndMonitorVersions() = run { c, s ->
        s.reply("""{"totalTokens":12,"totalRequests":3}""")
        assertEquals(12, c.fetchUsageSummary().totalTokens)
        s.path()
        s.reply(
            """{"ok":true,"uptime":90061,"groups":[{"active":true},{"active":false}],"claudeCodeVersions":{"host":"v2"},"activeContainers":2}"""
        )
        val monitor = c.fetchMonitorStatus()
        assertTrue(monitor.healthy)
        assertEquals("v2", monitor.version)
        assertEquals(1, monitor.activeSessions)
        assertEquals("1天 1小时 1分", monitor.uptimeDisplay)
        assertEquals("/api/status", s.path())
    }

    @Test
    fun filesContextAndModelOptionsEndpoints() = run { c, s ->
        s.reply("""{"entries":[{"name":"dir","path":"dir","type":"directory"}]}""")
        assertTrue(c.fetchFiles("web:w", "s", "docs").single().isDirectory)
        val files = s.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("docs", files.requestUrl!!.queryParameter("path"))
        assertEquals("s", files.requestUrl!!.queryParameter("agentId"))
        s.reply("""{"percentage":50}""")
        assertEquals(50.0, c.fetchContextUsage("web:w", "s").percentage)
        assertEquals("/api/groups/web%3Aw/context-usage?agentId=s", s.path())
        s.reply("""{"options":[{"id":"relay","kind":"third_party"}]}""")
        assertTrue(c.fetchModelOptions("web:w").single().isRelayPassthrough)
        assertEquals("/api/groups/web%3Aw/model-options", s.path())
        s.reply()
        c.clearHistory("web:w", "s")
        assertEquals("/api/groups/web%3Aw/clear-history", s.path())
    }
}
