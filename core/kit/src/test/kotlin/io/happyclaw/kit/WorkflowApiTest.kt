package io.happyclaw.kit

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class WorkflowApiTest {
    private fun run(block: suspend (HappyClawApiClient, MockWebServer) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/proxy").toString(), "bearer", enableResponseCache = false).use { api -> block(api, server) }
        }
    }
    @Test fun createCronIntervalAndOnceUsesServerSchemaAndFreshSessions() = run { api, server ->
        for (schedule in listOf(AutomationSchedule("cron", cronExpr = "0 9 * * *", timezone = "Asia/Shanghai"), AutomationSchedule("interval", intervalMs = 60000), AutomationSchedule("once", runAt = "2027-01-01T00:00:00Z"))) {
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"automation":{"id":"new","name":"Task","schedule":{"kind":"${schedule.kind}"},"revision":1}}"""))
            val result = api.saveWorkflowAutomation(AutomationItem("", "Task", "prompt", schedule = schedule, workspaceJid = "web:main"), true)
            assertEquals("new", result.id)
            val request = server.takeRequest(); assertEquals("POST", request.method); assertEquals("/proxy/api/automations", request.path); assertEquals("Bearer bearer", request.getHeader("Authorization"))
            val body = HappyClawJson.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("web:main", body["workspaceJid"]!!.jsonPrimitive.content); assertEquals("fresh", body["sessionMode"]!!.jsonPrimitive.content)
            assertEquals(schedule.kind, body["schedule"]!!.jsonObject["kind"]!!.jsonPrimitive.content); assertNull(body["expectedRevision"])
        }
    }
    @Test fun updateSendsExpectedRevisionAndEscapesIdExactlyOnce() = run { api, server ->
        server.enqueue(MockResponse().setBody("""{"automation":{"id":"a/b","name":"Edited","revision":8}}"""))
        val result = api.saveWorkflowAutomation(AutomationItem("a/b", "Edited", "prompt", schedule = AutomationSchedule("interval", intervalMs = 60000), revision = 7), false)
        assertEquals(8, result.revision)
        val request = server.takeRequest(); assertEquals("PATCH", request.method); assertEquals("/proxy/api/automations/a%2Fb", request.path)
        val body = HappyClawJson.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(7, body["expectedRevision"]!!.jsonPrimitive.int); assertNull(body["workspaceJid"])
    }
    @Test fun deleteKeepsExistingSessionsAndAcceptsEmpty204() = run { api, server ->
        server.enqueue(MockResponse().setResponseCode(204)); api.deleteWorkflowAutomation("a/b")
        val request = server.takeRequest(); assertEquals("DELETE", request.method); assertEquals("/proxy/api/automations/a%2Fb?sessions=keep", request.path)
    }
    @Test fun revisionConflictSurfacesWithoutRetryingMutation() = run { api, server ->
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"修改冲突"}"""))
        try { api.saveWorkflowAutomation(AutomationItem("a", "Task", schedule = AutomationSchedule("cron", cronExpr = "0 9 * * *"), revision = 2), false); fail() }
        catch (e: HappyClawApiError.ServerError) { assertEquals(409, e.status) }
        assertEquals(1, server.requestCount)
    }
}
