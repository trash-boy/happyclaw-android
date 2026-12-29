package io.happyclaw.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarRestSessionTest {
    @Test fun elapsedDeadlineIgnoresDelayedTicksAndPausePreservesCaptureStart() {
        val timer = RestTimer.start(10, wall = 42, elapsed = 100)
        val paused = timer.tick(1_000).toggle(10_100)
        assertEquals(590_000L, paused.remaining)
        assertEquals(paused, paused.tick(4_000_000))
        val extended = paused.extend(4_000_000)
        assertEquals(RestPhase.Paused, extended.phase)
        val resumed = extended.toggle(5_000_000).extend(5_000_100)
        assertEquals(42L, resumed.enteredAt)
        assertEquals(1_189_900L, resumed.remaining)
        assertEquals(1L, resumed.tick(6_189_999).remaining)
        val done = resumed.tick(6_190_000)
        assertEquals(RestPhase.Finished, done.phase)
        assertEquals(0L, done.remaining)
        assertEquals(done, resumed.toggle(6_190_001))
        assertEquals(done, resumed.extend(6_190_001))
        assertEquals(done, done.tick(Long.MAX_VALUE).toggle(0).extend(0))
        val cancelled = timer.cancel()
        assertEquals(RestPhase.Cancelled, cancelled.phase)
        assertEquals(cancelled, cancelled.tick(Long.MAX_VALUE).toggle(0).extend(0))
        assertThrows(IllegalArgumentException::class.java) { RestTimer.start(0, 0, 0) }
    }

    internal class Window(override var brightness: Float = -1f, override var keepAwake: Boolean = false) : RestWindow {
        var fullscreen = false
        var fail = false
        var releases = 0
        override fun systemBrightness() = 0.6f
        override fun enterFullscreen() { hideSystemBars(); check(!fail) }
        override fun hideSystemBars() { fullscreen = true }
        override fun leaveFullscreen() { fullscreen = false; releases++ }
    }

    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    private fun TestScope.create(window: Window, wake: suspend (Long, Long) -> Int?) = CarRestSession(
        this, RestWindowLease(window), { testScheduler.currentTime }, { testScheduler.currentTime + 42 }, wake,
    )

    @Test fun stopDestroyAndResizeRestoreOriginalFlagsEvenDuringFades() = runTest {
        val window = Window()
        val owner = Owner()
        val rest = create(window) { _, _ -> error("unexpected wake") }
        owner.lifecycle.addObserver(rest)
        advanceTimeBy(200)
        assertTrue(window.fullscreen && window.keepAwake && window.brightness in 0.03f..0.59f)
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        advanceTimeBy(1000)
        assertEquals(-1f, window.brightness)
        assertFalse(window.keepAwake || window.fullscreen)
        window.brightness = 0.38f
        window.keepAwake = true
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        advanceTimeBy(800)
        assertEquals(0.025f, window.brightness)
        rest.toggleBrightness()
        advanceTimeBy(800)
        assertEquals(0.38f, window.brightness)
        assertTrue(window.keepAwake)
        rest.toggleBrightness()
        advanceTimeBy(150)
        owner.lifecycle.removeObserver(rest)
        rest.detach()
        assertEquals(0.38f, window.brightness)
        assertTrue(window.keepAwake)
        owner.lifecycle.addObserver(rest)
        advanceTimeBy(800)
        assertEquals(42L, rest.timer.enteredAt)
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        advanceUntilIdle()
        assertEquals(0.38f, window.brightness)
        assertTrue(window.keepAwake)
        assertFalse(window.fullscreen)
        assertEquals(RestPhase.Cancelled, rest.timer.phase)
    }

    @Test fun inPlaceChangesPreserveTheFadeAndManualBrightnessOnlyWhileStarted() = runTest {
        val owner = Owner()
        val window = Window(0.45f)
        val rest = create(window) { _, _ -> error("unexpected wake") }
        rest.refreshFullscreen()
        assertFalse(window.fullscreen || window.keepAwake)
        rest.onStart(owner)
        advanceTimeBy(250)
        val partial = window.brightness
        assertTrue(partial in 0.03f..0.44f)
        window.fullscreen = false
        rest.refreshFullscreen()
        assertTrue(window.fullscreen && window.keepAwake)
        assertEquals(partial, window.brightness)
        advanceTimeBy(320)
        assertEquals(0.025f, window.brightness)
        rest.toggleBrightness()
        advanceTimeBy(600)
        rest.refreshFullscreen()
        advanceTimeBy(600)
        assertEquals(0.45f, window.brightness)
        assertFalse(rest.state.value.dim)
        assertEquals(0, window.releases)
        rest.onStop(owner)
        window.brightness = 0.27f
        rest.refreshFullscreen()
        assertFalse(window.fullscreen || window.keepAwake)
        rest.onStart(owner)
        rest.toggleBrightness()
        advanceTimeBy(600)
        rest.cancel()
        rest.refreshFullscreen()
        assertEquals(0.27f, window.brightness)
        assertEquals(2, window.releases)
        assertFalse(window.fullscreen || window.keepAwake)
    }

    @Test fun failedSetupRollsBackAndAnAlreadyDarkerWindowNeverBrightens() = runTest {
        val window = Window(0.01f).apply { fail = true }
        val lease = RestWindowLease(window)
        assertThrows(IllegalStateException::class.java) { lease.acquire() }
        assertFalse(window.fullscreen || window.keepAwake)
        window.fail = false
        lease.acquire()
        lease.acquire()
        lease.fade(true)
        assertEquals(0.01f, window.brightness)
        lease.release()
        lease.release()
        assertFalse(window.keepAwake)
    }

    @Test fun zeroRestoresBeforeSpeakingOnceAndTapOrNewPresetCancelsOldWake() = runTest {
        val window = Window()
        val intervals = mutableListOf<Pair<Long, Long>>()
        var interrupted = 0
        val rest = create(window) { start, end ->
            assertEquals(-1f, window.brightness)
            intervals += start to end
            try { awaitCancellation() } finally { interrupted++ }
        }
        rest.onStart(Owner())
        rest.preset(30)
        assertEquals(1_800_000L, rest.timer.remaining)
        rest.preset(10)
        advanceTimeBy(601_000)
        assertTrue(rest.waking)
        rest.mute()
        advanceTimeBy(4000)
        assertEquals(listOf(42L to 600_042L), intervals)
        assertFalse(rest.waking)
        assertEquals(1, interrupted)
        assertFalse(window.keepAwake)
        rest.preset(10)
        assertTrue(window.keepAwake)
        advanceTimeBy(601_000)
        rest.preset(20)
        runCurrent()
        assertEquals(2, interrupted)
        assertFalse(rest.waking)
        assertEquals(RestPhase.Running, rest.timer.phase)
        rest.cancel()
        advanceUntilIdle()
        assertFalse(window.keepAwake || window.fullscreen)
        assertEquals(-1f, window.brightness)
        assertEquals(2, intervals.size)
    }

    @Test fun presetAndResumeWakeAtTheirOwnDeadlineEvenWithOneMillisecondLeft() = runTest {
        val window = Window()
        val intervals = mutableListOf<Pair<Long, Long>>()
        val rest = create(window) { start, end ->
            assertEquals(-1f, window.brightness)
            intervals += start to end
            null
        }
        rest.onStart(Owner())
        advanceTimeBy(375)
        rest.preset(10)
        advanceTimeBy(600_000)
        runCurrent()
        assertTrue(rest.waking)
        advanceTimeBy(600)
        assertEquals(listOf(417L to 600_417L), intervals)

        rest.preset(10)
        advanceTimeBy(599_999)
        rest.toggle()
        assertEquals(1L, rest.timer.remaining)
        advanceTimeBy(2_123)
        assertEquals(RestPhase.Paused, rest.timer.phase)
        assertEquals(1, intervals.size)
        rest.toggle()
        runCurrent()
        assertFalse(rest.waking)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(rest.waking)
        val cutoff = testScheduler.currentTime + 42
        advanceTimeBy(2_000)
        assertEquals(listOf(417L to 600_417L, 601_017L to cutoff), intervals)
        rest.cancel()
    }

    @Test fun overdueResumeKeepsTheOriginalCutoffAndIgnoresBackgroundCommands() = runTest {
        val window = Window()
        val owner = Owner()
        val intervals = mutableListOf<Pair<Long, Long>>()
        val rest = create(window) { start, end ->
            intervals += start to end
            assertEquals(-1f, window.brightness)
            null
        }
        rest.onStart(owner)
        advanceTimeBy(1000)
        rest.onStop(owner)
        advanceTimeBy(1_300_000)
        rest.extend()
        rest.toggle()
        rest.preset(10)
        runCurrent()
        assertTrue(intervals.isEmpty())
        assertFalse(window.keepAwake || window.fullscreen)
        rest.onStart(owner)
        advanceTimeBy(3000)
        assertEquals(listOf(42L to 1_200_042L), intervals)
        assertFalse(window.keepAwake || rest.waking)
        rest.cancel()
    }

    @Test fun failedWakeReleasesKeepAwakeAndNewPresetClearsTheError() = runTest {
        val window = Window(0.42f)
        val rest = create(window) { _, _ -> throw IllegalStateException("audio service unavailable") }
        rest.onStart(Owner())
        advanceTimeBy(1_201_000)
        assertEquals(R.string.reply_speech_unavailable, rest.state.value.error)
        assertEquals(0.42f, window.brightness)
        assertFalse(window.keepAwake || rest.waking)
        rest.preset(10)
        assertNull(rest.state.value.error)
        assertTrue(window.keepAwake)
        rest.cancel()
        assertFalse(window.keepAwake || window.fullscreen)
    }

    @Test fun muteDuringRestoreDoesNotCancelRestorationOrReplayAfterStop() = runTest {
        val owner = Owner()
        val window = Window()
        val rest = create(window) { _, _ -> error("muted") }
        rest.onStart(owner)
        advanceTimeBy(1_200_100)
        assertTrue(rest.waking)
        rest.mute()
        advanceTimeBy(700)
        assertEquals(-1f, window.brightness)
        rest.onStop(owner)
        rest.onStart(owner)
        advanceTimeBy(2000)
        rest.cancel()
        assertFalse(rest.waking)
    }
}
