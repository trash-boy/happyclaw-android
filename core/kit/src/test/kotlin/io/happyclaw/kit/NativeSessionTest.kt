package io.happyclaw.kit

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

class NativeSessionTest {
    @Test fun loginAndTwoFactorPreferJsonBearerOverCookiesIncludingSocketUpgrade() = runBlocking {
        val server = MockWebServer(); server.start()
        val api = HappyClawApiClient(server.url("/").toString())
        val user = """{"id":"test-account","username":"test-account"}"""
        try {
            assertEquals("android", NATIVE_CLIENT_HEADER_VALUE)
            for (mfa in listOf(false, true)) {
                server.enqueue(MockResponse().setBody("""{"user":$user,"session_token":"native-session"}""").addHeader("Set-Cookie", "happyclaw_session=legacy-session; HttpOnly; Path=/"))
                val outcome = if (mfa) api.verifyTwoFactor("test-challenge", "123456") else api.login("test-account", "sample") as LoginOutcome.Authenticated
                assertEquals("native-session", outcome.sessionToken)
                assertEquals("android", server.takeRequest().getHeader("X-HappyClaw-Client"))
                server.enqueue(MockResponse().setBody("""{"user":$user}""")); api.me()
                assertEquals("Bearer native-session", server.takeRequest().getHeader("Authorization"))
                server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send("""{"type":"active_run_snapshot","runs":[],"queuedChatJids":[]}""") }
                }))
                HappyClawWebSocketClient(server.url("/").toString(), outcome.sessionToken).use { socket ->
                    withTimeout(5000) { socket.events().take(2).toList() }
                    val upgrade = server.takeRequest()
                    assertEquals("/ws", upgrade.path); assertEquals("Bearer native-session", upgrade.getHeader("Authorization")); assertNull(upgrade.getHeader("Cookie"))
                }
            }
        } finally { api.close(); server.shutdown() }
    }
}
