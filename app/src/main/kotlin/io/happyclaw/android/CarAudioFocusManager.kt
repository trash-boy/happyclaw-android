package io.happyclaw.android

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/** One main-thread owner per recorder or player. Never resume a preempted operation on GAIN. */
internal class CarAudioFocusManager(private val createRequest: ((Int) -> Unit) -> Request?) {
    interface Request {
        fun acquire(): Boolean
        fun abandon()
    }

    private var current: Request? = null

    fun request(onLoss: () -> Unit): Boolean {
        if (current != null) return false
        val request = runCatching {
            lateinit var owner: Request
            owner = createRequest { change ->
                // A queued callback may belong to a previous recording or utterance.
                if (change < 0 && current === owner) {
                    abandon()
                    onLoss()
                }
            } ?: return false
            owner
        }.getOrNull() ?: return false
        current = request
        val granted = runCatching { request.acquire() }.getOrDefault(false)
        if (current !== request) return false
        if (!granted) abandon()
        return granted
    }

    fun abandon() {
        val request = current ?: return
        current = null
        runCatching { request.abandon() }
    }

    companion object {
        internal fun speechRequest(changed: (Int) -> Unit): AudioFocusRequest =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener({ changed(it) }, Handler(Looper.getMainLooper()))
                .build()

        fun android(context: Context) = CarAudioFocusManager { changed ->
            val audio = context.getSystemService(AudioManager::class.java) ?: return@CarAudioFocusManager null
            if (audio.mode != AudioManager.MODE_NORMAL) return@CarAudioFocusManager null
            val request = speechRequest(changed)
            object : Request {
                override fun acquire() = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                override fun abandon() { audio.abandonAudioFocusRequest(request) }
            }
        }
    }
}
