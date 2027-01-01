package io.happyclaw.android

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.happyclaw.domain.CarBriefingItem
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

internal data class RestShift(val x: Int, val y: Int) {
    companion object {
        val Center = RestShift(0, 0)
        private val path = listOf(Center, RestShift(6, 4), RestShift(-4, 6), RestShift(-6, -4), RestShift(4, -6))
        fun at(elapsedMillis: Long) = path[((elapsedMillis.coerceAtLeast(0) / 60_000) % path.size).toInt()]
    }
}

/** A small raw value alone cannot distinguish a dark 12-bit panel from an 8-bit one. */
internal fun normalizedRestBrightness(normalized: Float, raw: Int, maximum: Int?): Float? = when {
    normalized in 0f..1f -> normalized
    maximum != null && maximum >= 255 && raw in 0..maximum -> raw.toFloat() / maximum
    else -> null
}

internal interface RestWindow : PolicyWindow {
    fun systemBrightness(): Float?
    fun enterFullscreen()
    fun leaveFullscreen()
}

/** STOP, configuration changes and disposal restore the window synchronously, even mid-fade. */
internal class RestWindowLease(
    private val window: RestWindow,
    private val policy: WindowPolicyCoordinator = WindowPolicyCoordinator(window),
) {
    private var lease: WindowPolicyCoordinator.Lease? = null
    private class Original(val brightness: Float) {
        var lastSystem: Float? = null
    }
    private class Resize(val original: Original, val brightness: Float, val alpha: Float)
    private val alpha = MutableStateFlow(1f)
    val contentAlpha = alpha.asStateFlow()
    private var original: Original? = null
    private var pendingResize: Resize? = null

    fun acquire(counting: Boolean = true): Boolean {
        if (original != null) return false
        val resize = pendingResize
        pendingResize = null
        // Compose disposes and reinstalls the effect on Main in one pass. Reuse the
        // snapshot identity so the existing fade and any greeting waiting on it continue.
        original = resize?.original ?: Original(window.brightness)
        try {
            lease = policy.acquire(WindowPolicyCoordinator.Token.RestSession, counting, window.brightness)
            window.enterFullscreen()
            if (resize != null) {
                lease?.brightness = resize.brightness
                alpha.value = resize.alpha
            }
            return true
        } catch (error: Exception) {
            release()
            throw error
        }
    }

    fun setCounting(counting: Boolean) {
        lease?.awake = counting
    }

    suspend fun fade(dim: Boolean) {
        val saved = original ?: return
        val target = if (dim) 0.025f else saved.brightness
        val current = window.brightness
        if (current == target && alpha.value == 1f) return
        if (current < 0 || target < 0) {
            val reading = window.systemBrightness()?.takeIf { it in 0f..1f }
            // Cache only for the return fade. A new dim must never rely on a stale, brighter reading.
            if (current < 0 || reading != null) saved.lastSystem = reading
        }
        // Unknown scale: leave automatic brightness alone and fade only the content over black.
        val contentOnly = alpha.value != 1f || (current < 0 && saved.lastSystem == null)
        val from = when {
            contentOnly -> alpha.value
            current < 0 -> saved.lastSystem ?: return
            else -> current
        }
        val to = when {
            contentOnly -> if (dim) 0.35f else 1f
            target < 0 -> saved.lastSystem ?: return
            else -> target
        }
        if (dim && from <= to) return
        for (step in 1..16) {
            delay(35)
            if (original !== saved) return
            val value = from + (to - from) * step / 16f
            if (contentOnly) alpha.value = value else lease?.brightness = value
        }
        if (contentOnly) alpha.value = to else lease?.brightness = target
    }

    fun release(forConfiguration: Boolean = false) {
        pendingResize = null
        val saved = original ?: return
        if (forConfiguration) pendingResize = Resize(saved, window.brightness, alpha.value)
        alpha.value = 1f
        original = null
        try {
            lease?.close()
        } finally {
            lease = null
            window.leaveFullscreen()
        }
    }
}

internal data class CarRestState(
    val time: Long,
    val timer: RestTimer,
    val dim: Boolean = true,
    val waking: Boolean = false,
    val error: Int? = null,
    val shift: RestShift = RestShift.Center,
    val summary: RestSummary? = null,
    val loadingSummary: Boolean = false,
)

