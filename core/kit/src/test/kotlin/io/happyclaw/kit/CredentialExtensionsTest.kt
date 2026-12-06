package io.happyclaw.kit

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class CredentialExtensionsTest {
    @Test fun publicLoginHelperDecodesMethodsWithoutExecutableConfiguration() {
        val publicApp = HappyClawJson.decodeFromString<CredentialApp>("""{"id":"a","name":"App","slug":"app","login_helper":{"timeout_seconds":120,"methods":[{"id":"sms","label":"短信验证码"},{"id":"cookie","label":"粘贴 Cookie"}]}}""")
        assertEquals(listOf(CredentialLoginMethod("sms", "短信验证码"), CredentialLoginMethod("cookie", "粘贴 Cookie")), publicApp.login_helper!!.methods)
        assertEquals(120, publicApp.login_helper!!.timeout_seconds)
        assertTrue(HappyClawJson.decodeFromString<CredentialLoginHelper>("{}").methods.isEmpty())
        assertTrue(HappyClawJson.decodeFromString<CredentialLoginHelper>("""{"methods":[]}""").methods.isEmpty())
    }
    @Test fun loginStartPostsSelectedMethodId() = runBlocking {
        val server = MockWebServer(); server.start()
        val api = HappyClawApiClient(server.url("/").toString())
        try {
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"sessionId":"session"}"""))
            assertEquals("session", api.startCredentialLogin("a", "sms"))
            val request = server.takeRequest()
            assertEquals("POST", request.method); assertEquals("/api/credentials/apps/a/login", request.path)
            assertEquals("""{"method":"sms"}""", request.body.readUtf8())
        } finally { api.close(); server.shutdown() }
    }

    @Test fun expiryAlertsDecodeWithoutInferringFlagsAndOldServersRemainUnsupported() {
        val old = HappyClawJson.decodeFromString<CredentialEntry>("""{"id":"old","key":"KEY"}""")
        assertNull(old.expiry_alert); assertNull(old.expiry_alert_effective)
        assertFalse(old.supportsExpiryAlert); assertFalse(old.automaticallyRenews)
        val paired = HappyClawJson.decodeFromString<CredentialEntry>("""{"id":"e","key":"ACCESS_TOKEN","expires_at":"2020-01-01T00:00:00Z","expiry_alert":"auto","expiry_alert_effective":"off","expired":false,"expiring_soon":false}""")
        assertTrue(paired.supportsExpiryAlert); assertTrue(paired.automaticallyRenews)
        assertFalse(paired.expired); assertFalse(paired.expiring_soon)
        assertFalse(CredentialApp("a", "App", "app", entries = listOf(paired)).needsRenewal)
        assertFalse(paired.copy(expiry_alert = "off").automaticallyRenews)
        assertFalse(paired.copy(expiry_alert_effective = null).supportsExpiryAlert)
        assertFalse(paired.copy(expiry_alert = "future").supportsExpiryAlert)
    }

    @Test fun expiryAlertPatchIsExplicitAndOtherEditsOmitIt() = runBlocking {
        val server = MockWebServer(); server.start()
        val api = HappyClawApiClient(server.url("/").toString())
        try {
            for (alert in listOf(null, "off", "auto")) {
                server.enqueue(MockResponse().setBody("{}"))
                api.updateCredentialEntry("a", "e", null, true, null, alert)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/credentials/apps/a/entries/e", request.path)
                val body = HappyClawJson.parseToJsonElement(request.body.readUtf8()).jsonObject
                assertFalse(body.containsKey("value"))
                if (alert == null) assertFalse(body.containsKey("expiry_alert"))
                else assertEquals(alert, body["expiry_alert"]!!.jsonPrimitive.content)
            }
        } finally { api.close(); server.shutdown() }
    }

    @Test fun loginErrorDetailsDecodeThroughPollAndWebSocketWithLegacyDefaults() = runBlocking {
        val event = """{"type":"error","seq":1,"message":"登录失败","code":"LOGIN_TIMEOUT","hint":"请重新扫码"}"""
        val legacy = HappyClawJson.decodeFromString<CredentialLoginEvent>("""{"type":"error","seq":1,"message":"FAILED"}""")
        assertNull(legacy.code); assertNull(legacy.hint)
        val push = HappyClawWebSocketClient.parseFrame("""{"type":"credential_login","appId":"a","sessionId":"s","event":$event}""") as HappyClawSocketEvent.CredentialLogin
        assertEquals("LOGIN_TIMEOUT", push.event.code); assertEquals("请重新扫码", push.event.hint)
        val server = MockWebServer(); server.start()
        val api = HappyClawApiClient(server.url("/").toString())
        try {
            server.enqueue(MockResponse().setBody("""{"events":[$event],"seq":1,"done":true}"""))
            assertEquals(push.event, api.pollCredentialLogin("a", "s", 0).events.single())
        } finally { api.close(); server.shutdown() }
    }

    @Test fun linkedSourcesAndLoginContracts() = runBlocking {
        val server = MockWebServer(); server.start()
        val api = HappyClawApiClient(server.url("/").toString(), "contract-token")
        val source = """{"id":"s","app_id":"a","path":"credentials/demo.json","format":"json","last_synced_at":null,"last_error":"SOURCE_PARSE_ERROR"}"""
        try {
            suspend fun call(method: String, path: String, response: String, block: suspend () -> Unit): JsonObject {
                server.enqueue(MockResponse().setBody(response))
                block()
                val request = server.takeRequest()
                assertEquals(method, request.method); assertEquals(path, request.path)
                assertEquals("Bearer contract-token", request.getHeader("Authorization"))
                val body = request.body.readUtf8()
                return if (body.isEmpty()) JsonObject(emptyMap()) else HappyClawJson.parseToJsonElement(body).jsonObject
            }
            call("GET", "/api/credentials/apps/a/sources", """{"sources":[$source]}""") {
                assertEquals("SOURCE_PARSE_ERROR", api.fetchCredentialSources("a").single().last_error)
            }
            call("POST", "/api/credentials/apps/a/sources/s/sync", """{"source":$source}""") {
                assertEquals("json", api.syncCredentialSource("a", "s").format)
            }
            assertTrue(call("POST", "/api/credentials/apps/a/login", """{"sessionId":"session"}""") { assertEquals("session", api.startCredentialLogin("a")) }.isEmpty())
            call("GET", "/api/credentials/apps/a/login/session?after=3", """{"events":[{"type":"prompt","seq":4,"id":"sms","label":"验证码","kind":"code"}],"seq":4,"done":false}""") {
                val page = api.pollCredentialLogin("a", "session", 3)
                assertEquals(4L, page.seq); assertEquals("code", page.events.single().kind); assertFalse(page.done)
            }
            call("POST", "/api/credentials/apps/a/login/session/answer", "{}") { api.answerCredentialLogin("a", "session", "sms", "test-code") }.let {
                assertEquals(setOf("id", "value"), it.keys); assertEquals("sms", it.str("id")); assertEquals("test-code", it.str("value"))
            }
            call("POST", "/api/credentials/apps/a/login/session/cancel", "{}") { api.cancelCredentialLogin("a", "session") }
            call("GET", "/api/credentials/apps/a/login/session?after=4", """{"events":[{"type":"result","seq":5,"keys":["cookie"],"values":{"cookie":"must-be-ignored"}}],"seq":5,"done":true}""") {
                val result = api.pollCredentialLogin("a", "session", 4)
                assertEquals(listOf("cookie"), result.events.single().keys)
                assertFalse(HappyClawJson.encodeToString(CredentialLoginPage.serializer(), result).contains("must-be-ignored"))
            }
            Unit
        } finally { api.close(); server.shutdown() }
    }

    @Test fun newCapabilitiesAreIndependentAndResource404DoesNotDisableLogin() = runBlocking {
        val server = MockWebServer(); server.start()
        try {
            val actions: List<Pair<ServerCapability, suspend (HappyClawApiClient) -> Any?>> = listOf(
                ServerCapability.credentialSources to { it.fetchCredentialSources("a") },
                ServerCapability.credentialSources to { it.syncCredentialSource("a", "s") },
                ServerCapability.credentialLogin to { it.startCredentialLogin("a") },
                ServerCapability.credentialLogin to { it.pollCredentialLogin("a", "session", 2) },
                ServerCapability.credentialLogin to { it.answerCredentialLogin("a", "session", "id", "input") },
                ServerCapability.credentialLogin to { it.cancelCredentialLogin("a", "session") },
            )
            for ((cap, action) in actions) HappyClawApiClient(server.url("/").toString()).use { api ->
                server.enqueue(MockResponse().setResponseCode(404).setBody("404 Not Found"))
                repeat(2) { try { action(api); fail() } catch (e: HappyClawApiError.UnsupportedEndpoint) { assertEquals(cap, e.capability) } }
                assertFalse(api.isUnsupported(ServerCapability.credentials))
            }
            assertEquals(actions.size, server.requestCount)
            HappyClawApiClient(server.url("/").toString()).use { api ->
                server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"Credential not found"}"""))
                try { api.pollCredentialLogin("a", "gone", 0); fail() } catch (e: HappyClawApiError.ServerError) { assertEquals(404, e.status) }
                assertFalse(api.isUnsupported(ServerCapability.credentialLogin))
                server.enqueue(MockResponse().setResponseCode(409).setBody("""{"code":"SOURCE_CHANGED","error":"SOURCE_CHANGED"}"""))
                try { api.updateCredentialEntry("a", "e", "replacement", false, null); fail() } catch (e: HappyClawApiError.ServerError) { assertEquals("SOURCE_CHANGED", e.code) }
            }
        } finally { server.shutdown() }
    }

    @Test fun cancellingPollAllowsImmediateResumeAtSameCursor() = runBlocking {
        val server = MockWebServer(); server.start()
        val api = HappyClawApiClient(server.url("/").toString())
        try {
            // Delay a normal response so the server remains available for a fresh connection.
            server.enqueue(MockResponse().setBody("""{"events":[],"seq":99,"done":false}""")
                .setHeadersDelay(2, java.util.concurrent.TimeUnit.SECONDS))
            val poll = async(start = CoroutineStart.UNDISPATCHED) { api.pollCredentialLogin("a", "s", 7) }
            withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)) }
            poll.cancelAndJoin()
            server.enqueue(MockResponse().setBody("""{"events":[],"seq":7,"done":false}"""))
            assertEquals(7L, withTimeout(5_000) { api.pollCredentialLogin("a", "s", 7) }.seq)
            assertEquals(2, server.requestCount)
        } finally { api.close(); server.shutdown() }
    }

    @Test fun modelsDecodeOldAndNewMetadataAndSortWarningsFirst() {
        val old = HappyClawJson.decodeFromString<CredentialApp>("""{"id":"old","name":"Old","slug":"old"}""")
        assertFalse(old.needsRenewal); assertNull(old.login_helper); assertTrue(old.sources.isEmpty())
        val app = HappyClawJson.decodeFromString<CredentialApp>("""{"id":"a","name":"App","slug":"app","login_helper":{"command":"ignored","args":["ignored"]},"expires_at":"2031-01-01T00:00:00Z","expired":true,"expiring_soon":true,"sources":[{"id":"s","path":"credentials/demo.json","format":"json"}],"entries":[{"id":"e","key":"cookie","source_id":"s","source_key":"cookies","source_missing":true,"expires_at":"2031-01-01T00:00:00Z","expired":true,"expiring_soon":true}]}""")
        assertNotNull(app.login_helper); assertTrue(app.entries.single().source_missing)
        assertEquals("cookies", app.entries.single().source_key)
        assertEquals(listOf(app, old), listOf(old, app).expiryFirst())
        assertFalse(HappyClawJson.encodeToString(CredentialApp.serializer(), app).contains("ignored"))
        val push = HappyClawWebSocketClient.parseFrame("""{"type":"credential_login","appId":"a","sessionId":"s","event":{"type":"qr","seq":2,"data":"DEMO"}}""") as HappyClawSocketEvent.CredentialLogin
        assertEquals("s", push.sessionId); assertEquals("DEMO", push.event.data); assertEquals(2L, push.event.seq)
        assertNull(HappyClawWebSocketClient.parseFrame("""{"type":"credential_login","appId":"a","event":{"type":"qr","seq":2}}"""))
    }
}
