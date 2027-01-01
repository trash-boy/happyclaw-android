package io.happyclaw.android

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.media.AudioManager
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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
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

class AppViewModel(private val store: AppStore) : ViewModel() {
    fun vaultStore() = store.vaultStore()
    val platforms = store.platforms
    val workflows = store.workflows
    val state = store.state
    val appearance = store.appearance
    internal val cloudSpeech = store.cloudSpeech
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
        val policy = WindowPolicyCoordinator(AndroidPolicyWindow(window))
        val audio = CarAudioCoordinator(policy) { session ->
            AndroidBriefingAudioFocus(getSystemService(AudioManager::class.java), session.gain)
        }
        lifecycle.addObserver(audio)
        if (savedInstanceState == null) intent.dataString?.let(store::handleIncomingURL)
        val reduceMotion = runCatching {
            Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
        val updates = if (BuildConfig.JITUO) (application as HappyClawApplication).container.updates else null
        setContent {
            // Clipboard access may return after the user has navigated away from the vault.
            VaultClipboardFocus()
            val model: AppViewModel = viewModel(factory = object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(AppViewModel::class.java))
                    @Suppress("UNCHECKED_CAST")
                    return AppViewModel(store) as T
                }
            })
            val state by model.state.collectAsStateWithLifecycle()
            val appearance by model.appearance.collectAsStateWithLifecycle()
            val safeUriHandler = remember {
                SafeUriHandler(this) { link ->
                    if (link.startsWith("happyclaw://pair", ignoreCase = true)) {
                        store.handleIncomingURL(link)
                        true
                    } else false
                }
            }
            val canScanQr = remember { canUseGmsBarcodeScanner() }
            // Refresh immediately on waking the head unit and at local minute boundaries.
            val visualTime by produceState(System.currentTimeMillis()) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        value = System.currentTimeMillis()
                        kotlinx.coroutines.delay(60_000L - value % 60_000L)
                    }
                }
            }
            val clock = Clock.fixed(Instant.ofEpochMilli(visualTime), ZoneId.systemDefault())
            HappyClawTheme(appearance, carMode = BuildConfig.JITUO, clock = clock) {
                val tokens = LocalHappyClawTokens.current
                val dark = tokens.isDark
                val connected = state.connection == ConnectionState.connected
                var resting by remember(state.identity, connected) { mutableStateOf(false) }
                val restOverlay = BuildConfig.JITUO && resting
                val darkBars = dark || restOverlay
                val backdropArgb = if (restOverlay) android.graphics.Color.BLACK else tokens.canvas.toArgb()
                DisposableEffect(darkBars, backdropArgb) {
                    // Follow the selected app appearance and paint decorView to prevent white flashes on dark/resize.
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { darkBars },
                        navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { darkBars },
                    )
                    window.decorView.setBackgroundColor(backdropArgb)
                    onDispose {}
                }
                val keepAwake = connected &&
                    state.selectedTab == AppTab.chat &&
                    (state.wsConnected || state.isDemo) &&
                    state.activeChat().streaming
                if (keepAwake) DisposableEffect(policy) {
                    val lease = policy.acquire(WindowPolicyCoordinator.Token.ChatStreaming)
                    onDispose { lease.close() }
                }
                CompositionLocalProvider(
                    LocalCarAudio provides audio,
                    LocalWindowPolicy provides policy,
                    LocalCloudSpeech provides model.cloudSpeech,
                    LocalChatAppearance provides appearance,
                    LocalVisualTime provides visualTime,
                    LocalSystemReduceMotion provides reduceMotion,
                    LocalUriHandler provides safeUriHandler,
                ) {
                    KeyboardAsLeft()
                    Surface(Modifier.exportTestTags().fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        // Destinations own system/IME insets; do not consume IME at the app root.
                        Column(Modifier.fillMaxSize().then(if (restOverlay) Modifier.clearAndSetSemantics {} else Modifier)
                            .then(if (state.banner != null)
                            Modifier.windowInsetsPadding(appSystemInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                            else Modifier)) {
                            state.banner?.let { message ->
                                val style = FloatingSurface.Banner.style(tokens, LocalCarLiteRender.current)
                                Surface(Modifier.fillMaxWidth().padding(12.dp), shape = RoundedCornerShape(24.dp),
                                    tonalElevation = 3.dp, shadowElevation = style.shadowElevation, border = style.border) {
                                    Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Rounded.Info, null, tint = MaterialTheme.colorScheme.primary)
                                        Text(message.text(), Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall)
                                        ActionIcon(Icons.Rounded.Close, androidx.compose.ui.res.stringResource(R.string.dismiss), onClick = model::dismissBanner)
                                    }
                                }
                            }
                            Box(Modifier.weight(1f)) {
                                key(state.identity, connected) {
                                    if (connected) MainShell(model, state, appearance, ::scanPairing, canScanQr, updates?.let { it::checkManually },
                                        openRest = { if (BuildConfig.JITUO) { audio.interrupt(); resting = true } })
                                    else LoginNavigation(model, state, appearance, ::scanPairing, canScanQr)
                                }
                            }
                        }
                        if (restOverlay) {
                            CarRestScreen(this@MainActivity, model.state, state.identity) { resting = false }
                        } else {
                            if (updates != null) JituoUpdateHost(updates)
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
