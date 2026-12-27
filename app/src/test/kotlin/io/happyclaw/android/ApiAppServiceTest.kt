package io.happyclaw.android

import io.happyclaw.kit.HappyClawApiClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.ConnectionPool
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

class ApiAppServiceTest {
    @Test fun evictionThroughAppServiceForcesTheNextPostOntoAFreshConnection() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val pool = ConnectionPool()
            val transport = HappyClawApiClient.defaultClient.newBuilder().connectionPool(pool).build()
            val api = HappyClawApiClient(server.url("/").toString(), "test", transport, enableResponseCache = true)
            val service: AppService = ApiAppService(api)
            fun request() = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS))

            service.use {
                service.evictIdleConnections() // Recovery can precede the first request.
                repeat(2) { sequence ->
                    server.enqueue(MockResponse().setBody("""{"user":{"id":"u1","username":"alice","role":"admin","status":"active"}}"""))
                    service.me()
                    assertEquals(sequence, request().sequenceNumber)
                }
                assertEquals(1, pool.idleConnectionCount())

                service.evictIdleConnections()
                assertEquals(0, pool.connectionCount())
                server.enqueue(MockResponse().setBody("{}"))
                service.logout()
                val post = request()
                assertEquals("POST", post.method)
                assertEquals(0, post.sequenceNumber)
                assertEquals(3, server.requestCount)
            }
        }
    }
}
