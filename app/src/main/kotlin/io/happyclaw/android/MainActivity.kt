package io.happyclaw.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.*
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import io.happyclaw.design.HappyClawTheme
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.domain.*

class AppViewModel(private val store: AppStore) : ViewModel() {
    fun vaultStore(scope: kotlinx.coroutines.CoroutineScope) = store.vaultStore(scope)
    val platforms = store.platforms
    val workflows = store.workflows
    val state = store.state
    val appearance = store.appearance
    fun signIn(server: String, username: String, password: String) { store.signIn(server, username, password) }
    fun verify(code: String) { store.submitTwoFactor(code) }
    fun cancelTwoFactor() = store.cancelTwoFactor()
    fun enterDemo() = store.enterDemoMode()
    fun signOut() { store.signOut() }
    fun selectTab(tab: AppTab) = store.selectTab(tab)
    fun selectSession(workspace: String, session: String) = store.selectSession(workspace, session)
    fun refresh() { store.refresh(userInitiated = true) }
    fun reconnect() { store.reconnect(); refresh() }
    fun updateAppearance(value: AppearancePreferences) = store.updateAppearance(value)
    fun incomingURL(raw: String) = store.handleIncomingURL(raw)
    fun confirmPairing() { store.confirmPairing() }
    fun dismissPairing() = store.dismissPairing()
    fun scannerFailed() = store.showScannerError()
    fun dismissBanner() = store.dismissBanner()
    // TODO: Implement Android Credential Manager passkeys through kit.PasskeyProvider.
}

class MainActivity : ComponentActivity() {
    private val store get() = (application as HappyClawApplication).container.appStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) intent.dataString?.let(store::handleIncomingURL)
        setContent {
            val model: AppViewModel = viewModel(factory = object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(AppViewModel::class.java))
                    @Suppress("UNCHECKED_CAST")
                    return AppViewModel(store) as T
                }
            })
            val state by model.state.collectAsStateWithLifecycle()
            val appearance by model.appearance.collectAsStateWithLifecycle()
            HappyClawTheme(appearance) {
                val dark = LocalHappyClawTokens.current.isDark
                SideEffect {
                    // Follow the selected app appearance, including changes made in Settings.
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                        navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                    )
                }
                val visualTime by produceState(System.currentTimeMillis()) {
                    while (true) { kotlinx.coroutines.delay(60_000); value = System.currentTimeMillis() }
                }
                CompositionLocalProvider(LocalChatAppearance provides appearance, LocalVisualTime provides visualTime) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        // Destinations own system/IME insets; do not consume IME at the app root.
                        Column(Modifier.fillMaxSize().then(if (state.banner != null)
                            Modifier.windowInsetsPadding(appSystemInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                            else Modifier)) {
                            state.banner?.let { message ->
                                Surface(Modifier.fillMaxWidth().padding(12.dp), shape = RoundedCornerShape(24.dp), tonalElevation = 3.dp, shadowElevation = 4.dp) {
                                    Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Rounded.Info, null, tint = MaterialTheme.colorScheme.primary)
                                        Text(message.text(), Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall)
                                        ActionIcon(Icons.Rounded.Close, androidx.compose.ui.res.stringResource(R.string.dismiss), onClick = model::dismissBanner)
                                    }
                                }
                            }
                            Box(Modifier.weight(1f)) {
                                val connected = state.connection == ConnectionState.connected
                                key(state.identity, connected) {
                                    if (connected) MainShell(model, state, appearance, ::scanPairing)
                                    else LoginNavigation(model, state, appearance, ::scanPairing)
                                }
                            }
                        }
                        state.pendingPairing?.let { link ->
                            AppAlertDialog(onDismissRequest = model::dismissPairing,
                                title = { Text(androidx.compose.ui.res.stringResource(R.string.pair_title)) },
                                text = { Text(androidx.compose.ui.res.stringResource(R.string.pair_message, link.serverURL)) },
                                confirmButton = { TextButton(onClick = model::confirmPairing) { Text(androidx.compose.ui.res.stringResource(R.string.pair_confirm)) } },
                                dismissButton = { TextButton(onClick = model::dismissPairing) { Text(androidx.compose.ui.res.stringResource(R.string.cancel)) } })
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.dataString?.let(store::handleIncomingURL)
    }

    private fun scanPairing() {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
        try {
            GmsBarcodeScanning.getClient(this, options).startScan()
                .addOnSuccessListener { barcode -> barcode.rawValue?.let(store::handleIncomingURL) ?: store.showScannerError() }
                .addOnFailureListener { store.showScannerError() }
            // Cancellation deliberately leaves the current login/session untouched.
        } catch (_: Exception) { store.showScannerError() }
    }
}

@Composable
private fun LoginNavigation(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit) {
    val nav = rememberNavController()
    NavHost(nav, startDestination = "login", modifier = Modifier.windowInsetsPadding(appSystemInsets).imePadding()) {
        composable("login") { ServerLoginScreen(model, state, appearance, scan, { nav.navigate("appearance") }) }
        composable("appearance") { AppearanceScreen(appearance, model::updateAppearance, { nav.popBackStack() }) }
    }
}
