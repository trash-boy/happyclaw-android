package io.happyclaw.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.happyclaw.domain.CarBriefingItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarBriefingPlayerTest {
    private val cards = listOf("晨报", "收件箱", "工作").map { CarBriefingItem(it, it) }

    private class Focus : BriefingAudioFocus {
        var requests = 0
        var releases = 0
        var allow = true
        lateinit var lost: () -> Unit
        override fun request(onLoss: () -> Unit): Boolean {
            requests++
            lost = onLoss
            return allow
        }
        override fun abandon() { releases++ }
    }

    private class Voice : ReplySpeechEngine {
        override val maxLength = 2
        val spoken = mutableListOf<String>()
        val rates = mutableListOf<Float>()
        val pending = mutableListOf<CompletableDeferred<Boolean>>()
        var stops = 0
        var releases = 0
        var rejectRate = false
        override suspend fun awaitReady() = true
        override fun setRate(rate: Float): Boolean { rates += rate; return !rejectRate }
        override suspend fun speak(text: String): Boolean {
            spoken += text
            return CompletableDeferred<Boolean>().also { pending += it }.await()
        }
        override fun stop() { stops++ }
        override fun shutdown() { releases++ }
    }

    private class Media : BriefingMediaSession {
        val callbacks = mutableListOf<(BriefingCommand) -> Unit>()
        var releases = 0
        var failClose = false
        override fun activate(dispatch: (BriefingCommand) -> Unit): AutoCloseable {
            callbacks += dispatch
            return AutoCloseable { releases++; check(!failClose) }
        }
    }

    @Test fun mediaCommandsControlSpeechAndRetiredCallbacksCannotAffectTheNextSession() = runTest {
        val focus = Focus()
        val media = Media()
        val voice = Voice()
        val player = CarBriefingPlayer(cards, this, focus, media) { voice }
        player.toggle(); runCurrent()
        val first = media.callbacks.single()
        val lost = focus.lost
        first(BriefingCommand.Play); first(BriefingCommand.Previous); runCurrent()
        assertEquals(listOf("晨报"), voice.spoken)
        first(BriefingCommand.Next); runCurrent()
        assertEquals("收件", voice.spoken.last())
        first(BriefingCommand.Previous); runCurrent()
        assertEquals("晨报", voice.spoken.last())
        first(BriefingCommand.Pause)
        assertFalse(player.state.value.playing)
        assertEquals(1, media.releases)
        first(BriefingCommand.Play); first(BriefingCommand.PlayPause)
        assertEquals(1, focus.requests)
        player.toggle(); runCurrent()
        lost(); first(BriefingCommand.Stop); first(BriefingCommand.Next)
        assertEquals(BriefingPlayback(playing = true), player.state.value)
        media.callbacks.last()(BriefingCommand.PlayPause)
        assertFalse(player.state.value.playing)
        assertEquals(2, media.releases)
        player.toggle(); runCurrent()
        media.callbacks.last()(BriefingCommand.Next); runCurrent()
        media.failClose = true
        media.callbacks.last()(BriefingCommand.Stop)
        assertEquals(BriefingPlayback(), player.state.value)
        assertEquals(3, media.releases)
        assertEquals(3, focus.releases)
        player.dispose(); media.callbacks.last()(BriefingCommand.Play)
        assertEquals(3, focus.requests)
    }

    @Test fun mediaFollowsFocusEngineCompletionDisposalAndScopeCancellation() = runTest {
        val focus = Focus()
        val media = Media()
        val voice = Voice()
        val scope = CoroutineScope(coroutineContext + Job())
        val player = CarBriefingPlayer(cards.take(1), scope, focus, media) { voice }
        focus.allow = false
        player.toggle(); runCurrent()
        assertTrue(media.callbacks.isEmpty())
        focus.allow = true
        player.toggle(); runCurrent(); focus.lost()
        assertEquals(1, media.releases)
        player.toggle(); runCurrent(); voice.pending.last().complete(true); runCurrent()
        assertTrue(player.state.value.completed)
        assertEquals(2, media.releases)
        player.toggle(); runCurrent(); voice.pending.last().complete(false); runCurrent()
        assertEquals(3, media.releases)
        player.toggle(); runCurrent(); scope.cancel(); runCurrent()
        assertFalse(player.state.value.playing)
        assertEquals(4, media.releases)
        assertEquals(4, focus.releases)
        assertEquals(4, voice.releases)
        val final = CarBriefingPlayer(cards, this, focus, media) { voice }
        final.toggle(); final.dispose(); final.dispose(); runCurrent()
        assertEquals(5, media.releases)
        assertEquals(5, focus.releases)
    }

    @Test fun independentSpeechCancellationReleasesTheSessionAndAFreshPlayCanRetry() = runTest {
        val media = Media()
        val voice = Voice()
        val focus = Focus()
        val player = CarBriefingPlayer(cards, this, focus, media) { voice }
        player.toggle(); runCurrent()
        voice.pending.single().cancel(); runCurrent()
        assertEquals(BriefingPlayback(), player.state.value)
        assertEquals(1, media.releases)
        assertEquals(1, focus.releases)
        player.toggle(); runCurrent()
        assertTrue(player.state.value.playing)
        player.dispose()
        val blank = CarBriefingPlayer(listOf(CarBriefingItem("空", "  ")), this, focus, media) { voice }
        blank.toggle(); runCurrent()
        assertEquals(R.string.reply_speech_unavailable, blank.state.value.error)
        assertEquals(2, media.callbacks.size)
        assertEquals(3, focus.releases)
        blank.dispose()
    }

    @Test fun hostRefusingMediaSessionStillAllowsLocalPlaybackAndPause() = runTest {
        val voice = Voice()
        val focus = Focus()
        val player = CarBriefingPlayer(cards, this, focus, BriefingMediaSession { throw SecurityException() }) { voice }
        player.toggle(); runCurrent()
        assertEquals(listOf("晨报"), voice.spoken)
        player.toggle()
        assertEquals(1, focus.releases)
        player.dispose()
    }

    @Test fun playsEveryChunkInOrderStopsAtEndAndReplaysFromFirst() = runTest {
        val focus = Focus()
        val voice = Voice()
        val player = CarBriefingPlayer(cards, this, focus) { voice }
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
        val focus = Focus()
        val player = CarBriefingPlayer(cards, this, focus) { voice }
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
        val focus = Focus()
        val empty = CarBriefingPlayer(emptyList(), this, focus) { error("no voice expected") }
        empty.toggle(); empty.next(); empty.cycleRate(); empty.dispose()
        assertEquals(BriefingPlayback(), empty.state.value)
        assertEquals(0, focus.requests)
        val player = CarBriefingPlayer(cards, this, focus) { voice }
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

    @Test fun focusLossBackgroundAndExitDuringDispatchReleaseImmediatelyWithoutAutoplay() = runTest {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val voice = Voice()
        val focus = Focus()
        val player = CarBriefingPlayer(cards, this, focus) { voice }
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