/** All commands run on Main. A new preset retires both the old fade and any pending greeting. */
internal class CarRestSession(
    private val scope: CoroutineScope,
    private val window: RestWindowLease,
    private val elapsed: () -> Long,
    private val wall: () -> Long,
    private val summarize: suspend (Long, Long) -> List<CarBriefingItem> = { _, _ -> emptyList() },
    private val wake: suspend (RestSummary) -> Int?,
) : DefaultLifecycleObserver {
    private var shiftOrigin = 0L
    private fun start(minutes: Int): CarRestState {
        shiftOrigin = elapsed()
        val time = wall()
        return CarRestState(time, RestTimer.start(minutes, time, shiftOrigin))
    }
    val contentAlpha = window.contentAlpha
    private val current = MutableStateFlow(start(20))
    val state = current.asStateFlow()
    val timer get() = current.value.timer
    val waking get() = current.value.waking
    private var ticker: Job? = null
    private var fade: Job? = null
    private var greeting: Job? = null
    private var summaryJob: Job? = null
    private var windowAllowed = true
    private var paused = false
    private var missedWake = false

    override fun onPause(owner: LifecycleOwner) {
        paused = true
        mute()
    }

    override fun onResume(owner: LifecycleOwner) {
        if (paused && timer.phase == RestPhase.Running && elapsed() >= timer.deadline) missedWake = true
        paused = false
    }

    fun updateWindow(focused: Boolean, multiWindow: Boolean) {
        val allowed = focused && !multiWindow
        if (allowed == windowAllowed) return
        windowAllowed = allowed
        if (!allowed) {
            fade?.cancel()
            fade = null
            window.release() // Also discard any pending resize snapshot.
        } else if (ticker != null) {
            reacquireWindow()
            adjustBrightness()
        }
    }

    fun releaseWindow() = window.release(forConfiguration = true)

    fun reacquireWindow() {
        if (!windowAllowed || ticker == null || timer.phase == RestPhase.Cancelled) return
        window.acquire(counting = timer.phase != RestPhase.Finished || waking)
    }

    override fun onStart(owner: LifecycleOwner) {
        if (ticker != null || timer.phase == RestPhase.Cancelled) return
        if (windowAllowed) {
            window.acquire(counting = timer.phase != RestPhase.Finished || waking)
            adjustBrightness()
        }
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
        summaryJob?.cancel()
        summaryJob = null
        missedWake = false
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
        if (windowAllowed) fade = scope.launch { window.fade(current.value.dim) }
    }

    private fun update(next: RestTimer, now: Long) {
        val time = wall()
        if (next.phase != RestPhase.Finished || timer.phase == RestPhase.Finished) {
            val shift = if (next.phase == RestPhase.Finished) RestShift.Center else RestShift.at(now - shiftOrigin)
            current.value = current.value.copy(time = time, timer = next, shift = shift)
            return
        }
        val endedAt = time - (now - next.deadline)
        current.value = CarRestState(time, next, dim = false, loadingSummary = true)
        adjustBrightness()
        // Muting during the fade or TTS startup must not cancel the readable summary.
        summaryJob = scope.launch {
            try {
                val summary = RestSummary(next.enteredAt, endedAt, summarize(next.enteredAt, endedAt))
                ensureActive()
                if (timer === next) current.value = current.value.copy(summary = summary)
            } catch (error: Exception) {
                error.rethrowIfCancellation()
                // A missing summary after loading displays a distinct error, never an empty inbox.
            } finally {
                if (timer === next) current.value = current.value.copy(loadingSummary = false)
            }
        }
        if (paused || missedWake) window.setCounting(false) else playSummary()
    }

    fun replay() {
        if (paused || ticker == null || timer.phase != RestPhase.Finished || waking || current.value.summary == null) return
        current.value = current.value.copy(error = null)
        playSummary()
    }

    private fun playSummary() {
        current.value = current.value.copy(waking = true)
        window.setCounting(true)
        // Install the job before it can finish synchronously on Main.immediate. A replay may
        // use the very same timer while a muted playback is still unwinding.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                fade?.join()
                summaryJob?.join()
                ensureActive()
                val summary = current.value.summary ?: return@launch
                val result = wake(summary)
                ensureActive()
                if (greeting === coroutineContext.job) current.value = current.value.copy(error = result)
            } catch (error: Exception) {
                error.rethrowIfCancellation()
                ensureActive()
                if (greeting === coroutineContext.job) current.value = current.value.copy(error = R.string.reply_speech_unavailable)
            } finally {
                if (greeting === coroutineContext.job) finishWake()
            }
        }
        greeting = job
        job.start()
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
        current.value = current.value.copy(timer = timer.cancel(), loadingSummary = false, summary = null)
        summaryJob?.cancel()
        summaryJob = null
        detach()
    }
}
