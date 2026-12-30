package io.happyclaw.kit

import java.io.Closeable
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.serialization.json.*
import okhttp3.*
import okio.ByteString

/** OkHttp's pingInterval sends RFC 6455 pings and fails a socket when its pong is overdue. */
class HappyClawWebSocketClient(
    baseURL: String,
    private val sessionToken: String,
    client: OkHttpClient = HappyClawApiClient.defaultClient,
    pingIntervalMillis: Long = 20000,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) : Closeable {
    private val baseUrl = HappyClawApiClient(baseURL).use { it.baseUrl }
    private val client =
        client.newBuilder().pingInterval(pingIntervalMillis, TimeUnit.MILLISECONDS).build()
    private val lock = Any()
    private var activeSocket: ActiveSocket? = null
    private var runner: Job? = null
    private var backoffJob: Job? = null
    private var connected = false
    private var immediate = false
    private var redialRequested = false
    private var resetBackoffRequested = false
    private var lastForceReconnectAt: Long? = null
    private var lastRedialAt: Long? = null
    private var generation = 0L
    private var lastReceivedSeq = 0
    private var lastStreamId: String? = null

    /** Called under lock. Only a valid ack can replace the server's sequence space. */
    private fun advanceCursor(json: JsonObject): Boolean {
        if (json.str("type") == "ws_resume_ack") {
            val latest = (json["latestSeq"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            if (latest != null && latest >= 0) {
                val stream = (json["streamId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?.takeIf { it.isNotEmpty() }
                val changed = stream != null && lastStreamId != null && stream != lastStreamId
                val gap = changed || latest < lastReceivedSeq
                lastReceivedSeq = latest
                if (stream != null) lastStreamId = stream
                return gap
            }
        }
        json.int("seq")?.let { lastReceivedSeq = maxOf(lastReceivedSeq, it) }
        return false
    }

    private sealed interface Frame {
        data object Open : Frame

        data class Text(val text: String) : Frame

        data class End(val reason: String?, val status: Int? = null) : Frame
    }

    private class ActiveSocket(private val socket: WebSocket, private val frames: Channel<Frame>) {
        fun cancel(wakeHandshake: Boolean = false) {
            socket.cancel()
            // A stalled handshake may not deliver onFailure promptly. Wake only its own loop.
            if (wakeHandshake) frames.trySend(Frame.End(null))
        }
    }

    fun events(): Flow<HappyClawSocketEvent> =
        channelFlow {
                val ownJob = currentCoroutineContext()[Job]
                val ownGeneration =
                    synchronized(lock) {
                        runner?.cancel()
                        backoffJob?.cancel()
                        backoffJob = null
                        activeSocket?.cancel()
                        activeSocket = null
                        generation++
                        runner = ownJob
                        connected = false
                        immediate = false
                        redialRequested = false
                        resetBackoffRequested = false
                        generation
                    }
                var backoff = 1L
                try {
                    while (isActive && synchronized(lock) { generation == ownGeneration }) {
                        val frames = Channel<Frame>(Channel.UNLIMITED)
                        val url =
                            baseUrl
                                .newBuilder()
                                .encodedPath(baseUrl.encodedPath.trimEnd('/') + "/ws")
                                .apply {
                                    synchronized(lock) {
                                        if (lastReceivedSeq > 0) {
                                            addQueryParameter("afterSeq", "$lastReceivedSeq")
                                            lastStreamId?.let { addQueryParameter("streamId", it) }
                                        }
                                    }
                                }
                                .build()
                        val request =
                            Request.Builder()
                                .url(url)
                                .header("User-Agent", "HappyClaw-Android/0.1")
                                .apply { HappyClawApiClient.applyAuthHeader(sessionToken, this) }
                                .build()
                        val socket =
                            client.newWebSocket(
                                request,
                                object : WebSocketListener() {
                                    override fun onOpen(webSocket: WebSocket, response: Response) {
                                        frames.trySend(Frame.Open)
                                    }

                                    override fun onMessage(webSocket: WebSocket, text: String) {
                                        frames.trySend(Frame.Text(text))
                                    }

                                    override fun onMessage(
                                        webSocket: WebSocket,
                                        bytes: ByteString,
                                    ) {
                                        frames.trySend(Frame.Text(bytes.utf8()))
                                    }

                                    override fun onFailure(
                                        webSocket: WebSocket,
                                        t: Throwable,
                                        response: Response?,
                                    ) {
                                        frames.trySend(Frame.End(t.message, response?.code))
                                    }

                                    override fun onClosing(
                                        webSocket: WebSocket,
                                        code: Int,
                                        reason: String,
                                    ) {
                                        webSocket.close(code, reason)
                                        frames.trySend(Frame.End(reason.ifEmpty { null }))
                                    }

                                    override fun onClosed(
                                        webSocket: WebSocket,
                                        code: Int,
                                        reason: String,
                                    ) {
                                        frames.trySend(Frame.End(reason.ifEmpty { null }))
                                    }
                                },
                            )
                        synchronized(lock) {
                            if (generation == ownGeneration) activeSocket = ActiveSocket(socket, frames)
                            else socket.cancel()
                        }
                        var openedAt: Long? = null
                        try {
                            loop@ while (isActive) when (val frame = frames.receive()) {
                                Frame.Open -> {
                                    val resetNow =
                                        synchronized(lock) {
                                            // A queued open must not undo a forced retry of this handshake.
                                            if (generation != ownGeneration || immediate) {
                                                return@synchronized null
                                            }
                                            connected = true
                                            redialRequested = false
                                            resetBackoffRequested.also { resetBackoffRequested = false }
                                        }
                                    if (resetNow == null) {
                                        send(HappyClawSocketEvent.Disconnected(null))
                                        break@loop
                                    }
                                    openedAt = clock()
                                    if (resetNow) backoff = 1
                                    send(HappyClawSocketEvent.Connected)
                                }
                                is Frame.Text -> {
                                    backoff = 1
                                    val json = frameObject(frame.text) ?: continue@loop
                                    val forceGap = synchronized(lock) {
                                        if (generation != ownGeneration) return@channelFlow
                                        advanceCursor(json)
                                    }
                                    parseFrame(json, forceGap)?.let { send(it) }
                                }
                                is Frame.End -> {
                                    if (frame.status == 401) throw HappyClawApiError.Unauthorized()
                                    send(HappyClawSocketEvent.Disconnected(frame.reason))
                                    break@loop
                                }
                            }
                        } finally {
                            socket.cancel()
                            frames.close()
                            synchronized(lock) {
                                if (generation == ownGeneration) {
                                    connected = false
                                    activeSocket = null
                                }
                            }
                        }
                        val healthyDrop = openedAt?.let { clock() - it >= HEALTHY_SESSION_MS } == true
                        val (manualReconnect, resetBackoff) =
                            synchronized(lock) {
                                if (generation == ownGeneration) {
                                    val wasRedial = redialRequested
                                    val wasImmediate = immediate
                                    val wasReset = resetBackoffRequested
                                    immediate = false
                                    redialRequested = false
                                    resetBackoffRequested = false
                                    (wasImmediate || wasRedial) to (wasRedial || wasReset)
                                } else false to false
                            }
                        if (healthyDrop || resetBackoff) backoff = 1
                        val reconnectNow = manualReconnect || healthyDrop
                        if (!reconnectNow) {
                            val waitMs = backoff * 1000
                            backoff = nextBackoffSeconds(backoff)
                            val sleepJob = launch { sleep(waitMs) }
                            val skipSleep =
                                synchronized(lock) {
                                    if (generation == ownGeneration) {
                                        if (redialRequested) {
                                            redialRequested = false
                                            true
                                        } else {
                                            backoffJob = sleepJob
                                            false
                                        }
                                    } else false
                                }
                            if (skipSleep) {
                                sleepJob.cancel()
                                backoff = 1
                            } else {
                                try {
                                    sleepJob.join()
                                } finally {
                                    synchronized(lock) {
                                        if (backoffJob === sleepJob) backoffJob = null
                                    }
                                }
                                val wokeByRedial =
                                    synchronized(lock) {
                                        if (generation == ownGeneration && redialRequested) {
                                            redialRequested = false
                                            true
                                        } else false
                                    }
                                if (wokeByRedial) backoff = 1
                            }
                        }
                    }
                } finally {
                    synchronized(lock) {
                        if (generation == ownGeneration) {
                            backoffJob?.cancel()
                            backoffJob = null
                            activeSocket?.cancel()
                            activeSocket = null
                            connected = false
                            redialRequested = false
                            resetBackoffRequested = false
                            runner = null
                        }
                    }
                }
            }
            .buffer(Channel.UNLIMITED)

    fun disconnect() {
        synchronized(lock) {
            generation++
            backoffJob?.cancel()
            backoffJob = null
            runner?.cancel()
            runner = null
            connected = false
            immediate = false
            redialRequested = false
            resetBackoffRequested = false
            activeSocket?.cancel()
            activeSocket = null
        }
    }

    /** Wake backoff or request a retry if the current handshake fails. */
    fun redialNow() = requestReconnect(RetryMode.REDIAL_ONLY)

    /** Interrupt an active handshake or connection. Leave sleeping retries alone. */
    fun forceReconnect() = requestReconnect(RetryMode.FORCE_ONLY)

    /** Choose one action for an app retry, even when waking backoff resumes the loop inline. */
    fun reconnect() = requestReconnect(RetryMode.AUTO)

    private enum class RetryMode { REDIAL_ONLY, FORCE_ONLY, AUTO }

    private fun requestReconnect(mode: RetryMode) {
        val active: ActiveSocket?
        var handshaking = false
        var sleeper: Job? = null
        synchronized(lock) {
            active = if (mode == RetryMode.REDIAL_ONLY) null else activeSocket
            if (active != null) {
                val now = clock()
                if (lastForceReconnectAt?.let { now - it in 0L until 2000L } == true) return
                lastForceReconnectAt = now
                immediate = true
                if (mode == RetryMode.AUTO) resetBackoffRequested = true
                handshaking = !connected
                connected = false
            } else {
                if (mode == RetryMode.FORCE_ONLY || runner == null || connected) return
                val now = clock()
                if (lastRedialAt?.let { now - it in 0L until 500L } == true) return
                lastRedialAt = now
                redialRequested = true
                resetBackoffRequested = true
                sleeper = backoffJob
                backoffJob = null
            }
        }
        // Both cancellations can resume events() synchronously. Only touch the captured attempt.
        active?.cancel(wakeHandshake = handshaking)
        sleeper?.cancel()
    }

    override fun close() = disconnect()

    companion object {
        private const val HEALTHY_SESSION_MS = 5_000L
        fun nextBackoffSeconds(current: Long, max: Long = 16) = minOf(current * 2, max)

        private fun frameObject(raw: String): JsonObject? = try {
            HappyClawJson.parseToJsonElement(raw) as? JsonObject
        } catch (_: kotlinx.serialization.SerializationException) { null }

        fun extractSequence(raw: String): Int? {
            val json = frameObject(raw) ?: return null
            return json.int("seq")?.takeIf { it > 0 }
                ?: if (json.str("type") == "ws_resume_ack") json.int("latestSeq")?.takeIf { it > 0 }
                else null
        }

        fun parseFrame(raw: String): HappyClawSocketEvent? =
            frameObject(raw)?.let { parseFrame(it, forceGap = false) }

        private fun parseFrame(json: JsonObject, forceGap: Boolean): HappyClawSocketEvent? = try {
            val event = parseObject(json)
            if (forceGap && event is HappyClawSocketEvent.Resumed) event.copy(gap = true) else event
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            null
        }

        private inline fun <reified T> decode(raw: JsonElement): T =
            HappyClawJson.decodeFromJsonElement(raw)

        private fun parseObject(json: JsonObject): HappyClawSocketEvent? {
            val type = json.str("type") ?: return null
            val rawJid = json.str("chatJid") ?: json.str("chat_jid") ?: ""
            val agentId = json.str("agentId")?.takeIf(String::isNotEmpty)
            val jid =
                if (agentId != null && rawJid.isNotEmpty() && !rawJid.contains("#agent:"))
                    SessionAddress.runtimeJid(rawJid, agentId)
                else rawJid
            fun effectiveMessageJid(): String {
                val msgJid = json.str("messageChatJid").orEmpty()
                return if (msgJid.contains("#agent:")) msgJid else jid.ifEmpty { msgJid }
            }
            return when (type) {
                "credential_login" -> HappyClawSocketEvent.CredentialLogin(json.required("appId"), json.required("sessionId"), decode(json.getValue("event")))
                "context_usage" -> if (jid.isNotEmpty()) HappyClawSocketEvent.ContextUpdated(jid, decode(json)) else null
                "agent_status" -> if (rawJid.isNotEmpty() && agentId != null)
                    HappyClawSocketEvent.SessionUpdated(SessionAddress.split(rawJid).first, agentId,
                        json.required("name"), json.required("status"), json.str("kind"), json.str("resultSummary") == "__removed__")
                    else null
                "runner_state" -> if (jid.isNotEmpty() && json.str("state") in listOf("idle", "running")) HappyClawSocketEvent.RunnerState(jid, json.required("state")) else null
                "work_item_updated" -> HappyClawSocketEvent.WorkItemUpdated(decodeWorkItem(json.getValue("item").jsonObject))
                "automation_changed" -> HappyClawSocketEvent.AutomationChanged(json.required("automationId"), json.bool("deleted") ?: false)
                "automation_run_updated" -> HappyClawSocketEvent.AutomationRunUpdated(json.required("automationId"), HappyClawJson.decodeFromJsonElement<AutomationRunRecord>(json.getValue("run")))
                "ws_resume_ack" ->
                    HappyClawSocketEvent.Resumed(
                        json.int("replayed") ?: 0,
                        json.bool("gap") ?: false,
                    )
                "new_message" -> {
                    val message: ChatMessage = decode(json["message"] ?: return null)
                    val effective =
                        when {
                            jid.contains("#agent:") -> jid
                            message.chatJid.contains("#agent:") -> message.chatJid
                            jid.isNotEmpty() -> jid
                            agentId != null -> SessionAddress.runtimeJid(message.chatJid, agentId)
                            else -> message.chatJid
                        }
                    HappyClawSocketEvent.NewMessage(effective, message)
                }
                "message_deleted" -> {
                    val id = json.str("messageId")?.takeIf(String::isNotEmpty) ?: return null
                    val effective = effectiveMessageJid().takeIf(String::isNotEmpty) ?: return null
                    HappyClawSocketEvent.MessageDeleted(effective, id)
                }
                "message_trace" -> {
                    val id = json.str("messageId")?.takeIf(String::isNotEmpty) ?: return null
                    val turnId = json.str("turnId")?.takeIf(String::isNotEmpty) ?: return null
                    val effective = effectiveMessageJid().takeIf(String::isNotEmpty) ?: return null
                    HappyClawSocketEvent.MessageTrace(effective, id, turnId)
                }
                "agent_reply" ->
                    HappyClawSocketEvent.AgentReply(
                        jid,
                        json.str("text").orEmpty(),
                        json.str("runId"),
                    )
                "stream_event" -> {
                    val event = json["event"] as? JsonObject ?: return null
                    if (event.str("eventType") == null) return null
                    val m = event.toMutableMap()
                    parseQuestions(event["toolInput"])?.let {
                        m["questions"] = HappyClawJson.encodeToJsonElement(it)
                    }
                    HappyClawSocketEvent.StreamEvent(jid, decode(JsonObject(m)), json.str("runId"))
                }
                "active_run_snapshot" ->
                    HappyClawSocketEvent.ActiveRunSnapshot(
                        rawList(json, "runs").mapNotNull { entry ->
                            val chat = entry.str("chatJid") ?: return@mapNotNull null
                            val id = entry.str("runId") ?: return@mapNotNull null
                            ActiveRunEntry(chat, id, entry.str("startedAt"), entry.str("phase"))
                        },
                        (json["queuedChatJids"] as? JsonArray)?.map { it.jsonPrimitive.content }
                            ?: emptyList(),
                    )
                "stream_snapshot" -> {
                    if (jid.isEmpty()) return null
                    val snap = json["snapshot"] as? JsonObject ?: return null
                    val tools =
                        rawList(snap, "activeTools").mapNotNull { item ->
                            val name = item.str("toolName") ?: return@mapNotNull null
                            StreamSnapshotActiveTool(
                                item.str("toolUseId") ?: name,
                                name,
                                item.str("skillName"),
                                item.str("toolInputSummary"),
                                item.bool("isNested") ?: false,
                            )
                        }
                    val progress =
                        rawList(snap, "progress").mapNotNull {
                            it.str("text")?.takeIf(String::isNotEmpty)
                        }
                    val snapshot =
                        StreamSnapshotPayload(
                            partialText = snap.str("partialText").orEmpty(),
                            thinkingText = snap.str("thinkingText").orEmpty(),
                            thinkingDurationMs = snap.int("thinkingDurationMs"),
                            thinkingStartedAt = snap.double("thinkingStartedAt"),
                            isThinking = snap.bool("isThinking") ?: false,
                            awaitingModel = snap.bool("awaitingModel") ?: false,
                            activeTools = tools,
                            systemStatus = snap.str("systemStatus"),
                            turnId = snap.str("turnId"),
                            progress = progress,
                        )
                    HappyClawSocketEvent.StreamSnapshot(jid, json.str("runId"), snapshot)
                }
                "follow_up_update" -> {
                    if (jid.isEmpty()) return null
                    val items =
                        runCatching { decode<List<QueuedFollowUp>>(json.getValue("items")) }
                            .getOrDefault(emptyList())
                    val transition =
                        json["transition"]
                            ?.takeUnless { it == JsonNull }
                            ?.let { runCatching { decode<FollowUpTransition>(it) }.getOrNull() }
                    HappyClawSocketEvent.FollowUpUpdate(jid, items, transition)
                }
                "run_started" -> HappyClawSocketEvent.RunStarted(jid, json.str("runId"))
                "run_finished" -> HappyClawSocketEvent.RunFinished(jid, json.str("runId"))
                "agent_error" ->
                    HappyClawSocketEvent.AgentError(
                        jid,
                        json.str("error") ?: json.str("message") ?: "运行失败",
                    )
                else -> null
            }
        }

        internal fun parseQuestions(raw: JsonElement?): List<StepQuestion>? {
            val dict = raw as? JsonObject ?: return null
            val items =
                dict["questions"] as? JsonArray
                    ?: if (dict.str("question") != null) JsonArray(listOf(dict)) else return null
            return items
                .take(4)
                .mapNotNull { item ->
                    val entry = item as? JsonObject ?: return@mapNotNull null
                    val question =
                        entry.str("question")?.trim()?.takeIf(String::isNotEmpty)
                            ?: return@mapNotNull null
                    val options =
                        (entry["options"] as? JsonArray).orEmpty().take(10).mapNotNull { option ->
                            if (option is JsonObject)
                                (option.str("label") ?: option.str("value"))?.let {
                                    it to option.str("description").orEmpty()
                                }
                            else
                                (option as? JsonPrimitive)
                                    ?.takeIf { it.isString }
                                    ?.content
                                    ?.let { it to "" }
                        }
                    if (options.isEmpty()) null
                    else
                        StepQuestion(
                            question,
                            entry.bool("multiSelect") ?: false,
                            options.map { it.first },
                            options.map { it.second },
                        )
                }
                .takeIf { it.isNotEmpty() }
        }
    }
}
