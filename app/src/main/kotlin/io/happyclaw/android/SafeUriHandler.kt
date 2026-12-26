package io.happyclaw.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.ui.platform.UriHandler

/**
 * Normalizes a tapped link, returning null for targets Android cannot safely open externally
 * (fragments, bare relative paths, `file://` URIs that throw FileUriExposedException on API 24+).
 */
internal object LinkTargets {
    private val scheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    fun target(uri: String): String? {
        val trimmed = uri.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return null
        if (trimmed.startsWith("www.", ignoreCase = true)) return "https://$trimmed"
        if (!scheme.containsMatchIn(trimmed)) return null
        if (trimmed.startsWith("file:", ignoreCase = true)) return null
        return trimmed
    }
}

/**
 * Safe drop-in [UriHandler] provided at the app root (inspired by Alma's SafeUriHandler).
 * Prevents crashes on car head-units / minimal Android VMs (e.g., Zeekr Jituo) where no browser,
 * dialer, or mail client is installed, or when an intent throws SecurityException / ActivityNotFoundException.
 */
internal class SafeUriHandler(
    private val context: Context,
    private val inApp: (String) -> Boolean = { false },
) : UriHandler {
    override fun openUri(uri: String) {
        val target = LinkTargets.target(uri) ?: return
        if (inApp(target)) return
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(target).normalizeScheme())
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(context, R.string.link_open_failed, Toast.LENGTH_SHORT).show()
        }
    }
}
