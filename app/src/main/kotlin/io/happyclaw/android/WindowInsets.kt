package io.happyclaw.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import io.happyclaw.design.LocalHappyClawTokens

/** Keep IME separate: it changes the viewport, but must not reserve space in the rail/bottom bar. */
internal val appSystemInsets: WindowInsets
    @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout)

/** Custom dialogs have their own window and do not inherit the shell's inset protection. */
@Composable
internal fun InsetDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onDismissRequest, properties = DialogProperties(decorFitsSystemWindows = false)) {
        DialogSystemBars()
        Box(Modifier.windowInsetsPadding(appSystemInsets).imePadding()) { content() }
    }
}

// Constrain tall sheets from outside. Material applies content insets above the drag handle too.
@Composable
internal fun Modifier.sheetTopPadding(): Modifier = windowInsetsPadding(appSystemInsets.only(WindowInsetsSides.Top))

internal val sheetContentWindowInsets: WindowInsets
    @Composable get() = appSystemInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InsetBottomSheet(
    onDismissRequest: () -> Unit,
    skipPartiallyExpanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Material 3 handles IME on the whole sheet window.
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = Modifier.sheetTopPadding(),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = skipPartiallyExpanded),
        dragHandle = { SheetDragHandle() },
        contentWindowInsets = { sheetContentWindowInsets },
    ) {
        DialogSystemBars()
        content()
    }
}

// The handle owns the entire gap above the first row. Material supplies the sheet actions.
@Composable
internal fun SheetDragHandle() {
    val label = stringResource(R.string.sheet_drag_handle)
    Spacer(
        Modifier.padding(top = 8.dp, bottom = 4.dp)
            .size(width = 32.dp, height = 4.dp)
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f), CircleShape)
            .semantics { contentDescription = label },
    )
}

@Composable
internal fun AppAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    secure: Boolean = false,
) {
    // Small alerts retain the platform-fitted floating window: Android resizes it for the IME
    // and protects system bars/cutouts. Custom, scrollable editors use InsetDialog instead.
    AlertDialog(onDismissRequest = onDismissRequest, confirmButton = confirmButton,
        title = { DialogSystemBars(); title() }, text = text, dismissButton = dismissButton,
        properties = DialogProperties(securePolicy = if (secure) androidx.compose.ui.window.SecureFlagPolicy.SecureOn else androidx.compose.ui.window.SecureFlagPolicy.Inherit))
}

@Composable
private fun DialogSystemBars() {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window
    val dark = LocalHappyClawTokens.current.isDark
    SideEffect {
        window?.let {
            WindowCompat.getInsetsController(it, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }
}
