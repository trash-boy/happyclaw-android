package io.happyclaw.android

import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo

/** The shell has already subtracted the IME from each pane's available height. */
internal fun useCompactIme(imeOpen: Boolean, compactHeight: Boolean, jituo: Boolean = BuildConfig.JITUO): Boolean =
    imeOpen && (jituo || compactHeight)

/** Respects Android's ANIMATOR_DURATION_SCALE == 0f (reduce motion). */
internal val LocalReduceMotion = staticCompositionLocalOf { false }

/**
 * Distinguishes physical/Bluetooth keyboard key events from soft IME key events (inspired by Alma).
 * Hardware Enter sends a message (Shift+Enter inserts newline), while soft-keyboard Enter keeps
 * inserting newlines.
 */
internal fun isHardwareKey(deviceId: Int, flags: Int, deviceIsVirtual: Boolean?): Boolean =
    deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD &&
        (flags and AndroidKeyEvent.FLAG_SOFT_KEYBOARD) == 0 &&
        deviceIsVirtual != true

internal val KeyEvent.isFromHardwareKeyboard: Boolean
    get() = isHardwareKey(
        nativeKeyEvent.deviceId,
        nativeKeyEvent.flags,
        nativeKeyEvent.device?.isVirtual,
    )

internal enum class HardwareReturnAction { Ignore, ApplyCompletion, Send }

/**
 * Mirrors Apple's HCComposerReturnPolicy for hardware keyboards:
 * - Yield while an IME has active composing text (e.g., Chinese Pinyin candidates).
 * - Shift+Enter and Alt+Enter insert newlines.
 * - Apply active slash/file autocomplete before submitting.
 */
internal fun resolveHardwareReturnAction(
    isHardwareKeyboard: Boolean,
    isShiftPressed: Boolean,
    isAltPressed: Boolean,
    isComposing: Boolean,
    hasCompletion: Boolean,
): HardwareReturnAction = when {
    !isHardwareKeyboard || isComposing || isShiftPressed || isAltPressed -> HardwareReturnAction.Ignore
    hasCompletion -> HardwareReturnAction.ApplyCompletion
    else -> HardwareReturnAction.Send
}

/**
 * Tracks whether the user manually dismissed the soft keyboard before leaving the window.
 * Without this, Compose keeps focus on the text field and re-pops the huge on-screen keyboard
 * every time the user switches back from car navigation or music into Jituo.
 */
internal class KeyboardPutAway {
    private var up = false
    private var shutAt: Long? = null

    fun step(imeUp: Boolean, windowFocused: Boolean, nowMs: Long): Boolean {
        if (imeUp) shutAt = null
        else if (up && windowFocused) shutAt = nowMs
        up = imeUp
        if (windowFocused) return false
        val at = shutAt ?: return false
        shutAt = null
        return nowMs - at >= SYSTEM_MS
    }

    companion object {
        const val SYSTEM_MS = 400L
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KeyboardAsLeft() {
    val focus = LocalFocusManager.current
    val window = LocalWindowInfo.current
    val imeUp by rememberUpdatedState(WindowInsets.isImeVisible)
    LaunchedEffect(window, focus) {
        val state = KeyboardPutAway()
        snapshotFlow { imeUp to window.isWindowFocused }.collect { (ime, focused) ->
            if (state.step(ime, focused, SystemClock.uptimeMillis())) focus.clearFocus()
        }
    }
}
