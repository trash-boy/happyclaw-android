package io.happyclaw.android

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.happyclaw.kit.rethrowIfCancellation
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class RestPhase { Running, Paused, Finished, Cancelled }

/** Wall time bounds the inbox, elapsedRealtime bounds the timer (including sleep and delayed ticks). */
internal data class RestTimer(
    val enteredAt: Long,
    val remaining: Long,
    val deadline: Long,
    val phase: RestPhase = RestPhase.Running,
) {
    companion object {
        fun start(minutes: Int, wall: Long, elapsed: Long): RestTimer {
            require(minutes in 1..30)
            val duration = minutes * 60_000L
            return RestTimer(wall, duration, elapsed + duration)
        }
    }

    fun tick(now: Long): RestTimer = when {
        phase != RestPhase.Running -> this
        now >= deadline -> copy(remaining = 0, phase = RestPhase.Finished)
        else -> copy(remaining = deadline - now)
    }

    fun toggle(now: Long): RestTimer = when (phase) {
        RestPhase.Running -> if (now >= deadline) tick(now) else tick(now).copy(phase = RestPhase.Paused)
        RestPhase.Paused -> copy(deadline = now + remaining, phase = RestPhase.Running)
        else -> this
    }

    fun extend(now: Long): RestTimer {
        val current = tick(now)
        if (current.phase != RestPhase.Running && current.phase != RestPhase.Paused) return current
        return current.copy(remaining = current.remaining + 300_000, deadline = deadline + 300_000)
    }

    fun cancel() = copy(remaining = 0, phase = RestPhase.Cancelled)
}

internal interface RestWindow {
    var brightness: Float
    var keepAwake: Boolean
    fun systemBrightness(): Float?
    fun enterFullscreen()
    fun leaveFullscreen()
}

/** STOP, configuration changes and disposal restore the window synchronously, even mid-fade. */
internal class RestWindowLease(private val window: RestWindow) {
    private class Original(val brightness: Float, val awake: Boolean)
    private class Resize(val original: Original, val brightness: Float)
    private var original: Original? = null
    private var pendingResize: Resize? = null

    fun acquire(counting: Boolean = true): Boolean {
        if (original != null) return false
        val resize = pendingResize
        pendingResize = null
        // Compose disposes and reinstalls the effect on Main in one pass. Reuse the
        // snapshot identity so the existing fade and any greeting waiting on it continue.
        original = resize?.original ?: Original(window.brightness, window.keepAwake)
        try {
            setCounting(counting)
            window.enterFullscreen()
            if (resize != null) window.brightness = resize.brightness
            return true
        } catch (error: Exception) {
            release()
            throw error
        }
    }

    fun setCounting(counting: Boolean) {
        original?.let { window.keepAwake = counting || it.awake }
    }

    suspend fun fade(dim: Boolean) {
        val saved = original ?: return
        val target = if (dim) 0.025f else saved.brightness
        val current = window.brightness
        if (current == target) return
        val system = if (current < 0 || target < 0) window.systemBrightness() else null
        val from = if (current < 0) system else current
        val to = if (target < 0) system else target
        // Never raise an already darker manual setting on entry. Preserve the -1 system sentinel.
        if (dim && from != null && from <= target) return
        if (from != null && to != null) {
            for (step in 1..16) {
                delay(35)
                if (original !== saved) return
                window.brightness = from + (to - from) * step / 16f
            }
        }
        if (original === saved) window.brightness = target
    }

    fun release(forConfiguration: Boolean = false) {
        pendingResize = null
        val saved = original ?: return
        if (forConfiguration) pendingResize = Resize(saved, window.brightness)
        original = null
        try {
            window.brightness = saved.brightness
        } finally {
            try { window.keepAwake = saved.awake } finally { window.leaveFullscreen() }
        }
    }
}

