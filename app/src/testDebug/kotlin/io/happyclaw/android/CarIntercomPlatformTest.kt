package io.happyclaw.android

import android.app.Dialog
import android.content.Intent
import android.media.AudioAttributes
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
import android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
import android.widget.FrameLayout
import androidx.compose.ui.window.DialogWindowProvider
import app.cash.paparazzi.Paparazzi
import io.happyclaw.kit.AudioTranscribeResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Exercise framework objects in layoutlib without requesting audio from a device. */
@OptIn(ExperimentalCoroutinesApi::class)
class CarIntercomPlatformTest {
    @get:Rule val paparazzi = Paparazzi()
    @get:Rule val folder = TemporaryFolder()

    @Test fun speechUsesTransientDuckingWithoutDelayedFocus() {
        val attrs = CarAudioFocusManager.speechAudioAttributes()
        assertEquals(AudioAttributes.USAGE_ASSISTANT, attrs.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, attrs.contentType)

        val request = CarAudioFocusManager.speechRequest { fail() }
        // Layoutlib's AudioManager omits the public constant AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK (3).
        assertEquals(3, request.focusGain)
        assertEquals(AudioAttributes.USAGE_ASSISTANT, request.audioAttributes.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, request.audioAttributes.contentType)
        assertTrue(request.willPauseWhenDucked())
        assertFalse(request.acceptsDelayedFocusGain())

        var applied: AudioAttributes? = null
        assertTrue(applyReplySpeechAudioAttributes(ready = true, audioAttributes = attrs) { applied = it })
        assertEquals(attrs, applied)

        applied = null
        assertFalse(applyReplySpeechAudioAttributes(ready = false, audioAttributes = attrs) { applied = it })
        assertNull(applied)
        assertTrue(applyReplySpeechAudioAttributes(ready = true, audioAttributes = null) { applied = it })
        assertNull(applied)
    }

