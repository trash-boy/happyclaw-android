package io.happyclaw.kit

import org.junit.Assert.*
import org.junit.Test

class OrderingAndUrlTest {
    @Test
    fun pinnedBeforeRecent() {
        val sessions =
            listOf(
                SessionInfo(
                    "s1",
                    "Old",
                    createdAt = "2026-12-01T08:00:00Z",
                    lastActiveAt = "2026-12-02T10:00:00Z",
                ),
                SessionInfo(
                    "s2",
                    "New",
                    createdAt = "2026-12-04T08:00:00Z",
                    lastActiveAt = "2026-12-05T08:00:00Z",
                ),
                SessionInfo(
                    "s3",
                    "Pinned Older",
                    createdAt = "2026-12-01T08:00:00Z",
                    lastActiveAt = "2026-12-01T09:00:00Z",
                    pinnedAt = "2026-12-01T10:00:00Z",
                ),
                SessionInfo(
                    "s4",
                    "Pinned Newer",
                    createdAt = "2026-12-01T08:00:00Z",
                    lastActiveAt = "2026-12-04T09:00:00Z",
                    pinnedAt = "2026-12-02T10:00:00Z",
                ),
            )
        assertEquals(listOf("s4", "s3", "s2", "s1"), SessionOrdering.sort(sessions).map { it.id })
    }

    @Test
    fun deterministicTiesFractionalAndInvalidDates() {
        val sessions =
            listOf(
                SessionInfo("z", "Z", createdAt = "bad"),
                SessionInfo("b", "B", createdAt = "2026-12-05T08:00:00.123Z"),
                SessionInfo("a", "A", createdAt = "bad"),
                SessionInfo("c", "C", createdAt = "2026-12-05T08:00:00Z"),
            )
        assertEquals(listOf("b", "c", "a", "z"), SessionOrdering.sort(sessions).map { it.id })
    }

    @Test
    fun addressRoundTrip() {
        assertEquals("web:abc#agent:sess-1", SessionAddress.runtimeJid("web:abc", "sess-1"))
        assertEquals("web:abc" to "sess-1", SessionAddress.split("web:abc#agent:sess-1"))
        assertEquals("web:abc" to null, SessionAddress.split("web:abc#agent:"))
        assertEquals("web:abc" to null, SessionAddress.split("web:abc"))
    }

    @Test
    fun swiftUrlNormalization() {
        val cases =
            mapOf(
                "  " to "",
                "https://claw.example.com/root/// " to "https://claw.example.com/root",
                "claw.example.com" to "https://claw.example.com",
                "localhost:3000/" to "http://localhost:3000",
                "203.0.113.10" to "http://203.0.113.10",
                "nas.local" to "http://nas.local",
                "nas.lan" to "http://nas.lan",
                "claw.example.com:8443/path" to "http://claw.example.com:8443/path",
                "claw.example.com:443" to "https://claw.example.com:443",
                "[::1]:3000" to "http://[::1]:3000",
                "http://public.example.com/" to "http://public.example.com",
            )
        cases.forEach { (input, expected) ->
            assertEquals(input, expected, ServerUrl.normalize(input))
        }
    }

    @Test
    fun pairingLinkParsing() {
        val link =
            HCPairingLink.parse(
                "happyclaw://pair?server=https%3A%2F%2Fclaw.example.com%3A8443&code=abcdefghijklmnop"
            )!!
        assertEquals("claw.example.com:8443", link.hostDisplay)
        assertEquals("abcdefghijklmnop", link.code)
        assertEquals(
            "https://claw.example.com",
            HCPairingLink.parse("https://claw.example.com/pair?code=abcdefghijklmnop")?.serverURL,
        )
        assertNull(HCPairingLink.parse("https://claw.example.com/pair?code=short"))
        assertNull(
            HCPairingLink.parse("happyclaw://other?server=https://x.com&code=abcdefghijklmnop")
        )
        assertEquals("[::1]:8080", HCPairingLink.formatHostDisplay("http://[::1]:8080"))
    }
}