internal data class CarRestState(
    val time: Long,
    val timer: RestTimer,
    val dim: Boolean = true,
    val waking: Boolean = false,
    val error: Int? = null,
)

/** All commands run on Main. A new preset retires both the old fade and any pending greeting. */
internal class CarRestSession(
    private val scope: CoroutineScope,
    private val window: RestWindowLease,
    private val elapsed: () -> Long,
    private val wall: () -> Long,
    private val wake: suspend (Long, Long) -> Int?,
) : DefaultLifecycleObserver {
    private fun start(minutes: Int) = wall().let { CarRestState(it, RestTimer.start(minutes, it, elapsed())) }
    private val current = MutableStateFlow(start(20))
    val state = current.asStateFlow()
    val timer get() = current.value.timer
    val waking get() = current.value.waking
    private var ticker: Job? = null
    private var fade: Job? = null
    private var greeting: Job? = null

    fun releaseWindow() = window.release(forConfiguration = true)

    fun reacquireWindow() {
        if (ticker == null || timer.phase == RestPhase.Cancelled) return
        window.acquire(counting = timer.phase != RestPhase.Finished || waking)
    }

    override fun onStart(owner: LifecycleOwner) {
        if (ticker != null || timer.phase == RestPhase.Cancelled) return
        window.acquire(counting = timer.phase != RestPhase.Finished || waking)
        adjustBrightness()
        restartTicker()
    }

    // A preset or resume changes the sub-second alignment, even with only 1 ms left.
    private fun restartTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                val now = elapsed()
                update(timer.tick(now), now)
                delay(if (timer.phase == RestPhase.Running) (timer.remaining - 1) % 1000 + 1 else 1000)
            }
        }
    }

    fun preset(minutes: Int) {
        if (ticker == null) return
        mute()
        current.value = start(minutes)
        window.setCounting(true)
        adjustBrightness()
        restartTicker()
    }

    fun toggle() {
        if (ticker == null) return
        val now = elapsed()
        update(timer.toggle(now), now)
        if (timer.phase == RestPhase.Running) restartTicker()
    }

    fun extend() {
        if (ticker != null) elapsed().let { update(timer.extend(it), it) }
    }

    fun toggleBrightness() {
        if (ticker == null || timer.phase == RestPhase.Finished) return
        current.value = current.value.copy(dim = !current.value.dim)
        adjustBrightness()
    }

    private fun adjustBrightness() {
        fade?.cancel()
        fade = scope.launch { window.fade(current.value.dim) }
    }

    private fun update(next: RestTimer, now: Long) {
        val time = wall()
        if (next.phase != RestPhase.Finished || timer.phase == RestPhase.Finished) {
            current.value = current.value.copy(time = time, timer = next)
            return
        }
        val endedAt = time - (now - next.deadline)
        current.value = CarRestState(time, next, dim = false, waking = true)
        adjustBrightness()
        greeting = scope.launch {
            try {
                fade?.join()
                ensureActive()
                val result = wake(next.enteredAt, endedAt)
                ensureActive()
                if (timer === next) current.value = current.value.copy(error = result)
            } catch (error: Exception) {
                error.rethrowIfCancellation()
                ensureActive()
                if (timer === next) current.value = current.value.copy(error = R.string.reply_speech_unavailable)
            } finally {
                if (timer === next && waking) finishWake()
            }
        }
    }

    private fun finishWake() {
        current.value = current.value.copy(waking = false)
        window.setCounting(false)
    }

    fun mute() {
        greeting?.cancel()
        greeting = null
        if (waking) finishWake()
    }

    override fun onStop(owner: LifecycleOwner) = detach()
    override fun onDestroy(owner: LifecycleOwner) = cancel()

    fun detach() {
        ticker?.cancel()
        ticker = null
        fade?.cancel()
        fade = null
        try { mute() } finally { window.release() }
    }

    fun cancel() {
        current.value = current.value.copy(timer = timer.cancel())
        detach()
    }
}
