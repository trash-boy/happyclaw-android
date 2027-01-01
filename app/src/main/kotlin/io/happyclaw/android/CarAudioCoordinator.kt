package io.happyclaw.android

import android.media.AudioManager
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.happyclaw.kit.rethrowIfCancellation
import kotlinx.coroutines.Job

internal val LocalCarAudio = staticCompositionLocalOf<CarAudioCoordinator?> { null }

/** Main-looper arbitration. Each request has a distinct identity, including repeated requests by one player. */
internal class CarAudioCoordinator(
    private val window: WindowPolicyCoordinator,
    private val focusFor: (Session) -> BriefingAudioFocus,
) : DefaultLifecycleObserver {
    enum class Session(val gain: Int, val token: WindowPolicyCoordinator.Token? = null) {
        ReplyReading(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK),
        CommuteBriefing(AudioManager.AUDIOFOCUS_GAIN, WindowPolicyCoordinator.Token.BriefingPlaying),
        VoiceDictation(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, WindowPolicyCoordinator.Token.Recording),
        RestWake(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK),
    }

    private class Owner(val session: Session, val focus: BriefingAudioFocus, val stop: () -> Unit) {
        var windowLease: WindowPolicyCoordinator.Lease? = null
    }
    private var owner: Owner? = null
    private var paused = false
    private var changing = false
    private val draining = mutableSetOf<Job>()
    var revision = 0L
        private set
    val active get() = owner?.session

    // AudioRecord.stop can block. Retire the session synchronously and wait off the UI thread
    // for the device teardown before a replacement may produce sound or open the microphone.
    fun retiringRecorder(job: Job) {
        draining.removeAll { it.isCompleted }
        if (!job.isCompleted) draining += job
    }

    suspend fun awaitSilence() {
        for (job in draining.toList()) {
            job.join()
            draining.remove(job)
        }
    }

    fun channel(session: Session): BriefingAudioFocus = object : BriefingAudioFocus {
        private var mine: Owner? = null
        override suspend fun awaitSilence() = this@CarAudioCoordinator.awaitSilence()
        override fun request(onLoss: () -> Unit): Boolean {
            if (paused || changing) return false
            changing = true
            try {
                val attempt = ++revision
                retire(interrupt = true)
                if (paused || revision != attempt) return false
                val next = Owner(session, focusFor(session), onLoss)
                var lost = false
                val granted = next.focus.request {
                    lost = true
                    if (owner === next) interrupt()
                }
                if (!granted) return false
                if (paused || lost || revision != attempt) {
                    next.focus.abandon()
                    return false
                }
                owner = next
                mine = next
                next.windowLease = session.token?.let { window.acquire(it) }
                return true
            } catch (error: Exception) {
                if (mine === owner) retire(interrupt = false)
                error.rethrowIfCancellation()
                return false
            } finally {
                changing = false
            }
        }

        override fun abandon() {
            val old = mine ?: return
            mine = null
            if (old === owner) retire(interrupt = false)
        }
    }

    private fun retire(interrupt: Boolean) {
        val old = owner ?: return
        owner = null
        try {
            if (interrupt) old.stop()
        } finally {
            try { old.windowLease?.close() } finally {
                try { old.focus.abandon() } catch (error: Exception) { error.rethrowIfCancellation() }
            }
        }
    }

    fun interrupt() {
        revision++
        if (changing) return
        changing = true
        try { retire(interrupt = true) } finally { changing = false }
    }

    override fun onPause(owner: LifecycleOwner) { paused = true; interrupt() }
    override fun onResume(owner: LifecycleOwner) { paused = false }
    override fun onDestroy(owner: LifecycleOwner) = onPause(owner)
}
