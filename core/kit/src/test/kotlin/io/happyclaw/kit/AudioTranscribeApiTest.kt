package io.happyclaw.kit

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class AudioTranscribeApiTest {
    private lateinit var server: MockWebServer
    private val clients = mutableListOf<HappyClawApiClient>()

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() {
        clients.forEach { it.close() }
        server.shutdown()
    }

    private fun client(
        token: String? = "bearer.sig",
        base: String = server.url("/").toString(),
    ) = HappyClawApiClient(base, token).also { clients.add(it) }

    private fun received(): RecordedRequest =
        server.takeRequest(3, TimeUnit.SECONDS) ?: error("Expected request")

    private suspend inline fun <reified E : Throwable> expectFailure(
        noinline action: suspend () -> Unit
    ): E {
        try {
            action()
        } catch (e: Throwable) {
            if (e is E) return e
            throw e
        }
        error("Expected ${E::class.simpleName}")
    }

    @Test
    fun statusUsesAuthenticatedBasePathAndRequiresExplicitConfiguration() = runBlocking {
        val c = client(base = server.url("/prefix/").toString())
        server.enqueue(MockResponse().setBody("""{"configured":true,"model":"asr","other":1}"""))
        assertEquals(AudioTranscribeStatus(true, "asr"), c.fetchAudioTranscribeStatus())
        val request = received()
        assertEquals("GET", request.method)
        assertEquals("/prefix/api/audio/transcribe/status", request.path)
        assertEquals("Bearer bearer.sig", request.getHeader("Authorization"))
        server.enqueue(MockResponse().setBody("""{"configured":false}"""))
        assertEquals(AudioTranscribeStatus(false), c.fetchAudioTranscribeStatus())
        for (body in listOf("", "{}", "{\"configured\":null}", "not json")) {
            server.enqueue(MockResponse().setBody(body))
            expectFailure<HappyClawApiError.DecodingError> { c.fetchAudioTranscribeStatus() }
        }
        server.enqueue(MockResponse().setResponseCode(401))
        expectFailure<HappyClawApiError.Unauthorized> { c.fetchAudioTranscribeStatus() }
        server.enqueue(MockResponse().setResponseCode(503))
        expectFailure<HappyClawApiError.ServerError> { c.fetchAudioTranscribeStatus() }
        assertFalse(c.isUnsupported(ServerCapability.audioTranscribe))
    }

    @Test
    fun missingDiscoveryNeverSuppressesLegacyPost() = runBlocking {
        val c = client()
        for (code in listOf(404, 405, 501)) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("missing"))
            assertNull(c.fetchAudioTranscribeStatus())
            assertFalse(c.isUnsupported(ServerCapability.audioTranscribe))
            server.enqueue(MockResponse().setBody("""{"text":"ok"}"""))
            assertEquals("ok", c.transcribeAudio(byteArrayOf(1)).text)
        }
    }

    @Test
    fun transcribeAudioSuccessWithBearerAuthAndUnknownJsonKeys() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"text":"  你好 HappyClaw 语音测试  ","model":"qwen3-asr","duration_ms":310,"provider":"dashscope","extra":{"nested":true}}"""
                )
        )
        val wav = Pcm16WavCodec.encodeWav(byteArrayOf(0, 1, 2, 3, 4, 5))
        val c = client(token = "tok.sig")
        val response = c.transcribeAudio(
            audioBytes = wav,
            fileName = "dictation.wav",
            mimeType = "audio/wav",
            language = " zh ",
            prompt = " 极氪 ",
        )
        assertEquals("你好 HappyClaw 语音测试", response.text)
        assertEquals("qwen3-asr", response.model)
        assertEquals(310, response.durationMs)

        val req = received()
        assertEquals("POST", req.method)
        assertEquals("/api/audio/transcribe", req.path)
        assertEquals("Bearer tok.sig", req.getHeader("Authorization"))
        assertNull(req.getHeader("Cookie"))
        assertTrue(req.getHeader("Content-Type")!!.startsWith("multipart/form-data; boundary="))
        val multipart = req.body.readUtf8()
        assertTrue(multipart.contains("name=\"response_format\""))
        assertTrue(multipart.contains("json"))
        assertTrue(multipart.contains("name=\"language\""))
        assertTrue(multipart.contains("zh"))
        assertTrue(multipart.contains("name=\"prompt\""))
        assertTrue(multipart.contains("极氪"))
        assertTrue(multipart.contains("name=\"file\"; filename=\"dictation.wav\""))
        assertTrue(multipart.contains("Content-Type: audio/wav"))
        assertTrue(multipart.contains("RIFF"))
        assertTrue(multipart.contains("WAVE"))
    }

    @Test
    fun transcribeAudioUsesCookieAuthUnderBasePathPrefix() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"text":"打开空调"}""")
        )
        val c = client(
            token = "cookie:__Host-happyclaw_session=signed.cookie",
            base = server.url("/happyclaw").toString(),
        )
        val response = c.transcribeAudio(
            audioBytes = byteArrayOf(1, 2, 3, 4),
            fileName = "clip\"1\r\n.m4a",
            mimeType = "audio/mp4",
            language = "   ",
            prompt = null,
        )
        assertEquals("打开空调", response.text)
        assertNull(response.model)
        assertNull(response.durationMs)

        val req = received()
        assertEquals("/happyclaw/api/audio/transcribe", req.path)
        assertEquals("__Host-happyclaw_session=signed.cookie", req.getHeader("Cookie"))
        assertNull(req.getHeader("Authorization"))
        val multipart = req.body.readUtf8()
        assertTrue(multipart.contains("name=\"file\"; filename=\"clip_1.m4a\""))
        assertTrue(multipart.contains("Content-Type: audio/mp4"))
        assertFalse(multipart.contains("name=\"language\""))
        assertFalse(multipart.contains("name=\"prompt\""))
    }

    @Test
    fun transcribeAudioHandlesPlainTextResponse() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/plain; charset=utf-8")
                .setBody("  纯文本转写结果  ")
        )
        val response = client().transcribeAudio(byteArrayOf(1, 2))
        assertEquals("纯文本转写结果", response.text)
        assertNull(response.model)
        assertNull(response.durationMs)
    }

    @Test
    fun transcribeAudioPlainAndJson404MapToUnsupportedEndpointAndCache() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setHeader("Content-Type", "text/plain").setBody("404 Not Found"))
        val plainClient = client()
        val plainErr = expectFailure<HappyClawApiError.UnsupportedEndpoint> {
            plainClient.transcribeAudio(byteArrayOf(1, 2))
        }
        assertEquals(ServerCapability.audioTranscribe, plainErr.capability)
        assertTrue(plainClient.isUnsupported(ServerCapability.audioTranscribe))
        // Cached capability prevents duplicate uploads to an unsupported server.
        expectFailure<HappyClawApiError.UnsupportedEndpoint> {
            plainClient.transcribeAudio(byteArrayOf(1, 2))
        }
        assertEquals(1, server.requestCount)

        server.enqueue(
            MockResponse()
                .setResponseCode(404)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"Audio transcribe route disabled"}""")
        )
        val jsonClient = client()
        val jsonErr = expectFailure<HappyClawApiError.UnsupportedEndpoint> {
            jsonClient.transcribeAudio(byteArrayOf(1, 2))
        }
        assertEquals(ServerCapability.audioTranscribe, jsonErr.capability)
        assertTrue(jsonClient.isUnsupported(ServerCapability.audioTranscribe))
    }

    @Test
    fun transcribeAudio501MapsToUnsupportedEndpointAndResetsOnTokenChange() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(501)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"HAPPYCLAW_ASR_URL is not configured"}""")
        )
        val c = client()
        val err = expectFailure<HappyClawApiError.UnsupportedEndpoint> {
            c.transcribeAudio(byteArrayOf(1, 2))
        }
        assertEquals(ServerCapability.audioTranscribe, err.capability)
        assertTrue(c.isUnsupported(ServerCapability.audioTranscribe))

        c.setSessionToken("new-token")
        assertFalse(c.isUnsupported(ServerCapability.audioTranscribe))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"text":"恢复可用"}""")
        )
        assertEquals("恢复可用", c.transcribeAudio(byteArrayOf(1, 2)).text)
    }

    @Test
    fun delayed501FromOldTokenDoesNotPoisonNewTokenCapabilityCache() = runBlocking {
        val oldRequestReceived = CountDownLatch(1)
        val releaseOldResponse = CountDownLatch(1)
        val newTokenRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.getHeader("Authorization")) {
                    "Bearer token-a" -> {
                        oldRequestReceived.countDown()
                        assertTrue(releaseOldResponse.await(5, TimeUnit.SECONDS))
                        MockResponse()
                            .setResponseCode(501)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"error":"HAPPYCLAW_ASR_URL is not configured"}""")
                    }
                    "Bearer token-b" -> {
                        newTokenRequests.incrementAndGet()
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"text":"账号B转写成功"}""")
                    }
                    else -> MockResponse().setResponseCode(400)
                }
            }
        }

        val c = client(token = "token-a")
        val oldCall = async(Dispatchers.IO) {
            expectFailure<HappyClawApiError.UnsupportedEndpoint> {
                c.transcribeAudio(byteArrayOf(1, 2))
            }
        }
        assertTrue(oldRequestReceived.await(5, TimeUnit.SECONDS))

        // Switch token while token-a's request is still in flight.
        c.setSessionToken("token-b")
        releaseOldResponse.countDown()
        assertEquals(ServerCapability.audioTranscribe, oldCall.await().capability)

        // Token-a's delayed 501 must not poison token-b's negative capability cache.
        assertFalse(c.isUnsupported(ServerCapability.audioTranscribe))
        val res = c.transcribeAudio(byteArrayOf(3, 4))
        assertEquals("账号B转写成功", res.text)
        assertEquals(1, newTokenRequests.get())
    }

    @Test
    fun delayedPlain404FromOldTokenDoesNotPoisonNewTokenCapabilityCache() = runBlocking {
        val oldTranscribeReceived = CountDownLatch(1)
        val releaseOldTranscribe = CountDownLatch(1)
        val oldSkillsReceived = CountDownLatch(1)
        val releaseOldSkills = CountDownLatch(1)
        val newTokenTranscribeRequests = AtomicInteger(0)
        val newTokenSkillsRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val auth = request.getHeader("Authorization")
                return when (request.path) {
                    "/api/audio/transcribe" -> when (auth) {
                        "Bearer token-a" -> {
                            oldTranscribeReceived.countDown()
                            assertTrue(releaseOldTranscribe.await(5, TimeUnit.SECONDS))
                            MockResponse()
                                .setResponseCode(404)
                                .setHeader("Content-Type", "text/plain")
                                .setBody("404 Not Found")
                        }
                        "Bearer token-b" -> {
                            newTokenTranscribeRequests.incrementAndGet()
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/json")
                                .setBody("""{"text":"纯文本404隔离成功"}""")
                        }
                        else -> MockResponse().setResponseCode(400)
                    }
                    "/api/skills" -> when (auth) {
                        "Bearer token-a" -> {
                            oldSkillsReceived.countDown()
                            assertTrue(releaseOldSkills.await(5, TimeUnit.SECONDS))
                            MockResponse()
                                .setResponseCode(404)
                                .setHeader("Content-Type", "text/plain")
                                .setBody("404 Not Found")
                        }
                        "Bearer token-b" -> {
                            newTokenSkillsRequests.incrementAndGet()
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "application/json")
                                .setBody("""{"skills":[]}""")
                        }
                        else -> MockResponse().setResponseCode(400)
                    }
                    else -> MockResponse().setResponseCode(400)
                }
            }
        }

        val c = client(token = "token-a")
        val oldTranscribe = async(Dispatchers.IO) {
            expectFailure<HappyClawApiError.UnsupportedEndpoint> {
                c.transcribeAudio(byteArrayOf(1, 2))
            }
        }
        val oldSkills = async(Dispatchers.IO) {
            expectFailure<HappyClawApiError.UnsupportedEndpoint> {
                c.fetchSkills()
            }
        }
        assertTrue(oldTranscribeReceived.await(5, TimeUnit.SECONDS))
        assertTrue(oldSkillsReceived.await(5, TimeUnit.SECONDS))

        c.setSessionToken("token-b")
        releaseOldTranscribe.countDown()
        releaseOldSkills.countDown()
        assertEquals(ServerCapability.audioTranscribe, oldTranscribe.await().capability)
        assertEquals(ServerCapability.skills, oldSkills.await().capability)

        assertFalse(c.isUnsupported(ServerCapability.audioTranscribe))
        assertFalse(c.isUnsupported(ServerCapability.skills))
        assertEquals("纯文本404隔离成功", c.transcribeAudio(byteArrayOf(3, 4)).text)
        assertTrue(c.fetchSkills().isEmpty())
        assertEquals(1, newTokenTranscribeRequests.get())
        assertEquals(1, newTokenSkillsRequests.get())
    }

    @Test
    fun transcribeAudio401And500ErrorsDoNotCacheUnsupported() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Unauthorized"}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(500)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"ASR upstream error","code":"ASR_UPSTREAM"}""")
        )
        val c = client()
        expectFailure<HappyClawApiError.Unauthorized> {
            c.transcribeAudio(byteArrayOf(1, 2))
        }
        assertFalse(c.isUnsupported(ServerCapability.audioTranscribe))

        val serverErr = expectFailure<HappyClawApiError.ServerError> {
            c.transcribeAudio(byteArrayOf(1, 2))
        }
        assertEquals(500, serverErr.status)
        assertEquals("ASR upstream error", serverErr.message)
        assertEquals("ASR_UPSTREAM", serverErr.code)
        assertFalse(c.isUnsupported(ServerCapability.audioTranscribe))
    }

    @Test
    fun transcribeAudioMalformedJsonThrowsDecodingError() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{broken")
        )
        expectFailure<HappyClawApiError.DecodingError> {
            client().transcribeAudio(byteArrayOf(1, 2))
        }
        Unit
    }

    @Test
    fun pcm16WavCodecEncodesAndPatchesHeaderAccurately() {
        val pcm = byteArrayOf(0x10, 0x00, 0x20, 0x00, 0x30, 0x00)
        val wav = Pcm16WavCodec.encodeWav(pcm, sampleRate = 16_000, channels = 1)
        assertEquals(Pcm16WavCodec.WAV_HEADER_SIZE + pcm.size, wav.size)
        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
        assertEquals("WAVE", wav.copyOfRange(8, 12).decodeToString())
        assertEquals("fmt ", wav.copyOfRange(12, 16).decodeToString())
        assertEquals("data", wav.copyOfRange(36, 40).decodeToString())
        assertEquals(36 + pcm.size, readLe32(wav, 4))
        assertEquals(16_000, readLe32(wav, 24))
        assertEquals(32_000, readLe32(wav, 28))
        assertEquals(pcm.size, readLe32(wav, 40))

        val temp = File.createTempFile("wav_codec_test_", ".wav")
        try {
            temp.outputStream().use { out ->
                out.write(Pcm16WavCodec.buildHeader(0L, sampleRate = 16_000))
                out.write(pcm)
            }
            Pcm16WavCodec.writeHeaderToFile(temp, pcm.size.toLong(), sampleRate = 16_000)
            assertArrayEquals(wav, temp.readBytes())
        } finally {
            temp.delete()
        }
    }

    private fun readLe32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
