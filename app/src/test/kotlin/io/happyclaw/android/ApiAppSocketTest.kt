package io.happyclaw.android

import io.happyclaw.kit.HappyClawSocketEvent.Connected
import io.happyclaw.kit.HappyClawSocketEvent.Disconnected
import io.happyclaw.kit.HappyClawWebSocketClient
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.produceIn
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

class ApiAppSocketTest {
    private fun upgrade() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }
    })

    @Test
    fun reconnectReplacesStalledHandshakeBeforeItsFailureCallback() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            server.enqueue(upgrade())
            val cancelled = CompletableDeferred<Boolean>()
            val releaseFailure = CountDownLatch(1)
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                try {
                    chain.proceed(chain.request())
                } catch (failure: IOException) {
                    // Keep OkHttp's onFailure pending until the replacement has connected.
                    cancelled.complete(chain.call().isCanceled())
                    releaseFailure.await(10, TimeUnit.SECONDS)
                    throw failure
                }
            }.build()
            val client = HappyClawWebSocketClient(
                server.url("/").toString(), "test", client = http,
                sleep = { fail("Interrupting a handshake must skip backoff") },
            )
            ApiAppSocket(client).use { socket ->
                withTimeout(5_000) {
                    val events = socket.events.produceIn(this)
                    try {
                        val request = withContext(Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS) }
                        assertEquals("/ws", request?.path)
                        socket.reconnect()
                        assertTrue(cancelled.await())
                        assertEquals(Disconnected(null), events.receive())
                        assertEquals(Connected, events.receive())
                        assertEquals(2, server.requestCount)
                    } finally {
                        releaseFailure.countDown()
                        events.cancel()
                    }
                }
            }
        }
    }

    @Test
    fun reconnectWakesBackoffOnceAndAllowsImmediateConnectedRetry() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(503))
            repeat(2) { server.enqueue(upgrade()) }
            val sleeping = CompletableDeferred<Long>()
            val firstCallFinished = CompletableDeferred<Unit>()
            val http = OkHttpClient()
            http.dispatcher.idleCallback = Runnable { firstCallFinished.complete(Unit) }
            val client = HappyClawWebSocketClient(
                server.url("/").toString(), "test", client = http,
                sleep = { delayMillis ->
                    sleeping.complete(delayMillis)
                    awaitCancellation()
                },
                clock = { 0L },
            )
            ApiAppSocket(client).use { socket ->
                withTimeout(5_000) {
                    // As on Main.immediate, waking the sleeper can start a handshake inline.
                    val events = socket.events.produceIn(this + Dispatchers.Unconfined)
                    try {
                        assertTrue(events.receive() is Disconnected)
                        assertEquals(1_000L, sleeping.await())
                        // Let the 503 callback finish so cancellation can resume the loop inline.
                        firstCallFinished.await()
                        socket.reconnect()
                        assertEquals(Connected, events.receive())
                        assertEquals(2, server.requestCount)

                        // Waking backoff must leave the force throttle available at the same instant.
                        socket.reconnect()
                        assertTrue(events.receive() is Disconnected)
                        assertEquals(Connected, events.receive())
                        assertEquals(3, server.requestCount)
                    } finally {
                        events.cancel()
                    }
                }
            }
        }
    }
}
