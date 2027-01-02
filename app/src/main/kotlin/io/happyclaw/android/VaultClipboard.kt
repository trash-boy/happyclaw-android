package io.happyclaw.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import io.happyclaw.kit.rethrowIfCancellation
import java.util.UUID

private const val CLIP_LIFETIME_MS = 60_000L

// ClipDescription.EXTRA_IS_SENSITIVE uses this same key starting with API 33.
internal fun vaultClipExtras() = PersistableBundle().apply {
    putBoolean("android.content.extra.IS_SENSITIVE", true)
}

internal class PendingVaultClip(val marker: String, val expiresAt: Long)

private fun SharedPreferences.restoreVaultClip(): PendingVaultClip? {
    val marker = getString("marker", null) ?: return null
    val expiresAt = getLong("expiresAt", 0L)
    if (expiresAt <= 0L || UUID.fromString(marker).toString() != marker) return null
    return PendingVaultClip(marker, expiresAt)
}

private fun SharedPreferences.saveVaultClip(clip: PendingVaultClip?) {
    val editor = edit().clear()
    if (clip != null) editor.putString("marker", clip.marker).putLong("expiresAt", clip.expiresAt)
    editor.apply()
}

/** Main-thread only. The application shares a single pending check across all windows. */
internal class VaultClipboard(
    private val write: (marker: String, value: String) -> Unit,
    private val readMarker: () -> String?,
    private val clearIfMatching: (marker: String, stillPending: () -> Boolean) -> Boolean,
    private val now: () -> Long,
    private val schedule: (Long, Runnable) -> Unit,
    private val observeChanges: (changed: () -> Unit) -> () -> Unit,
    private val post: (Runnable) -> Unit,
    restore: () -> PendingVaultClip? = { null },
    private val persist: (PendingVaultClip?) -> Unit = {},
) {
    private var pending: PendingVaultClip? = try {
        restore()
    } catch (e: RuntimeException) {
        e.rethrowIfCancellation()
        null
    }
        set(value) {
            field = value
            try {
                persist(value)
            } catch (e: RuntimeException) {
                e.rethrowIfCancellation()
                // Storage failure must not disable cleanup in this process.
            }
        }
    private val timeout = Runnable { checkExpired() }

    init {
        // elapsedRealtime survives process death. Already expired copies wait for focus.
        pending?.let { clip ->
            val remaining = clip.expiresAt - now()
            if (remaining in 1..CLIP_LIFETIME_MS) schedule(remaining, timeout)
        }
    }

    fun copy(value: String) {
        val marker = UUID.randomUUID().toString()
        try {
            write(marker, value)
        } catch (e: RuntimeException) {
            e.rethrowIfCancellation()
            // A rejected write must not disarm cleanup for the previous copy.
            return
        }
        pending = PendingVaultClip(marker, now() + CLIP_LIFETIME_MS)
        schedule(CLIP_LIFETIME_MS, timeout)
    }

    private var checking = false

    fun checkExpired() {
        val clip = pending ?: return
        // A deadline further away than the entire lifetime indicates a reset clock.
        if (checking || clip.expiresAt - now() in 1..CLIP_LIFETIME_MS) return
        checking = true
        var stop: (() -> Unit)? = null
        var queued = false
        fun finish() {
            checking = false
            val remove = stop
            stop = null
            remove?.invoke()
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
                } catch (e: RuntimeException) {
                    e.rethrowIfCancellation()
                    // Access can disappear again between confirmation and the queued check.
                } finally {
                    finish()
                }
            })
            queued = true
        } catch (e: RuntimeException) {
            e.rethrowIfCancellation()
            // Keep the original deadline for the next focused window.
        } finally {
            if (!queued) finish()
        }
    }

    private fun matches(clip: PendingVaultClip): Boolean {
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
    val preferences = context.applicationContext.getSharedPreferences("vault_clipboard", Context.MODE_PRIVATE)
    return VaultClipboard(
        restore = preferences::restoreVaultClip,
        persist = preferences::saveVaultClip,
        write = { marker, value ->
            val clip = ClipData.newPlainText(marker, value)
            clip.description.extras = vaultClipExtras()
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
                } catch (e: RuntimeException) {
                    e.rethrowIfCancellation()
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
