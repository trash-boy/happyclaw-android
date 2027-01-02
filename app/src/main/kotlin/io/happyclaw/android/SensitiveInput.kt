package io.happyclaw.android

import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation

internal fun View.observeWindowFocus(onFocus: (Boolean) -> Unit): () -> Unit {
    val listener = ViewTreeObserver.OnWindowFocusChangeListener { onFocus(it) }
    val tree = viewTreeObserver
    tree.addOnWindowFocusChangeListener(listener)
    return {
        // A view attached after registration transfers listeners to the window tree.
        val current = if (tree.isAlive) tree else viewTreeObserver
        current.removeOnWindowFocusChangeListener(listener)
    }
}

/** Call inside the field's window, including inside a dialog's content slot. */
@Composable
internal fun rememberSensitiveWindowFocus(onLoss: () -> Unit = {}): State<Boolean> {
    val view = LocalView.current
    val reset by rememberUpdatedState(onLoss)
    val focused = remember(view) { mutableStateOf(view.hasWindowFocus()) }
    DisposableEffect(view) {
        fun update(active: Boolean) {
            // Click handlers must see a loss immediately, before Compose redraws.
            focused.value = active
            // Reset toggles even when focus returns before the next composition.
            if (!active) reset()
        }
        val stop = view.observeWindowFocus(::update)
        update(view.hasWindowFocus())
        onDispose { stop() }
    }
    return focused
}

internal fun sensitiveTransformation(focused: Boolean, visible: Boolean = true): VisualTransformation =
    if (focused && visible) VisualTransformation.None else PasswordVisualTransformation()
