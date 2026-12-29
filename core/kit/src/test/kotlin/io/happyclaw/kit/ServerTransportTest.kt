package io.happyclaw.kit

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class ServerTransportTest {
    @Test fun publicHostsPreferTlsRegardlessOfPortAndLocalServersCanOptInToTls() {
        for (raw in listOf("CLAW.example.com:8443/App/Path/", "example.com:80", "example.com:3000",
            "203.0.113.10:8080", "[2001:db8::1]:8443", "localhost.example:80", "HTTPS://NAS.local:3000")) {
            assertNull(raw, ServerUrl.cleartextOrigin(ServerUrl.connection(raw)))
        }
        HappyClawApiClient(" CLAW.example.com:8443/App/Path/ ").use {
            assertEquals("https://claw.example.com:8443/App/Path", it.baseUrl.toString())
        }
        assertEquals(80, ServerUrl.connection("example.com:80").port)
        for (raw in listOf("localhost:3000", "nas.local", "nas.lan", "127.0.0.1", "[::1]:443", "[fd00::1]")) {
            assertEquals(raw, "http://$raw", ServerUrl.cleartextOrigin(ServerUrl.connection(raw)))
        }
        for (raw in listOf("", "https://", "http:/nas", "http:///nas", "ws://nas.local", "ftp://example.com", "host:65536")) {
            assertNull(raw, ServerUrl.connectionOrNull(raw))
            assertThrows(raw, HappyClawApiError.InvalidBaseUrl::class.java) { ServerUrl.connection(raw) }
        }
    }

    @Test fun onlyLocalLiteralsAndLanNamesGetAnImplicitCleartextOrigin() {
        fun ip(a: Int, b: Int) = listOf(a, b, 0, 1).joinToString(".")
        for (host in listOf("mac", "my-nas-01", ip(10, 1), ip(172, 16), ip(172, 31), ip(192, 168),
            ip(169, 254), ip(100, 64), ip(100, 127), "[fe80::1]", "[fc00::1]")) {
            val server = ServerUrl.connection("$host:3000/proxy/")
            assertEquals("http://$host:3000", ServerUrl.cleartextOrigin(server))
            assertEquals("/proxy", server.encodedPath)
        }
        assertEquals("http://[::1]", ServerUrl.cleartextOrigin(ServerUrl.connection("::1")))
        for (host in listOf("localhost@claw.example", "nas.local.example", "node.example.ts.net", "0x7f000001",
            "2130706433", "-invalid", "mac.", "0127.0.0.1", "127.0.0.256", ip(172, 15), ip(172, 32),
            ip(100, 63), ip(100, 128), "[2001:db8::1]")) {
            assertTrue(host, ServerUrl.connection("$host:8443").isHttps)
        }
        assertTrue(ServerUrl.connection("2001:db8::1").isHttps)
        assertFalse(ServerUrl.connection("host.office.local.:3000").isHttps)
        for (host in listOf(".local", "a..lan", "-bad.local", "nas.local..", "[::ffff:252.1.2.3]")) {
            assertNotEquals(host, false, ServerUrl.connectionOrNull("$host:8443")?.isHttps)
        }
    }

    @Test fun originsAreCanonicalAndExcludeUserInfoPathsAndQueries() {
        val url = ServerUrl.connection("HTTP://user:password@EXAMPLE.com:80/prefix/?secret=value#fragment")
        assertEquals("http://example.com/prefix", url.toString())
        assertEquals("http://example.com", ServerUrl.cleartextOrigin(url))
        assertEquals("http://[::1]:3000", ServerUrl.cleartextOrigin(ServerUrl.connection("http://[0:0:0:0:0:0:0:1]:3000/a")))
        val pair = HCPairingLink.parse("happyclaw://pair?server=http://EXAMPLE.com:8443/base&code=0123456789abcdef")!!
        assertEquals("http://example.com:8443", ServerUrl.cleartextOrigin(ServerUrl.connection(pair.serverURL)))
    }

    @Test fun neitherAuthenticatedRequestsNorSocketHandshakesFollowRedirectsToAnotherOrigin() = runBlocking {
        MockWebServer().use { server ->
            MockWebServer().use { other ->
                other.enqueue(MockResponse().setResponseCode(401))
                val location = other.url("/unapproved")
                repeat(2) { server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", location)) }
                val base = server.url("/prefix/").toString()
                HappyClawApiClient(base, "cookie:session=test").use { api ->
                    try {
                        api.me()
                        fail("The redirect must be returned as an API error")
                    } catch (failure: HappyClawApiError.ServerError) {
                        assertEquals(302, failure.status)
                    }
                }
                HappyClawWebSocketClient(base, "cookie:session=test").use { socket ->
                    assertTrue(withTimeout(5000) { socket.events().first() } is HappyClawSocketEvent.Disconnected)
                }
                assertEquals(2, server.requestCount)
                assertEquals(0, other.requestCount)
            }
        }
    }
}
