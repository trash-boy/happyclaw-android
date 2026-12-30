package io.happyclaw.kit

import java.io.IOException
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import okhttp3.*
import okhttp3.mockwebserver.*
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test

class HappyClawWebSocketTest {
    @Test
    fun unauthorizedHandshakeEndsFlowWithoutReconnecting() = runBlocking {
        val server = MockWebServer()
        server.start()
        val socket = HappyClawWebSocketClient(server.url("/").toString(), "expired")
        try {
            server.enqueue(MockResponse().setResponseCode(401))
            try {
                withTimeout(5000) { socket.events().collect() }
                fail("Expected an unauthorized handshake")
            } catch (_: HappyClawApiError.Unauthorized) {
                assertEquals(1, server.requestCount)
            }
        } finally { socket.close(); server.shutdown() }
    }

    private fun parse(raw: String) = HappyClawWebSocketClient.parseFrame(raw)

    @Test
    fun standardFrames() {
        val jid = "web:w1#agent:s1"
        assertEquals(
            HappyClawSocketEvent.AgentReply(jid, "done", "r1"),
            parse("""{"type":"agent_reply","chatJid":"$jid","text":"done","runId":"r1"}"""),
        )
        assertEquals(
            HappyClawSocketEvent.RunStarted(jid, "r1"),
            parse("""{"type":"run_started","chatJid":"$jid","runId":"r1"}"""),
        )
        assertEquals(
            HappyClawSocketEvent.RunFinished(jid, "r1"),
            parse("""{"type":"run_finished","chatJid":"$jid","runId":"r1"}"""),
        )
        assertEquals(
            HappyClawSocketEvent.AgentError(jid, "rate limited"),
            parse("""{"type":"agent_error","chatJid":"$jid","error":"rate limited"}"""),
        )
    }

    @Test
    fun newMessagePreservesOptionalClientMessageId() {
        for (field in listOf("", ",\"client_message_id\":null", ",\"client_message_id\":\"retry-id\"")) {
            val message = """{"id":"server-id","chat_jid":"web:w#agent:s","sender":"u","sender_name":"User","timestamp":"now"$field}"""
            val event = parse("""{"type":"new_message","message":$message}""") as HappyClawSocketEvent.NewMessage
            val expected = if ("retry-id" in field) "retry-id" else null
            assertEquals(expected, event.message.clientMessageId)
            val encoded = HappyClawJson.encodeToString(ChatMessage.serializer(), event.message)
            assertEquals(event.message, HappyClawJson.decodeFromString(ChatMessage.serializer(), encoded))
            if (expected != null) assertTrue(encoded.contains("\"client_message_id\":\"retry-id\""))
        }
    }

    @Test
    fun newMessageRuntimeJidResolution() {
        val message =
            """{"id":"m","chat_jid":"web:w1","sender":"u","sender_name":"Alice","content":"hello","timestamp":"2026-12-05T08:00:00Z","is_from_me":false}"""
        val event =
            parse("""{"type":"new_message","chatJid":"web:w1","agentId":"s1","message":$message}""")
                as HappyClawSocketEvent.NewMessage
        assertEquals("web:w1#agent:s1", event.chatJid)
        assertEquals("hello", event.message.content)
        val msgRuntime = message.replace("web:w1", "web:w1#agent:s2")
        assertEquals(
            "web:w1#agent:s2",
            (parse("""{"type":"new_message","chatJid":"web:w1","message":$msgRuntime}""")
                    as HappyClawSocketEvent.NewMessage)
                .chatJid,
        )
    }

    @Test
    fun deletedAndTraceUseMessageRuntimeJid() {
        assertEquals(
            HappyClawSocketEvent.MessageDeleted("web:w1#agent:s2", "m"),
            parse(
                """{"type":"message_deleted","chatJid":"web:w1","messageChatJid":"web:w1#agent:s2","messageId":"m"}"""
            ),
        )
        assertEquals(
            HappyClawSocketEvent.MessageTrace("web:w1#agent:s2", "m", "t"),
            parse(
                """{"type":"message_trace","chatJid":"web:w1","messageChatJid":"web:w1#agent:s2","messageId":"m","turnId":"t"}"""
            ),
        )
        assertNull(parse("""{"type":"message_trace","chatJid":"web:w1","messageId":"m"}"""))
    }

