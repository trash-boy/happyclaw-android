package io.happyclaw.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import io.happyclaw.design.LocalHappyClawTokens

// Android accessibility traverses each Compose window independently.
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun Modifier.exportTestTags(): Modifier = semantics { testTagsAsResourceId = true }

/** Keep IME separate: it changes the viewport, but must not reserve space in the rail/bottom bar. */
internal val appSystemInsets: WindowInsets
    @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout)

/** Custom dialogs have their own window and do not inherit the shell's inset protection. */
@Composable
internal fun InsetDialog(onDismissRequest: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onDismissRequest, properties = DialogProperties(decorFitsSystemWindows = false)) {
        DialogSystemBars()
        Box(Modifier.exportTestTags().windowInsetsPadding(appSystemInsets).imePadding()) { content() }
    }
}

internal fun useWideSheetDialog(width: Dp, height: Dp): Boolean =
    width >= 760.dp && height > 0.dp && width > height

internal fun wideSheetWidth(available: Dp): Dp =
    (available * 0.7f).coerceIn(520.dp, 640.dp).coerceAtMost(available)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun rememberInsetBottomSheetState() = rememberModalBottomSheetState(skipPartiallyExpanded = true)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InsetBottomSheet(onDismissRequest: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    // The modal owns a window. Its caller can be in a narrow chat pane beside a navigation rail.
    val window = LocalConfiguration.current
    if (useWideSheetDialog(window.screenWidthDp.dp, window.screenHeightDp.dp)) {
        Dialog(
            onDismissRequest = onDismissRequest,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            DialogSystemBars()
            WideSheetDialogContent(onDismissRequest, content)
        }
    } else {
        // Material 3 applies IME padding to the whole sheet window.
        ModalBottomSheet(
            modifier = Modifier.exportTestTags(),
            onDismissRequest = onDismissRequest,
            sheetState = rememberInsetBottomSheetState(),
            contentWindowInsets = { appSystemInsets },
        ) {
            DialogSystemBars()
            content()
        }
    }
}

@Composable
internal fun WideSheetDialogContent(onDismissRequest: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(
        modifier = Modifier.exportTestTags().fillMaxSize().windowInsetsPadding(appSystemInsets).imePadding(),
        contentAlignment = Alignment.Center,
    ) {
        // The full-window dialog catches outside taps. Keep the dismiss target behind the surface.
        val dismissLabel = stringResource(R.string.dismiss)
        Spacer(Modifier.matchParentSize()
            .clickable(interactionSource = null, indication = null, onClick = onDismissRequest)
            .semantics { contentDescription = dismissLabel })
        val heightLimit = with(LocalDensity.current) { (constraints.maxHeight * 0.85f).toInt().toDp() }
        Surface(
            modifier = Modifier.width(wideSheetWidth(maxWidth)).heightIn(max = heightLimit),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(content = content)
        }
    }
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
    AlertDialog(onDismissRequest = onDismissRequest, modifier = Modifier.exportTestTags(), confirmButton = confirmButton,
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
