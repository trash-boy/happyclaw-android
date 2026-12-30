package io.happyclaw.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.happyclaw.domain.CarBriefingItem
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

    internal data class ReleaseSnapshot(val brightness: Float, val keepAwake: Boolean)

    internal class Window(override var brightness: Float = -1f, override var keepAwake: Boolean = false) : RestWindow {
        var fullscreen = false
        var fail = false
        var acquires = 0
        val releaseLog = mutableListOf<ReleaseSnapshot>()
        val releases get() = releaseLog.size
        var system: Float? = 0.6f
        override fun systemBrightness() = system
        override fun enterFullscreen() {
            fullscreen = true
            acquires++
            check(!fail)
        }
        override fun leaveFullscreen() {
            fullscreen = false
            releaseLog += ReleaseSnapshot(brightness, keepAwake)
        }
    }

    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    private fun TestScope.create(window: Window, wake: suspend (Long, Long) -> Int?) = CarRestSession(
        this, RestWindowLease(window), { testScheduler.currentTime }, { testScheduler.currentTime + 42 },
    ) { wake(it.enteredAt, it.endedAt) }

    @Test fun extendedScalesAndNormalizedSettingsNeverGuessFromRawValues() {
        assertEquals(0.42f, normalizedRestBrightness(0.42f, 50, 4095))
        assertEquals(0f, normalizedRestBrightness(0f, -1, null))
        for (max in listOf(255, 1023, 4095)) {
            assertEquals(1f, normalizedRestBrightness(Float.NaN, max, max))
            assertEquals(50f / max, normalizedRestBrightness(-1f, 50, max))
            assertNull(normalizedRestBrightness(1.1f, max + 1, max))
            assertNull(normalizedRestBrightness(Float.NaN, -1, max))
        }
        assertNull(normalizedRestBrightness(Float.NaN, 50, null))
        assertNull(normalizedRestBrightness(Float.NaN, 512, 0))
    }

    @Test fun extendedPanelFadesBothWaysAndCachesTargetIfWakeReadFails() = runTest {
        val window = Window().apply { system = normalizedRestBrightness(Float.NaN, 50, 4095) }
        val lease = RestWindowLease(window)
        lease.acquire()
        lease.fade(true)
        assertEquals(-1f, window.brightness)
        assertEquals(0L, testScheduler.currentTime)
        window.system = normalizedRestBrightness(Float.NaN, 780, 1023)
        lease.fade(true)
        assertEquals(0.025f, window.brightness)
        assertEquals(560L, testScheduler.currentTime)
        window.system = null
        val wake = launch { lease.fade(false) }
        var previous = window.brightness
        repeat(15) {
            advanceTimeBy(35)
            runCurrent()
            assertTrue(window.brightness > previous && window.brightness < 780f / 1023)
            previous = window.brightness
        }
        wake.join()
        assertEquals(-1f, window.brightness)
        assertEquals(1120L, testScheduler.currentTime)
        lease.fade(true)
        assertEquals(-1f, window.brightness)
        assertTrue(lease.contentAlpha.value < 1f)
        lease.release()
    }

    @Test fun unknownScaleFadesOnlyContentAndRestoresOnLossMidFade() = runTest {
        val window = Window().apply { system = null }
        val lease = RestWindowLease(window)
        lease.acquire()
        lease.fade(true)
        assertEquals(-1f, window.brightness)
        val dim = lease.contentAlpha.value
        assertTrue(dim in 0.1f..0.9f)
        val wake = launch { lease.fade(false) }
        advanceTimeBy(280)
        assertTrue(lease.contentAlpha.value > dim && lease.contentAlpha.value < 1f)
        assertEquals(-1f, window.brightness)
        lease.release()
        wake.join()
        assertEquals(1f, lease.contentAlpha.value)
        lease.acquire()
        lease.fade(true)
        lease.fade(false)
        assertEquals(1f, lease.contentAlpha.value)
        assertEquals(-1f, window.brightness)
        lease.release()
    }

    @Test fun focusAndMultiWindowIndependentlyGateLeaseWithoutStoppingTimer() = runTest {
        val owner = Owner()
        val window = Window()
        val rest = create(window) { _, _ -> null }
        rest.updateWindow(focused = true, multiWindow = true)
        rest.onStart(owner)
        advanceTimeBy(1001)
        assertEquals(0, window.acquires)
        assertEquals(1_199_000L, rest.timer.remaining)
        rest.updateWindow(false, false)
        rest.reacquireWindow()
        assertFalse(window.fullscreen)
        rest.updateWindow(true, false)
        advanceTimeBy(200)
        assertTrue(window.brightness in 0.03f..0.59f)
        rest.updateWindow(false, false)
        assertEquals(-1f, window.brightness)
        assertFalse(window.fullscreen || window.keepAwake)
        rest.updateWindow(true, true)
        rest.releaseWindow()
        rest.reacquireWindow()
        advanceTimeBy(1000)
        assertEquals(1, window.acquires)
        assertEquals(-1f, window.brightness)
        window.brightness = 0.52f
        rest.updateWindow(true, false)
        rest.updateWindow(true, false)
        advanceTimeBy(600)
        assertEquals(0.025f, window.brightness)
        rest.updateWindow(true, true)
        assertEquals(0.52f, window.brightness)
        assertFalse(window.fullscreen || window.keepAwake)
        rest.onStop(owner)
        rest.updateWindow(true, false)
        assertEquals(2, window.acquires)
        rest.cancel()
    }

    @Test fun minuteShiftIsBoundedDeterministicAndIndependentOfPauseAndExtensions() = runTest {
        assertEquals(RestShift.Center, RestShift.at(-1))
        assertEquals(RestShift.Center, RestShift.at(59_999))
        assertEquals(RestShift(6, 4), RestShift.at(60_000))
        for (minute in 1L..120L) {
            val shift = RestShift.at(minute * 60_000)
            assertTrue(shift.x in -6..6 && shift.y in -6..6)
            assertEquals(shift, RestShift.at(minute * 60_000 + 59_999))
            assertNotEquals(shift, RestShift.at(minute * 60_000 - 1))
        }
        val rest = create(Window()) { _, _ -> null }
        rest.onStart(Owner())
        rest.toggle()
        rest.extend()
        advanceTimeBy(60_001)
        assertEquals(RestShift.at(60_000), rest.state.value.shift)
        rest.preset(1)
        assertEquals(RestShift.Center, rest.state.value.shift)
        advanceTimeBy(60_001)
        assertEquals(RestPhase.Finished, rest.timer.phase)
        assertEquals(RestShift.Center, rest.state.value.shift)
        rest.cancel()
    }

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

    @Test fun inPlaceChangesRestoreAndReacquireWindowOnlyWhileStarted() = runTest {
        val owner = Owner()
        val window = Window(0.45f)
        val rest = create(window) { _, _ -> error("unexpected wake") }
        rest.releaseWindow()
        rest.reacquireWindow()
        assertFalse(window.fullscreen || window.keepAwake)
        assertEquals(0, window.releases)

        rest.onStart(owner)
        advanceTimeBy(250)
        val partial = window.brightness
        assertTrue(partial in 0.03f..0.44f)
        // The resize must restore the window without restarting the in-flight fade.
        window.fullscreen = false
        rest.releaseWindow()
        assertEquals(0.45f, window.brightness)
        assertFalse(window.fullscreen || window.keepAwake)
        assertEquals(listOf(ReleaseSnapshot(0.45f, false)), window.releaseLog)
        rest.reacquireWindow()
        assertTrue(window.fullscreen && window.keepAwake)
        assertEquals(partial, window.brightness)
        advanceTimeBy(320)
        assertEquals(0.025f, window.brightness)

        // Settled dim config change restores original brightness & flags, then immediately re-applies dim without brightening.
        rest.releaseWindow()
        assertEquals(0.45f, window.brightness)
        assertFalse(window.fullscreen || window.keepAwake)
        rest.reacquireWindow()
        assertTrue(window.fullscreen && window.keepAwake)
        assertEquals(0.025f, window.brightness)
        assertEquals(2, window.releases)

        // Manual restored brightness is preserved across restore + re-acquire.
        rest.toggleBrightness()
        advanceTimeBy(600)
        assertEquals(0.45f, window.brightness)
        rest.releaseWindow()
        assertEquals(0.45f, window.brightness)
        assertFalse(window.fullscreen || window.keepAwake)
        rest.reacquireWindow()
        advanceTimeBy(600)
        assertEquals(0.45f, window.brightness)
        assertFalse(rest.state.value.dim)
        assertEquals(3, window.releases)

        // Stopped or cancelled sessions never re-acquire on configuration change.
        rest.onStop(owner)
        assertEquals(4, window.releases)
        window.brightness = 0.27f
        rest.releaseWindow()
        rest.reacquireWindow()
        assertFalse(window.fullscreen || window.keepAwake)
        assertEquals(4, window.releases)
        rest.onStart(owner)
        rest.toggleBrightness()
        advanceTimeBy(600)
        rest.cancel()
        rest.releaseWindow()
        rest.reacquireWindow()
        assertEquals(0.27f, window.brightness)
        assertEquals(5, window.releases)
        assertEquals(ReleaseSnapshot(0.27f, false), window.releaseLog.last())
        assertFalse(window.fullscreen || window.keepAwake)
    }

    @Test fun resizeDuringWakeFadePreservesItsDeadlineAndOriginalKeepAwakeFlag() = runTest {
        val window = Window(0.45f, keepAwake = true)
        val greetings = mutableListOf<Long>()
        val rest = create(window) { _, _ ->
            assertEquals(0.45f, window.brightness)
            greetings += testScheduler.currentTime
            null
        }
        rest.onStart(Owner())
        advanceTimeBy(1_200_250)
        val partial = window.brightness
        assertTrue(partial in 0.03f..0.44f)
        rest.releaseWindow()
        assertEquals(listOf(ReleaseSnapshot(0.45f, true)), window.releaseLog)
        rest.reacquireWindow()
        assertEquals(partial, window.brightness)
        advanceTimeBy(310)
        assertTrue(greetings.isEmpty())
        runCurrent()
        assertEquals(listOf(1_200_560L), greetings)
        rest.cancel()
        assertTrue(window.keepAwake)
        assertEquals(0.45f, window.brightness)
    }

    @Test fun failedSetupRollsBackAndAnAlreadyDarkerWindowNeverBrightens() = runTest {
        val window = Window(0.01f).apply { fail = true }
        val lease = RestWindowLease(window)
        assertThrows(IllegalStateException::class.java) { lease.acquire() }
        assertFalse(window.fullscreen || window.keepAwake)
        window.fail = false
        assertTrue(lease.acquire())
        assertFalse(lease.acquire())
        lease.fade(true)
        assertEquals(0.01f, window.brightness)
        lease.release(forConfiguration = true)
        assertTrue(lease.acquire())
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

    @Test fun muteDoesNotLoseSummaryAndReplayUsesSameHighlightsEvenAfterSpeechFailure() = runTest {
        val window = Window()
        var loads = 0
        val plays = mutableListOf<RestSummary>()
        val now = { testScheduler.currentTime }
        val rest = CarRestSession(this, RestWindowLease(window), now, now, summarize = { _, _ ->
            loads++
            delay(800)
            (1..6).map { CarBriefingItem("工作", "动态 $it") }
        }) { summary ->
            plays += summary
            when (plays.size) {
                1 -> error("TTS unavailable")
                2 -> try { awaitCancellation() } finally { withContext(NonCancellable) { delay(100) } }
                else -> { delay(500); null }
            }
        }
        rest.onStart(Owner())
        rest.preset(1)
        advanceTimeBy(60_100)
        assertTrue(rest.state.value.loadingSummary)
        rest.mute()
        rest.replay()
        advanceTimeBy(800)
        assertTrue(plays.isEmpty())
        assertFalse(rest.state.value.loadingSummary)
        val card = requireNotNull(rest.state.value.summary)
        assertEquals(listOf("动态 1", "动态 2", "动态 3", "动态 4"), card.highlights.map { it.speech })
        assertEquals(2, card.more)
        rest.replay()
        runCurrent()
        assertEquals(R.string.reply_speech_unavailable, rest.state.value.error)
        assertFalse(rest.waking || window.keepAwake)
        rest.replay()
        rest.replay()
        runCurrent()
        assertNull(rest.state.value.error)
        assertEquals(2, plays.size)
        rest.mute()
        rest.replay()
        advanceTimeBy(200)
        assertTrue(rest.waking && window.keepAwake)
        advanceTimeBy(500)
        assertFalse(rest.waking || window.keepAwake)
        assertEquals(listOf(card, card, card), plays)
        assertEquals(1, loads)
        rest.preset(1)
        rest.replay()
        assertNull(rest.state.value.summary)
        assertEquals(3, plays.size)
        rest.cancel()
    }

    @Test fun staleFailedAndCancelledSummaryCannotPublishOrLeavePlaybackActive() = runTest {
        val window = Window()
        val now = { testScheduler.currentTime }
        var loads = 0
        var plays = 0
        val rest = CarRestSession(this, RestWindowLease(window), now, now, summarize = { _, _ ->
            when (++loads) {
                1 -> withContext(NonCancellable) { delay(1000); listOf(CarBriefingItem("旧", "旧摘要")) }
                2 -> error("failed")
                else -> throw CancellationException()
            }
        }) { plays++; null }
        rest.onStart(Owner())
        rest.preset(1)
        advanceTimeBy(60_100)
        rest.preset(1)
        advanceTimeBy(1100)
        assertNull(rest.state.value.summary)
        assertFalse(rest.state.value.loadingSummary || rest.waking)
        repeat(2) {
            rest.preset(1)
            advanceTimeBy(61_000)
            rest.replay()
            assertNull(rest.state.value.summary)
            assertFalse(rest.state.value.loadingSummary || rest.waking || window.keepAwake)
        }
        assertEquals(3, loads)
        assertEquals(0, plays)
        rest.cancel()
    }

    @Test fun statusSemanticsThrottlesSteadyTicksButPublishesActionsAndPhasesImmediately() {
        val semantics = RestStatusSemantics(minIntervalSeconds = 3L)
        val initial = RestTimer.start(20, wall = 1000, elapsed = 0)
        assertEquals("剩余 20:00", semantics.resolve(initial, 1200, "剩余 20:00"))
        assertEquals("剩余 20:00", semantics.resolve(initial.tick(1_000), 1199, "剩余 19:59"))
        assertEquals("剩余 20:00", semantics.resolve(initial.tick(2_000), 1198, "剩余 19:58"))
        assertEquals("剩余 19:57", semantics.resolve(initial.tick(3_000), 1197, "剩余 19:57"))
        assertEquals("剩余 19:57", semantics.resolve(initial.tick(4_000), 1196, "剩余 19:56"))

        val extended = initial.tick(4_000).extend(4_000)
        assertEquals("剩余 24:56", semantics.resolve(extended, 1496, "剩余 24:56"))

        val paused = extended.toggle(5_000)
        assertEquals("已暂停 24:55", semantics.resolve(paused, 1495, "已暂停 24:55"))

        val resumed = paused.toggle(10_000)
        assertEquals("剩余 24:55", semantics.resolve(resumed, 1495, "剩余 24:55"))

        val preset = RestTimer.start(10, wall = 11_000, elapsed = 10_000)
        assertEquals("剩余 10:00", semantics.resolve(preset, 600, "剩余 10:00"))

        val finished = preset.tick(preset.deadline)
        assertEquals("小憩结束", semantics.resolve(finished, 0, "小憩结束"))
    }
}
