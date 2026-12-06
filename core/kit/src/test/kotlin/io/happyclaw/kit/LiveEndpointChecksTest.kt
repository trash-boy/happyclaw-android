package io.happyclaw.kit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class LiveEndpointChecksTest {
    @Test fun optionalPlainText404LogsUnsupportedAndRemainingReadsContinue() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            HappyClawApiClient(server.url("/").toString()).use { api ->
                val logs = mutableListOf<String>()
                val checks = LiveEndpointChecks(logs::add)
                server.enqueue(MockResponse().setResponseCode(404).setHeader("Content-Type", "text/plain").setBody("404 Not Found"))
                assertNull(checks.endpoint("model-options", optional = true) { api.fetchModelOptions("w") })
                server.enqueue(MockResponse().setBody("{\"files\":[]}"))
                assertNotNull(checks.endpoint("files") { api.fetchFiles("w", "s") })
                assertTrue(logs.contains("[E2E] model-options unsupported (404)"))
                checks.assertNoFailures()
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test fun collectsHttpDecoderAndAssertionFailuresAndSanitizesDetails() = runBlocking {
        val logs = mutableListOf<String>()
        val checks = LiveEndpointChecks(logs::add)
        checks.endpoint("model", optional = true) { throw HappyClawApiError.ServerError(500, "secret") }
        checks.endpoint("files") { throw HappyClawApiError.ServerError(404, "secret") }
        checks.endpoint("resource", optional = true) { throw HappyClawApiError.ServerError(404, "secret") }
        checks.endpoint("decode", optional = true) { throw HappyClawApiError.DecodingError("secret") }
        checks.endpoint("me") { throw HappyClawApiError.Unauthorized() }
        checks.endpoint("assertion") { assertTrue("secret", false) }
        assertEquals("healthy", checks.endpoint("last") { "healthy" })
        try {
            checks.assertNoFailures()
            fail("Should report every failure")
        } catch (e: AssertionError) {
            assertEquals("E2E failures: model HTTP 500, files HTTP 404, resource HTTP 404, decode, me HTTP 401, assertion", e.message)
        }
        assertFalse(logs.joinToString().contains("secret"))
    }

    @Test fun cancellationPropagates() = runBlocking {
        val checks = LiveEndpointChecks { }
        try { checks.endpoint("cancel") { throw CancellationException() }; fail() }
        catch (_: CancellationException) { }
        checks.assertNoFailures()
    }

    @Test fun skipsEmptyNewSessionsAndUsesFirstHistoryForPagination() = runBlocking {
        val attempted = mutableListOf<Int>()
        val message = ChatMessage("m", "w", "u", "User", "hello", "2026-12-06T00:00:00Z")
        val selected = firstPopulatedSession((1..10).toList(), LiveEndpointChecks { }) { id ->
            attempted += id
            HappyClawApiClient.MessagesPage(if (id == 3) listOf(message) else emptyList(), false)
        }
        assertEquals(listOf(1, 2, 3), attempted)
        assertEquals(3, selected!!.first)
        assertEquals(message.timestamp, selected.second.messages.first().timestamp)
    }

    @Test fun triesAtMostFiveSessionsAndContinuesAfterFailedReads() = runBlocking {
        val attempted = mutableListOf<Int>()
        val checks = LiveEndpointChecks { }
        assertNull(firstPopulatedSession((1..10).toList(), checks) { id ->
            attempted += id
            if (id == 1) throw HappyClawApiError.ServerError(500, "private")
            HappyClawApiClient.MessagesPage(emptyList(), false)
        })
        assertEquals(listOf(1, 2, 3, 4, 5), attempted)
        assertEquals(true, checks.endpoint("remaining") { true })
        try { checks.assertNoFailures(); fail() }
        catch (e: AssertionError) { assertEquals("E2E failures: fetchMessagesPage HTTP 500", e.message) }
    }
}
