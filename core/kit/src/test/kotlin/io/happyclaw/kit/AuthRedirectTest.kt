package io.happyclaw.kit

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AuthRedirectTest {
    @get:Rule val origin = MockWebServer()
    @get:Rule val target = MockWebServer()
    private val base get() = origin.url("/").toString()
    private val cookie = "happyclaw_session=legacy"
    private val statuses = listOf(301, 302, 303, 307, 308)

    private fun redirect(status: Int) {
        // A different port alone makes this a different origin. Fail fast if followed.
        target.enqueue(MockResponse().setResponseCode(500))
        origin.enqueue(
            MockResponse().setResponseCode(status)
                .setHeader("Location", target.url("/private-target"))
                .setBody("""{"error":"untrusted-body"}""")
        )
    }

    private fun assertRedirectMessage(status: Int, message: String?) {
        val text = requireNotNull(message)
        assertTrue(text.contains("重定向") && text.contains(status.toString()))
        assertFalse(text.contains("private-target"))
        assertFalse(text.contains("untrusted-body"))
    }

    private suspend fun blocked(status: Int, send: suspend () -> Unit): RecordedRequest {
        redirect(status)
        val failure = runCatching { send() }.exceptionOrNull()
        assertEquals("HTTP $status reached the redirect target", 0, target.requestCount)
        assertTrue("Expected a redirect error, got $failure", failure is HappyClawApiError.ServerError)
        assertEquals(status, (failure as HappyClawApiError.ServerError).status)
        assertRedirectMessage(status, failure.message)
        return requireNotNull(origin.takeRequest(3, TimeUnit.SECONDS))
    }

    @Test fun cookieRequestsAndInjectedBearerPollsNeverFollowRedirects() = runBlocking {
        assertFalse(HappyClawApiClient.defaultClient.followRedirects)
        assertFalse(HappyClawApiClient.defaultClient.followSslRedirects)
        HappyClawApiClient(base, "cookie:$cookie").use { api ->
            for (status in statuses) {
                val request = blocked(status) { api.me() }
                assertEquals("/api/auth/me", request.path)
                assertEquals(cookie, request.getHeader("Cookie"))
            }
        }
        val transport = OkHttpClient()
        HappyClawApiClient(base, "token", transport).use { api ->
            for (status in statuses) {
                val request = blocked(status) { api.pollCredentialLogin("app", "session", 0) }
                assertEquals("Bearer token", request.getHeader("Authorization"))
            }
        }
        assertTrue(transport.followRedirects && transport.followSslRedirects)
    }

    @Test fun vaultPostNeverForwardsCookieOrCredentialValue() = runBlocking {
        HappyClawApiClient(base, "cookie:$cookie").use { api ->
            for (status in statuses) {
                val request = blocked(status) {
                    api.addCredentialEntry("app", "key", "private-value", false, null)
                }
                assertEquals("POST", request.method)
                assertEquals(cookie, request.getHeader("Cookie"))
                assertTrue(request.body.readUtf8().contains("private-value"))
            }
        }
    }

    @Test fun loginAndAudioBodiesStayAtOrigin() = runBlocking {
        HappyClawApiClient(base, client = OkHttpClient()).use { api ->
            for (status in statuses) {
                val login = blocked(status) { api.login("user", "private-password") }
                assertEquals("POST", login.method)
                assertTrue(login.body.readUtf8().contains("private-password"))
                assertNull(api.currentSessionToken())
            }
            api.setSessionToken("token")
            for (status in statuses) {
                val audio = blocked(status) { api.transcribeAudio("private-wav".toByteArray()) }
                assertEquals("POST", audio.method)
                assertEquals("Bearer token", audio.getHeader("Authorization"))
                assertTrue(audio.body.readUtf8().contains("private-wav"))
            }
        }
    }

    @Test fun relativeAndMissingLocationsAreRejectedWithoutPoisoningTheNextRequest() = runBlocking {
        origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/elsewhere"))
        origin.enqueue(MockResponse().setResponseCode(302))
        origin.enqueue(MockResponse().setBody("""{"version":"1.2.3"}"""))
        HappyClawApiClient(base, "token").use { api ->
            repeat(2) {
                val failure = runCatching { api.fetchServerVersion() }.exceptionOrNull()
                assertRedirectMessage(302, failure?.message)
            }
            assertEquals("1.2.3", api.fetchServerVersion().version)
        }
        repeat(3) { assertEquals("/api/version", origin.takeRequest(3, TimeUnit.SECONDS)?.path) }
    }

    @Test fun webSocketHandshakesReportRedirectsWithoutSendingCredentialsToTarget() = runBlocking {
        for (status in statuses) {
            redirect(status)
            val client = HappyClawWebSocketClient(base, "cookie:$cookie", client = OkHttpClient())
            client.use {
                val event = withTimeout(5000) { it.events().first() }
                assertEquals(0, target.requestCount)
                assertRedirectMessage(status, (event as HappyClawSocketEvent.Disconnected).reason)
            }
            val request = requireNotNull(origin.takeRequest(3, TimeUnit.SECONDS))
            assertEquals("/ws", request.path)
            assertEquals(cookie, request.getHeader("Cookie"))
        }
    }

    @Test fun onlyPublicImagesCanFollowRedirectsAndSendNoSessionHeaders() = runBlocking {
        HappyClawApiClient(base, "cookie:$cookie").use { api ->
            val response = MockResponse().setResponseCode(302).setHeader("Location", target.url("/image"))
            origin.enqueue(response)
            origin.enqueue(response)
            target.enqueue(MockResponse().setBody("image"))
            val failure = runCatching {
                api.fetchMarkdownAsset(MarkdownAsset.Workspace("w", null, "image.jpg"))
            }.exceptionOrNull()
            assertEquals(0, target.requestCount)
            assertTrue(failure is IOException)
            assertRedirectMessage(302, failure?.message)
            assertEquals(cookie, origin.takeRequest(3, TimeUnit.SECONDS)?.getHeader("Cookie"))
            assertEquals("image", api.fetchMarkdownAsset(MarkdownAsset.Remote(base)).decodeToString())
            for (server in listOf(origin, target)) {
                val request = requireNotNull(server.takeRequest(3, TimeUnit.SECONDS))
                assertNull(request.getHeader("Authorization"))
                assertNull(request.getHeader("Cookie"))
            }
        }
    }
}