    @Test
    fun askUserQuestionParsing() {
        val event =
            parse(
                """{"type":"stream_event","chatJid":"web:main","agentId":"s1","event":{"eventType":"tool_use_start","toolName":"AskUserQuestion","toolInput":{"questions":[{"question":"  选择部署策略？  ","options":[{"label":"独立仓库","description":"推荐，与主仓解耦"},{"label":"放进 fork","description":"同仓维护"}]}]}}}"""
            )
                as HappyClawSocketEvent.StreamEvent
        assertEquals("web:main#agent:s1", event.chatJid)
        assertEquals("选择部署策略？", event.payload.questions!!.single().question)
        assertEquals(listOf("独立仓库", "放进 fork"), event.payload.questions.single().options)
    }

    @Test
    fun questionLimitsAndStringOptions() {
        val options = (1..12).joinToString(",") { "\"option$it\"" }
        val questions =
            (1..5).joinToString(",") {
                """{"question":"Question$it","multiSelect":true,"options":[$options]}"""
            }
        val event =
            parse(
                """{"type":"stream_event","event":{"eventType":"tool_use_start","toolInput":{"questions":[$questions]}}}"""
            )
                as HappyClawSocketEvent.StreamEvent
        assertEquals(4, event.payload.questions!!.size)
        assertEquals(10, event.payload.questions.first().options.size)
        assertTrue(event.payload.questions.first().multiSelect)
    }

    @Test
    fun activeRunAndStreamSnapshots() {
        val active =
            parse(
                """{"type":"active_run_snapshot","runs":[{"chatJid":"web:w1#agent:s2","runId":"r-7","startedAt":"2026-12-06T01:00:00Z","phase":"running"},{}],"queuedChatJids":["web:w1#agent:s3"]}"""
            )
                as HappyClawSocketEvent.ActiveRunSnapshot
        assertEquals(1, active.runs.size)
        assertEquals("r-7", active.runs.single().runId)
        assertEquals(listOf("web:w1#agent:s3"), active.queuedChatJids)
        val event =
            parse(
                """{"type":"stream_snapshot","chat_jid":"web:w1","agentId":"s2","runId":"r-7","snapshot":{"partialText":"正在输出","thinkingText":"**思考中**","thinkingDurationMs":2300,"thinkingStartedAt":1000,"isThinking":true,"activeTools":[{"toolName":"Bash","toolInputSummary":"git status"},{}],"progress":[{"text":"执行步骤 1"}]}}"""
            )
                as HappyClawSocketEvent.StreamSnapshot
        assertEquals("web:w1#agent:s2", event.chatJid)
        assertEquals("正在输出", event.snapshot.partialText)
        assertEquals(1000.0, event.snapshot.thinkingStartedAt)
        assertTrue(event.snapshot.isThinking)
        assertEquals("Bash", event.snapshot.activeTools.single().toolUseId)
        assertEquals(listOf("执行步骤 1"), event.snapshot.progress)
    }

    @Test
    fun followUpUpdateAndTransition() {
        val event =
            parse(
                """{"type":"follow_up_update","chatJid":"web:w1#agent:s2","items":[{"id":"fu-1","content":"继续","delivery_status":"queued","queue_position":1}],"transition":{"id":"fu-1","delivery_status":"queued","delivery_run_id":"run-1","delivery_updated_at":"2026-12-06T01:02:00Z"}}"""
            )
                as HappyClawSocketEvent.FollowUpUpdate
        assertEquals("fu-1", event.items.single().id)
        assertEquals("queued", event.transition!!.deliveryStatus)
        val invalid =
            parse("""{"type":"follow_up_update","chatJid":"web:w1","items":[{}],"transition":{}}""")
                as HappyClawSocketEvent.FollowUpUpdate
        assertTrue(invalid.items.isEmpty())
        assertNull(invalid.transition)
    }

