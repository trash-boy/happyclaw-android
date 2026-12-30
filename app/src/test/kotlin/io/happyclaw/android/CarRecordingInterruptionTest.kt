package io.happyclaw.android

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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

    @Test fun emptyReadsBackOffAndTimeOutButProgressRestartsTheDeadline() = runTest {
        for (recover in listOf(false, true)) {
            val file = folder.newFile()
            val source = object : Source() {
                override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
                    reads++
                    return if (recover && reads % 101 == 0) 16_000 else 0
                }
            }
            val failures = mutableListOf<Throwable>()
            var limits = 0
            val io = StandardTestDispatcher(testScheduler)
            val session = AndroidWavRecordingSession(source, 16_000, 64_000, file, 1,
                { limits++ }, { failures += it }, io, controlDispatcher = io, nowMs = { testScheduler.currentTime })
            runCurrent()
            assertEquals(1, source.reads)
            testScheduler.advanceTimeBy(2_999)
            assertTrue(failures.isEmpty())
            assertTrue(source.reads in 2..152)
            testScheduler.advanceUntilIdle()
            if (recover) {
                assertEquals(1, limits)
                assertTrue(failures.isEmpty())
                assertEquals(32_000L, session.stopAndFinalize()!!.pcmBytes)
            } else {
                assertEquals(0, limits)
                assertEquals(151, source.reads)
                assertTrue(failures.single() is java.io.IOException)
                assertFalse(file.exists())
            }
            session.cancelAndDelete()
            source.assertClosedOnce()
        }
    }

    @Test fun continuousDigitalSilenceHintsOnceWithoutDiscardingAudioOrCountingShortPauses() = runTest {
        for (interrupted in listOf(false, true)) {
            val source = object : Source() {
                override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
                    buffer.fill(0)
                    if (interrupted && reads % 4 == 3) buffer[0] = 1
                    return super.read(buffer, offset, size)
                }
            }
            val io = StandardTestDispatcher(testScheduler)
            var hints = 0
            var limits = 0
            val session = AndroidWavRecordingSession(source, 16_000, 64_000, folder.newFile(), 12,
                { limits++ }, { fail(it.message) }, io, onQuietPcm = { hints++ }, controlDispatcher = io)
            runCurrent()
            assertEquals(if (interrupted) 0 else 1, hints)
            assertEquals(1, limits)
            assertEquals(12_000L, session.stopAndFinalize()!!.durationMs)
            session.cancelAndDelete()
            source.assertClosedOnce()
        }
    }

    @Test fun api28WithoutConfigurationAndUnsilencedClientAcceptQuietPcm() = runTest {
        for (source in listOf(Source(), MonitoredSource())) {
            val file = folder.newFile()
            var limits = 0
            val failures = mutableListOf<Throwable>()
            val session = AndroidWavRecordingSession(
                source, 16_000, 64_000, file, 1, { limits++ }, { failures += it }, StandardTestDispatcher(testScheduler),
                controlDispatcher = StandardTestDispatcher(testScheduler),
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
                controlDispatcher = StandardTestDispatcher(testScheduler),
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

    @Test fun wavPreparationKeepsTheDeviceOpenAndProtectsTheActiveFile() {
        val source = Source()
        val file = source.prepareDictationWav(folder.root) {}
        try {
            cleanupStaleCarDictationFiles(folder.root)
            assertTrue(file.isFile)
            assertEquals(0, source.releases.get())
        } finally {
            source.release()
            deleteTempAudioFileQuietly(file)
        }
    }

    @Test fun releaseFailureDoesNotMaskCancellationOrWavCreationFailure() {
        val releaseError = IllegalStateException("driver failed to release")
        val source = object : Source() {
            override fun release() {
                super.release()
                throw releaseError
            }
        }
        val cancellation = CancellationException("focus lost")
        val cancelled = assertThrows(CancellationException::class.java) {
            source.prepareDictationWav(folder.root) { throw cancellation }
        }
        assertSame(cancellation, cancelled)
        assertSame(releaseError, cancelled.suppressed.single())
        assertEquals(1, source.releases.get())
        assertFalse(File(folder.root, "dictation").exists())

        folder.newFile("dictation") // A file blocks creation of the cache directory.
        val failed = assertThrows(IOException::class.java) { source.prepareDictationWav(folder.root) {} }
        assertSame(releaseError, failed.suppressed.single())
        assertEquals(2, source.releases.get())
        assertEquals(0, source.reads)
        assertEquals(0, source.stops.get())
    }

    @Test fun cancellingStopBeforeReaderStartsStillReleasesDeviceAndDeletesWav() = runTest {
        val reader = TestCoroutineScheduler()
        val io = StandardTestDispatcher(reader)
        val source = Source()
        val file = source.prepareDictationWav(folder.root) {}
        val session = AndroidWavRecordingSession(source, 16_000, 64_000, file, 1,
            { fail("Unexpected limit") }, { fail(it.message) }, io, controlDispatcher = io)
        val stop = async { session.stopAndFinalize() }
        runCurrent()
        assertEquals(1, source.stops.get())
        assertEquals(0, source.releases.get())
        stop.cancelAndJoin()
        assertTrue(stop.isCancelled)
        reader.advanceUntilIdle()
        session.cancelAndDelete()
        source.assertClosedOnce()
        assertEquals(0, source.reads)
        assertFalse(file.exists())
    }

    @Test fun cancellationDuringDeviceInitializationClosesBeforeAnyRead() = runTest {
        for (cancelAt in 1..2) {
            val file = folder.newFile()
            var checks = 0
            var starts = 0
            val source = object : Source() { override fun start() { starts++ } }
            try {
                AndroidWavRecordingSession(source, 16_000, 64_000, file, 1, { fail() },
                    checkActive = { if (++checks == cancelAt) throw kotlinx.coroutines.CancellationException() })
                fail("Cancellation must propagate")
            } catch (_: kotlinx.coroutines.CancellationException) {
                assertEquals(cancelAt - 1, starts)
                assertEquals(0, source.reads)
                source.assertClosedOnce()
                assertFalse(file.exists())
            }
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
                controlDispatcher = StandardTestDispatcher(testScheduler),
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
