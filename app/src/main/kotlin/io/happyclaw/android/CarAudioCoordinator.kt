package io.happyclaw.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.core.content.ContextCompat

internal interface SpeechAudioFocus {
    fun request(onLoss: () -> Unit): Boolean
    fun abandon()
}

internal fun speechAttributes(): AudioAttributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .build()

internal class AndroidSpeechAudioFocus(private val context: Context) : SpeechAudioFocus {
    private val manager get() = checkNotNull(context.getSystemService(AudioManager::class.java))
    private var held: AudioFocusRequest? = null

    override fun request(onLoss: () -> Unit): Boolean {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(speechAttributes())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { change -> if (change < 0) onLoss() }
            .build()
        if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        held = request
        return true
    }

    override fun abandon() {
        val request = held ?: return
        held = null
        manager.abandonAudioFocusRequest(request)
    }
}

internal fun interface AudioRouteMonitor {
    /** Returns the unregister action for this playback only. */
    fun listen(onNoisy: () -> Unit): () -> Unit
}

internal fun androidCarAudio(context: Context): CarAudioCoordinator =
    CarAudioCoordinator(AndroidSpeechAudioFocus(context)) { onNoisy ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onNoisy()
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        return@CarAudioCoordinator { context.unregisterReceiver(receiver) }
    }

/** Application-owned, main-thread only. A callback belongs to one acquisition, even on replay. */
class CarAudioCoordinator internal constructor(
    private val focus: SpeechAudioFocus? = null,
    private val routes: AudioRouteMonitor? = null,
) {
    private class Session(val owner: Any, val recording: Boolean, val stop: () -> Unit) {
        var unregister: (() -> Unit)? = null
    }

    private var active: Session? = null
    private var stopping = false
    internal val recordingActive get() = active?.recording == true

    internal fun startPlayback(owner: Any, stop: () -> Unit): Boolean {
        if (stopping || recordingActive) return false
        if (active?.owner === owner) return true // Next card or speed change retains focus.
        cancelAll()
        val session = Session(owner, false, stop)
        var lost = false
        val interrupt = {
            lost = true
            if (active === session) cancelAll()
        }
        focus?.let { manager ->
            if (!runCatching { manager.request(interrupt) }.getOrDefault(false)) return false
        }
        try {
            session.unregister = routes?.listen(interrupt)
        } catch (_: Exception) {
            lost = true // Fail closed if we cannot monitor output changes.
        }
        active = session
        if (lost) release(owner)
        return !lost
    }

    internal fun startRecording(owner: Any, stop: () -> Unit): Boolean {
        if (stopping || recordingActive) return false
        cancelAll()
        active = Session(owner, true, stop)
        return true
    }

    internal fun release(owner: Any) {
        val session = active ?: return
        if (session.owner !== owner) return
        active = null
        if (!session.recording) {
            runCatching { session.unregister?.invoke() }
            runCatching { focus?.abandon() }
        }
    }

    internal fun cancelAll() {
        val session = active ?: return
        if (stopping) return
        stopping = true
        try {
            session.stop()
        } finally {
            release(session.owner)
            stopping = false
        }
    }
}
