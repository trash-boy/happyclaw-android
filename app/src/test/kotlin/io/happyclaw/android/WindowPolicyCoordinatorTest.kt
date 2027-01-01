package io.happyclaw.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.happyclaw.android.WindowPolicyCoordinator.Token
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WindowPolicyCoordinatorTest {
    @Test fun holdersOfSameOrDifferentTokensCannotReleaseEachOther() {
        val window = CarRestSessionTest.Window()
        val policy = WindowPolicyCoordinator(window)
        val all = Token.entries.map { policy.acquire(it) }
        val another = policy.acquire(Token.Recording)
        for (lease in all) {
            lease.close(); lease.close()
            assertTrue(window.keepAwake)
        }
        another.close()
        assertFalse(window.keepAwake)
        window.keepAwake = true
        policy.acquire(Token.ChatStreaming).close()
        assertTrue(window.keepAwake)
    }

    @Test fun restOverridesBrightnessAndReleasingDuringChatRecomputesTheLiveSet() = runTest {
        val window = CarRestSessionTest.Window(0.8f)
        val policy = WindowPolicyCoordinator(window)
        val chat = policy.acquire(Token.ChatStreaming, brightness = 0.6f)
        val rest = RestWindowLease(window, policy)
        rest.acquire()
        rest.fade(true)
        val recording = policy.acquire(Token.Recording, brightness = 0.9f)
        chat.close()
        assertEquals(0.025f, window.brightness)
        rest.setCounting(false)
        assertTrue(window.keepAwake)
        rest.release()
        assertEquals(0.9f, window.brightness)
        assertTrue(window.keepAwake)
        recording.close()
        assertEquals(0.8f, window.brightness)
        assertFalse(window.keepAwake)
    }

    @Test fun missedWakeWhilePausedShowsSummaryButOnlyExplicitReplayCanSpeak() = runTest {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val window = CarRestSessionTest.Window()
        var spoken = 0
        val rest = CarRestSession(this, RestWindowLease(window), { testScheduler.currentTime },
            { testScheduler.currentTime }) { spoken++; null }
        owner.lifecycle.addObserver(rest)
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        advanceTimeBy(1_300_000)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        advanceTimeBy(2000)
        assertNotNull(rest.state.value.summary)
        assertEquals(0, spoken)
        assertFalse(window.keepAwake)
        rest.replay(); runCurrent()
        assertEquals(1, spoken)
        rest.cancel()
    }
}