    @Test
    fun sequenceAndResumeAck() {
        val ack =
            """{"type":"ws_resume_ack","afterSeq":12,"latestSeq":15,"replayed":3,"gap":false}"""
        assertEquals(15, HappyClawWebSocketClient.extractSequence(ack))
        assertEquals(HappyClawSocketEvent.Resumed(3, false), parse(ack))
        assertEquals(7, HappyClawWebSocketClient.extractSequence("""{"seq":7}"""))
        assertNull(HappyClawWebSocketClient.extractSequence("""{"seq":0}"""))
    }

    @Test fun oneParseYieldsBothCursorAndEventAndCancellationEscapes() {
        var parses = 0
        val raw = """{"seq":42,"type":"run_finished","chatJid":"ws"}"""
        val frame = HappyClawWebSocketClient.decodeFrame(raw) { parses++; HappyClawJson.parseToJsonElement(it) }
        assertEquals(1, parses)
        assertEquals(42, frame?.sequence)
        assertEquals(HappyClawSocketEvent.RunFinished("ws", null), frame?.event)
        assertNull(HappyClawWebSocketClient.decodeFrame("[]"))
        assertNull(HappyClawWebSocketClient.decodeFrame("""{"seq":7,"type":"credential_login"}"""))
        assertEquals(0, HappyClawWebSocketClient.decodeFrame("""{"type":"ws_resume_ack","latestSeq":0}""")?.sequence)
        assertThrows(CancellationException::class.java) {
            HappyClawWebSocketClient.decodeFrame(raw) { throw CancellationException() }
        }
    }

