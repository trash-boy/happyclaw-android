package io.happyclaw.android

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AttachmentInputTest {
    /** An arbitrarily long log/video with no backing array. */
    private class GeneratedStream(private val length: Long) : InputStream() {
        var consumed = 0L
        var closes = 0
        var maxRequest = 0
        override fun read(): Int = if (consumed == length) -1 else { consumed++; 42 }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            maxRequest = maxOf(maxRequest, len)
            if (consumed == length) return -1
            val n = minOf(len.toLong(), length - consumed).toInt()
            b.fill(42, off, off + n)
            consumed += n
            return n
        }
        override fun close() { closes++ }
    }

    // Isolate the stream stress test from layoutlib and Gradle's much larger worker heap.
    @Test fun actualLimitsAndCancellationFitInA48MiBJvm() {
        val classpath = listOf(
            AttachmentInputTest::class.java, AttachmentLimits::class.java, Unit::class.java,
            kotlinx.coroutines.Dispatchers::class.java, okio.Buffer::class.java,
            org.junit.Assert::class.java, org.hamcrest.Matcher::class.java,
        ).map { java.io.File(it.protectionDomain.codeSource.location.toURI()) }.distinct()
        val process = ProcessBuilder(
            java.io.File(System.getProperty("java.home"), "bin/java").absolutePath,
            "-Xmx48m", "-cp", classpath.joinToString(java.io.File.pathSeparator), AttachmentInputTest::class.java.name,
        ).redirectErrorStream(true).start()
        try {
            assertTrue("Heap probe timed out", process.waitFor(45, TimeUnit.SECONDS))
            assertEquals(process.inputStream.bufferedReader().use { it.readText() }, 0, process.exitValue())
        } finally {
            process.destroyForcibly()
        }
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            val tests = AttachmentInputTest()
            tests.unknownOrUnderreportedGiantFileStopsAtOneByteOverLimit()
            tests.cancellationClosesABlockedReadExactlyOnceAndAllowsRetry()
            runBlocking {
                val limit = AttachmentLimits.FILE_BYTES
                val stream = GeneratedStream(limit.toLong())
                val bytes = readPickedBytes(limit, { null }) { stream }
                assertEquals(limit, bytes.size)
                assertEquals(42, bytes.last().toInt())
                assertEquals(1, stream.closes)
            }
        }
    }

    @Test fun knownOversizeNeverOpensEitherKindOfInput() = runBlocking {
        for (limit in listOf(AttachmentLimits.IMAGE_BYTES, AttachmentLimits.FILE_BYTES)) {
            for (size in listOf(limit + 1L, Long.MAX_VALUE)) {
                try {
                    readPickedBytes(limit, { size }) { error("Must not open") }
                    fail("Accepted $size")
                } catch (_: InputTooLarge) { }
            }
        }
    }

    @Test fun unknownOrUnderreportedGiantFileStopsAtOneByteOverLimit() = runBlocking {
        for ((limit, reported) in listOf(AttachmentLimits.FILE_BYTES to null, AttachmentLimits.IMAGE_BYTES to 1L, 1024 to -1L)) {
            val input = GeneratedStream(1L shl 40)
            try {
                readPickedBytes(limit, { reported }) { input }
                fail("File was truncated instead of rejected")
            } catch (_: InputTooLarge) { }
            assertEquals(limit + 1L, input.consumed)
            assertTrue(input.maxRequest <= DEFAULT_BUFFER_SIZE)
            assertEquals(1, input.closes)
        }
    }

    @Test fun exactLimitShortAndEmptyInputsAreReadWithoutTrustingSizeHints() = runBlocking {
        val input = GeneratedStream(8193)
        val bytes = readPickedBytes(8193, { 8193L }) { input }
        assertEquals(8193, bytes.size)
        assertTrue(bytes.all { it == 42.toByte() })
        assertEquals(1, input.closes)
        val payload = byteArrayOf(1, 2, 3)
        for (size in listOf(null, -1L, 0L, 1L, 9L)) {
            assertArrayEquals(payload, readPickedBytes(9, { size }) { payload.inputStream() })
        }
        assertTrue(readPickedBytes(9, { null }) { ByteArrayInputStream(byteArrayOf()) }.isEmpty())
    }

    @Test fun missingBrokenAndNonProgressingStreamsFailAndReleaseResources() = runBlocking {
        for (mode in 0..2) {
            var closed = false
            try {
                readPickedBytes(16, { null }) {
                    if (mode == 0) null else object : InputStream() {
                        override fun read(): Int = throw IOException("USB disconnected")
                        override fun read(b: ByteArray, off: Int, len: Int): Int = if (mode == 1) read() else 0
                        override fun close() { closed = true }
                    }
                }
                fail("Expected read failure")
            } catch (_: IOException) { }
            assertEquals(mode != 0, closed)
        }
    }

    @Test fun cancellationClosesABlockedReadExactlyOnceAndAllowsRetry() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val released = CountDownLatch(1)
        val closes = AtomicInteger()
        val job = launch {
            readPickedBytes(64, { null }) {
                object : InputStream() {
                    override fun read(): Int {
                        entered.complete(Unit)
                        check(released.await(10, TimeUnit.SECONDS))
                        throw IOException("Closed")
                    }
                    override fun close() { closes.incrementAndGet(); released.countDown() }
                }
            }
            fail("Cancelled read returned data")
        }
        withTimeout(5_000) { entered.await(); job.cancelAndJoin() }
        assertEquals(1, closes.get())
        assertArrayEquals(byteArrayOf(5), readPickedBytes(1, { null }) { byteArrayOf(5).inputStream() })
    }

    @Test fun cancellationDuringSizeQuerySignalsProviderWithoutOpeningStream() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val released = CountDownLatch(1)
        val job = launch {
            readPickedBytes(64, {
                entered.complete(Unit)
                check(released.await(10, TimeUnit.SECONDS))
                null
            }, released::countDown) { error("Opened after cancellation") }
        }
        withTimeout(5_000) { entered.await(); job.cancelAndJoin() }
        assertEquals(0L, released.count)
    }
}
