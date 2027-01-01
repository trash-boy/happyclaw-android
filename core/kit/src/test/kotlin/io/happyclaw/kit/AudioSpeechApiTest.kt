package io.happyclaw.kit

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class AudioSpeechApiTest {
    private val server = MockWebServer().apply { start() }
    private val cancelled = CountDownLatch(1)
    private val http = OkHttpClient.Builder().eventListener(object : EventListener() {
        override fun canceled(call: Call) { cancelled.countDown() }
    }).build()
    private val api = HappyClawApiClient(server.url("/prefix/").toString(), "token", http)
    private fun audio(type: String = "audio/mpeg") = MockResponse().setHeader("Content-Type", type).setBody("bytes")
    private suspend fun speak() = api.synthesizeSpeech("早上好。", "voice", isDemo = false)
    private suspend inline fun <reified T : Throwable> fails(action: () -> Unit) {
        try { action() } catch (e: Throwable) { if (e is T) return else throw e }
        fail("Expected ${T::class.simpleName}")
    }

    @After fun close() { api.close(); server.shutdown() }

    @Test fun jsonPostUsesBothCredentialKindsAndExactMimeTypes() = runBlocking {
        for (type in listOf("audio/mpeg", "Audio/MP4; codecs=mp4a", "audio/wav")) {
            val cookie = type == "audio/wav"
            if (cookie) api.setSessionToken("cookie:sid=legacy")
            server.enqueue(audio(type))
            assertArrayEquals("bytes".toByteArray(), speak())
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/prefix/api/audio/speech", request.path)
            assertEquals(if (cookie) null else "Bearer token", request.getHeader("Authorization"))
            assertEquals(if (cookie) "sid=legacy" else null, request.getHeader("Cookie"))
            assertEquals(obj("text" to "早上好。", "voice" to "voice"), HappyClawJson.parseToJsonElement(request.body.readUtf8()))
        }
    }

    @Test fun demoMissingAuthAndBlankInputStayOffline() = runBlocking {
        fails<IllegalStateException> { api.synthesizeSpeech("private", "v", true) }
        fails<IllegalArgumentException> { api.synthesizeSpeech("  ", "v", false) }
        api.setSessionToken(null)
        fails<HappyClawApiError.Unauthorized> { speak() }
        assertEquals(0, server.requestCount)
    }

    @Test fun rejectsUnexpectedEmptyAndOversizedEvenWhenChunked() = runBlocking {
        for (response in listOf(MockResponse().setBody("bytes"), audio("audio/mpegx"), audio("application/json"),
            audio().setBody(""), audio().addHeader("Content-Type", "text/html"))) {
            server.enqueue(response)
            fails<IOException> { speak() }
        }
        val limit = HappyClawApiClient.MAX_SPEECH_BYTES
        server.enqueue(audio().setBody(Buffer().write(ByteArray(limit))))
        assertEquals(limit, speak().size)
        server.enqueue(audio().setBody(Buffer().write(ByteArray(limit + 1))))
        fails<IOException> { speak() }
        server.enqueue(audio().setChunkedBody(Buffer().write(ByteArray(limit + 1)), 8192))
        fails<IOException> { speak() }
    }

    @Test fun plainMissingRouteOnlyIsCachedUntilAuthChanges() = runBlocking {
        assertNull(ServerCapability.forRequest("GET", "/api/audio/speech"))
        for (code in listOf(404, 501, 503)) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":"Voice missing"}"""))
            fails<HappyClawApiError.ServerError> { speak() }
            assertFalse(api.isUnsupported(ServerCapability.audioSpeech))
        }
        server.enqueue(MockResponse().setResponseCode(401))
        fails<HappyClawApiError.Unauthorized> { speak() }
        server.enqueue(MockResponse().setResponseCode(404).setBody("404 Not Found"))
        repeat(2) { fails<HappyClawApiError.UnsupportedEndpoint> { speak() } }
        assertEquals(5, server.requestCount)
        assertTrue(api.isUnsupported(ServerCapability.audioSpeech))
        assertFalse(api.isUnsupported(ServerCapability.audioTranscribe))
        api.setSessionToken("new")
        server.enqueue(audio())
        assertEquals("bytes", speak().decodeToString())
    }

    @Test fun noRedirectOfPrivateSentenceOrCookie() = runBlocking {
        MockWebServer().use { other ->
            other.start()
            api.setSessionToken("cookie:sid=private")
            other.enqueue(audio())
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/target")))
            fails<HappyClawApiError.ServerError> { speak() }
            assertEquals(0, other.requestCount)
        }
    }

    @Test fun cancellationClosesInFlightCall() = runBlocking {
        server.enqueue(audio().setBodyDelay(2, TimeUnit.SECONDS))
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { speak() }
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        pending.cancelAndJoin()
        assertTrue(cancelled.await(2, TimeUnit.SECONDS))
    }

    @Test fun late404CannotPoisonNewLogin() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("Not Found").setBodyDelay(100, TimeUnit.MILLISECONDS))
        val old = async(start = CoroutineStart.UNDISPATCHED) { speak() }
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        api.setSessionToken("other")
        fails<CancellationException> { old.await() }
        assertFalse(api.isUnsupported(ServerCapability.audioSpeech))
    }
}
