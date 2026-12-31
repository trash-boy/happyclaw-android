package io.happyclaw.android

import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.view.KeyEvent
import app.cash.paparazzi.HtmlReportWriter
import app.cash.paparazzi.Paparazzi
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AndroidBriefingMediaSessionTest {
    @get:Rule val paparazzi = Paparazzi(
        theme = "android:style/Theme.Material.Light.NoActionBar",
        snapshotHandler = HtmlReportWriter(),
    )

    private class FakeSessionHandle : BriefingMediaSessionHandle {
        val events = mutableListOf<String>()
        var currentCallback: MediaSession.Callback? = null
        var currentMetadata: MediaMetadata? = null
        val playbackStates = mutableListOf<PlaybackState>()
        val activeHistory = mutableListOf<Boolean>()
        var failOnActivate = false
        var released = false

        override fun setCallback(callback: MediaSession.Callback?, handler: Handler?) {
            events += if (callback == null) "clearCallback" else "setCallback"
            currentCallback = callback
        }

        override fun setMetadata(metadata: MediaMetadata) {
            events += "setMetadata"
            currentMetadata = metadata
        }

        override fun setPlaybackState(state: PlaybackState) {
            events += "setPlaybackState:${state.state}"
            playbackStates += state
        }

        override fun setActive(active: Boolean) {
            events += "setActive:$active"
            activeHistory += active
            if (active && failOnActivate) throw SecurityException("media session denied")
        }

        override fun release() {
            events += "release"
            released = true
        }
    }

    @Test fun publishesRedactedMetadataSupportedActionsDispatchesCommandsAndStopsCleanly() {
        val handle = FakeSessionHandle()
        val commands = mutableListOf<BriefingCommand>()
        val session = AndroidBriefingMediaSession(
            title = { paparazzi.context.getString(R.string.briefing_media_title) },
            createSession = { handle },
            callbackHandler = { null },
        )

        val closeable = session.activate { commands += it }

        val metadata = requireNotNull(handle.currentMetadata)
        assertEquals(setOf(MediaMetadata.METADATA_KEY_TITLE), metadata.keySet())
        assertEquals("小氪通勤播报", metadata.getString(MediaMetadata.METADATA_KEY_TITLE))

        val playing = handle.playbackStates.single()
        assertEquals(PlaybackState.STATE_PLAYING, playing.state)
        val expectedActions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP
        assertEquals(expectedActions, playing.actions)
        assertEquals(listOf(true), handle.activeHistory)

        val callback = requireNotNull(handle.currentCallback)
        callback.onPlay()
        callback.onPause()
        callback.onSkipToNext()
        callback.onSkipToPrevious()
        callback.onStop()

        val playPauseDown = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
        )
        val playPauseUp = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
        )
        val playPauseRepeat = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 1),
        )
        val wrongAction = Intent("other.action").putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
        )
        val nextKey = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT),
        )
        assertTrue(callback.onMediaButtonEvent(playPauseDown))
        assertTrue(callback.onMediaButtonEvent(playPauseUp))
        assertTrue(callback.onMediaButtonEvent(playPauseRepeat))
        assertFalse(callback.onMediaButtonEvent(wrongAction))
        // Without a platform MediaSession attached, super.onMediaButtonEvent returns false for non-PlayPause keys.
        assertFalse(callback.onMediaButtonEvent(nextKey))

        assertEquals(
            listOf(
                BriefingCommand.Play,
                BriefingCommand.Pause,
                BriefingCommand.Next,
                BriefingCommand.Previous,
                BriefingCommand.Stop,
                BriefingCommand.PlayPause,
            ),
            commands,
        )

        closeable.close()
        assertEquals(PlaybackState.STATE_STOPPED, handle.playbackStates.last().state)
        assertEquals(0L, handle.playbackStates.last().actions)
        assertEquals(listOf(true, false), handle.activeHistory)
        assertNull(handle.currentCallback)
        assertTrue(handle.released)
    }

    @Test fun activationFailureStillStopsDeactivatesClearsCallbackAndReleasesSession() {
        val handle = FakeSessionHandle().apply { failOnActivate = true }
        val session = AndroidBriefingMediaSession(
            title = { paparazzi.context.getString(R.string.briefing_media_title) },
            createSession = { handle },
            callbackHandler = { null },
        )

        val error = runCatching { session.activate {} }.exceptionOrNull()
        assertTrue(error is SecurityException)
        assertEquals(PlaybackState.STATE_STOPPED, handle.playbackStates.last().state)
        assertEquals(listOf(true, false), handle.activeHistory)
        assertNull(handle.currentCallback)
        assertTrue(handle.released)
    }
}
