package io.happyclaw.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import io.happyclaw.kit.rethrowIfCancellation

/** OEM audio services may fail even during cleanup. Cancellation still belongs to the caller. */
internal inline fun <T> audioCallOrNull(block: () -> T): T? = try {
    block()
} catch (e: Exception) {
    e.rethrowIfCancellation()
    null
}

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
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var held: AudioFocusRequest? = null

    override fun request(onLoss: () -> Unit): Boolean {
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(speechAttributes())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (held === request && change < 0) onLoss()
            }, mainHandler)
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
        var cancelled = false
    }

    private var active: Session? = null
    private var acquiring: Session? = null
    private var stopping = false
    internal val recordingActive get() = active?.recording == true

    internal fun startPlayback(owner: Any, stop: () -> Unit) = acquire(Session(owner, false, stop))

    internal fun startRecording(owner: Any, stop: () -> Unit) = acquire(Session(owner, true, stop))

    private fun acquire(session: Session): Boolean {
        if (stopping || acquiring != null || recordingActive) return false
        if (!session.recording && active?.owner === session.owner) return true // Keep focus across cards.

        // Logout can re-enter even while the previous owner stops or abandons focus.
        acquiring = session
        var granted = false
        try {
            stopActive()
            if (session.cancelled) return false
            if (!session.recording) {
                val interrupt = {
                    session.cancelled = true
                    if (active === session) stopActive()
                }
                granted = focus == null || audioCallOrNull { focus.request(interrupt) } == true
                if (!granted || session.cancelled) return false
                if (routes != null) {
                    session.unregister = audioCallOrNull { routes.listen(interrupt) } ?: return false
                }
                if (session.cancelled) return false
            }
            active = session
            return true
        } finally {
            try {
                if (granted && active !== session) releasePlayback(session)
            } finally {
                acquiring = null
            }
        }
    }

    internal fun release(owner: Any) {
        val session = active
        if (session == null || session.owner !== owner) {
            acquiring?.takeIf { it.owner === owner }?.cancelled = true
            return
        }
        active = null
        if (!session.recording) {
            val wasStopping = stopping
            stopping = true
            try { releasePlayback(session) } finally { stopping = wasStopping }
        }
    }

    private fun releasePlayback(session: Session) {
        try {
            audioCallOrNull { session.unregister?.invoke() }
        } finally {
            audioCallOrNull { focus?.abandon() }
        }
    }

    internal fun cancelAll() {
        acquiring?.cancelled = true
        stopActive()
    }

    private fun stopActive() {
        val session = active ?: return
        if (stopping) return
        stopping = true
        try {
            try {
                session.stop()
            } finally {
                if (active === session) release(session.owner)
            }
        } finally {
            stopping = false
        }
    }
}
