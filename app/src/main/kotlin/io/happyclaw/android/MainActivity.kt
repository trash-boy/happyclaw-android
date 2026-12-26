package io.happyclaw.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalUriHandler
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Google Code Scanner requires enabled GMS and a camera; domestic car head-units (e.g., Zeekr Jituo) lack GMS. */
internal fun Context.canUseGmsBarcodeScanner(): Boolean {
    if (BuildConfig.JITUO) return false
    if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)) return false
    return runCatching {
        @Suppress("DEPRECATION")
        val info = packageManager.getPackageInfo("com.google.android.gms", 0)
        info.applicationInfo?.enabled == true
    }.getOrDefault(false)
}

class AppViewModel internal constructor(
    private val store: AppStore,
    private val jituoUpdater: JituoUpdateStore?,
) : ViewModel() {
    constructor(store: AppStore) : this(store, null)

    fun vaultStore() = store.vaultStore()
    val platforms = store.platforms
    val workflows = store.workflows
    val state = store.state
    val appearance = store.appearance
    internal val jituoUpdate: StateFlow<JituoUpdateUiState> =
        jituoUpdater?.state ?: MutableStateFlow(JituoUpdateUiState())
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
    internal fun checkJituoUpdate() { jituoUpdater?.checkManually() }
    // TODO: Implement Android Credential Manager passkeys through kit.PasskeyProvider.
}

class MainActivity : ComponentActivity() {
    private val container get() = (application as HappyClawApplication).container
    private val store get() = container.appStore
    private val jituoUpdater get() = container.jituoUpdater

    override fun onStart() {
        super.onStart()
        store.onForeground()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) store.onBackground()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) intent.dataString?.let(store::handleIncomingURL)
        jituoUpdater.checkOnStartup()
        val reduceMotion = runCatching {
            Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
        setContent {
            val model: AppViewModel = viewModel(factory = object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(AppViewModel::class.java))
                    @Suppress("UNCHECKED_CAST")
                    return AppViewModel(store, jituoUpdater) as T
                }
            })
            val state by model.state.collectAsStateWithLifecycle()
            val appearance by model.appearance.collectAsStateWithLifecycle()
            val jituoUpdateState by model.jituoUpdate.collectAsStateWithLifecycle()
            val safeUriHandler = remember {
                SafeUriHandler(this) { link ->
                    if (link.startsWith("happyclaw://pair", ignoreCase = true)) {
                        store.handleIncomingURL(link)
                        true
                    } else false
                }
            }
            val canScanQr = remember { canUseGmsBarcodeScanner() }
            HappyClawTheme(appearance) {
                val tokens = LocalHappyClawTokens.current
                val dark = tokens.isDark
                DisposableEffect(dark, tokens.canvas) {
                    // Follow the selected app appearance and paint decorView to prevent white flashes on dark/resize.
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                        navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                    )
                    window.decorView.setBackgroundColor(tokens.canvas.toArgb())
                    onDispose {}
                }
                // Keep screen awake only while a visible chat conversation is actively streaming on a live link.
                val keepAwake = state.connection == ConnectionState.connected &&
                    state.selectedTab == AppTab.chat &&
                    (state.wsConnected || state.isDemo) &&
                    state.activeChat().streaming
                DisposableEffect(keepAwake) {
                    if (keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                }
                val visualTime by produceState(System.currentTimeMillis()) {
                    while (true) { kotlinx.coroutines.delay(60_000); value = System.currentTimeMillis() }
                }
                CompositionLocalProvider(
                    LocalChatAppearance provides appearance,
                    LocalVisualTime provides visualTime,
                    LocalReduceMotion provides reduceMotion,
                    LocalUriHandler provides safeUriHandler,
                ) {
                    KeyboardAsLeft()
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
                                    if (connected) MainShell(model, state, appearance, ::scanPairing, canScanQr)
                                    else LoginNavigation(model, state, appearance, ::scanPairing, canScanQr)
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
                        if (jituoUpdateState.enabled) {
                            val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
                            DisposableEffect(lifecycleOwner) {
                                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                                    when (event) {
                                        androidx.lifecycle.Lifecycle.Event.ON_RESUME -> jituoUpdater.setForegroundActive(true)
                                        androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> jituoUpdater.setForegroundActive(false)
                                        else -> Unit
                                    }
                                }
                                jituoUpdater.setForegroundActive(
                                    lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED),
                                )
                                lifecycleOwner.lifecycle.addObserver(observer)
                                onDispose {
                                    lifecycleOwner.lifecycle.removeObserver(observer)
                                    jituoUpdater.setForegroundActive(false)
                                }
                            }
                            val installPermissionLauncher = rememberLauncherForActivityResult(
                                ActivityResultContracts.StartActivityForResult(),
                            ) {
                                val granted = runCatching { packageManager.canRequestPackageInstalls() }.getOrDefault(false)
                                jituoUpdater.onInstallPermissionResult(granted)
                            }
                            val awaiting = jituoUpdateState.phase as? JituoUpdatePhase.AwaitingInstallPermission
                            var lastHandledPermissionRequest by remember { mutableLongStateOf(0L) }
                            LaunchedEffect(awaiting?.requestId) {
                                if (awaiting != null && awaiting.requestId != lastHandledPermissionRequest) {
                                    lastHandledPermissionRequest = awaiting.requestId
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:$packageName"),
                                    )
                                    try {
                                        installPermissionLauncher.launch(intent)
                                    } catch (_: Throwable) {
                                        jituoUpdater.onInstallPermissionResult(false)
                                    }
                                }
                            }
                            JituoUpdateDialog(
                                phase = jituoUpdateState.phase,
                                onUpdate = { jituoUpdater.startUpdate() },
                                onCancelDownload = { jituoUpdater.cancelDownload() },
                                onRetryInstall = { jituoUpdater.retryInstall() },
                                onDismiss = { jituoUpdater.dismissDialog() },
                            )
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
private fun LoginNavigation(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit, canScanQr: Boolean = true) {
    val nav = rememberNavController()
    NavHost(nav, startDestination = "login", modifier = Modifier.windowInsetsPadding(appSystemInsets).imePadding()) {
        composable("login") { ServerLoginScreen(model, state, appearance, scan, { nav.navigate("appearance") }, canScanQr) }
        composable("appearance") { AppearanceScreen(appearance, model::updateAppearance, { nav.popBackStack() }) }
    }
}
