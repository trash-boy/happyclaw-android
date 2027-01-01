package io.happyclaw.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.happyclaw.domain.CarBriefingItem
import kotlinx.coroutines.CompletableDeferred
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

    @Test fun restoresStableItemIdAfterHeadInsertionSupportsQueueJumpAndDegradesToSilentMode() = runTest {
        val shifted = listOf(
            CarBriefingItem("新增快讯", "新增", id = "report:new:2"),
            CarBriefingItem("晨报", "晨报正文", id = "report:morning:1"),
            CarBriefingItem("待办", "待办正文", id = "work:99"),
        )
        val saved = mutableListOf<SavedBriefingProgress>()
        val focus = Focus()
        val missingVoice = object : ReplySpeechEngine {
            override val maxLength = 4000
            override val silentWhenUnavailable = true
            override suspend fun awaitReady() = false
            override suspend fun speak(text: String) = false
            override fun stop() {}
            override fun shutdown() {}
        }
        val silentPlayer = CarBriefingPlayer(
            items = shifted,
            scope = this,
            focus = focus,
            initialProgress = SavedBriefingProgress(lastItemId = "report:morning:1", playbackRate = 1.25f),
            onProgressChanged = { saved += it },
        ) { missingVoice }
        assertEquals(1, silentPlayer.state.value.index)
        assertEquals(1.25f, silentPlayer.state.value.rate, 0f)
        silentPlayer.toggle()
        runCurrent()
        assertTrue(silentPlayer.state.value.silentMode)
        assertFalse(silentPlayer.state.value.playing)
        assertNull(silentPlayer.state.value.error)
        assertEquals(SpeechTrack.SilentSummary, silentPlayer.state.value.track)
        assertTrue(focus.releases >= 1)

        silentPlayer.selectItem(2)
        assertEquals(2, silentPlayer.state.value.index)
        assertEquals(SavedBriefingProgress(lastItemId = "work:99", playbackRate = 1.25f), saved.last())
        silentPlayer.dispose()
    }
}
