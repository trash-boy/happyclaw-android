package io.happyclaw.kit

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class PlatformDetailsApiTest {
    @Test fun workItemDetailsActionsAndAliasesPreserveWorkflowFields() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/proxy").toString(), "bearer").use { api ->
                val item = """{"id":"id/1","title":"Approval","status":"waiting_human","stage":"approval","attention":"Write?","workspaceJid":"web:w","agentId":"s","lastSummary":"latest","summary":"old"}"""
                server.enqueue(MockResponse().setBody("""{"items":[$item]}"""))
                val list = api.fetchWorkItems().single(); assertTrue(list.needsApproval); assertEquals("latest", list.summary); assertEquals("web:w", list.workspaceJid); assertEquals("s", list.agentId); server.takeRequest()
                server.enqueue(MockResponse().setBody("""{"item":$item}""")); assertEquals(list, api.fetchWorkItem("id/1"))
                assertEquals("/proxy/api/work-items/id%2F1", server.takeRequest().path)
                for (approve in listOf(true, false)) {
                    server.enqueue(MockResponse().setBody("""{"item":$item}""")); api.actOnWorkItem("id/1", approve)
                    val request = server.takeRequest(); assertEquals("POST", request.method); assertEquals("Bearer bearer", request.getHeader("Authorization")); assertEquals("/proxy/api/work-items/id%2F1/${if (approve) "approve" else "stop"}", request.path)
                }
            }
        }
    }
    @Test fun memoryDetailsVersionsCursorAndRevisionConflicts() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/").toString(), "bearer").use { api ->
                val item = """{"id":"m","kind":"fact","title":"Title","content":"Body","revision":3}"""
                server.enqueue(MockResponse().setBody("""{"item":$item}""")); assertEquals(3, api.fetchMemoryItem("web:w", "m/1").revision)
                assertEquals("/api/memory/workspaces/web%3Aw/items/m%2F1", server.takeRequest().path)
                server.enqueue(MockResponse().setBody("""{"versions":[$item],"nextCursor":"next"}""")); val page = api.fetchMemoryVersions("web:w", "m/1", "cursor +/")
                assertEquals("next", page.nextCursor); assertEquals(3, page.versions.single().revision)
                val request = server.takeRequest(); assertEquals("cursor +/", request.requestUrl!!.queryParameter("cursor")); assertEquals("Bearer bearer", request.getHeader("Authorization"))
                server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"Revision conflict"}"""))
                try { api.updateMemoryItem("web:w", "m/1", 3, "edited", "body"); fail() } catch (e: HappyClawApiError.ServerError) { assertEquals(409, e.status) }
                val patch = server.takeRequest(); assertEquals(3, HappyClawJson.parseToJsonElement(patch.body.readUtf8()).jsonObject.int("expectedRevision"))
            }
        }
    }
    @Test fun pluginToggleAndBillingUseServerRoutesAndShapes() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/").toString(), "bearer").use { api ->
                server.enqueue(MockResponse().setBody("{}")); api.togglePlugin("name@market/id", false)
                val request = server.takeRequest(); assertEquals("PATCH", request.method); assertEquals("/api/plugins/enabled/name%40market%2Fid", request.path); assertEquals(false, HappyClawJson.parseToJsonElement(request.body.readUtf8()).jsonObject.bool("enabled"))
                server.enqueue(MockResponse().setBody("""{"balance_usd":12.34}""")); server.enqueue(MockResponse().setBody("""{"plan":{"name":"Pro"},"subscription":{"auto_renew":true}}""")); server.enqueue(MockResponse().setBody("""{"warningPercent":45}"""))
                val billing = api.fetchBillingBalance(); assertEquals("Pro", billing.planName); assertEquals("$12.34", billing.balanceDisplay); assertTrue(billing.autoRenew); assertEquals(0.45, billing.quotaUsedRatio, 0.001)
                assertEquals(listOf("/api/billing/my/balance", "/api/billing/my/subscription", "/api/billing/my/quota"), List(3) { server.takeRequest().path })
            }
        }
    }
    @Test fun realtimePlatformEventsAndLedgerActionsMatchSwift() = runBlocking {
        val work = HappyClawWebSocketClient.parseFrame("""{"type":"work_item_updated","item":{"id":"w","title":"Task","status":"waiting_human","stage":"approval"}}""") as HappyClawSocketEvent.WorkItemUpdated
        assertTrue(work.item.needsApproval)
        val run = HappyClawWebSocketClient.parseFrame("""{"type":"automation_run_updated","automationId":"a","run":{"id":"r","status":"failed","error":"Oops","sessionJid":"web:w#agent:s","readAt":"today"}}""") as HappyClawSocketEvent.AutomationRunUpdated
        assertTrue(run.run.isFailure); assertEquals("today", run.run.readAt); assertEquals("web:w#agent:s", run.run.sessionJid)
        assertEquals(HappyClawSocketEvent.AutomationChanged("a", true), HappyClawWebSocketClient.parseFrame("""{"type":"automation_changed","automationId":"a","deleted":true}"""))
        assertEquals(HappyClawSocketEvent.RunnerState("web:w#agent:s", "idle"), HappyClawWebSocketClient.parseFrame("""{"type":"runner_state","chatJid":"web:w","agentId":"s","state":"idle"}"""))
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/").toString(), "bearer").use { api ->
                server.enqueue(MockResponse().setBody("{}")); api.markAutomationRunsRead("a/id", listOf("r1", "r2"))
                val read = server.takeRequest(); assertEquals("/api/automations/a%2Fid/runs/read", read.path); assertEquals("POST", read.method); assertEquals(listOf("r1", "r2"), HappyClawJson.parseToJsonElement(read.body.readUtf8()).jsonObject.getValue("runIds").jsonArray.map { it.jsonPrimitive.content })
                server.enqueue(MockResponse().setBody("{}")); api.cancelAutomationRun("a/id", "r/id")
                val cancel = server.takeRequest(); assertEquals("/api/automations/a%2Fid/runs/r%2Fid/cancel", cancel.path); assertEquals("POST", cancel.method); assertEquals("Bearer bearer", cancel.getHeader("Authorization"))
            }
        }
    }

}