    @Test fun blockedCollectorDrainsCriticalFramesBeforeIncrementalResume() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val count = HappyClawWebSocketClient.FRAME_CAPACITY + 4
            val sent = CompletableDeferred<Unit>()
            server.enqueue(upgrade { socket ->
                for (seq in 1..count) socket.send("""{"seq":$seq,"type":"run_started","runId":"$seq"}""")
                socket.send("""{"type":"credential_login","appId":"a","sessionId":"s","event":{"type":"done","seq":1}}""")
                socket.send("""{"type":"work_item_updated","item":{"id":"w","stage":"approval"}}""")
                socket.send("""{"type":"message_deleted","messageId":"m","chatJid":"ws"}""".encodeUtf8())
                socket.send("""{"seq":99,"type":"run_finished","chatJid":"ws"}""")
                sent.complete(Unit)
            })
            server.enqueue(upgrade { it.send("""{"type":"ws_resume_ack","latestSeq":0,"replayed":0}""") })
            HappyClawWebSocketClient(server.url("/").toString(), "t", sleep = { fail("Backlog entered backoff") }).use { client ->
                val events = withTimeout(8_000) {
                    client.events().onEach { if (it == HappyClawSocketEvent.Connected && server.requestCount == 1) {
                        sent.await(); delay(650)
                    } }.take(count + 8).toList()
                }
                assertEquals((1..count).map(Int::toString), events.filterIsInstance<HappyClawSocketEvent.RunStarted>().map { it.runId })
                assertTrue(events[count + 1] is HappyClawSocketEvent.CredentialLogin)
                assertTrue((events[count + 2] as HappyClawSocketEvent.WorkItemUpdated).item.needsApproval)
                assertEquals(HappyClawSocketEvent.MessageDeleted("ws", "m"), events[count + 3])
                assertEquals(HappyClawSocketEvent.RunFinished("ws", null), events[count + 4])
                assertEquals(HappyClawSocketEvent.Resumed(0, true), events.last())
                assertEquals("/ws", server.takeRequest().path)
                assertEquals("/ws?afterSeq=99", server.takeRequest().path)
            }
        }
    }

    @Test fun cancellingWithAFullQueueUnblocksTheSocketReader() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(upgrade { socket -> repeat(128) { socket.send("""{"type":"run_started"}""") } })
            HappyClawWebSocketClient(server.url("/").toString(), "t").use { client ->
                withTimeout(5_000) {
                    val first = client.events().onEach { delay(400) }.first()
                    assertEquals(HappyClawSocketEvent.Connected, first)
                }
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun ignoresInvalidAndUnknownFrames() {
        for (raw in
            listOf(
                "not-json",
                "[]",
                "{}",
                """{"type":"pong"}""",
                """{"type":"stream_event"}""",
                """{"type":"new_message","message":{}}""",
                """{"type":"stream_snapshot","snapshot":{}}""",
            )) assertNull(parse(raw))
    }

    @Test
    fun failedHandshakesEscalateWithoutConnected() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            repeat(3) { s.enqueue(MockResponse().setResponseCode(503)) }
            s.enqueue(upgrade { it.send("""{"type":"run_started","chatJid":"web:w"}""") })
            val delays = mutableListOf<Long>()
            HappyClawWebSocketClient(s.url("/").toString(), "token", sleep = { delays.add(it) })
                .use { c ->
                    val events = withTimeout(5000) { c.events().take(5).toList() }
                    assertEquals(listOf(1000L, 2000L, 4000L), delays)
                    assertTrue(events.take(3).all { it is HappyClawSocketEvent.Disconnected })
                    assertEquals(HappyClawSocketEvent.Connected, events[3])
                    assertTrue(events[4] is HappyClawSocketEvent.RunStarted)
                }
        }
    }

    private fun upgrade(action: (WebSocket) -> Unit = {}) =
        MockResponse()
            .withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        action(webSocket)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                }
            )

    @Test
    fun binaryFramesAuthBasePathAndSequenceResume() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(
                upgrade {
                    it.send(
                        """{"type":"ws_resume_ack","latestSeq":15,"replayed":3,"gap":false}"""
                            .encodeUtf8()
                    )
                    it.close(1000, "reconnect")
                }
            )
            s.enqueue(upgrade { it.send("""{"type":"run_finished","chatJid":"web:w"}""") })
            HappyClawWebSocketClient(s.url("/proxy/").toString(), "bearer.sig", sleep = {}).use { c
                ->
                val events = withTimeout(5000) { c.events().take(5).toList() }
                assertTrue(events[1] is HappyClawSocketEvent.Resumed)
                assertTrue(events.last() is HappyClawSocketEvent.RunFinished)
                val first = s.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("/proxy/ws", first.path)
                assertEquals("Bearer bearer.sig", first.getHeader("Authorization"))
                assertNull(first.getHeader("Cookie"))
                assertEquals("/proxy/ws?afterSeq=15", s.takeRequest(2, TimeUnit.SECONDS)!!.path)
            }
        }
    }

    @Test
    fun shortLivedHandshakesKeepBackoff() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            repeat(3) { s.enqueue(upgrade { it.close(1000, "short") }) }
            s.enqueue(upgrade { it.send("""{"type":"run_started"}""") })
            val delays = mutableListOf<Long>()
            HappyClawWebSocketClient(s.url("/").toString(), "t", sleep = { delays.add(it) }).use { c
                ->
                withTimeout(5000) { c.events().take(8).toList() }
                assertEquals(listOf(1000L, 2000L, 4000L), delays)
            }
        }
    }

    @Test
    fun firstFrameResetsBackoff() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(MockResponse().setResponseCode(503))
            s.enqueue(
                upgrade {
                    it.send("""{"type":"run_started"}""")
                    it.close(1000, "end")
                }
            )
            s.enqueue(upgrade { it.send("""{"type":"run_finished"}""") })
            val delays = mutableListOf<Long>()
            HappyClawWebSocketClient(s.url("/").toString(), "t", sleep = { delays.add(it) }).use { c
                ->
                withTimeout(5000) { c.events().take(6).toList() }
                assertEquals(listOf(1000L, 1000L), delays)
            }
        }
    }

    @Test
    fun disconnectCancelsBackoffAndForceDuringBackoffIsIgnored() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(MockResponse().setResponseCode(503))
            val sleeping = CompletableDeferred<Unit>()
            var sleepCancelled = false
            HappyClawWebSocketClient(
                    s.url("/").toString(),
                    "t",
                    sleep = {
                        sleeping.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            sleepCancelled = true
                        }
                    },
                )
                .use { c ->
                    val job = launch { c.events().collect() }
                    withTimeout(5000) { sleeping.await() }
                    c.forceReconnect()
                    yield()
                    assertFalse(sleepCancelled)
                    assertEquals(1, s.requestCount)
                    c.disconnect()
                    withTimeout(2000) { job.join() }
                    assertTrue(sleepCancelled)
                }
        }
    }

    @Test
    fun forceReconnectCancelsStalledHandshakeWithoutWaitingForFailureCallback() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            s.enqueue(upgrade())
            val cancelled = CompletableDeferred<Boolean>()
            val releaseFailure = CountDownLatch(1)
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                try {
                    chain.proceed(chain.request())
                } catch (failure: IOException) {
                    // Hold onFailure until the replacement connects, like a slow route teardown.
                    cancelled.complete(chain.call().isCanceled())
                    releaseFailure.await(10, TimeUnit.SECONDS)
                    throw failure
                }
            }.build()
            HappyClawWebSocketClient(
                    s.url("/").toString(),
                    "t",
                    client = http,
                    sleep = { fail("Forced handshake retry entered backoff") },
                )
                .use { c ->
                    val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
                    val job = launch { c.events().collect { events.send(it) } }
                    try {
                        val request = withContext(Dispatchers.IO) { s.takeRequest(5, TimeUnit.SECONDS) }
                        assertEquals("/ws", request?.path)
                        c.forceReconnect()
                        withTimeout(5000) {
                            assertTrue(cancelled.await())
                            assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                            assertEquals(HappyClawSocketEvent.Connected, events.receive())
                        }
                        assertEquals(2, s.requestCount)
                    } finally {
                        releaseFailure.countDown()
                        job.cancelAndJoin()
                    }
                }
        }
    }

    @Test
    fun forceDuringBackoffDoesNotThrottleNextHandshakeRetry() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(MockResponse().setResponseCode(503))
            s.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            s.enqueue(upgrade())
            val sleeping = CompletableDeferred<Unit>()
            HappyClawWebSocketClient(
                    s.url("/").toString(),
                    "t",
                    sleep = {
                        sleeping.complete(Unit)
                        awaitCancellation()
                    },
                    clock = { 0L },
                )
                .use { c ->
                    val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
                    val job = launch { c.events().collect { events.send(it) } }
                    withTimeout(5000) {
                        assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                        sleeping.await()
                        c.forceReconnect()
                        c.redialNow()
                        withContext(Dispatchers.IO) {
                            repeat(2) { assertNotNull(s.takeRequest(2, TimeUnit.SECONDS)) }
                        }
                        c.forceReconnect()
                        assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                        assertEquals(HappyClawSocketEvent.Connected, events.receive())
                    }
                    assertEquals(3, s.requestCount)
                    c.disconnect()
                    job.join()
                }
        }
    }

    @Test
    fun reconnectWakesBackoffOnceWithoutThrottlingTheNextForce() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(MockResponse().setResponseCode(503))
            repeat(2) { s.enqueue(upgrade()) }
            // Wait until the 503 callback has returned and the unconfined loop is suspended.
            val firstCallFinished = CompletableDeferred<Unit>()
            val http = OkHttpClient()
            http.dispatcher.idleCallback = Runnable { firstCallFinished.complete(Unit) }
            val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
            HappyClawWebSocketClient(
                    s.url("/").toString(),
                    "t",
                    client = http,
                    sleep = { awaitCancellation() },
                    clock = { 0L },
                )
                .use { c ->
                    // Like Main.immediate, cancellation can start the next handshake inline.
                    val job = launch(Dispatchers.Unconfined) { c.events().collect { events.send(it) } }
                    try {
                        withTimeout(5000) {
                            assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                            firstCallFinished.await()
                            c.reconnect()
                            assertEquals(HappyClawSocketEvent.Connected, events.receive())
                            assertEquals(2, s.requestCount)

                            // No clock advance. Waking the sleeper must leave the force window free.
                            c.reconnect()
                            assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                            assertEquals(HappyClawSocketEvent.Connected, events.receive())
                            assertEquals(3, s.requestCount)
                        }
                    } finally {
                        job.cancelAndJoin()
                    }
                }
        }
    }

    @Test
    fun reconnectInsideDisconnectedCallbackDoesNotThrottleNextForce() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(MockResponse().setResponseCode(503))
            repeat(2) { s.enqueue(upgrade()) }
            val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
            var retriedOnInitialDisconnect = false
            HappyClawWebSocketClient(
                    s.url("/").toString(),
                    "t",
                    sleep = { fail("Immediate reconnect from Disconnected callback entered backoff") },
                    clock = { 0L },
                )
                .use { c ->
                    val job = launch(Dispatchers.Unconfined) {
                        c.events().collect { event ->
                            if (event is HappyClawSocketEvent.Disconnected && !retriedOnInitialDisconnect) {
                                retriedOnInitialDisconnect = true
                                c.reconnect()
                            }
                            events.send(event)
                        }
                    }
                    try {
                        withTimeout(5000) {
                            assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                            assertEquals(HappyClawSocketEvent.Connected, events.receive())
                            assertEquals(2, s.requestCount)

                            // Same clock tick: inline reconnect on Disconnected must not consume the force window.
                            c.reconnect()
                            assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                            assertEquals(HappyClawSocketEvent.Connected, events.receive())
                            assertEquals(3, s.requestCount)
                        }
                    } finally {
                        job.cancelAndJoin()
                    }
                }
        }
    }

    @Test
    fun reconnectInterruptsHandshakeAndResetsAccumulatedBackoff() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            repeat(2) { s.enqueue(MockResponse().setResponseCode(503)) }
            s.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            s.enqueue(MockResponse().setResponseCode(503))
            s.enqueue(upgrade())
            val delays = mutableListOf<Long>()
            val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
            HappyClawWebSocketClient(s.url("/").toString(), "t", sleep = { delays.add(it) })
                .use { c ->
                    val job = launch { c.events().collect { events.send(it) } }
                    try {
                        withTimeout(5000) {
                            withContext(Dispatchers.IO) {
                                repeat(3) { assertNotNull(s.takeRequest(2, TimeUnit.SECONDS)) }
                            }
                            c.reconnect()
                            repeat(4) { assertTrue(events.receive() is HappyClawSocketEvent.Disconnected) }
                            assertEquals(HappyClawSocketEvent.Connected, events.receive())
                        }
                        assertEquals(listOf(1000L, 2000L, 1000L), delays)
                        assertEquals(5, s.requestCount)
                    } finally {
                        job.cancelAndJoin()
                    }
                }
        }
    }

    @Test
    fun forceReconnectSkipsBackoffAndIsThrottled() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            repeat(3) { s.enqueue(upgrade()) }
            var now = 0L
            val delays = mutableListOf<Long>()
            val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
            HappyClawWebSocketClient(
                    s.url("/").toString(),
                    "t",
                    sleep = { delays.add(it) },
                    clock = { now },
                )
                .use { c ->
                    val job = launch { c.events().collect { events.send(it) } }
                    withTimeout(5000) {
                        assertEquals(HappyClawSocketEvent.Connected, events.receive())
                        c.forceReconnect()
                        assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                        assertEquals(HappyClawSocketEvent.Connected, events.receive())
                    }
                    now = 100
                    c.forceReconnect()
                    assertNull(withTimeoutOrNull(100) { events.receive() })
                    assertEquals(2, s.requestCount)
                    now = 2500
                    c.forceReconnect()
                    withTimeout(5000) {
                        assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                        assertEquals(HappyClawSocketEvent.Connected, events.receive())
                    }
                    assertTrue(delays.isEmpty())
                    c.disconnect()
                    job.join()
                }
        }
    }

    @Test
    fun redialNowWakesSleepingBackoffImmediately() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            s.enqueue(MockResponse().setResponseCode(503))
            s.enqueue(upgrade())
            val sleeping = CompletableDeferred<Unit>()
            val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
            var now = 0L
            HappyClawWebSocketClient(
                    s.url("/").toString(),
                    "t",
                    sleep = {
                        sleeping.complete(Unit)
                        awaitCancellation()
                    },
                    clock = { now },
                )
                .use { c ->
                    val job = launch { c.events().collect { events.send(it) } }
                    withTimeout(5000) {
                        assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                        sleeping.await()
                        now = 1000L
                        c.redialNow()
                        assertEquals(HappyClawSocketEvent.Connected, events.receive())
                    }
                    assertEquals(2, s.requestCount)
                    c.disconnect()
                    job.join()
                }
        }
    }

    @Test
    fun healthySessionDropReconnectsWithoutInitialBackoff() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            var now = 1_000L
            val serverSocket = CompletableDeferred<WebSocket>()
            s.enqueue(upgrade { serverSocket.complete(it) })
            s.enqueue(upgrade())
            val delays = mutableListOf<Long>()
            val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
            HappyClawWebSocketClient(
                    s.url("/").toString(),
                    "t",
                    sleep = { delays.add(it) },
                    clock = { now },
                )
                .use { c ->
                    val job = launch { c.events().collect { events.send(it) } }
                    withTimeout(5000) {
                        assertEquals(HappyClawSocketEvent.Connected, events.receive())
                        now = 10_000L
                        serverSocket.await().close(1000, "tunnel")
                        assertTrue(events.receive() is HappyClawSocketEvent.Disconnected)
                        assertEquals(HappyClawSocketEvent.Connected, events.receive())
                    }
                    assertTrue(delays.isEmpty())
                    c.disconnect()
                    job.join()
                }
        }
    }

    @Test
    fun redialDuringHandshakeResetsAccumulatedBackoff() = runBlocking {
        MockWebServer().use { s ->
            val delays = mutableListOf<Long>()
            val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
            var now = 0L
            lateinit var client: HappyClawWebSocketClient
            var attempts = 0
            s.dispatcher =
                object : okhttp3.mockwebserver.Dispatcher() {
                    override fun dispatch(
                        request: okhttp3.mockwebserver.RecordedRequest
                    ): MockResponse {
                        attempts++
                        return when (attempts) {
                            1, 2, 4 -> MockResponse().setResponseCode(503)
                            3 -> {
                                // Redial arrives while the 3rd handshake is in flight (not during sleep).
                                now += 1000L
                                client.redialNow()
                                MockResponse().setResponseCode(503)
                            }
                            else -> upgrade()
                        }
                    }
                }
            s.start()
            client =
                HappyClawWebSocketClient(
                    s.url("/").toString(),
                    "t",
                    sleep = { ms -> delays.add(ms) },
                    clock = { now },
                )
            client.use { c ->
                val job = launch { c.events().collect { events.send(it) } }
                withTimeout(5000) {
                    while (events.receive() != HappyClawSocketEvent.Connected) Unit
                }
                // Attempts 1 & 2 sleep 1s & 2s; attempt 3 skips sleep and resets backoff to 1s;
                // attempt 4 sleeps 1s (not 4s) before attempt 5 connects.
                assertEquals(listOf(1000L, 2000L, 1000L), delays)
                c.disconnect()
                job.join()
            }
        }
    }

    @Test
    fun redialDuringShortSuccessfulHandshakeStillResetsBackoff() = runBlocking {
        MockWebServer().use { s ->
            val delays = mutableListOf<Long>()
            val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
            var now = 0L
            lateinit var client: HappyClawWebSocketClient
            var attempts = 0
            s.dispatcher =
                object : okhttp3.mockwebserver.Dispatcher() {
                    override fun dispatch(
                        request: okhttp3.mockwebserver.RecordedRequest
                    ): MockResponse {
                        attempts++
                        return when (attempts) {
                            1, 2 -> MockResponse().setResponseCode(503)
                            3 -> {
                                // Redial arrives during a handshake that succeeds but immediately closes without frames.
                                now += 1000L
                                client.redialNow()
                                upgrade { it.close(1000, "short") }
                            }
                            else -> upgrade()
                        }
                    }
                }
            s.start()
            client =
                HappyClawWebSocketClient(
                    s.url("/").toString(),
                    "t",
                    sleep = { ms -> delays.add(ms) },
                    clock = { now },
                )
            client.use { c ->
                val job = launch { c.events().collect { events.send(it) } }
                withTimeout(5000) {
                    var connectedCount = 0
                    while (connectedCount < 2) {
                        if (events.receive() == HappyClawSocketEvent.Connected) connectedCount++
                    }
                }
                // Backoff reset through Frame.Open so the drop after attempt 3 sleeps 1s (not 4s).
                assertEquals(listOf(1000L, 2000L, 1000L), delays)
                c.disconnect()
                job.join()
            }
        }
    }

    @Test
    fun replacingCollectionClosesPreviousSocket() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            repeat(2) { s.enqueue(upgrade()) }
            HappyClawWebSocketClient(s.url("/").toString(), "cookie:happyclaw_session=signed")
                .use { c ->
                    val events = Channel<HappyClawSocketEvent>(Channel.UNLIMITED)
                    val first = launch { c.events().collect { events.send(it) } }
                    withTimeout(5000) { events.receive() }
                    val second = launch { c.events().collect { events.send(it) } }
                    withTimeout(5000) {
                        events.receive()
                        first.join()
                    }
                    assertTrue(first.isCancelled)
                    assertEquals(
                        "happyclaw_session=signed",
                        s.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Cookie"),
                    )
                    c.disconnect()
                    second.join()
                }
        }
    }

    @Test
    fun pongWatchdogFailsUnresponsivePeer() = runBlocking {
        // A real RFC 6455 peer that accepts the upgrade and deliberately never answers control
        // pings.
        ServerSocket(0).use { server ->
            val peer =
                thread(isDaemon = true) {
                    runCatching {
                        server.accept().use { socket ->
                            val reader = socket.getInputStream().bufferedReader()
                            val headers = mutableListOf<String>()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                headers.add(line)
                            }
                            val key =
                                headers
                                    .first { it.startsWith("Sec-WebSocket-Key:", true) }
                                    .substringAfter(':')
                                    .trim()
                            val accept =
                                Base64.getEncoder()
                                    .encodeToString(
                                        MessageDigest.getInstance("SHA-1")
                                            .digest(
                                                (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                                    .toByteArray()
                                            )
                                    )
                            socket
                                .getOutputStream()
                                .write(
                                    "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n"
                                        .toByteArray()
                                )
                            socket.getOutputStream().flush()
                            while (socket.getInputStream().read() != -1) {
                                /* consume without responding */
                            }
                        }
                    }
                }
            HappyClawWebSocketClient(
                    "http://localhost:${server.localPort}",
                    "t",
                    pingIntervalMillis = 50,
                )
                .use { c ->
                    val events = withTimeout(5000) { c.events().take(2).toList() }
                    assertEquals(HappyClawSocketEvent.Connected, events.first())
                    assertTrue(events.last() is HappyClawSocketEvent.Disconnected)
                }
            peer.join(1000)
        }
    }

    @Test
    fun backoffCapsAtSixteenSeconds() {
        assertEquals(
            listOf(2L, 4L, 8L, 16L, 16L),
            generateSequence(1L) { HappyClawWebSocketClient.nextBackoffSeconds(it) }
                .drop(1)
                .take(5)
                .toList(),
        )
    }
}
