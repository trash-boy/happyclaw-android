package io.happyclaw.android

import io.happyclaw.domain.CarBriefingItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class FakeSpeechFocus : SpeechAudioFocus {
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

internal class FakeRoutes : AudioRouteMonitor {
    val listeners = mutableListOf<() -> Unit>()
    var removed = 0
    override fun listen(onNoisy: () -> Unit): () -> Unit {
        listeners += onNoisy
        return { removed++ }
    }
}

internal class PendingSpeech : ReplySpeechEngine {
    override val maxLength = 4000
    val result = CompletableDeferred<Boolean>()
    var stops = 0
    var shutdowns = 0
    var started = false
    override suspend fun awaitReady() = true
    override suspend fun speak(text: String): Boolean {
        started = true
        return result.await()
    }
    override fun stop() { stops++ }
    override fun shutdown() { shutdowns++ }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CarAudioCoordinatorTest {
    private val focus = FakeSpeechFocus()
    private val routes = FakeRoutes()
    private val audio = CarAudioCoordinator(focus, routes)

    @Test fun replyAndBriefingPreemptEachOtherAndLateCallbacksCannotTakeNewFocus() = runTest {
        val voices = mutableListOf<PendingSpeech>()
        val reply = ReplySpeechController(this, { PendingSpeech().also { voices += it } }, audio) { fail() }
        val card = PendingSpeech()
        val briefing = CarBriefingPlayer(listOf(CarBriefingItem("晨报", "内容")), this, audio) { card }
        reply.toggle("id", "回复"); runCurrent()
        val firstLoss = focus.lost
        briefing.toggle()
        assertNull(reply.activeId.value)
        assertEquals(1, voices.single().shutdowns)
        assertEquals(1, focus.releases)
        runCurrent()
        assertTrue(card.started)
        reply.toggle("id", "新回复"); runCurrent()
        assertFalse(briefing.state.value.playing)
        assertEquals(1, card.shutdowns)
        firstLoss(); card.result.complete(true); voices.first().result.complete(false); runCurrent()
        assertEquals("id", reply.activeId.value)
        assertEquals(3, focus.requests)
        assertEquals(2, focus.releases)
        assertEquals(2, routes.removed)
        voices.last().result.complete(true); runCurrent()
        assertEquals(3, focus.releases)
        assertEquals(3, routes.removed)
        assertNull(reply.activeId.value)
        briefing.dispose(); reply.dispose()
    }

    @Test fun deniedFocusLossAndNoisyBroadcastStopRepliesWithoutAutomaticRestart() = runTest {
        var errors = 0
        val voices = mutableListOf<PendingSpeech>()
        val reply = ReplySpeechController(this, { PendingSpeech().also { voices += it } }, audio) { errors++ }
        focus.allow = false
        reply.toggle("a", "回复"); runCurrent()
        assertEquals(1, errors)
        assertNull(reply.activeId.value)
        assertTrue(voices.isEmpty())
        assertTrue(routes.listeners.isEmpty())
        focus.allow = true
        reply.toggle("a", "回复"); runCurrent()
        focus.lost()
        assertNull(reply.activeId.value)
        assertEquals(1, voices.single().shutdowns)
        reply.toggle("a", "再试"); runCurrent()
        routes.listeners.last().invoke()
        runCurrent()
        assertNull(reply.activeId.value)
        assertEquals(2, voices.size)
        assertEquals(1, voices.last().shutdowns)
        assertEquals(1, errors)
        assertEquals(2, focus.releases)
        assertEquals(2, routes.removed)
    }

    @Test fun watchdogScalesWithLengthAndSpeedAndCapsEvenInvalidInputs() {
        assertTrue(speechTimeoutMillis(10, 1f) < speechTimeoutMillis(20, 1f))
        assertTrue(speechTimeoutMillis(20, 1.5f) < speechTimeoutMillis(20, 1f))
        assertEquals(120_000L, speechTimeoutMillis(Int.MAX_VALUE, 0.1f))
        assertEquals(10_000L, speechTimeoutMillis(0, 1f))
        listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY).forEach {
            assertEquals(speechTimeoutMillis(20, 1f), speechTimeoutMillis(20, it))
        }
    }

    @Test fun missingCallbackStopsAndShutsDownThenFreshEngineCanRetry() = runTest {
        val voices = mutableListOf<PendingSpeech>()
        var errors = 0
        val reply = ReplySpeechController(this, { PendingSpeech().also { voices += it } }, audio) { errors++ }
        reply.toggle("a", "回复"); runCurrent()
        advanceTimeBy(speechTimeoutMillis(2, 1f) - 1); runCurrent()
        assertEquals("a", reply.activeId.value)
        assertEquals(0, focus.releases)
        advanceTimeBy(1); runCurrent()
        assertNull(reply.activeId.value)
        assertEquals(1, errors)
        assertEquals(1, voices.single().stops)
        assertEquals(1, voices.single().shutdowns)
        assertEquals(1, focus.releases)
        assertEquals(1, routes.removed)
        reply.toggle("a", "重试"); runCurrent()
        voices.first().result.complete(true); runCurrent()
        assertEquals(2, voices.size)
        assertEquals("a", reply.activeId.value)
        voices.last().result.complete(true); runCurrent()
        assertNull(reply.activeId.value)
        assertEquals(2, focus.releases)
        assertEquals(1, errors)
        reply.dispose()
    }

    @Test fun recordingRejectsReentryAndStaleReleaseCannotClearAnotherOwner() {
        val first = Any()
        val second = Any()
        var cancelled = 0
        assertTrue(audio.startPlayback(first) {
            assertFalse(audio.startPlayback(Any()) { fail() })
            audio.release(first)
        })
        assertTrue(audio.startRecording(second) { cancelled++ })
        assertEquals(1, focus.releases)
        assertEquals(1, routes.removed)
        assertFalse(audio.startRecording(first) { fail() })
        assertFalse(audio.startPlayback(first) { fail() })
        focus.lost(); routes.listeners.single().invoke(); audio.release(first)
        assertTrue(audio.recordingActive)
        audio.cancelAll(); audio.cancelAll()
        assertEquals(1, cancelled)
        assertFalse(audio.recordingActive)
        assertEquals(1, focus.requests)
    }

    @Test fun scopeCancellationBeforeDispatchReleasesFocusWithoutCreatingEngine() = runTest {
        val parent = Job()
        val reply = ReplySpeechController(CoroutineScope(coroutineContext + parent),
            { error("Unexpected engine") }, audio) { fail() }
        reply.toggle("a", "消息")
        parent.cancel(); runCurrent()
        assertNull(reply.activeId.value)
        assertEquals(1, focus.releases)
        assertEquals(1, routes.removed)
    }

    @Test fun cancellationDuringPreviousOwnerCleanupPreventsNewPlaybackAndAllowsRetry() {
        val next = Any()
        assertTrue(audio.startPlayback(Any()) { audio.cancelAll() })
        assertFalse(audio.startPlayback(next) { fail() })
        assertEquals(1, focus.requests)
        assertEquals(1, focus.releases)
        assertEquals(1, routes.removed)
        assertTrue(audio.startPlayback(next) {})
        audio.cancelAll()
        assertEquals(2, focus.requests)
        assertEquals(2, focus.releases)
        assertEquals(2, routes.removed)
    }

    @Test fun outgoingInterruptAndSelfReleaseDoNotCancelIncomingRecording() {
        val owner = Any()
        assertTrue(audio.startPlayback(owner) {
            focus.lost()
            routes.listeners.single().invoke()
            audio.release(owner)
        })
        assertTrue(audio.startRecording(owner) {})
        assertTrue(audio.recordingActive)
        assertEquals(1, focus.releases)
        assertEquals(1, routes.removed)
        audio.cancelAll()
        assertFalse(audio.recordingActive)
    }

    @Test fun cancellationDuringFocusRequestDiscardsTheGrantBeforeRouteRegistration() {
        lateinit var coordinator: CarAudioCoordinator
        val owner = Any()
        var cancel = true
        val reentrantFocus = object : SpeechAudioFocus by focus {
            override fun request(onLoss: () -> Unit): Boolean {
                val granted = focus.request(onLoss)
                assertFalse(coordinator.startRecording(Any()) { fail() })
                assertFalse(coordinator.startPlayback(owner) { fail() })
                if (cancel) coordinator.cancelAll()
                return granted
            }
        }
        coordinator = CarAudioCoordinator(reentrantFocus, routes)
        assertFalse(coordinator.startPlayback(owner) { fail() })
        assertEquals(1, focus.releases)
        assertTrue(routes.listeners.isEmpty())
        val oldLoss = focus.lost
        cancel = false
        assertTrue(coordinator.startPlayback(owner) { fail() })
        oldLoss()
        assertEquals(1, focus.releases)
        coordinator.release(owner)
        assertEquals(2, focus.releases)
        assertEquals(1, routes.removed)
    }

    @Test fun ownerReleaseDuringRegistrationUnwindsOnceAndPreventsReentryDuringCleanup() {
        lateinit var coordinator: CarAudioCoordinator
        val owner = Any()
        var cancel = true
        coordinator = CarAudioCoordinator(focus) { onNoisy ->
            val unregister = routes.listen(onNoisy)
            coordinator.release(if (cancel) owner else Any())
            return@CarAudioCoordinator {
                assertFalse(coordinator.startRecording(Any()) { fail() })
                assertFalse(coordinator.startPlayback(Any()) { fail() })
                unregister()
            }
        }
        assertFalse(coordinator.startPlayback(owner) { fail() })
        assertEquals(1, focus.releases)
        assertEquals(1, routes.removed)
        cancel = false
        assertTrue(coordinator.startPlayback(owner) { fail() })
        coordinator.release(owner)
        assertEquals(2, focus.releases)
        assertEquals(2, routes.removed)
        assertTrue(coordinator.startRecording(owner) {})
        coordinator.cancelAll()
    }

    @Test fun disconnectDuringRegistrationUnregistersAndDeclinesPlayback() {
        var removed = false
        val disconnected = CarAudioCoordinator(focus) { onNoisy ->
            onNoisy()
            return@CarAudioCoordinator { removed = true }
        }
        assertFalse(disconnected.startPlayback(Any()) { fail() })
        assertTrue(removed)
        assertEquals(1, focus.releases)
    }

    @Test fun cancelledRouteRegistrationPropagatesAndRestoresBriefingBeforeRetry() = runTest {
        val cancelled = CancellationException("registration cancelled")
        var first = true
        val coordinator = CarAudioCoordinator(focus) { listener ->
            if (first) {
                first = false
                throw IllegalStateException(cancelled)
            }
            routes.listen(listener)
        }
        val voice = PendingSpeech()
        val player = CarBriefingPlayer(listOf(CarBriefingItem("今日", "晨报")), this, coordinator) { voice }
        assertSame(cancelled, assertThrows(CancellationException::class.java) { player.startAutomatically() })
        assertEquals(BriefingPlayback(), player.state.value)
        assertFalse(voice.started)
        assertEquals(1, focus.releases)
        player.toggle(); runCurrent()
        assertTrue(voice.started)
        player.dispose()
        assertEquals(2, focus.releases)
        assertEquals(1, routes.removed)
    }

    @Test fun cancelledUnregisterStillAbandonsFocusAndAllowsNewRecording() {
        val cancelled = CancellationException("unregister cancelled")
        val coordinator = CarAudioCoordinator(focus) { { throw cancelled } }
        assertTrue(coordinator.startPlayback(Any()) {})
        assertSame(cancelled, assertThrows(CancellationException::class.java) { coordinator.cancelAll() })
        assertEquals(1, focus.releases)
        assertTrue(coordinator.startRecording(Any()) {})
        coordinator.cancelAll()
        assertFalse(coordinator.recordingActive)
    }

    @Test fun cancelledEngineStopStillShutsDownAndReleasesTheRouteAndFocus() = runTest {
        val cancelled = CancellationException("stop cancelled")
        val voice = PendingSpeech()
        val broken = object : ReplySpeechEngine by voice {
            override fun stop() { throw cancelled }
        }
        val reply = ReplySpeechController(this, { broken }, audio) { fail() }
        reply.toggle("id", "回复"); runCurrent()
        assertTrue(voice.started)
        assertSame(cancelled, assertThrows(CancellationException::class.java) { focus.lost() })
        assertNull(reply.activeId.value)
        assertEquals(1, voice.shutdowns)
        assertEquals(1, routes.removed)
        assertEquals(1, focus.releases)
        assertTrue(audio.startRecording(Any()) {})
        audio.cancelAll()
    }

    @Test fun failedReceiverRegistrationReleasesGrantedFocusAndNeverStartsSpeech() = runTest {
        val unavailable = CarAudioCoordinator(focus) { throw SecurityException() }
        var failures = 0
        val reply = ReplySpeechController(this, { error("Unexpected engine") }, unavailable) { failures++ }
        reply.toggle("a", "回复"); runCurrent()
        assertEquals(1, failures)
        assertNull(reply.activeId.value)
        assertEquals(1, focus.requests)
        assertEquals(1, focus.releases)
        assertTrue(unavailable.startRecording(Any()) {})
        unavailable.cancelAll()
    }
}
