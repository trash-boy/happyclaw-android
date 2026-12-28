package io.happyclaw.android

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CarRecordingInterruptionTest {
    @get:Rule val folder = TemporaryFolder()

    // One full read would reach the PCM limit, even if the samples are all zero.
    private open class Source : PcmAudioSource {
        val stops = AtomicInteger()
        val releases = AtomicInteger()
        var reads = 0
        override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
            reads++
            return size
        }
        override fun stop() { stops.incrementAndGet() }
        override fun release() { releases.incrementAndGet() }
        fun assertClosedOnce() {
            assertEquals(1, stops.get())
            assertEquals(1, releases.get())
        }
    }

    private open class MonitoredSource : Source() {
        lateinit var silence: () -> Unit
        var silenced = false
        override fun observeSilencing(onSilenced: () -> Unit) { silence = onSilenced }
        override fun start() { assertTrue("Monitor before startup", ::silence.isInitialized) }
        override fun isSilenced() = silenced
    }

    @Test fun api28WithoutConfigurationAndUnsilencedClientAcceptQuietPcm() = runTest {
        for (source in listOf(Source(), MonitoredSource())) {
            val file = folder.newFile()
            var limits = 0
            val failures = mutableListOf<Throwable>()
            val session = AndroidWavRecordingSession(
                source, 16_000, 64_000, file, 1, { limits++ }, { failures += it }, StandardTestDispatcher(testScheduler),
            )
            runCurrent()
            val result = requireNotNull(session.stopAndFinalize())
            assertEquals(32_000L, result.pcmBytes)
            assertTrue(file.exists())
            assertEquals(1, limits)
            assertTrue(failures.isEmpty())
            if (source is MonitoredSource) source.silence() // Queued after unregister.
            assertTrue(file.exists())
            session.cancelAndDelete()
            session.cancelAndDelete()
            assertFalse(file.exists())
            source.assertClosedOnce()
        }
    }

    @Test fun initialSilenceCallbackAndFinalSnapshotAllBeatSuccessfulReadsAndPcmLimit() = runTest {
        val initial = MonitoredSource().apply { silenced = true }
        val duringRead = object : MonitoredSource() {
            override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
                silence()
                silence()
                return super.read(buffer, offset, size)
            }
        }
        val delayedCallback = object : MonitoredSource() {
            override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
                silenced = true
                return super.read(buffer, offset, size)
            }
        }
        for (source in listOf(initial, duringRead, delayedCallback)) {
            val file = folder.newFile()
            var limits = 0
            val failures = mutableListOf<Throwable>()
            val session = AndroidWavRecordingSession(
                source, 16_000, 64_000, file, 1, { limits++ }, { failures += it }, StandardTestDispatcher(testScheduler),
            )
            runCurrent()
            assertEquals(if (source === initial) 0 else 1, source.reads)
            assertTrue(failures.single() is RecordingSilencedException)
            assertEquals(0, limits)
            assertFalse(file.exists())
            assertTrue(runCatching { session.stopAndFinalize() }.exceptionOrNull() is RecordingSilencedException)
            session.cancelAndDelete()
            source.silence()
            source.assertClosedOnce()
        }
    }

    @Test fun monitorOrStartupFailureClosesWithoutReadingOrPublishingAWav() = runTest {
        val registrationFailure = object : Source() {
            override fun observeSilencing(onSilenced: () -> Unit) = throw SecurityException("monitor unavailable")
            override fun start() = fail("Capture must not start after failed registration")
        }
        val startupFailure = object : MonitoredSource() {
            override fun start() {
                super.start()
                throw SecurityException("microphone unavailable")
            }
        }
        for (source in listOf(registrationFailure, startupFailure)) {
            val file = folder.newFile()
            val failures = mutableListOf<Throwable>()
            var limits = 0
            val result = runCatching {
                AndroidWavRecordingSession(
                    source, 16_000, 64_000, file, 1, { limits++ }, { failures += it }, StandardTestDispatcher(testScheduler),
                )
            }
            runCurrent()
            assertEquals(0, source.reads)
            assertTrue(result.exceptionOrNull() is SecurityException)
            assertTrue(failures.isEmpty())
            assertEquals(0, limits)
            assertFalse(file.exists())
            source.assertClosedOnce()
        }
        startupFailure.silence()
        startupFailure.assertClosedOnce()
    }

    @Test fun silencingDuringTimerStopUnblocksReadAndConcurrentCancelOnlyReleasesOnce() = runTest {
        val reading = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        val source = object : MonitoredSource() {
            override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
                reading.countDown()
                stopped.await(5, TimeUnit.SECONDS)
                finishRead.await(5, TimeUnit.SECONDS)
                return size
            }
            override fun stop() {
                super.stop()
                stopped.countDown()
            }
        }
        val file: File = folder.newFile()
        val limits = AtomicInteger()
        val session = AndroidWavRecordingSession(source, 16_000, 64_000, file, 1, { limits.incrementAndGet() })
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            source.silence()
            assertTrue(stopped.await(5, TimeUnit.SECONDS))
            val result = async { session.stopAndFinalize() }
            runCurrent()
            session.cancelAndDelete()
            source.silence()
            session.cancelAndDelete()
            finishRead.countDown()
            assertNull(result.await())
            source.assertClosedOnce()
            assertFalse(file.exists())
            assertEquals(0, limits.get())
        } finally {
            finishRead.countDown()
            session.cancelAndDelete()
        }
    }
}
