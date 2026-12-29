package io.happyclaw.android

import org.junit.Assert.*
import org.junit.Test

// Platform OnAudioFocusChangeListener values, supplied directly to the fake request.
internal const val AUDIOFOCUS_GAIN = 1
internal const val AUDIOFOCUS_LOSS = -1
internal const val AUDIOFOCUS_LOSS_TRANSIENT = -2
internal const val AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK = -3

internal class TestAudioFocus {
    var grant = true
    var failRequest = false
    var failAbandon = false
    var loseImmediately = false
    val callbacks = mutableListOf<(Int) -> Unit>()
    var abandons = 0
    val manager = CarAudioFocusManager { change ->
        callbacks += change
        object : CarAudioFocusManager.Request {
            override fun acquire(): Boolean {
                if (failRequest) throw SecurityException()
                if (loseImmediately) change(AUDIOFOCUS_LOSS)
                return grant
            }
            override fun abandon() {
                abandons++
                if (failAbandon) throw SecurityException()
            }
        }
    }
}

class CarAudioFocusManagerTest {
    @Test fun gainAndRepeatedRequestCannotStealFocusAndAbandonIsIdempotent() {
        val focus = TestAudioFocus()
        assertTrue(focus.manager.request { fail() })
        assertFalse(focus.manager.request { fail() })
        focus.callbacks.single()(AUDIOFOCUS_GAIN)
        assertEquals(0, focus.abandons)
        focus.manager.abandon()
        focus.manager.abandon()
        assertEquals(1, focus.abandons)
    }

    @Test fun everyLossReleasesOnceAndStaleCallbacksCannotStopTheNextOwner() {
        val focus = TestAudioFocus()
        var losses = 0
        for (change in listOf(AUDIOFOCUS_LOSS, AUDIOFOCUS_LOSS_TRANSIENT,
            AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)) {
            assertTrue(focus.manager.request { losses++ })
            focus.callbacks.forEach { it(change) }
            focus.callbacks.last()(change)
            assertEquals(focus.callbacks.size, losses)
            assertEquals(losses, focus.abandons)
        }
        focus.loseImmediately = true
        assertFalse(focus.manager.request { losses++ })
        assertEquals(4, losses)
        assertEquals(4, focus.abandons)
    }

    @Test fun unavailableDeniedAndThrowingRequestsFailClosedAndPermitRetry() {
        assertFalse(CarAudioFocusManager { null }.request { fail() })
        assertFalse(CarAudioFocusManager { throw IllegalStateException() }.request { fail() })
        val focus = TestAudioFocus()
        focus.grant = false
        assertFalse(focus.manager.request { fail() })
        focus.failRequest = true
        focus.failAbandon = true
        assertFalse(focus.manager.request { fail() })
        assertEquals(2, focus.abandons)
        focus.failRequest = false
        focus.grant = true
        assertTrue(focus.manager.request { fail() })
        focus.manager.abandon()
        assertEquals(3, focus.abandons)
    }
}
