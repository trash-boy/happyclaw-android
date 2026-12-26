package io.happyclaw.android

import io.happyclaw.kit.MarkdownAsset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class CachedMarkdownImageLoaderTest {
    private fun withTempCache(block: suspend CoroutineScope.(File) -> Unit): Unit = runBlocking {
        val root = Files.createTempDirectory("hc-markdown-loader-test").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun tempFilesUnder(root: File): List<File> =
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()

    private fun allFilesUnder(root: File): List<File> =
        root.walkTopDown().filter { it.isFile }.toList()

    @Test fun slowAssetDoesNotBlockConcurrentDownloadOrCacheHit() = withTempCache { cacheRoot ->
        val slowAsset = MarkdownAsset.Workspace("web:main", "wt", "slow.png")
        val fastAsset = MarkdownAsset.Workspace("web:main", "wt", "fast.png")
        val slowBytes = "slow-image-payload".toByteArray()
        val fastBytes = "fast-image-payload".toByteArray()
        val slowStarted = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        val fastCalls = AtomicInteger(0)

        val loader = CachedMarkdownImageLoader(cacheRoot, "ns-concurrent") { asset ->
            when (asset) {
                slowAsset -> {
                    slowStarted.complete(Unit)
                    releaseSlow.await()
                    slowBytes
                }
                fastAsset -> {
                    fastCalls.incrementAndGet()
                    fastBytes
                }
                else -> error("Unexpected asset: $asset")
            }
        }

        val slowJob = async { loader.bytes(slowAsset) }
        withTimeout(5_000) { slowStarted.await() }

        // While slowAsset is suspended in network fetch, fastAsset must download and cache without blocking.
        val fastResult = withTimeout(5_000) { loader.bytes(fastAsset) }
        assertArrayEquals(fastBytes, fastResult)
        assertEquals(1, fastCalls.get())

        // Subsequent disk cache read for fastAsset must also complete immediately while slowAsset is still pending.
        val fastCached = withTimeout(5_000) { loader.bytes(fastAsset) }
        assertArrayEquals(fastBytes, fastCached)
        assertEquals(1, fastCalls.get())

        releaseSlow.complete(Unit)
        assertArrayEquals(slowBytes, withTimeout(5_000) { slowJob.await() })
        assertTrue(tempFilesUnder(cacheRoot).isEmpty())
    }

    @Test fun concurrentRequestsForSameAssetDeduplicateIntoSingleFetch() = withTempCache { cacheRoot ->
        val asset = MarkdownAsset.Remote("https://example.com/shared.png")
        val expected = "shared-image-bytes".toByteArray()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val bothJoined = CompletableDeferred<Unit>()
        val joined = AtomicInteger(0)
        val calls = AtomicInteger(0)

        val loader = CachedMarkdownImageLoader(
            cacheRoot,
            "ns-dedup",
            onJoinInFlight = { if (joined.incrementAndGet() == 2) bothJoined.complete(Unit) },
        ) {
            calls.incrementAndGet()
            started.complete(Unit)
            release.await()
            expected
        }

        val first = async(Dispatchers.IO) { loader.bytes(asset) }
        withTimeout(5_000) { started.await() }
        val second = async(Dispatchers.IO) { loader.bytes(asset) }
        val third = async(Dispatchers.IO) { loader.bytes(asset) }
        withTimeout(5_000) { bothJoined.await() }
        release.complete(Unit)

        val results = withTimeout(5_000) { awaitAll(first, second, third) }
        results.forEach { assertArrayEquals(expected, it) }
        assertEquals(1, calls.get())
        assertTrue(tempFilesUnder(cacheRoot).isEmpty())
    }

    @Test fun failedAndOversizedFetchesCleanUpInFlightAndAllowRetry() = withTempCache { cacheRoot ->
        val asset = MarkdownAsset.Workspace("web:main", "wt", "flaky.png")
        val expected = "recovered-bytes".toByteArray()
        val calls = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val waiterJoined = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()

        val loader = CachedMarkdownImageLoader(
            cacheRoot,
            "ns-failure",
            onJoinInFlight = { waiterJoined.complete(Unit) },
        ) {
            when (calls.incrementAndGet()) {
                1 -> {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    throw IOException("network timeout")
                }
                2 -> ByteArray(MarkdownAsset.MAX_BYTES + 1)
                else -> expected
            }
        }

        val first = async(Dispatchers.IO) { runCatching { loader.bytes(asset) } }
        withTimeout(5_000) { firstStarted.await() }
        val waiter = async(Dispatchers.IO) { runCatching { loader.bytes(asset) } }
        withTimeout(5_000) { waiterJoined.await() }
        releaseFirst.complete(Unit)

        val firstResult = withTimeout(5_000) { first.await() }
        val waiterResult = withTimeout(5_000) { waiter.await() }
        assertTrue(firstResult.exceptionOrNull() is IOException)
        assertTrue(waiterResult.exceptionOrNull() is IOException)
        assertEquals(1, calls.get())
        assertTrue(allFilesUnder(cacheRoot).isEmpty())

        try {
            loader.bytes(asset)
            fail("Expected IllegalArgumentException for oversized payload")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        assertEquals(2, calls.get())
        assertTrue(allFilesUnder(cacheRoot).isEmpty())

        val recovered = withTimeout(5_000) { loader.bytes(asset) }
        assertArrayEquals(expected, recovered)
        assertEquals(3, calls.get())
        assertEquals(1, allFilesUnder(cacheRoot).size)
        assertTrue(tempFilesUnder(cacheRoot).isEmpty())
    }

    @Test fun cancelledLeaderCleansUpInFlightAndAllowsSubsequentFetch() = withTempCache { cacheRoot ->
        val asset = MarkdownAsset.Workspace("web:main", "wt", "cancel-solo.png")
        val expected = "fresh-bytes".toByteArray()
        val firstStarted = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)

        val loader = CachedMarkdownImageLoader(cacheRoot, "ns-cancel-solo") {
            if (calls.incrementAndGet() == 1) {
                firstStarted.complete(Unit)
                CompletableDeferred<ByteArray>().await()
            } else {
                expected
            }
        }

        val job = launch { loader.bytes(asset) }
        withTimeout(5_000) { firstStarted.await() }
        job.cancelAndJoin()

        assertTrue(allFilesUnder(cacheRoot).isEmpty())
        assertArrayEquals(expected, withTimeout(5_000) { loader.bytes(asset) })
        assertEquals(2, calls.get())
        assertTrue(tempFilesUnder(cacheRoot).isEmpty())
    }

    @Test fun cancelledLeaderHandsOffToActiveWaiter() = withTempCache { cacheRoot ->
        val asset = MarkdownAsset.Workspace("web:main", "wt", "cancel-handover.png")
        val expected = "handover-bytes".toByteArray()
        val firstStarted = CompletableDeferred<Unit>()
        val waiterJoined = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)

        val loader = CachedMarkdownImageLoader(
            cacheRoot,
            "ns-cancel-handover",
            onJoinInFlight = { waiterJoined.complete(Unit) },
        ) {
            if (calls.incrementAndGet() == 1) {
                firstStarted.complete(Unit)
                CompletableDeferred<ByteArray>().await()
            } else {
                expected
            }
        }

        val leader = launch(Dispatchers.IO) { loader.bytes(asset) }
        withTimeout(5_000) { firstStarted.await() }
        val waiter = async(Dispatchers.IO) { loader.bytes(asset) }
        withTimeout(5_000) { waiterJoined.await() }
        leader.cancelAndJoin()

        assertArrayEquals(expected, withTimeout(5_000) { waiter.await() })
        assertEquals(2, calls.get())
        assertEquals(1, allFilesUnder(cacheRoot).size)
        assertTrue(tempFilesUnder(cacheRoot).isEmpty())
    }

    @Test fun cancelledWaiterDoesNotCancelLeader() = withTempCache { cacheRoot ->
        val asset = MarkdownAsset.Workspace("web:main", "wt", "cancel-waiter.png")
        val expected = "leader-still-succeeds".toByteArray()
        val started = CompletableDeferred<Unit>()
        val waiterJoined = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)

        val loader = CachedMarkdownImageLoader(
            cacheRoot,
            "ns-cancel-waiter",
            onJoinInFlight = { waiterJoined.complete(Unit) },
        ) {
            calls.incrementAndGet()
            started.complete(Unit)
            release.await()
            expected
        }

        val leader = async(Dispatchers.IO) { loader.bytes(asset) }
        withTimeout(5_000) { started.await() }
        val waiter = launch(Dispatchers.IO) { loader.bytes(asset) }
        withTimeout(5_000) { waiterJoined.await() }
        waiter.cancelAndJoin()
        release.complete(Unit)

        assertArrayEquals(expected, withTimeout(5_000) { leader.await() })
        assertEquals(1, calls.get())
        assertEquals(1, allFilesUnder(cacheRoot).size)
        assertTrue(tempFilesUnder(cacheRoot).isEmpty())
    }

    @Test fun nullCacheRootDoesNotThrowOnConstruction() {
        val loader = CachedMarkdownImageLoader(cacheRoot = null, namespace = "ns-null-root") {
            error("Unexpected fetch")
        }
        assertNotNull(loader)
    }
}