    @Test fun intercomDialogWindowFillsScreenWithoutStatusBarOffset() {
        val window = requireNotNull(Dialog(paparazzi.context).window)
        val view = View(paparazzi.context)
        window.addFlags(FLAG_DIM_BEHIND or FLAG_LAYOUT_NO_LIMITS)
        configureIntercomDialogWindow(window, view, dark = true)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, window.attributes.width)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, window.attributes.height)
        assertEquals(Gravity.FILL, window.attributes.gravity)
        assertNotEquals(0, window.attributes.flags and FLAG_LAYOUT_IN_SCREEN)
        assertNotEquals(0, window.attributes.flags and FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        assertEquals(0, window.attributes.flags and FLAG_DIM_BEHIND)
        assertEquals(0, window.attributes.flags and FLAG_LAYOUT_NO_LIMITS)
    }

    @Test fun dialogKeepsScreenOnOnlyWhileIntercomIsActive() {
        val host = object : FrameLayout(paparazzi.context), DialogWindowProvider {
            override val window = requireNotNull(Dialog(context).window)
        }
        val view = View(paparazzi.context)
        host.addView(view)
        val before = host.window.attributes.flags
        assertEquals(0, before and FLAG_KEEP_SCREEN_ON)
        activateIntercomWindow(view) { fail() }.use {
            assertEquals(before or FLAG_KEEP_SCREEN_ON, host.window.attributes.flags)
        }
        assertEquals(before, host.window.attributes.flags)
    }

    @Test fun playbackStateOmitsGenericPlayActionAndTracksActiveState() {
        val idle = intercomPlaybackState(false)
        assertEquals(PlaybackState.STATE_PAUSED, idle.state)
        assertEquals(0L, idle.actions and PlaybackState.ACTION_PLAY)
        assertNotEquals(0L, idle.actions and PlaybackState.ACTION_PAUSE)
        assertNotEquals(0L, idle.actions and PlaybackState.ACTION_PLAY_PAUSE)

        val active = intercomPlaybackState(true)
        assertEquals(PlaybackState.STATE_PLAYING, active.state)
        assertEquals(0L, active.actions and PlaybackState.ACTION_PLAY)
        assertNotEquals(0L, active.actions and PlaybackState.ACTION_PAUSE)
        assertNotEquals(0L, active.actions and PlaybackState.ACTION_PLAY_PAUSE)
    }

    @Test fun transportPlayNeverStartsRecordingOrUploadsWhileMediaButtonsStillWork() = runTest {
        val api = CarDictationTest.DictationFakeService().apply {
            transcribeResponse = AudioTranscribeResponse(text = "确认发送")
        }
        var state = AppState(data = StateSnapshot(selectedWorkspaceJid = "ws", selectedSessionId = "s1"))
        val target = requireNotNull(state.composerKey())
        val storeScope = this + SupervisorJob(backgroundScope.coroutineContext.job)
        val store = WorkflowStore({ api }, { storeScope }, { state }, { state = it(state) }, {})
        val mic = TestAudioFocus()
        val playback = TestAudioFocus()
        val speech = ReplySpeechController(this, {
            object : ReplySpeechEngine {
                override val maxLength = 4000
                override suspend fun awaitReady() = true
                override suspend fun speak(text: String) = true
                override fun stop() = Unit
                override fun shutdown() = Unit
            }
        }, playback.manager) {}
        val recorder = CarDictationTest.FakeCarAudioRecorder(folder.newFile().apply { writeBytes(ByteArray(3200)) })
        lateinit var callback: MediaSession.Callback
        var sessionActive = false
        val controller = CarIntercomController(
            store, target, this, speech, recorder, mic.manager,
            hasPermission = { true },
            askPermission = { fail() },
            notify = {},
            activateWindow = { dispatch ->
                sessionActive = true
                callback = intercomMediaSessionCallback({ sessionActive }, dispatch)
                object : IntercomWindow {
                    override fun setPlaying(playing: Boolean) = Unit
                    override fun close() { sessionActive = false }
                }
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        fun mediaButton(code: Int, action: Int, repeat: Int = 0): Boolean =
            callback.onMediaButtonEvent(
                Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
                    Intent.EXTRA_KEY_EVENT,
                    KeyEvent(0L, 0L, action, code, repeat),
                ),
            )

        controller.setActive(true)

        // Generic MediaController.transportControls.play() invokes Callback.onPlay() without a key event.
        repeat(2) { callback.onPlay() }
        advanceTimeBy(61_000)
        runCurrent()
        assertEquals(0, recorder.startCalls)
        assertNull(api.lastAudioBytes)
        assertEquals(0, api.sendCalls)
        assertEquals(CarDictationPhase.Idle, controller.recording.value.phase)

        // Explicit hardware PLAY media button still starts recording, and transport onPlay() cannot submit it.
        assertTrue(mediaButton(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_DOWN))
        assertTrue(mediaButton(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_DOWN, repeat = 1))
        assertTrue(mediaButton(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_UP))
        assertEquals(1, recorder.startCalls)
        assertEquals(CarDictationPhase.Recording, controller.recording.value.phase)
        callback.onPlay()
        runCurrent()
        assertNull(api.lastAudioBytes)
        assertEquals(0, api.sendCalls)

        // Generic transport pause cancels recording safely without uploading.
        callback.onPause()
        advanceTimeBy(61_000)
        runCurrent()
        assertTrue(recorder.lastSession!!.cancelled)
        assertNull(api.lastAudioBytes)
        assertEquals(0, api.sendCalls)
        assertEquals(CarDictationPhase.Idle, controller.recording.value.phase)

        // Combined PLAY_PAUSE hardware button toggles start -> stop & send.
        recorder.nextFile = folder.newFile().apply { writeBytes(ByteArray(3200)) }
        assertTrue(mediaButton(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN))
        assertTrue(mediaButton(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_UP))
        assertEquals(2, recorder.startCalls)
        assertTrue(mediaButton(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN))
        assertTrue(mediaButton(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_UP))
        runCurrent()
        assertNotNull(api.lastAudioBytes)
        assertEquals(1, api.sendCalls)
        assertEquals(CarDictationPhase.Idle, controller.recording.value.phase)

        // Once closed, MediaSession callback ignores both transport commands and media buttons.
        controller.close()
        callback.onPlay()
        callback.onPause()
        assertFalse(mediaButton(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN))
        assertEquals(2, recorder.startCalls)
        assertEquals(1, api.sendCalls)
    }
}
