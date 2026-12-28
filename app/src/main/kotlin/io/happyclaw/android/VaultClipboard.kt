package io.happyclaw.android

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import java.util.UUID

private const val CLIP_LIFETIME_MS = 60_000L

/** Main-thread only. A pending check survives navigation and activity recreation in this process. */
internal class VaultClipboard(
    private val write: (marker: String, value: String) -> Unit,
    private val readMarker: () -> String?,
    private val clearIfMatching: (marker: String, stillPending: () -> Boolean) -> Boolean,
    private val now: () -> Long,
    private val schedule: (Long, Runnable) -> Unit,
    private val observeChanges: (changed: () -> Unit) -> () -> Unit,
    private val post: (Runnable) -> Unit,
) {
    private class Pending(val marker: String, val expiresAt: Long)
    private var pending: Pending? = null
    private val timeout = Runnable { checkExpired() }

    fun copy(value: String) {
        val marker = UUID.randomUUID().toString()
        try {
            write(marker, value)
        } catch (_: RuntimeException) {
            // A rejected write must not disarm cleanup for the previous copy.
            return
        }
        pending = Pending(marker, now() + CLIP_LIFETIME_MS)
        schedule(CLIP_LIFETIME_MS, timeout)
    }

    private var checking = false

    fun checkExpired() {
        val clip = pending ?: return
        if (checking || now() < clip.expiresAt) return
        checking = true
        var stop: (() -> Unit)? = null
        var queued = false
        fun finish() {
            checking = false
            stop?.invoke()
        }
        try {
            if (!matches(clip)) return
            // Subscribe only for the verification interval. Let already queued Binder
            // notifications invalidate the snapshot before attempting the mutation.
            stop = observeChanges { if (pending === clip) pending = null }
            if (!matches(clip)) return
            post(Runnable {
                try {
                    if (pending !== clip) return@Runnable
                    val handled = clearIfMatching(clip.marker) { pending === clip }
                    if (handled && pending === clip) pending = null
                } catch (_: RuntimeException) {
                    // Access can disappear again between confirmation and the queued check.
                } finally {
                    finish()
                }
            })
            queued = true
        } catch (_: RuntimeException) {
            // Keep the original deadline for the next focused window.
        } finally {
            if (!queued) finish()
        }
    }

    private fun matches(clip: Pending): Boolean {
        // A missing description can mean Android denied access while unfocused.
        val marker = readMarker() ?: return false
        if (pending !== clip) return false
        if (marker == clip.marker) return true
        pending = null
        return false
    }
}

/** Return false only when we could not determine ownership and must retry later. */
internal inline fun clearMatchingVaultClip(
    marker: String, stillPending: () -> Boolean, current: () -> String?, clear: () -> Unit,
): Boolean {
    // ClipboardManager has no atomic compare-and-clear. Keep these two IPC calls adjacent.
    val live = current() ?: return false
    if (live == marker && stillPending()) clear()
    return true
}

internal val Context.vaultClipboard: VaultClipboard?
    get() = (applicationContext as? HappyClawApplication)?.container?.vaultClipboard

internal fun createVaultClipboard(context: Context): VaultClipboard? {
    val clipboard = context.applicationContext.getSystemService(ClipboardManager::class.java) ?: return null
    val handler = Handler(Looper.getMainLooper())
    // A readable description without a label belongs to a different copy.
    fun marker() = clipboard.primaryClipDescription?.let { it.label?.toString().orEmpty() }
    return VaultClipboard(
        write = { marker, value ->
            val clip = ClipData.newPlainText(marker, value)
            if (Build.VERSION.SDK_INT >= 33) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            clipboard.setPrimaryClip(clip)
        },
        readMarker = ::marker,
        clearIfMatching = { expected, stillPending ->
            clearMatchingVaultClip(expected, stillPending, ::marker, clipboard::clearPrimaryClip)
        },
        observeChanges = { changed ->
            val listener = ClipboardManager.OnPrimaryClipChangedListener { changed() }
            clipboard.addPrimaryClipChangedListener(listener)
            val stop: () -> Unit = {
                try {
                    clipboard.removePrimaryClipChangedListener(listener)
                } catch (_: RuntimeException) {
                    // The clipboard service may have disconnected.
                }
            }
            stop
        },
        post = { check(handler.post(it)) },
        now = SystemClock::elapsedRealtime,
        schedule = { delay, task ->
            handler.removeCallbacks(task)
            handler.postDelayed(task, delay)
        },
    )
}
