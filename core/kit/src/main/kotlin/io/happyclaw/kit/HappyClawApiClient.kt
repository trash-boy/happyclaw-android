package io.happyclaw.kit

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.serialization.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

// The native server contract accepts android and returns a signed bearer session.
// Older servers ignore this marker; Set-Cookie extraction remains the fallback.
const val NATIVE_CLIENT_HEADER_VALUE = "android"

sealed class HappyClawApiError(message: String) : Exception(message) {
    class InvalidBaseUrl : HappyClawApiError("服务器地址无效，请输入完整的 http(s):// 地址。")

    class Unauthorized : HappyClawApiError("登录已失效，请重新登录。")

    class ServerError(val status: Int, message: String, val code: String? = null) :
        HappyClawApiError(message)

    class DecodingError(detail: String) : HappyClawApiError("数据解析失败：$detail")

    class UnsupportedEndpoint(val capability: ServerCapability) :
        HappyClawApiError("当前服务端版本不支持")

    class MissingSessionToken :
        HappyClawApiError(
            "已收到登录响应，但未获取到会话凭证。请检查反向代理是否透传了 Set-Cookie 头，或升级至支持 Bearer Token 的 HappyClaw 服务端。"
        )
}

/**
 * A pooled, cancellable HTTP client. The injected clock makes TTL behavior deterministic in tests.
 */
