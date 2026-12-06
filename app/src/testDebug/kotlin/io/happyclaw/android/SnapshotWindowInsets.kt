package io.happyclaw.android

import android.graphics.Rect
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.DisplayCutoutCompat

/** Dispatch through Android's inset listener, rather than replacing production Compose APIs. */
@Composable
internal fun SnapshotWindowInsets(
    imeBottom: Int = 0,
    dismissIme: Boolean = false,
    landscape: Boolean = false,
    onInsets: (top: Int, ime: Int) -> Unit = { _, _ -> },
    onLayout: (SemanticsNode) -> Unit = {},
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val status = WindowInsets.statusBars.getTop(density)
    val ime = WindowInsets.ime.getBottom(density)
    var dismissed by remember { mutableStateOf(false) }
    val target = if (dismissed) 0 else imeBottom
    SideEffect { onInsets(status, ime) }
    LaunchedEffect(target) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 24, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 24))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, target))
            .setVisible(WindowInsetsCompat.Type.ime(), target > 0)
            .setDisplayCutout(DisplayCutoutCompat(
                if (landscape) Rect(32, 0, 0, 0) else Rect(0, 32, 0, 0),
                listOf(if (landscape) Rect(0, 380, 32, 420) else Rect(180, 0, 210, 32)),
            ))
            .build()
        view.dispatchApplyWindowInsets(requireNotNull(insets.toWindowInsets()))
    }
    // Wait until the shell has actually observed the open keyboard before sending its close event.
    LaunchedEffect(ime) { if (dismissIme && ime > 0) dismissed = true }
    Box(Modifier.fillMaxSize().onGloballyPositioned {
        onLayout((view as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }) {
        content()
        if (ime > 0) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(with(density) { ime.toDp() })
            .background(Color(0xFF555555)), contentAlignment = Alignment.Center) {
            Text("IME", color = Color.White)
        }
    }
}
