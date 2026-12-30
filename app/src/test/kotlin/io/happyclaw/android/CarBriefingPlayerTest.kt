package io.happyclaw.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.happyclaw.domain.CarBriefingItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarBriefingPlayerTest {
    private val cards = listOf("晨报", "收件箱", "工作").map { CarBriefingItem(it, it) }

    private class Voice : ReplySpeechEngine {
        override val maxLength = 2
        val spoken = mutableListOf<String>()
        val rates = mutableListOf<Float>()
        val pending = mutableListOf<CompletableDeferred<Boolean>>()
        var stops = 0
        var releases = 0
        var rejectRate = false
        var ready = CompletableDeferred(true)
        override suspend fun awaitReady() = ready.await()
        override fun setRate(rate: Float): Boolean { rates += rate; return !rejectRate }
        override suspend fun speak(text: String): Boolean {
            spoken += text
            return CompletableDeferred<Boolean>().also { pending += it }.await()
        }
        override fun stop() { stops++ }
        override fun shutdown() { releases++ }
    }

    @Test fun playsEveryChunkInOrderStopsAtEndAndReplaysFromFirst() = runTest {
        val focus = FakeSpeechFocus()
        val voice = Voice()
        val player = CarBriefingPlayer(cards, this, CarAudioCoordinator(focus)) { voice }
        player.toggle()
        runCurrent()
        for ((i, index) in listOf(0, 1, 1, 2).withIndex()) {
            assertEquals(index, player.state.value.index)
            assertTrue(player.state.value.playing)
            assertEquals(0, focus.releases)
            voice.pending[i].complete(true)
            runCurrent()
        }
        assertEquals(listOf("晨报", "收件", "箱", "工作"), voice.spoken)
        assertEquals(BriefingPlayback(index = 2, completed = true), player.state.value)
        assertEquals(1, focus.requests)
        assertEquals(1, focus.releases)
        assertEquals(1, voice.releases)
        player.toggle(); runCurrent()
        assertEquals(0, player.state.value.index)
        assertEquals("晨报", voice.spoken.last())
        player.dispose()
    }

    @Test fun manualNavigationAndSpeedCancelOldCallbacksAndPausedSelectionStaysSilent() = runTest {
        val voice = Voice()
        val focus = FakeSpeechFocus()
        val player = CarBriefingPlayer(cards, this, CarAudioCoordinator(focus)) { voice }
        player.previous(); player.toggle(); runCurrent()
        voice.pending.single().complete(true)
        player.next(); runCurrent()
        player.previous(); runCurrent()
        player.cycleRate(); runCurrent()
        voice.pending[1].complete(false); voice.pending[2].complete(true); runCurrent()
        assertEquals(BriefingPlayback(playing = true, rate = 1.25f), player.state.value)
        assertEquals(listOf("晨报", "收件", "晨报", "晨报"), voice.spoken)
        assertEquals(listOf(1f, 1f, 1f, 1.25f), voice.rates)
        assertEquals(3, voice.stops)
        player.toggle(); player.next(); player.next(); player.next(); player.cycleRate()
        voice.pending.last().complete(true); runCurrent()
        assertEquals(BriefingPlayback(index = 2, rate = 1.5f), player.state.value)
        assertEquals(4, voice.spoken.size)
        assertEquals(1, focus.releases)
        player.cycleRate(); player.toggle(); runCurrent()
        assertEquals(1f, voice.rates.last())
        assertEquals("工作", voice.spoken.last())
        player.dispose()
    }

    @Test fun emptyQueueDeniedFocusAndEngineErrorsNeverAdvanceAndAllowRetry() = runTest {
        val voice = Voice()
        val focus = FakeSpeechFocus()
        val empty = CarBriefingPlayer(emptyList(), this, CarAudioCoordinator(focus)) { error("no voice expected") }
        empty.toggle(); empty.next(); empty.cycleRate(); empty.dispose()
        assertEquals(BriefingPlayback(), empty.state.value)
        assertEquals(0, focus.requests)
        val player = CarBriefingPlayer(cards, this, CarAudioCoordinator(focus)) { voice }
        focus.allow = false
        player.toggle(); runCurrent()
        assertEquals(R.string.briefing_focus_unavailable, player.state.value.error)
        assertTrue(voice.spoken.isEmpty())
        focus.allow = true
        voice.rejectRate = true
        player.toggle(); runCurrent()
        assertEquals(R.string.reply_speech_unavailable, player.state.value.error)
        voice.rejectRate = false
        player.toggle(); runCurrent()
        voice.pending.single().complete(false); runCurrent()
        assertEquals(BriefingPlayback(error = R.string.reply_speech_unavailable), player.state.value)
        assertEquals(2, focus.releases)
        assertEquals(2, voice.releases)
        player.toggle(); runCurrent()
        assertEquals(BriefingPlayback(playing = true), player.state.value)
        player.dispose()
    }

    @Test fun firstWindowFocusBeforeQueueArrivalAllowsOneStartButLateFocusCannotReviveIt() {
        val loading = BriefingAutoPlay()
        loading.onWindowFocusChanged(true)
        assertTrue(loading.consume(true, true, false))
        assertFalse(loading.consume(true, true, false))

        val readyBeforeFocus = BriefingAutoPlay()
        assertFalse(readyBeforeFocus.consume(true, false, false))
        readyBeforeFocus.onWindowFocusChanged(true)
        assertFalse(readyBeforeFocus.consume(true, true, false))

        // When navigating inside an already focused host, the first event can be a loss.
        val alreadyAttached = BriefingAutoPlay()
        alreadyAttached.onWindowFocusChanged(false)
        alreadyAttached.onWindowFocusChanged(true)
        assertFalse(alreadyAttached.consume(true, true, false))
    }

    @Test fun splitScreenLossBeforeTheQueueArrivesConsumesAutoplayEvenAfterRefocus() = runTest {
        val focus = FakeSpeechFocus()
        val audio = CarAudioCoordinator(focus)
        val gate = BriefingAutoPlay()
        gate.onWindowFocusChanged(true)
        gate.onWindowFocusChanged(false) // Multi-resume keeps the lifecycle RESUMED.
        gate.onWindowFocusChanged(true)
        val player = CarBriefingPlayer(cards, this, audio) { Voice() }
        if (gate.consume(true, true, audio.recordingActive)) player.startAutomatically()
        runCurrent()
        assertEquals(0, focus.requests)
        assertFalse(player.state.value.playing)
        player.toggle()
        runCurrent()
        assertTrue(player.state.value.playing)
        player.dispose()
    }

    @Test fun splitScreenLossWhileStoppingPreviousSpeechCancelsPendingHandoff() = runTest {
        val focus = FakeSpeechFocus()
        val audio = CarAudioCoordinator(focus)
        val voice = Voice()
        val player = CarBriefingPlayer(cards, this, audio) { voice }
        assertTrue(audio.startPlayback(Any()) { player.onWindowFocusLost() })
        player.startAutomatically(); runCurrent()
        assertEquals(BriefingPlayback(), player.state.value)
        assertEquals(1, focus.requests)
        assertEquals(1, focus.releases)
        assertTrue(voice.spoken.isEmpty())
        player.toggle(); runCurrent()
        assertEquals(listOf("晨报"), voice.spoken)
        player.dispose()
        assertEquals(2, focus.releases)
    }

    @Test fun splitScreenLossDuringEngineStartupReleasesFocusAndRequiresManualRetry() = runTest {
        val focus = FakeSpeechFocus()
        val routes = FakeRoutes()
        val gate = BriefingAutoPlay()
        val voices = mutableListOf<Voice>()
        val player = CarBriefingPlayer(cards, this, CarAudioCoordinator(focus, routes)) {
            Voice().also { it.ready = CompletableDeferred(); voices += it }
        }
        if (gate.consume(true, true, false)) player.startAutomatically()
        runCurrent()
        val warming = voices.single()
        assertTrue(player.state.value.playing)
        gate.onWindowFocusChanged(false)
        player.onWindowFocusLost()
        assertEquals(BriefingPlayback(), player.state.value)
        assertEquals(1, warming.releases)
        assertEquals(1, routes.removed)
        assertEquals(1, focus.releases)
        gate.onWindowFocusChanged(true)
        warming.ready.complete(true); runCurrent()
        assertFalse(gate.consume(true, true, false))
        assertTrue(warming.spoken.isEmpty())
        assertEquals(1, focus.requests)
        player.toggle(); runCurrent()
        voices.last().ready.complete(true); runCurrent()
        assertEquals(listOf("晨报"), voices.last().spoken)
        player.dispose()
    }

    @Test fun windowFocusLossOnlyCancelsPendingAutoplayAndAudioLossStillPausesSpeech() = runTest {
        val focus = FakeSpeechFocus()
        val voice = Voice()
        val player = CarBriefingPlayer(cards, this, CarAudioCoordinator(focus)) { voice }
        player.startAutomatically(); runCurrent()
        assertEquals(listOf("晨报"), voice.spoken)
        player.onWindowFocusLost()
        assertTrue(player.state.value.playing)
        focus.lost()
        assertFalse(player.state.value.playing)
        assertEquals(1, focus.releases)
        player.dispose()
    }

    @Test fun manualNavigationOrSpeedDuringWarmupPromotesAutoplayPastWindowFocusLoss() = runTest {
        for (action in listOf("next", "rate")) {
            val focus = FakeSpeechFocus()
            val voice = Voice().apply { ready = CompletableDeferred() }
            val player = CarBriefingPlayer(cards, this, CarAudioCoordinator(focus)) { voice }
            player.startAutomatically(); runCurrent()
            if (action == "next") player.next() else player.cycleRate()
            player.onWindowFocusLost()
            assertTrue(player.state.value.playing)
            voice.ready.complete(true); runCurrent()
            assertEquals(if (action == "next") listOf("收件") else listOf("晨报"), voice.spoken)
            assertEquals(if (action == "next") 1 else 0, player.state.value.index)
            assertEquals(if (action == "rate") 1.25f else 1f, player.state.value.rate)
            player.dispose()
            assertEquals(1, focus.releases)
        }
    }

    @Test fun autoplayRequiresAllThreeConditionsAndNeverRetriesOnResumeOrRecordingEnd() {
        for (resumed in listOf(true, false)) for (focused in listOf(true, false)) for (recording in listOf(true, false)) {
            val gate = BriefingAutoPlay()
            assertEquals(resumed && focused && !recording, gate.consume(resumed, focused, recording))
            assertFalse(gate.consume(true, true, false))
        }
        val paused = BriefingAutoPlay()
        paused.cancel()
        assertFalse(paused.consume(true, true, false))
    }

    @Test fun hungSecondChunkReleasesFocusAndRetryRestartsCurrentCardAtSelectedRate() = runTest {
        val focus = FakeSpeechFocus()
        val voice = Voice()
        val player = CarBriefingPlayer(cards, this, CarAudioCoordinator(focus)) { voice }
        player.next(); player.cycleRate(); player.toggle(); runCurrent()
        advanceTimeBy(speechTimeoutMillis(2, 1.25f) - 1)
        voice.pending.single().complete(true); runCurrent()
        assertEquals(listOf("收件", "箱"), voice.spoken)
        advanceTimeBy(speechTimeoutMillis(1, 1.25f) - 1); runCurrent()
        assertTrue(player.state.value.playing)
        advanceTimeBy(1); runCurrent()
        assertEquals(BriefingPlayback(1, rate = 1.25f, error = R.string.reply_speech_unavailable), player.state.value)
        assertEquals(1, voice.stops)
        assertEquals(1, voice.releases)
        assertEquals(1, focus.releases)
        player.toggle(); runCurrent()
        voice.pending[1].complete(true); runCurrent()
        assertEquals(listOf("收件", "箱", "收件"), voice.spoken)
        assertTrue(player.state.value.playing)
        player.dispose()
        assertEquals(2, focus.releases)
    }

    @Test fun noisyRoutePausesAtCurrentCardAndOldBroadcastCannotStopTheReplay() = runTest {
        val focus = FakeSpeechFocus()
        val routes = FakeRoutes()
        val voice = Voice()
        val player = CarBriefingPlayer(cards, this, CarAudioCoordinator(focus, routes)) { voice }
        player.next(); player.toggle(); runCurrent()
        val disconnected = routes.listeners.single()
        disconnected()
        assertEquals(BriefingPlayback(index = 1), player.state.value)
        assertEquals(1, routes.removed)
        assertEquals(1, focus.releases)
        player.toggle(); runCurrent()
        disconnected(); voice.pending.first().complete(true); runCurrent()
        assertEquals(BriefingPlayback(index = 1, playing = true), player.state.value)
        player.dispose()
        assertEquals(2, routes.removed)
    }

    @Test fun focusLossBackgroundAndExitDuringDispatchReleaseImmediatelyWithoutAutoplay() = runTest {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val voice = Voice()
        val focus = FakeSpeechFocus()
        val player = CarBriefingPlayer(cards, this, CarAudioCoordinator(focus)) { voice }
        owner.lifecycle.addObserver(player)
        player.toggle(); runCurrent()
        focus.lost()
        assertEquals(1, voice.releases)
        assertEquals(1, focus.releases)
        voice.pending.single().complete(true); runCurrent()
        assertEquals(BriefingPlayback(), player.state.value)
        player.toggle(); runCurrent()
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        player.toggle(); runCurrent()
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        runCurrent()
        assertEquals(2, voice.releases)
        assertEquals(2, focus.requests)
        player.toggle(); player.dispose(); player.toggle(); runCurrent()
        assertEquals(2, voice.spoken.size)
        assertEquals(3, focus.releases)
        assertFalse(player.state.value.playing)
    }
}
