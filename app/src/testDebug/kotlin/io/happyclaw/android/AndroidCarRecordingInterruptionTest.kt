package io.happyclaw.android

import android.media.AudioFormat
import android.media.AudioManager.AudioRecordingCallback
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRecordingMonitor
import android.media.MediaRecorder
import android.media.audiofx.AudioEffect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidCarRecordingInterruptionTest {
    @get:Rule val folder = TemporaryFolder()

    // Layoutlib supplies the framework implementation. Android exposes getters but no
    // public constructor for the configurations normally created by the audio service.
    private fun config(session: Int, silenced: Boolean): AudioRecordingConfiguration {
        // Layoutlib doesn't supply the native sample-rate bounds. Leave the monitor's
        // rate unspecified. The WAV session below still checks 16 kHz mono PCM.
        val format = AudioFormat.Builder()
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val source = MediaRecorder.AudioSource.MIC
        val effects = emptyArray<AudioEffect.Descriptor>()
        val constructor = AudioRecordingConfiguration::class.java.declaredConstructors.single {
            it.parameterCount == 12 && it.parameterTypes[8] == Boolean::class.javaPrimitiveType
        }
        constructor.isAccessible = true
        val config = constructor.newInstance(1000, session, source, format, format, 1, "test", 2, silenced,
            source, effects, effects) as AudioRecordingConfiguration
        assertEquals(session, config.clientAudioSessionId)
        assertEquals(silenced, config.isClientSilenced)
        return config
    }

    private class Device : AudioRecordDevice, AudioRecordingMonitor {
        val events = mutableListOf<String>()
        override val audioSessionId = 41
        override var recordingState = AudioRecord.RECORDSTATE_STOPPED
        override val monitor: AudioRecordingMonitor get() {
            monitorAccesses++
            return this
        }
        var monitorAccesses = 0
        var active: AudioRecordingConfiguration? = null
        var registered: AudioRecordingCallback? = null
        var unregistered: AudioRecordingCallback? = null
        var failRegistration = false
        var failUnregistration = false
        var duringRead: () -> Unit = {}
        private lateinit var executor: Executor

        override fun registerAudioRecordingCallback(executor: Executor, callback: AudioRecordingCallback) {
            events += "register"
            if (failRegistration) throw SecurityException()
            this.executor = executor
            registered = callback
        }

        override fun unregisterAudioRecordingCallback(callback: AudioRecordingCallback) {
            events += "unregister"
            unregistered = callback
            if (failUnregistration) throw IllegalStateException()
        }

        override fun getActiveRecordingConfiguration() = active

        fun dispatch(vararg configs: AudioRecordingConfiguration) {
            val listener = requireNotNull(registered)
            executor.execute { listener.onRecordingConfigChanged(configs.toList()) }
        }

        override fun startRecording() {
            events += "start"
            recordingState = AudioRecord.RECORDSTATE_RECORDING
        }

        override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
            events += "read"
            duringRead()
            return size // One successful silent PCM read reaches the one-second cap.
        }

        override fun stop() {
            events += "stop"
            recordingState = AudioRecord.RECORDSTATE_STOPPED
        }

        override fun release() { events += "release" }
    }

    @Test fun api28NeverTouchesMonitorAndApi29AcceptsQuietPcmWithUnrelatedSilencing() = runTest {
        for (sdk in listOf(28, 29)) {
            val device = Device()
            val file = folder.newFile()
            if (sdk == 29) device.duringRead = {
                device.dispatch()
                device.dispatch(config(99, true), config(device.audioSessionId, false))
                device.active = config(99, true)
            }
            var limits = 0
            val failures = mutableListOf<Throwable>()
            val session = AndroidWavRecordingSession(
                AndroidAudioRecordSource(device, sdk), 16_000, 64_000, file, 1,
                { limits++ }, { failures += it }, StandardTestDispatcher(testScheduler), controlDispatcher = StandardTestDispatcher(testScheduler),
            )
            runCurrent()
            assertEquals(32_000L, session.stopAndFinalize()!!.pcmBytes)
            val wav = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("WAV sample rate", 16_000, wav.getInt(24))
            assertEquals(1, limits)
            assertTrue(failures.isEmpty())
            if (sdk == 28) {
                assertEquals(0, device.monitorAccesses)
                assertEquals(listOf("start", "read", "stop", "release"), device.events)
            } else {
                assertEquals(listOf("register", "start", "read", "stop", "unregister", "release"), device.events)
                assertNotNull(device.registered)
                assertSame(device.registered, device.unregistered)
                device.dispatch(config(device.audioSessionId, true)) // Already queued before unregister.
                assertEquals(32_000L, session.stopAndFinalize()!!.pcmBytes)
            }
            assertTrue(file.exists())
            session.cancelAndDelete()
            assertFalse(file.exists())
        }
    }

    @Test fun matchingCallbackAndBothActiveSnapshotsPreemptThePcmLimit() = runTest {
        for (signal in listOf("initial", "callback", "final")) {
            val device = Device()
            val file = folder.newFile()
            val silenced = config(device.audioSessionId, true)
            when (signal) {
                "initial" -> device.active = silenced
                "callback" -> device.duringRead = {
                    device.dispatch(config(99, false), silenced)
                    device.dispatch(silenced)
                }
                "final" -> device.duringRead = { device.active = silenced }
            }
            var limits = 0
            val failures = mutableListOf<Throwable>()
            val session = AndroidWavRecordingSession(
                AndroidAudioRecordSource(device, if (signal == "final") 35 else 29), 16_000, 64_000, file, 1,
                { limits++ }, { failures += it }, StandardTestDispatcher(testScheduler), controlDispatcher = StandardTestDispatcher(testScheduler),
            )
            runCurrent()
            assertTrue(failures.single() is RecordingSilencedException)
            assertTrue(runCatching { session.stopAndFinalize() }.exceptionOrNull() is RecordingSilencedException)
            session.cancelAndDelete()
            assertEquals(0, limits)
            assertFalse(file.exists())
            assertNotNull(device.registered)
            assertSame(device.registered, device.unregistered)
            val reads = if (signal == "initial") emptyList() else listOf("read")
            assertEquals(listOf("register", "start") + reads + listOf("stop", "unregister", "release"), device.events)
        }
    }

    @Test fun registrationAndUnregistrationErrorsStillReleaseTheDevice() = runTest {
        for (failRegistration in listOf(true, false)) {
            val device = Device()
            device.failRegistration = failRegistration
            device.failUnregistration = !failRegistration
            val file = folder.newFile()
            val result = runCatching {
                AndroidWavRecordingSession(
                    AndroidAudioRecordSource(device, 29), 16_000, 64_000, file, 1,
                    {}, {}, StandardTestDispatcher(testScheduler), controlDispatcher = StandardTestDispatcher(testScheduler),
                )
            }
            if (failRegistration) {
                assertTrue(result.exceptionOrNull() is SecurityException)
                assertEquals(listOf("register", "release"), device.events)
            } else {
                val session = result.getOrThrow()
                session.cancelAndDelete()
                session.cancelAndDelete()
                runCurrent()
                assertSame(device.registered, device.unregistered)
                assertEquals(listOf("register", "start", "stop", "unregister", "release"), device.events)
            }
            assertFalse(file.exists())
        }
    }
}
