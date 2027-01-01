package io.happyclaw.android

import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.compose.runtime.staticCompositionLocalOf

internal val LocalWindowPolicy = staticCompositionLocalOf<WindowPolicyCoordinator?> { null }

internal interface PolicyWindow {
    var keepAwake: Boolean
    var brightness: Float
}

internal class AndroidPolicyWindow(private val window: Window) : PolicyWindow {
    override var keepAwake: Boolean
        get() = window.attributes.flags and FLAG_KEEP_SCREEN_ON != 0
        set(value) { if (value) window.addFlags(FLAG_KEEP_SCREEN_ON) else window.clearFlags(FLAG_KEEP_SCREEN_ON) }
    override var brightness: Float
        get() = window.attributes.screenBrightness
        set(value) { window.attributes = window.attributes.apply { screenBrightness = value } }
}

/** One per activity window, confined to Main. Even two holders of the same token retire independently. */
internal class WindowPolicyCoordinator(private val window: PolicyWindow) {
    enum class Token { ChatStreaming, BriefingPlaying, Recording, RestSession }
    private val leases = linkedSetOf<Lease>()
    private var originalAwake = false
    private var originalBrightness = -1f

    inner class Lease(val token: Token, awake: Boolean, brightness: Float?) : AutoCloseable {
        var awake = awake
            set(value) { field = value; if (this in leases) applyPolicy() }
        var brightness = brightness
            set(value) { field = value; if (this in leases) applyPolicy() }
        override fun close() { if (leases.remove(this)) applyPolicy() }
    }

    fun acquire(token: Token, awake: Boolean = true, brightness: Float? = null): Lease {
        if (leases.isEmpty()) {
            originalAwake = window.keepAwake
            originalBrightness = window.brightness
        }
        val lease = Lease(token, awake, brightness)
        leases.add(lease)
        try {
            applyPolicy()
            return lease
        } catch (error: Exception) {
            lease.close()
            throw error
        }
    }

    private fun applyPolicy() {
        val awake = originalAwake || leases.any { it.awake }
        val brightness = leases.lastOrNull { it.token == Token.RestSession }?.brightness
            ?: leases.lastOrNull { it.brightness != null }?.brightness ?: originalBrightness
        if (window.keepAwake != awake) window.keepAwake = awake
        if (window.brightness != brightness) window.brightness = brightness
    }
}
