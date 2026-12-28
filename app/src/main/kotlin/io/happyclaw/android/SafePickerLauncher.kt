package io.happyclaw.android

import android.content.ActivityNotFoundException
import androidx.compose.runtime.MutableState

/** Keep the first tap's destination until Android delivers a result or the launch fails. */
internal fun <T : Any> MutableState<T?>.launchPickerSafely(
    target: T,
    onUnavailable: () -> Unit,
    launch: () -> Unit,
) {
    if (value != null) return
    value = target
    try {
        launch()
    } catch (e: RuntimeException) {
        value = null
        when (e) {
            is ActivityNotFoundException, is SecurityException -> onUnavailable()
            else -> throw e
        }
    }
}

/** Consume on cancellation too, before any asynchronous reads or subsequent launches. */
internal fun <T : Any> MutableState<T?>.consumePickerTarget(): T? = value.also { value = null }