class HappyClawApiClient(
    baseURL: String,
    sessionToken: String? = null,
    private val client: OkHttpClient = defaultClient,
    private val enableResponseCache: Boolean = client === defaultClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : Closeable {
    val baseUrl: HttpUrl =
        runCatching {
                require(
                    !baseURL.contains("://") ||
                        baseURL.trim().startsWith("http://") ||
                        baseURL.trim().startsWith("https://")
                )
                ServerUrl.normalize(baseURL).toHttpUrl()
            }
            .getOrElse { throw HappyClawApiError.InvalidBaseUrl() }
    @Volatile private var token = sessionToken
    private val lock = Any()

    private data class Wire(val bytes: ByteArray, val code: Int, val headers: Headers)

    private data class Cached(val wire: Wire, val expires: Long)

    private val responseCache = LinkedHashMap<String, Cached>()
    private val etags = LinkedHashMap<String, Pair<String, Wire>>()
    private val inFlight = mutableMapOf<String, Deferred<Wire>>()
    private var cacheGeneration = 0L
    private var authGeneration = 0L
    // Negative capability cache is client/account scoped, independent of response TTLs.
    private val unsupportedCapabilities = mutableSetOf<ServerCapability>()

    fun isUnsupported(capability: ServerCapability): Boolean =
        synchronized(lock) { capability in unsupportedCapabilities }

    fun currentSessionToken(): String? = token

    fun setSessionToken(value: String?) {
        synchronized(lock) {
            token = value
            authGeneration++
            unsupportedCapabilities.clear()
            clearResponseCache()
        }
    }

    private fun markUnsupported(capability: ServerCapability, requestAuthGeneration: Long) {
        synchronized(lock) {
            if (authGeneration == requestAuthGeneration) {
                unsupportedCapabilities += capability
            }
        }
    }

    fun clearResponseCache() {
        synchronized(lock) {
            cacheGeneration++
            responseCache.clear()
            etags.clear()
        }
    }

    /** Closing idle TLS sockets can perform I/O. Leave active requests and the response cache intact. */
    suspend fun evictIdleConnections() = withContext(Dispatchers.IO) {
        client.connectionPool.evictAll()
    }

    override fun close() {
        scope.cancel()
        clearResponseCache()
    }

    private fun ttl(path: String): Long =
        when {
            path.contains("/model-selection") || path.contains("/model-options") -> 12000
            path.contains("/files") -> 8000
            path == "/api/groups" -> 3000
            listOf("/api/skills", "/api/mcp-servers", "/api/plugins", "/api/agent-profiles")
                .any(path::startsWith) -> 15000
            else -> 0
        }

    private fun invalidate(path: String) {
        synchronized(lock) {
            cacheGeneration++
            if (path.startsWith("/api/auth")) {
                responseCache.clear()
                etags.clear()
                return
            }
            fun matches(key: String) =
                when {
                    path.contains("/model-selection") ->
                        key.contains("/model-selection") || key.contains("/model-options")
                    path.contains("/files") -> key.contains("/files")
                    else ->
                        listOf(
                                "/api/groups",
                                "/api/skills",
                                "/api/mcp-servers",
                                "/api/agent-profiles",
                                "/api/plugins",
                            )
                            .any { path.startsWith(it) && key.contains(it) }
                }
            responseCache.keys.removeAll(::matches)
            etags.keys.removeAll(::matches)
        }
    }

    private suspend fun wire(
        method: String,
        path: String,
        query: Map<String, String?> = emptyMap(),
        body: RequestBody? = null,
        authenticated: Boolean = true,
        headers: Map<String, String> = emptyMap(),
    ): Wire {
        val capability = ServerCapability.forRequest(method, path)
        val (authToken, requestAuthGeneration) =
            synchronized(lock) {
                if (capability != null && capability in unsupportedCapabilities) {
                    throw HappyClawApiError.UnsupportedEndpoint(capability)
                }
                (if (authenticated) token else null) to authGeneration
            }
        val speech = capability == ServerCapability.audioSpeech
        if (speech && authToken.isNullOrBlank()) throw HappyClawApiError.Unauthorized()
        val url =
            baseUrl
                .newBuilder()
                .encodedPath(baseUrl.encodedPath.trimEnd('/') + path)
                .apply {
                    if (query.isNotEmpty()) {
                        query(null)
                        query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
                    }
                }
                .build()
        val key = "$method:$url:${authToken.orEmpty()}"
        val request =
            Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "HappyClaw-Android/0.1")
                .apply {
                    authToken?.let { applyAuthHeader(it, this) }
                    headers.forEach { (k, v) -> header(k, v) }
                }
                .method(
                    method,
                    body
                        ?: if (method in setOf("POST", "PUT", "PATCH")) ByteArray(0).toRequestBody()
                        else null,
                )
        if (method != "GET" && !speech) invalidate(path)
        val duration = if (method == "GET" && enableResponseCache) ttl(path) else 0
        // Long polls belong to their caller: pausing the flow must cancel the wire request.
        val loginPoll = path.contains("/login/") && query["after"] != null
        val result =
            // The bounded audio preflight must also cancel its own socket on timeout.
            if (method == "GET" && !loginPoll && path != "/api/audio/transcribe/status") {
                val deferred =
                    synchronized(lock) {
                        val generation = cacheGeneration
                        val flightKey = "$generation:$key"
                        responseCache[key]
                            ?.takeIf { it.expires > clock() && duration > 0 }
                            ?.let {
                                return@synchronized CompletableDeferred(it.wire)
                            }
                        val conditional = if (path.startsWith("/api/credentials")) null else etags[key]
                        conditional?.let { request.header("If-None-Match", it.first) }
                        inFlight[flightKey]
                            ?: scope
                                .async(start = CoroutineStart.LAZY) {
                                    val raw = execute(request.build(), method)
                                    val resolved =
                                        if (raw.code == 304 && conditional != null)
                                            conditional.second
                                        else raw
                                    synchronized(lock) {
                                        if (
                                            generation == cacheGeneration &&
                                                resolved.code in 200..299
                                        ) {
                                            raw.headers["ETag"]?.takeIf { it.isNotEmpty() && !path.startsWith("/api/credentials") }?.let {
                                                etags.remove(key)
                                                etags[key] = it to resolved
                                            }
                                            if (duration > 0) {
                                                responseCache.remove(key)
                                                responseCache[key] =
                                                    Cached(resolved, clock() + duration)
                                            }
                                            while (responseCache.size > 64) responseCache.remove(
                                                responseCache.keys.first()
                                            )
                                            while (etags.size > 64) etags.remove(etags.keys.first())
                                        }
                                    }
                                    resolved
                                }
                                .also { created ->
                                    inFlight[flightKey] = created
                                    created.invokeOnCompletion {
                                        synchronized(lock) {
                                            if (inFlight[flightKey] === created)
                                                inFlight.remove(flightKey)
                                        }
                                    }
                                    created.start()
                                }
                    }
                deferred.await()
            } else execute(request.build(), method, speech)
        if (speech && synchronized(lock) { authGeneration != requestAuthGeneration }) {
            throw CancellationException("Speech session changed")
        }
        if (result.code == 401) {
            clearResponseCache()
            throw HappyClawApiError.Unauthorized()
        }
        if (result.code !in 200..299) {
            val error =
                runCatching {
                        HappyClawJson.parseToJsonElement(result.bytes.decodeToString()).jsonObject
                    }
                    .getOrNull()
            // Hono's absent routes return a plain 404. A JSON resource/ACL 404
            // (e.g. "Agent not found") says nothing about route availability.
            val plainRoute = !speech || (result.headers["Content-Type"]?.substringBefore(';')?.trim()
                ?.equals("text/plain", ignoreCase = true) != false &&
                result.bytes.decodeToString().trim().lowercase() in setOf("", "404", "not found", "404 not found"))
            if (result.code == 404 && capability != null && error == null && plainRoute) {
                markUnsupported(capability, requestAuthGeneration)
                throw HappyClawApiError.UnsupportedEndpoint(capability)
            }
            if (capability == ServerCapability.audioTranscribe && (result.code == 404 || result.code == 501)) {
                markUnsupported(ServerCapability.audioTranscribe, requestAuthGeneration)
                throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.audioTranscribe)
            }
            throw HappyClawApiError.ServerError(
                result.code,
                error?.str("error") ?: error?.str("message") ?: "服务器返回错误 (${result.code})",
                error?.str("code"),
            )
        }
        return result
    }

    private fun Response.speechBytes(): ByteArray {
        val data = body ?: throw IOException("Missing speech body")
        if (isSuccessful) {
            val mime = data.contentType()?.let { "${it.type}/${it.subtype}" }
            if (headers.values("Content-Type").size != 1 || mime !in speechTypes) throw IOException("Invalid speech MIME")
        }
        // Bound the decoded stream too, including chunked, gzip and non-success bodies.
        val source = data.source()
        if (data.contentLength() > MAX_SPEECH_BYTES || source.request(MAX_SPEECH_BYTES + 1L)) {
            throw IOException("Speech response too large")
        }
        if (isSuccessful && source.exhausted()) throw IOException("Empty speech body")
        return source.readByteArray()
    }

    private suspend fun execute(request: Request, method: String, speech: Boolean = false): Wire {
        suspend fun once(): Wire = suspendCancellableCoroutine { continuation ->
            // Login event reads long-poll for 20 seconds on the server.
            val loginPoll = method == "GET" && request.url.encodedPath.contains("/login/") && request.url.queryParameter("after") != null
            val audioTranscribe = method == "POST" && request.url.encodedPath.endsWith("/api/audio/transcribe")
            // A cancelled socket can postpone its address in OkHttp's route database.
            // Idempotent polls may try alternate addresses when reconnecting.
            val requestClient = when {
                speech -> client.newBuilder().followRedirects(false).followSslRedirects(false)
                    .retryOnConnectionFailure(false).cache(null).build()
                loginPoll -> client.newBuilder().readTimeout(35, TimeUnit.SECONDS)
                    .retryOnConnectionFailure(true).build()
                audioTranscribe -> client.newBuilder().readTimeout(AUDIO_TRANSCRIBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .writeTimeout(AUDIO_TRANSCRIBE_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
                else -> client
            }
            val call = requestClient.newCall(request)
            call.timeout().timeout(
                when {
                    audioTranscribe -> AUDIO_TRANSCRIBE_TIMEOUT_SECONDS
                    speech -> 15L
                    loginPoll -> 35L
                    method == "GET" -> 20L
                    else -> 30L
                },
                TimeUnit.SECONDS,
            )
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { r ->
                            try {
                                val result =
                                    Wire(if (speech) r.speechBytes() else r.body?.bytes() ?: ByteArray(0), r.code, r.headers)
                                if (continuation.isActive) continuation.resume(result)
                            } catch (e: IOException) {
                                if (continuation.isActive) continuation.resumeWithException(e)
                            }
                        }
                    }
                }
            )
        }
        val started = System.nanoTime()
        val title = "$method ${request.url.encodedPath}"
        try {
            val result =
                try {
                    once()
                } catch (e: IOException) {
            e.rethrowIfCancellation()
                    if (method != "GET" || !isTransient(e)) throw e
                    delay(500)
                    once()
                }
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).toInt()
            HCDiagnosticsLog.shared.record(
                HCDiagnosticEvent.Category.http,
                if (result.code >= 400) HCDiagnosticEvent.Level.error
                else if (elapsed >= 3000) HCDiagnosticEvent.Level.warning
                else HCDiagnosticEvent.Level.info,
                title,
                durationMs = elapsed,
                statusCode = result.code,
            )
            return result
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            HCDiagnosticsLog.shared.record(
                HCDiagnosticEvent.Category.http,
                HCDiagnosticEvent.Level.error,
                title,
                detail = "网络请求失败",
                durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).toInt(),
            )
            throw e
        }
    }

    internal suspend fun request(
        method: String,
        path: String,
        query: Map<String, String?> = emptyMap(),
        body: JsonObject? = null,
        authenticated: Boolean = true,
        headers: Map<String, String> = emptyMap(),
    ): JsonObject {
        val result =
            wire(
                method,
                path,
                query,
                body?.toString()?.toRequestBody("application/json".toMediaType()),
                authenticated,
                headers,
            )
        if (result.bytes.isEmpty()) return JsonObject(emptyMap())
        return try {
            HappyClawJson.parseToJsonElement(result.bytes.decodeToString()).jsonObject
        } catch (e: IllegalArgumentException) {
            throw HappyClawApiError.DecodingError(e.message.orEmpty())
        }
    }

    internal inline fun <reified T> decode(value: JsonElement): T =
        try {
            HappyClawJson.decodeFromJsonElement(value)
        } catch (e: IllegalArgumentException) {
            throw HappyClawApiError.DecodingError(e.message.orEmpty())
        }

    internal inline fun <reified T> list(env: JsonObject, vararg names: String): List<T> =
        names
            .firstNotNullOfOrNull { env[it]?.takeUnless { v -> v == JsonNull } }
            ?.let { decode(it) } ?: emptyList()

    suspend fun authStatus(): AuthStatusResponse =
        decode(request("GET", "/api/auth/status", authenticated = false))

    suspend fun login(username: String, password: String): LoginOutcome =
        authenticate("/api/auth/login", obj("username" to username, "password" to password))

    suspend fun verifyTwoFactor(challenge: String, code: String): LoginOutcome.Authenticated =
        authenticate("/api/auth/login/2fa", obj("challenge" to challenge, "code" to code))
            as? LoginOutcome.Authenticated ?: throw HappyClawApiError.DecodingError("缺少用户信息")

    internal suspend fun authenticate(path: String, body: JsonObject): LoginOutcome {
        val raw =
            wire(
                "POST",
                path,
                body = body.toString().toRequestBody("application/json".toMediaType()),
                authenticated = false,
                headers = mapOf("X-HappyClaw-Client" to NATIVE_CLIENT_HEADER_VALUE),
            )
        val env = parseObject(raw.bytes)
        if (env.bool("mfa_required") == true && env.str("challenge") != null)
            return LoginOutcome.MfaRequired(env.str("challenge")!!)
        val user: UserPublic =
            env["user"]?.takeUnless { it == JsonNull }?.let { decode(it) }
                ?: throw HappyClawApiError.DecodingError("缺少用户信息")
        val credential =
            env.str("session_token")?.takeIf(String::isNotEmpty)
                ?: extractSessionCookieToken(raw.headers)
                ?: throw HappyClawApiError.MissingSessionToken()
        setSessionToken(credential)
        return LoginOutcome.Authenticated(user, credential)
    }

    suspend fun me(): MeResponse = decode(request("GET", "/api/auth/me"))

    suspend fun logout() {
        request("POST", "/api/auth/logout")
        setSessionToken(null)
    }

    data class WorkspacesWithSessions(
        val workspaces: List<WorkspaceGroup>,
        val sessionsByWorkspace: Map<String, List<SessionInfo>>?,
    )

    suspend fun fetchWorkspaces() = fetchWorkspacesWithSessions(false).workspaces

    suspend fun fetchWorkspacesWithSessions(
        includeSessions: Boolean = true
    ): WorkspacesWithSessions {
        val env =
            request(
                "GET",
                "/api/groups",
                if (includeSessions) mapOf("include_sessions" to "1") else emptyMap(),
            )
        val workspaces =
            (env["groups"] as? JsonObject ?: throw HappyClawApiError.DecodingError("缺少 groups 字段"))
                .map { (jid, raw) -> decodeWorkspace(jid, raw.jsonObject) }
                .sortedWith(
                    compareByDescending<WorkspaceGroup> { it.isMyHome == true }
                        .thenByDescending { it.isPinned }
                        .thenByDescending { if (it.isPinned) it.pinnedAt.orEmpty() else "" }
                        .thenByDescending { it.lastMessageTime.orEmpty() }
                )
        val sessions =
            (env["sessions_by_group"] as? JsonObject)?.mapValues {
                SessionOrdering.sort(decode(it.value))
            }
        return WorkspacesWithSessions(workspaces, sessions)
    }

    internal fun decodeWorkspace(jid: String, raw: JsonObject): WorkspaceGroup {
        val mappings =
            mapOf(
                "added_at" to "addedAt",
                "interaction_mode" to "interactionMode",
                "work_mode" to "workMode",
                "is_home" to "isHome",
                "is_my_home" to "isMyHome",
                "execution_mode" to "executionMode",
                "agent_profile_name" to "agentProfileName",
                "agent_profile_avatar_emoji" to "agentProfileAvatarEmoji",
                "pinned_at" to "pinnedAt",
                "read_only" to "readOnly",
            )
        val m = raw.toMutableMap()
        m["jid"] = JsonPrimitive(jid)
        mappings.forEach { (k, v) -> m[v] = raw[k] ?: JsonNull }
        return decode(JsonObject(m))
    }

    suspend fun setWorkspacePinned(workspaceJid: String, pinned: Boolean) =
        request("PATCH", "/api/groups/${enc(workspaceJid)}", body = obj("is_pinned" to pinned))
            .str("pinned_at")

    suspend fun setSessionPinned(workspaceJid: String, sessionId: String, pinned: Boolean) =
        request(
                "PATCH",
                "/api/groups/${enc(workspaceJid)}/sessions/${enc(sessionId)}",
                body = obj("pinned" to pinned),
            )
            .str("pinned_at")

    suspend fun fetchSessions(workspaceJid: String): List<SessionInfo> {
        val sessions = try {
            list<SessionInfo>(request("GET", "/api/groups/${enc(workspaceJid)}/sessions"), "sessions")
        } catch (e: HappyClawApiError.UnsupportedEndpoint) {
            if (e.capability != ServerCapability.sessions) throw e
            list<SessionInfo>(request("GET", "/api/groups/${enc(workspaceJid)}/agents"), "agents")
        }
        // The legacy agents list also includes /spawn tasks, which cannot receive chat input.
        return SessionOrdering.sort(sessions.filter { it.kind == null || it.kind == "conversation" })
    }

    suspend fun createSession(workspaceJid: String, name: String? = null): SessionInfo {
        val env =
            request(
                "POST",
                "/api/groups/${enc(workspaceJid)}/sessions",
                body = obj("name" to name?.trim()?.takeIf(String::isNotEmpty)?.take(40)),
            )
        return decode(
            env["session"]?.takeUnless { it == JsonNull }
                ?: env["agent"]
                ?: throw HappyClawApiError.DecodingError("新建会话响应缺少 session 字段")
        )
    }

    data class MessagesPage(val messages: List<ChatMessage>, val hasMore: Boolean)

    internal fun ordered(messages: List<ChatMessage>) =
        if (messages.size >= 2 &&
            (if (messages.all { it.ingestSequence != null }) messages.first().ingestSequence!! > messages.last().ingestSequence!!
             else messages.first().timestamp > messages.last().timestamp))
            messages.reversed()
        else messages

    suspend fun fetchMessages(
        workspaceJid: String,
        sessionId: String,
        limit: Int = 50,
        before: String? = null,
        beforeSequence: Long? = null,
    ) = fetchMessagesPage(workspaceJid, sessionId, limit, before, beforeSequence).messages

    suspend fun fetchMessagesPage(
        workspaceJid: String,
        sessionId: String,
        limit: Int = 50,
        before: String? = null,
        beforeSequence: Long? = null,
    ): MessagesPage {
        val env =
            request(
                "GET",
                "/api/groups/${enc(workspaceJid)}/messages",
                mapOf(
                    "agentId" to sessionId,
                    "limit" to "$limit",
                    "before" to before?.takeIf(String::isNotEmpty),
                    "beforeSequence" to beforeSequence?.toString(),
                ),
            )
        return MessagesPage(ordered(decode(env.getValue("messages"))), env.bool("hasMore") ?: false)
    }

    suspend fun sendMessage(
        workspaceJid: String,
        sessionId: String,
        content: String,
        attachments: List<OutgoingImageAttachment> = emptyList(),
        followUpBehavior: FollowUpMode = FollowUpMode.queue,
        clientMessageId: String? = null,
    ): MessageCreateResponse {
        val body =
            obj(
                    "chatJid" to workspaceJid,
                    "agentId" to sessionId,
                    "content" to content,
                    "followUpBehavior" to followUpBehavior.rawValue,
                    "clientMessageId" to (clientMessageId ?: java.util.UUID.randomUUID().toString()),
                )
                .toMutableMap()
        if (attachments.isNotEmpty())
            body["attachments"] = HappyClawJson.encodeToJsonElement(attachments)
        suspend fun send(): MessageCreateResponse =
            decode(request("POST", "/api/messages", body = JsonObject(body)))
        return try {
            send()
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            if (!isTransient(e)) throw e
            delay(450)
            send()
        }
    }

    suspend fun fetchOriginalAttachment(chatJid: String, messageId: String, index: Int): ByteArray {
        val result =
            wire(
                "GET",
                "/api/groups/${enc(chatJid)}/messages/${enc(messageId)}/attachments/$index/original",
            )
        if (result.bytes.isEmpty()) throw HappyClawApiError.ServerError(result.code, "无效响应")
        return result.bytes
    }

    suspend fun uploadWorkspaceFile(
        workspaceJid: String,
        fileName: String,
        data: ByteArray,
        mimeType: String = "application/octet-stream",
        subpath: String = "",
        sessionId: String? = null,
    ): List<UploadedFileResult> {
        val safeName = fileName.replace('"', '_').replace("\r", "").replace("\n", "")
        val body =
            MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .apply {
                    if (subpath.isNotEmpty()) addFormDataPart("path", subpath)
                    addFormDataPart("files", safeName, data.toRequestBody(mimeType.toMediaType()))
                }
                .build()
        val result = wire("POST", "/api/groups/${enc(workspaceJid)}/files", query = mapOf("agentId" to sessionId), body = body)
        val env = parseObject(result.bytes)
        return if (env["files"] is JsonArray) (env.getValue("files") as JsonArray).map { file ->
            // Deployed/upstream servers return string names; some native bridges
            // return richer objects. Preserve both response contracts.
            if (file is JsonPrimitive && file.isString) {
                val name = file.content
                UploadedFileResult(name, if (subpath.isEmpty()) name else "$subpath/$name", data.size)
            } else decode<UploadedFileResult>(file)
        }
        else
            listOf(
                UploadedFileResult(
                    safeName,
                    if (subpath.isEmpty()) safeName else "$subpath/$safeName",
                    data.size,
                )
            )
    }

    /** Null means the server lacks discovery. Only the upload can then establish support. */
    suspend fun fetchAudioTranscribeStatus(): AudioTranscribeStatus? = try {
        decode<AudioTranscribeStatus>(request("GET", "/api/audio/transcribe/status"))
    } catch (e: HappyClawApiError.ServerError) {
        if (e.status in setOf(404, 405, 501)) null else throw e
    }

    /** Passive read-only cockpit telemetry cache. Never wakes a sleeping vehicle. */
    suspend fun fetchCockpitSnapshot(): CockpitSnapshot =
        decode(request("GET", "/api/cockpit/snapshot"))

    /** One normalized sentence per POST. Callers must explicitly supply their current demo state. */
    suspend fun synthesizeSpeech(text: String, voice: String, isDemo: Boolean, model: String? = null): ByteArray {
        currentCoroutineContext().ensureActive()
        check(!isDemo) { "Cloud speech is disabled in demo mode" }
        require(text.isNotBlank() && voice.isNotBlank())
        val json = obj("text" to text, "voice" to voice, "model" to model)
        return wire("POST", "/api/audio/speech", body = json.toString().toRequestBody("application/json".toMediaType()),
            headers = mapOf("Accept" to speechTypes.joinToString())).bytes
    }

    suspend fun transcribeAudio(
        audioBytes: ByteArray,
        fileName: String = "dictation.wav",
        mimeType: String = "audio/wav",
        language: String? = null,
        prompt: String? = null,
    ): AudioTranscribeResponse {
        val safeName =
            fileName.replace('"', '_').replace("\r", "").replace("\n", "").ifBlank { "dictation.wav" }
        val body =
            MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .apply {
                    addFormDataPart("response_format", "json")
                    language?.trim()?.takeIf(String::isNotEmpty)?.let { addFormDataPart("language", it) }
                    prompt?.trim()?.takeIf(String::isNotEmpty)?.let { addFormDataPart("prompt", it) }
                    addFormDataPart("file", safeName, audioBytes.toRequestBody(mimeType.toMediaType()))
                }
                .build()
        val result = wire("POST", "/api/audio/transcribe", body = body)
        if (result.bytes.isEmpty()) return AudioTranscribeResponse()
        val rawText = result.bytes.decodeToString()
        val contentType = result.headers["Content-Type"].orEmpty()
        if (contentType.startsWith("text/plain", ignoreCase = true) && !rawText.trimStart().startsWith("{")) {
            return AudioTranscribeResponse(text = rawText.trim())
        }
        val decoded: AudioTranscribeResponse = decode(parseObject(result.bytes))
        return decoded.copy(text = decoded.text.trim())
    }

    suspend fun stopSession(workspaceJid: String, sessionId: String) {
        request("POST", "/api/groups/${enc(workspaceJid)}/stop", body = obj("agentId" to sessionId))
    }

    suspend fun fetchTurnTrace(chatJid: String, turnId: String): TurnTraceData =
        decode(request("GET", "/api/groups/${enc(chatJid)}/turn-traces/${enc(turnId)}"))

    suspend fun fetchFollowUps(chatJid: String): List<QueuedFollowUp> =
        list(request("GET", "/api/follow-ups", mapOf("chatJid" to chatJid)), "items")

    suspend fun actOnFollowUp(
        chatJid: String,
        messageId: String,
        action: FollowUpQueueAction,
        expectedRunId: String? = null,
        content: String? = null,
    ): FollowUpActionResponse =
        decode(
            request(
                "POST",
                "/api/follow-ups/${enc(messageId)}/action",
                body =
                    obj(
                        "chatJid" to chatJid,
                        "action" to action.rawValue,
                        "expectedRunId" to expectedRunId,
                        "content" to content,
                    ),
            )
        )

    suspend fun fetchContextUsage(workspaceJid: String, sessionId: String): ContextUsage =
        decode(
            request(
                "GET",
                "/api/groups/${enc(workspaceJid)}/context-usage",
                mapOf("agentId" to sessionId),
            )
        )

    suspend fun fetchFiles(
        workspaceJid: String,
        sessionId: String,
        subpath: String = "",
    ): List<WorkspaceFileEntry> =
        list(
            request(
                "GET",
                "/api/groups/${enc(workspaceJid)}/files",
                mapOf("agentId" to sessionId, "path" to subpath.takeIf(String::isNotEmpty)),
            ),
            "files",
            "entries",
        )

    /** Bounded binary transport. Credentials belong only to a resolved workspace endpoint. */
    suspend fun fetchMarkdownAsset(asset: MarkdownAsset): ByteArray = withContext(Dispatchers.IO) {
        if (asset is MarkdownAsset.Inline) return@withContext decodeMarkdownInlineImage(asset.uri)
        val url = when (asset) {
            is MarkdownAsset.Workspace -> asset.fileUrl(baseUrl.newBuilder().addPathSegment("").build())
            is MarkdownAsset.Remote -> asset.url.toHttpUrl()
            else -> error("Unsupported image")
        }
        val request = Request.Builder().url(url).apply {
            if (asset is MarkdownAsset.Workspace) token?.let { applyAuthHeader(it, this) }
        }.build()
        // Never forward cookie credentials via redirects (including cross-origin redirects).
        val call = client.newBuilder().followRedirects(asset is MarkdownAsset.Remote)
            .followSslRedirects(asset is MarkdownAsset.Remote).build().newCall(request)
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use {
                            if (!it.isSuccessful) throw IOException("Image HTTP ${it.code}")
                            val body = it.body ?: throw IOException("Empty image")
                            require(body.contentLength() <= MarkdownAsset.MAX_BYTES) { "Image too large" }
                            val output = java.io.ByteArrayOutputStream()
                            body.byteStream().use { input ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    require(output.size() + count <= MarkdownAsset.MAX_BYTES) { "Image too large" }
                                    output.write(buffer, 0, count)
                                }
                            }
                            output.toByteArray()
                        }
                        if (continuation.isActive) continuation.resume(bytes)
                    } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
                }
            })
        }
    }

    /** Account/session partition for private image caches; never exposes the credential. */
    fun markdownCacheNamespace(): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest((baseUrl.toString() + "\n" + token.orEmpty()).toByteArray()).joinToString("") { "%02x".format(it) }

    private fun parseObject(bytes: ByteArray): JsonObject =
        try {
            HappyClawJson.parseToJsonElement(bytes.decodeToString()).jsonObject
        } catch (e: IllegalArgumentException) {
            throw HappyClawApiError.DecodingError(e.message.orEmpty())
        }

    internal suspend fun probeAppleBridge(): Boolean =
        try {
            val raw =
                wire("GET", "/api/auth/passkey/apple-bridge", authenticated = false)
                    .bytes
                    .decodeToString()
            raw.contains("happyclaw://pair") ||
                raw.contains("passkey/apple-bridge") ||
                raw.contains("navigator.credentials.get")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }

    companion object {
        const val MAX_SPEECH_BYTES = 4 * 1024 * 1024
        private val speechTypes = setOf("audio/mpeg", "audio/mp4", "audio/wav")
        val defaultClient: OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()

        fun enc(value: String): String = buildString {
            value.toByteArray(Charsets.UTF_8).forEach { byte ->
                val i = byte.toInt() and 255
                if (i in 65..90 || i in 97..122 || i in 48..57 || i.toChar() in "-._~!$&'()*+,;=")
                    append(i.toChar())
                else append("%%%02X".format(i))
            }
        }

        internal fun applyAuthHeader(token: String, builder: Request.Builder) {
            if (token.startsWith("cookie:")) builder.header("Cookie", token.removePrefix("cookie:"))
            else builder.header("Authorization", "Bearer $token")
        }

        fun extractSessionCookieToken(headers: Headers): String? {
            val raw = headers.values("Set-Cookie")
            val preferred = listOf("__Host-happyclaw_session", "happyclaw_session")
            for (name in preferred) for (value in raw) Regex(
                    "(?:^|[,\\s])${Regex.escape(name)}=([^;,\\s]+)"
                )
                .find(value)
                ?.groupValues
                ?.get(1)
                ?.trim('"', ' ')
                ?.takeIf(String::isNotEmpty)
                ?.let {
                    return "cookie:$name=$it"
                }
            for (value in raw) Regex(
                    "(?:^|[,\\s])([^=;,\\s]*session[^=;,\\s]*)=([^;,\\s]+)",
                    RegexOption.IGNORE_CASE,
                )
                .find(value)
                ?.let {
                    return "cookie:${it.groupValues[1]}=${it.groupValues[2]}"
                }
            return null
        }

        private fun isTransient(e: IOException) =
            e is java.net.SocketTimeoutException ||
                e is java.net.ConnectException ||
                e is java.net.UnknownHostException ||
                e is java.net.SocketException ||
                e is java.io.EOFException
    }
}

internal fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.double(key: String) = (this[key] as? JsonPrimitive)?.doubleOrNull

internal fun obj(vararg entries: Pair<String, Any?>, includeNulls: Boolean = false): JsonObject =
    JsonObject(
        entries
            .mapNotNull { (k, v) ->
                val value =
                    when (v) {
                        null -> if (includeNulls) JsonNull else return@mapNotNull null
                        is JsonElement -> v
                        is Boolean -> JsonPrimitive(v)
                        is Number -> JsonPrimitive(v)
                        else -> JsonPrimitive(v.toString())
                    }
                k to value
            }
            .toMap()
    )
