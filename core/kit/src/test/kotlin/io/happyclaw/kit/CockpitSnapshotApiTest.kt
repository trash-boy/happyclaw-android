package io.happyclaw.kit

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class CockpitSnapshotApiTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() {
        server.shutdown()
    }

    @Test fun decodesSleepingAndPartialSnapshotsWithoutFabricatingZeroes() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"status":"sleeping","capturedAt":"2027-01-01T08:10:00Z","socPercent":76}""")
        )
        val client = HappyClawApiClient(server.url("/").toString(), "token-1")
        val snapshot = client.fetchCockpitSnapshot()
        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/api/cockpit/snapshot", recorded.path)
        assertEquals("Bearer token-1", recorded.getHeader("Authorization"))
        assertEquals(CockpitSnapshotStatus.Sleeping, snapshot.status)
        assertEquals("2027-01-01T08:10:00Z", snapshot.capturedAt)
        assertEquals(76, snapshot.socPercent)
        assertNull(snapshot.rangeKm)
        assertNull(snapshot.tripDistanceKm)
        assertNull(snapshot.energyKwhPer100Km)
    }

    @Test fun mapsPlainHttp404ToCockpitSnapshotUnsupportedEndpoint() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(404)
                .addHeader("Content-Type", "text/plain; charset=UTF-8")
                .setBody("404 Not Found")
        )
        val client = HappyClawApiClient(server.url("/").toString(), "token-1")
        try {
            client.fetchCockpitSnapshot()
            fail("Expected UnsupportedEndpoint")
        } catch (error: HappyClawApiError.UnsupportedEndpoint) {
            assertEquals(ServerCapability.cockpitSnapshot, error.capability)
        }
    }
}
