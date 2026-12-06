package io.happyclaw.kit

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class CredentialVaultTest {
    private val app = """{"id":"a","name":"工具","slug":"tools","entries":[{"id":"e","key":"KEY","expose_to_agents":true,"env_var_name":"TOOLS_KEY","encrypted_value":"ignored"}]}"""
    @Test fun allVaultEndpointsAndVersionUseBearerWithoutPersistingValues() = runBlocking {
        val server = MockWebServer(); server.start()
        val api = HappyClawApiClient(server.url("/").toString(), "test-session")
        try {
            suspend fun call(method: String, path: String, response: String = "{}", block: suspend () -> Unit): JsonObject {
                server.enqueue(MockResponse().setBody(response).setHeader("Cache-Control", "private, no-store"))
                block()
                val request = server.takeRequest()
                assertEquals(method, request.method); assertEquals(path, request.path)
                assertEquals("Bearer test-session", request.getHeader("Authorization"))
                val text = request.body.readUtf8()
                return if (text.isEmpty()) JsonObject(emptyMap()) else HappyClawJson.parseToJsonElement(text).jsonObject
            }
            call("GET", "/api/credentials", """{"apps":[$app]}""") {
                val apps = api.fetchCredentialApps(); assertTrue(apps.single().entries.single().expose_to_agents)
                assertFalse(HappyClawJson.encodeToString(CredentialApp.serializer(), apps.single()).contains("ignored"))
            }
            call("POST", "/api/credentials/apps", """{"app":$app}""") { api.createCredentialApp("工具", "tools", null, "notes") }.let {
                assertEquals("tools", it.str("slug")); assertEquals("notes", it.str("notes"))
            }
            call("GET", "/api/credentials/apps/a", """{"app":$app}""") { assertEquals("KEY", api.fetchCredentialApp("a").entries.single().key) }
            call("PATCH", "/api/credentials/apps/a") { api.updateCredentialApp("a", "工具", "tools", null, "") }.let { assertEquals(JsonNull, it["url"]) }
            call("POST", "/api/credentials/apps/a/entries") { api.addCredentialEntry("a", "KEY", "sample", true, "TOOLS_KEY") }.let {
                assertEquals("sample", it.str("value")); assertTrue(it.bool("expose_to_agents") == true)
            }
            call("PATCH", "/api/credentials/apps/a/entries/e") { api.updateCredentialEntry("a", "e", null, false, null) }.let {
                assertFalse(it.containsKey("value")); assertEquals(JsonNull, it["env_var_name"])
            }
            call("PATCH", "/api/credentials/apps/a/entries/e") { api.updateCredentialEntry("a", "e", "replacement", true, "TOOLS_KEY") }.let { assertEquals("replacement", it.str("value")) }
            repeat(2) { call("POST", "/api/credentials/apps/a/entries/e/reveal", """{"value":"sample"}""") { assertEquals("sample", api.revealCredentialEntry("a", "e")) } }
            call("PUT", "/api/credentials/apps/a") { api.bulkCredentialEntries("a", mapOf("A" to "b=c")) }.let { assertEquals("b=c", it["entries"]!!.jsonObject.str("A")) }
            call("DELETE", "/api/credentials/apps/a/entries/e") { api.deleteCredentialEntry("a", "e") }
            call("GET", "/api/credentials/audit", """{"items":[{"id":9,"action":"reveal","entry_key":"KEY","actor":"test-actor","created_at":"now"}],"nextCursor":9}""") { assertEquals(9L, api.fetchCredentialAudit().nextCursor) }
            call("GET", "/api/credentials/audit?before=9", """{"items":[],"nextCursor":null}""") { assertNull(api.fetchCredentialAudit(9).nextCursor) }
            call("DELETE", "/api/credentials/apps/a") { api.deleteCredentialApp("a") }
            call("GET", "/api/version", """{"version":"1.2","revision":"abcdef1234","dirty":false,"builtAt":1234567890}""") { val version = api.fetchServerVersion(); assertEquals("1.2 · abcdef1", version.display); assertEquals(1234567890L, version.builtAt) }
            call("GET", "/api/version", """{"version":null,"revision":null,"dirty":null,"builtAt":null}""") { assertEquals("", api.fetchServerVersion().display) }
            Unit
        } finally { api.close(); server.shutdown() }
    }
    @Test fun absentRoutesAreNegativelyCachedButResource404IsNot() = runBlocking {
        val server = MockWebServer(); server.start(); val api = HappyClawApiClient(server.url("/").toString())
        try {
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"Credential not found"}"""))
            try { api.fetchCredentialApp("missing"); fail() } catch (e: HappyClawApiError.ServerError) { assertEquals(404, e.status) }
            assertFalse(api.isUnsupported(ServerCapability.credentials))
            suspend fun missing(cap: ServerCapability, read: suspend () -> Unit) {
                server.enqueue(MockResponse().setResponseCode(404).setBody("404 Not Found"))
                repeat(2) { try { read(); fail() } catch (e: HappyClawApiError.UnsupportedEndpoint) { assertEquals(cap, e.capability) } }
            }
            missing(ServerCapability.credentials) { api.fetchCredentialApps() }
            missing(ServerCapability.serverVersion) { api.fetchServerVersion() }
            missing(ServerCapability.pairing) { api.redeemPairingCode("test-code") }
            assertEquals(4, server.requestCount)
        } finally { api.close(); server.shutdown() }
    }
    @Test fun eachVaultRouteRecognizesMissingCapability() = runBlocking {
        val server = MockWebServer(); server.start()
        val actions: List<suspend (HappyClawApiClient) -> Any?> = listOf(
            { it.fetchCredentialApps() }, { it.fetchCredentialApp("a") },
            { it.createCredentialApp("Tools", "tools", null, "") },
            { it.updateCredentialApp("a", "Tools", "tools", null, "") },
            { it.deleteCredentialApp("a") }, { it.bulkCredentialEntries("a", emptyMap()) },
            { it.addCredentialEntry("a", "K", "v", false, null) },
            { it.updateCredentialEntry("a", "e", null, false, null) },
            { it.deleteCredentialEntry("a", "e") }, { it.revealCredentialEntry("a", "e") },
            { it.fetchCredentialAudit(5) },
        )
        try {
            for (action in actions) HappyClawApiClient(server.url("/").toString()).use { api ->
                server.enqueue(MockResponse().setResponseCode(404).setBody("404 Not Found"))
                repeat(2) { try { action(api); fail() } catch (e: HappyClawApiError.UnsupportedEndpoint) { assertEquals(ServerCapability.credentials, e.capability) } }
            }
            assertEquals(actions.size, server.requestCount)
        } finally { server.shutdown() }
    }
    @Test fun bulkParsingAndValidation() {
        assertEquals(mapOf("A" to "b=c", "B" to "quoted # text", "C" to "literal=ok", "D" to "", "E" to "line\nnext", "F" to "hash#inside"), CredentialInput.parseBulk("""
            # comment
            A=b=c # comment
            B="quoted # text" # comment
            C='literal=ok'
            D=
            E="line\nnext"
            F=hash#inside
        """.trimIndent()))
        listOf("bad", "A='unterminated", "A=\"ok\" junk", "A=1\nA=2", "=empty", (1..201).joinToString("\n") { "K$it=v" }).forEach {
            assertTrue(runCatching { CredentialInput.parseBulk(it) }.isFailure)
        }
        listOf("", "A", "_KEY", "KEY_2").forEach { assertTrue(CredentialInput.validEnvName(it)) }
        listOf("2KEY", "lower", "HAS SPACE", "A-B", "Ä", "A\n").forEach { assertFalse(CredentialInput.validEnvName(it)) }
        assertEquals("my-tools", CredentialInput.slug("My Tools")); assertEquals("app", CredentialInput.slug("工具"))
    }
}
