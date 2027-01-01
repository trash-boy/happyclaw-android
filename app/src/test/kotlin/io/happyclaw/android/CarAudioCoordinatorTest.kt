package io.happyclaw.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.happyclaw.android.CarAudioCoordinator.Session
import io.happyclaw.domain.CarBriefingItem
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarAudioCoordinatorTest {
    private val window = CarRestSessionTest.Window()
    private val events = mutableListOf<String>()
    private val callbacks = mutableListOf<() -> Unit>()
    private var granted = true
    private var loseImmediately = false
    private val audio = CarAudioCoordinator(WindowPolicyCoordinator(window)) { session ->
        object : BriefingAudioFocus {
            override fun request(onLoss: () -> Unit): Boolean {
                events += "request $session"
                callbacks += onLoss
                if (loseImmediately) onLoss()
                return granted
            }
            override fun abandon() { events += "release $session" }
        }
    }
    private class Voice : ReplySpeechEngine {
        override val maxLength = 100
        override suspend fun awaitReady() = true
        var speaking = false
        override suspend fun speak(text: String): Boolean { speaking = true; awaitCancellation() }
        override fun stop() { speaking = false }
        override fun shutdown() {}
    }

    @Test fun allPairsStopBeforeNextFocusRequestAndIgnoreOldLossAndRelease() {
        // Public Android SDK value of AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK (absent in the JVM stub).
        val transientMayDuck = 3
        assertEquals(transientMayDuck, Session.ReplyReading.gain)
        assertEquals(transientMayDuck, Session.RestWake.gain)
        for (first in Session.entries) for (second in Session.entries) {
            events.clear()
            val previous = audio.channel(first)
            val next = audio.channel(second)
            assertTrue(previous.request {
                events += "stop $first"
                previous.abandon()
                assertFalse(audio.channel(Session.RestWake).request { fail() })
            })
            val lateLoss = callbacks.last()
            assertTrue(next.request { events += "stop $second" })
            lateLoss(); previous.abandon()
            assertEquals(second, audio.active)
            assertEquals(listOf("request $first", "stop $first", "release $first", "request $second"), events)
            assertEquals(second.token != null, window.keepAwake)
            callbacks.last()(); next.abandon()
            assertNull(audio.active)
            assertFalse(window.keepAwake)
            assertEquals(listOf("stop $second", "release $second"), events.takeLast(2))
        }
    }

    @Test fun denialImmediateLossAndThrowingStopCannotLeavePhantomOwnership() {
        val channel = audio.channel(Session.CommuteBriefing)
        granted = false
        assertFalse(channel.request { fail() })
        granted = true
        loseImmediately = true
        assertFalse(channel.request { fail() })
        loseImmediately = false
        assertNull(audio.active)
        assertFalse(window.keepAwake)
        assertTrue(channel.request { error("failed to stop") })
        assertFalse(audio.channel(Session.VoiceDictation).request { fail() })
        assertNull(audio.active)
        assertFalse(window.keepAwake)
        assertTrue(channel.request { })
        channel.abandon()
    }

    @Test fun actualPlayersPreemptSynchronouslyAndPauseNeverResumes() = runTest {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        owner.lifecycle.addObserver(audio)
        val reply = Voice()
        val briefing = Voice()
        val wake = Voice()
        val reader = ReplySpeechController(this, { reply }, audio.channel(Session.ReplyReading)) { fail() }
        val player = CarBriefingPlayer(listOf(CarBriefingItem("title", "hello")), this,
            audio.channel(Session.CommuteBriefing)) { briefing }
        reader.toggle("r", "reply"); runCurrent()
        assertTrue(reply.speaking)
        player.toggle()
        assertFalse(reply.speaking)
        assertNull(reader.activeId.value)
        runCurrent()
        assertTrue(briefing.speaking && window.keepAwake)
        val greeting = launch { playRestWake(audio.channel(Session.RestWake), { wake }) { listOf("wake") } }
        runCurrent()
        assertTrue(wake.speaking)
        assertFalse(briefing.speaking || player.state.value.playing || window.keepAwake)
        val dictation = audio.channel(Session.VoiceDictation)
        var stopped = false
        assertTrue(dictation.request { stopped = true })
        assertTrue(greeting.isCancelled)
        assertFalse(wake.speaking)
        assertTrue(window.keepAwake)
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertTrue(stopped)
        assertFalse(window.keepAwake)
        assertFalse(dictation.request { fail() })
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        runCurrent()
        assertNull(audio.active)
        assertFalse(briefing.speaking || wake.speaking || reply.speaking)
        player.dispose(); reader.dispose()
    }

    @Test fun scopeCancellationBeforeDispatchOrWhileSpeakingReleasesPlayerAndWindow() = runTest {
        for (dispatch in listOf(false, true)) {
            val scope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
            val voice = Voice()
            val player = CarBriefingPlayer(listOf(CarBriefingItem("title", "hello")), scope,
                audio.channel(Session.CommuteBriefing)) { voice }
            player.toggle()
            if (dispatch) runCurrent()
            scope.cancel(); runCurrent()
            assertFalse(window.keepAwake || player.state.value.playing || voice.speaking)
            assertNull(audio.active)
        }
    }
}
