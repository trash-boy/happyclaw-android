package io.happyclaw.kit

import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class HappyClawApiClientTest {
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
        cache: Boolean = false,
        token: String? = "tok.sig",
        clock: () -> Long = System::currentTimeMillis,
        transport: OkHttpClient = HappyClawApiClient.defaultClient,
        base: String = server.url("/").toString(),
    ) = HappyClawApiClient(base, token, transport, cache, clock).also { clients.add(it) }

    private fun json(body: String = "{}", code: Int = 200) =
        MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun enqueue(body: String = "{}", code: Int = 200) {
        server.enqueue(json(body, code))
    }

    private fun received(): RecordedRequest =
        server.takeRequest(3, TimeUnit.SECONDS) ?: error("Expected request")

    private val user = """{"id":"u1","username":"alice","role":"admin","status":"active"}"""
    private val groups =
        """{"groups":{"web:home":{"name":"Home","folder":"main","is_my_home":true}}}"""

    private fun body(request: RecordedRequest) =
        HappyClawJson.parseToJsonElement(request.body.readUtf8()).jsonObject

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
    fun loginAndAuthenticatedMe() = runBlocking {
        enqueue("""{"success":true,"user":$user,"session_token":"bearer.sig"}""")
        enqueue("""{"user":$user}""")
        val c = client(token = null)
        val outcome = c.login("alice", "password") as LoginOutcome.Authenticated
        assertEquals("bearer.sig", outcome.sessionToken)
        c.me()
        val login = received()
        assertEquals("POST", login.method)
        assertEquals("/api/auth/login", login.path)
        assertEquals(NATIVE_CLIENT_HEADER_VALUE, login.getHeader("X-HappyClaw-Client"))
        assertNull(login.getHeader("Authorization"))
        assertNull(login.getHeader("Origin"))
        assertEquals("alice", body(login).str("username"))
        assertEquals("Bearer bearer.sig", received().getHeader("Authorization"))
    }

    @Test
    fun loginTwoFactorFlow() = runBlocking {
        enqueue("""{"mfa_required":true,"challenge":"challenge-123"}""")
        enqueue("""{"user":$user,"session_token":"mfa.sig"}""")
        val c = client(token = null)
        assertEquals(LoginOutcome.MfaRequired("challenge-123"), c.login("alice", "pw"))
        assertNull(c.currentSessionToken())
        assertEquals("mfa.sig", c.verifyTwoFactor("challenge-123", "123456").sessionToken)
        received()
        val req = received()
        assertEquals("/api/auth/login/2fa", req.path)
        assertEquals(NATIVE_CLIENT_HEADER_VALUE, req.getHeader("X-HappyClaw-Client"))
        assertEquals("123456", body(req).str("code"))
    }

    @Test
    fun missingTokenAndUserAreReported() = runBlocking {
        enqueue("""{"user":$user}""")
        enqueue("""{"session_token":"t"}""")
        val c = client()
        expectFailure<HappyClawApiError.MissingSessionToken> { c.login("a", "b") }
        expectFailure<HappyClawApiError.DecodingError> { c.login("a", "b") }
        Unit
    }

    @Test
    fun cookieOnlyLoginUnderPathPrefixAuthenticatesHttpAndWebSocket() = runBlocking {
        server.enqueue(
            json("""{"user":$user}""")
                .addHeader("Set-Cookie", "happyclaw_session=; Max-Age=0; Path=/")
                .addHeader(
                    "Set-Cookie",
                    "__Host-happyclaw_session=signed.cookie; Secure; HttpOnly; Path=/",
                )
        )
        enqueue("""{"user":$user}""")
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"active_run_snapshot","runs":[],"queuedChatJids":[]}""")
                }
            })
        )
        val base = server.url("/happyclaw").toString()
        val c = client(token = null, base = base)
        val authenticated = c.login("a", "b") as LoginOutcome.Authenticated
        assertEquals(
            "cookie:__Host-happyclaw_session=signed.cookie",
            authenticated.sessionToken,
        )
        c.me()
        val login = received()
        assertEquals("/happyclaw/api/auth/login", login.path)
        assertEquals(NATIVE_CLIENT_HEADER_VALUE, login.getHeader("X-HappyClaw-Client"))
        assertNull(login.getHeader("Origin"))
        assertNull(login.getHeader("Cookie"))
        assertNull(login.getHeader("Authorization"))
        val req = received()
        assertEquals("/happyclaw/api/auth/me", req.path)
        assertEquals("__Host-happyclaw_session=signed.cookie", req.getHeader("Cookie"))
        assertNull(req.getHeader("Authorization"))
        HappyClawWebSocketClient(base, authenticated.sessionToken).use { socket ->
            val events = withTimeout(5000) { socket.events().take(2).toList() }
            assertEquals(HappyClawSocketEvent.Connected, events.first())
            assertTrue(events.last() is HappyClawSocketEvent.ActiveRunSnapshot)
            val upgrade = received()
            assertEquals("/happyclaw/ws", upgrade.path)
            assertEquals("__Host-happyclaw_session=signed.cookie", upgrade.getHeader("Cookie"))
            assertNull(upgrade.getHeader("Authorization"))
        }
    }

    @Test
    fun cookieParserHandlesCommaJoinedExpires() {
        val headers =
            Headers.Builder()
                .add(
                    "Set-Cookie",
                    "happyclaw_session=; Max-Age=0, __Host-happyclaw_session=signed; Expires=Wed, 09 Jun 2027 10:18:14 GMT",
                )
                .build()
        assertEquals(
            "cookie:__Host-happyclaw_session=signed",
            HappyClawApiClient.extractSessionCookieToken(headers),
        )
    }

    @Test
    fun workspaceSortingBundledSessionsAndLegacyFallback() = runBlocking {
        enqueue(
            """{"groups":{"web:other":{"name":"Other","folder":"o","lastMessageTime":"2026-12-06"},"web:pinned":{"name":"Pinned","folder":"p","pinned_at":"2026-12-01"},"web:home":{"name":"Home","folder":"h","is_my_home":true}},"sessions_by_group":{"web:home":[{"id":"b","name":"B","created_at":"2026-01-01"},{"id":"a","name":"A","pinned_at":"now"}]}}"""
        )
        enqueue(groups)
        val c = client()
        val all = c.fetchWorkspacesWithSessions()
        assertEquals(listOf("web:home", "web:pinned", "web:other"), all.workspaces.map { it.jid })
        assertEquals("a", all.sessionsByWorkspace!!["web:home"]!!.first().id)
        assertEquals("/api/groups?include_sessions=1", received().path)
        assertNull(c.fetchWorkspacesWithSessions().sessionsByWorkspace)
    }

    @Test
    fun encodedPathsAndBasePrefixArePreservedExactlyOnce() = runBlocking {
        enqueue("""{"agents":[]}""")
        client(base = server.url("/proxy%20root/").toString()).fetchSessions("web:a/b#agent:s?x%@中")
        val path = received().path!!
        assertEquals(
            "/proxy%20root/api/groups/web%3Aa%2Fb%23agent%3As%3Fx%25%40%E4%B8%AD/sessions",
            path,
        )
    }

    @Test
    fun emptyMutationResponses() = runBlocking {
        enqueue("", 204)
        enqueue("", 204)
        val c = client()
        c.stopSession("web:w", "s")
        c.logout()
        assertNull(c.currentSessionToken())
        assertEquals("POST", received().method)
        assertEquals("/api/auth/logout", received().path)
    }

    @Test
    fun structuredServerAndUnauthorizedErrors() = runBlocking {
        enqueue("""{"error":"revision conflict","code":"CONFLICT"}""", 409)
        enqueue("{}", 401)
        val c = client()
        val e = expectFailure<HappyClawApiError.ServerError> { c.pauseAutomation("a") }
        assertEquals(409, e.status)
        assertEquals("CONFLICT", e.code)
        assertEquals("revision conflict", e.message)
        expectFailure<HappyClawApiError.Unauthorized> { c.me() }
        Unit
    }

    @Test
    fun sessionCrudAndNameNormalization() = runBlocking {
        enqueue("""{"agent":{"id":"s","name":"New"}}""")
        enqueue()
        enqueue("", 204)
        enqueue()
        val c = client()
        assertEquals("s", c.createSession("web:w", "  " + "a".repeat(45) + "  ").id)
        assertEquals("a".repeat(40), body(received()).str("name"))
        c.renameSession("web:w", "s", "renamed")
        assertEquals("PATCH", received().method)
        c.deleteSession("web:w", "s")
        assertEquals("DELETE", received().method)
        c.resetSession("web:w", "s")
        val req = received()
        assertEquals("/api/groups/web%3Aw/reset-session", req.path)
        assertEquals("s", body(req).str("agentId"))
    }

    @Test
    fun workspaceCrudAndPinBodies() = runBlocking {
        enqueue(
            """{"jid":"web:new","group":{"name":"New","folder":"new","execution_mode":"container"}}"""
        )
        enqueue()
        enqueue("""{"pinned_at":"pin"}""")
        enqueue("""{"pinned_at":"pin2"}""")
        enqueue("", 204)
        val c = client()
        val w = c.createWorkspace("New", executionMode = "container", agentProfileId = "profile")
        assertEquals("container", w.executionMode)
        assertEquals("profile", body(received()).str("agent_profile_id"))
        c.renameWorkspace("web:new", "Renamed")
        assertEquals("Renamed", body(received()).str("name"))
        assertEquals("pin", c.setWorkspacePinned("web:new", true))
        assertEquals(true, body(received()).bool("is_pinned"))
        assertEquals("pin2", c.setSessionPinned("web:new", "s", false))
        assertEquals(false, body(received()).bool("pinned"))
        c.deleteWorkspace("web:new")
        assertEquals("DELETE", received().method)
    }

    @Test
    fun messagesChronologyAndCursor() = runBlocking {
        enqueue(
            """{"messages":[{"id":"m2","chat_jid":"web:w","sender":"u","sender_name":"User","timestamp":"2026-12-06T02:00:00Z"},{"id":"m1","chat_jid":"web:w","sender":"u","sender_name":"User","timestamp":"2026-12-06T01:00:00Z"}],"hasMore":true}"""
        )
        val page = client().fetchMessagesPage("web:w", "s", 20, "cursor:1")
        assertEquals(listOf("m1", "m2"), page.messages.map { it.id })
        assertTrue(page.hasMore)
        val url = received().requestUrl!!
        assertEquals("s", url.queryParameter("agentId"))
        assertEquals("20", url.queryParameter("limit"))
        assertEquals("cursor:1", url.queryParameter("before"))
    }

    @Test
    fun sendsAttachmentsAndIdempotencyKey() = runBlocking {
        enqueue("""{"messageId":"m","deduplicated":true}""")
        val result =
            client()
                .sendMessage(
                    "web:w",
                    "s",
                    "",
                    listOf(OutgoingImageAttachment(data = "AQID")),
                    FollowUpMode.steer,
                    "stable-id",
                )
        assertEquals("m", result.messageId)
        val b = body(received())
        assertEquals("stable-id", b.str("clientMessageId"))
        assertEquals("steer", b.str("followUpBehavior"))
        assertEquals(
            setOf("type", "data", "mimeType"),
            b.getValue("attachments").jsonArray.single().jsonObject.keys,
        )
    }

    @Test
    fun getRetriesTransientFailureOnce() = runBlocking {
        val attempts = AtomicInteger()
        val transport =
            HappyClawApiClient.defaultClient
                .newBuilder()
                .addInterceptor { chain ->
                    if (attempts.incrementAndGet() == 1) throw SocketTimeoutException("test")
                    chain.proceed(chain.request())
                }
                .build()
        enqueue("""{"initialized":true}""")
        assertTrue(client(transport = transport).authStatus().initialized)
        assertEquals(2, attempts.get())
    }

    @Test
    fun sendRetryReusesIdempotencyKey() = runBlocking {
        val attempts = AtomicInteger()
        val bodies = mutableListOf<String>()
        val transport =
            HappyClawApiClient.defaultClient
                .newBuilder()
                .addInterceptor { chain ->
                    val buffer = Buffer()
                    chain.request().body!!.writeTo(buffer)
                    bodies.add(buffer.readUtf8())
                    if (attempts.incrementAndGet() == 1) throw SocketTimeoutException("test")
                    chain.proceed(chain.request())
                }
                .build()
        enqueue("""{"messageId":"m"}""")
        client(transport = transport).sendMessage("web:w", "s", "hello")
        assertEquals(2, bodies.size)
        assertEquals(bodies[0], bodies[1])
        assertTrue(
            HappyClawJson.parseToJsonElement(bodies[0])
                .jsonObject
                .str("clientMessageId")!!
                .isNotEmpty()
        )
    }

    @Test
    fun evictionForcesTheNextWriteOntoAFreshConnection() = runBlocking {
        val pool = ConnectionPool()
        val transport = HappyClawApiClient.defaultClient.newBuilder().connectionPool(pool).build()
        val api = client(transport = transport)
        api.evictIdleConnections() // Empty pool on first use.
        repeat(2) { enqueue("""{"user":$user}""") }
        enqueue()
        api.me()
        api.me()
        assertEquals(0, received().sequenceNumber)
        assertEquals(1, received().sequenceNumber)
        assertEquals(1, pool.idleConnectionCount())

        api.evictIdleConnections()
        assertEquals(0, pool.connectionCount())
        api.logout()
        val write = received()
        assertEquals("POST", write.method)
        assertEquals(0, write.sequenceNumber)
        assertEquals("Bearer tok.sig", write.getHeader("Authorization"))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun ordinaryWritesNeverRetry() = runBlocking {
        val attempts = AtomicInteger()
        val transport =
            HappyClawApiClient.defaultClient
                .newBuilder()
                .addInterceptor {
                    attempts.incrementAndGet()
                    throw SocketTimeoutException("test")
                }
                .build()
        expectFailure<SocketTimeoutException> {
            client(transport = transport).createWorkspace("New")
        }
        assertEquals(1, attempts.get())
    }

    @Test
    fun inFlightCoalescingAndReadThroughCache() = runBlocking {
        server.enqueue(json(groups).setBodyDelay(150, TimeUnit.MILLISECONDS))
        val c = client(cache = true)
        val results = coroutineScope { (1..12).map { async { c.fetchWorkspaces() } }.awaitAll() }
        assertEquals(12, results.size)
        assertTrue(results.all { it.size == 1 })
        c.fetchWorkspaces()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun cacheTtlAndWriteInvalidation() = runBlocking {
        var now = 0L
        val c = client(cache = true, clock = { now })
        enqueue(groups)
        c.fetchWorkspaces()
        now = 2999
        c.fetchWorkspaces()
        assertEquals(1, server.requestCount)
        now = 3000
        enqueue(groups)
        c.fetchWorkspaces()
        assertEquals(2, server.requestCount)
        enqueue()
        c.renameWorkspace("web:home", "Changed")
        enqueue(groups)
        c.fetchWorkspaces()
        assertEquals(4, server.requestCount)
    }

    @Test
    fun etag304ReusesSnapshotEvenWhenTtlDisabled() = runBlocking {
        server.enqueue(json(groups).setHeader("ETag", "W/\"v1\""))
        server.enqueue(MockResponse().setResponseCode(304))
        val c = client()
        assertEquals(c.fetchWorkspaces(), c.fetchWorkspaces())
        assertNull(received().getHeader("If-None-Match"))
        assertEquals("W/\"v1\"", received().getHeader("If-None-Match"))
    }

    @Test
    fun authSwitchCannotReuseCachedData() = runBlocking {
        val c = client(cache = true)
        enqueue(groups)
        c.fetchWorkspaces()
        c.setSessionToken("second")
        enqueue("""{"groups":{}}""")
        assertTrue(c.fetchWorkspaces().isEmpty())
        received()
        assertEquals("Bearer second", received().getHeader("Authorization"))
    }

    @Test
    fun mutationPreventsStaleInflightCacheRepopulation() = runBlocking {
        val c = client(cache = true)
        server.enqueue(json(groups).setBodyDelay(250, TimeUnit.MILLISECONDS))
        enqueue()
        enqueue("""{"groups":{}}""")
        val old = async(start = CoroutineStart.UNDISPATCHED) { c.fetchWorkspaces() }
        received()
        c.renameWorkspace("web:home", "new")
        old.await()
        assertTrue(c.fetchWorkspaces().isEmpty())
        assertEquals(3, server.requestCount)
    }

    @Test
    fun hydrationRequiresMessagesAndDecodesAllFields() = runBlocking {
        enqueue(
            """{"messages":[],"modelSelection":{"default":{"source":"agent","modelConfigId":"c","model":"claude"},"options":[{"id":"c","name":"Relay","kind":"third_party","model":"claude"}]},"followUps":[{"id":"q"}],"contextUsage":{"percentage":16}}"""
        )
        enqueue()
        val c = client()
        val h = c.fetchSessionHydration("web:home", "s")
        assertEquals("claude", h.modelSelection?.effectiveModel)
        assertEquals(16.0, h.contextUsage?.percentage)
        assertEquals("q", h.followUps.single().id)
        val req = received()
        assertEquals("/api/groups/web%3Ahome/sessions/s/hydrate?limit=50", req.path)
        expectFailure<HappyClawApiError.DecodingError> { c.fetchSessionHydration("web:home", "s") }
        Unit
    }

    @Test
    fun modelResetEncodesExplicitNulls() = runBlocking {
        enqueue("""{"options":[]}""")
        client().updateModelSelection("web:w", "s", null, null)
        val req = received()
        assertEquals("PUT", req.method)
        val b = body(req)
        for (key in listOf("modelConfigId", "model", "effort")) assertEquals(JsonNull, b[key])
    }

    @Test
    fun modelConnectionsPreservePinnedRelayAndCodexEfforts() = runBlocking {
        enqueue(
            """{"selectedModelConfigId":"relay","selectedModel":"pinned","options":[{"id":"relay","name":"团队中转","kind":"third_party","models":[{"id":"listed","effortsSource":"none"}]},{"id":"codex","kind":"codex","codex":{"needsReauth":true,"defaultEffort":"high","models":[{"value":"gpt","efforts":["high","xhigh"]}]}}]}"""
        )
        val s = client().fetchModelSelection("web:w", "s")
        assertEquals(listOf("pinned", "", "listed"), s.connections[0].models.map { it.model })
        assertEquals(listOf("low", "medium", "high", "max"), s.connections[0].models.last().efforts)
        assertTrue(s.connections[1].needsReauth)
        assertFalse(s.connections[1].usable)
        assertEquals(listOf("high", "xhigh"), s.connections[1].models.single().efforts)
    }

    @Test
    fun uploadAndOriginalAttachment() = runBlocking {
        enqueue("""{"files":[{"name":"spec.txt","path":"docs/spec.txt","size":12}]}""")
        server.enqueue(MockResponse().setBody(Buffer().write(byteArrayOf(1, 2, 3))))
        val c = client()
        assertEquals(
            "docs/spec.txt",
            c.uploadWorkspaceFile(
                    "web:w",
                    "spec.txt",
                    "hello world!".toByteArray(),
                    "text/plain",
                    "docs",
                )
                .single()
                .path,
        )
        val req = received()
        assertTrue(req.getHeader("Content-Type")!!.startsWith("multipart/form-data; boundary="))
        val text = req.body.readUtf8()
        assertTrue(text.contains("name=\"files\"; filename=\"spec.txt\""))
        assertTrue(text.contains("name=\"path\""))
        assertTrue(text.contains("hello world!"))
        assertArrayEquals(byteArrayOf(1, 2, 3), c.fetchOriginalAttachment("web:w#agent:s", "m", 0))
        assertEquals(
            "/api/groups/web%3Aw%23agent%3As/messages/m/attachments/0/original",
            received().path,
        )
    }

    @Test
    fun followUpActionsAndHistoricalTrace() = runBlocking {
        enqueue("""{"items":[{"id":"fu-1","content":"排队消息 1"}]}""")
        enqueue("""{"ok":true}""")
        enqueue(
            """{"turn_id":"turn-77","thinking":"**复盘日志**","thinking_duration_ms":950,"steps":[{"id":"tool","kind":"tool","at":1000,"status":"done","toolName":"Read"}]}"""
        )
        val c = client()
        assertEquals("fu-1", c.fetchFollowUps("web:w#agent:s").single().id)
        assertEquals("web:w#agent:s", received().requestUrl!!.queryParameter("chatJid"))
        assertTrue(c.actOnFollowUp("web:w#agent:s", "fu-1", FollowUpQueueAction.steer, "run-42").ok)
        val b = body(received())
        assertEquals("steer", b.str("action"))
        assertEquals("run-42", b.str("expectedRunId"))
        val trace = c.fetchTurnTrace("web:w#agent:s", "turn-77")
        assertEquals(2, trace.resolvedSteps.size)
        assertEquals("复盘日志", trace.resolvedSteps.first().title)
    }

    @Test
    fun pairingCodeRedemption() = runBlocking {
        enqueue("""{"user":$user,"session_token":"paired.sig"}""")
        val c = client(token = null)
        assertEquals("paired.sig", c.redeemPairingCode("one-time-code", "Android").sessionToken)
        val req = received()
        assertEquals("/api/auth/pair-codes/redeem", req.path)
        assertEquals(NATIVE_CLIENT_HEADER_VALUE, req.getHeader("X-HappyClaw-Client"))
        assertEquals("Android", body(req).str("device_name"))
    }

    @Test
    fun serverProbeDistinguishesSpaFromAppleBridge() = runBlocking {
        enqueue("""{"initialized":true}""")
        server.enqueue(MockResponse().setBody("<html>SPA</html>"))
        val c = client()
        val stock = c.probeServer()
        assertTrue(stock.reachable)
        assertFalse(stock.supportsApplePasskeyBridge)
        enqueue("""{"initialized":true}""")
        server.enqueue(MockResponse().setBody("navigator.credentials.get"))
        assertTrue(c.probeServer().supportsApplePasskeyBridge)
    }

    @Test
    fun malformedResponseRootsAreDecodingErrors() = runBlocking {
        enqueue("[]")
        enqueue("not-json")
        enqueue("{}")
        val c = client()
        expectFailure<HappyClawApiError.DecodingError> { c.me() }
        expectFailure<HappyClawApiError.DecodingError> { c.login("a", "b") }
        expectFailure<HappyClawApiError.DecodingError> { c.fetchWorkspaces() }
        Unit
    }
}
