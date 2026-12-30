package io.happyclaw.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import io.happyclaw.design.LocalCarMode
import io.happyclaw.domain.AppearancePreferences
import io.happyclaw.kit.ServerCapability
import io.happyclaw.kit.ServerUrl

@Composable
internal fun AppMessage.text(): String = if (detail == null) stringResource(resource) else stringResource(resource, detail)

@Composable
internal fun ServerLoginScreen(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit, openAppearance: () -> Unit, canScanQr: Boolean = true) {
    LoginContent(state, scan, openAppearance, model::signIn, model::verify, model::cancelTwoFactor, model::enterDemo, canScanQr, model::incomingURL, model::retrySessionClear)
}

@Composable
internal fun LoginContent(state: AppState, scan: () -> Unit, openAppearance: () -> Unit,
    signIn: (String, String, String) -> Unit, verify: (String) -> Unit, cancelTwoFactor: () -> Unit, enterDemo: () -> Unit,
    canScanQr: Boolean = true, pastePairing: (String) -> Unit = {}, retrySessionClear: () -> Unit = {}) {
    if (state.clearingSession) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally) {
            LinearProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.clearing_session))
        }
        return
    }
    if (state.sessionClearBlocked) {
        val carMode = LocalCarMode.current
        Box(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            PaperCard(Modifier.widthIn(max = 440.dp).fillMaxWidth()) {
                Icon(
                    Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    modifier = Modifier.size(36.dp),
                    tint = MaterialTheme.colorScheme.error,
                )
                Text(
                    stringResource(R.string.credential_clear_blocked_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.credential_clear_blocked_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Button(
                    onClick = retrySessionClear,
                    modifier = Modifier.fillMaxWidth().height(if (carMode) 54.dp else 48.dp).testTag("retry_clear_session"),
                ) {
                    Text(stringResource(R.string.retry_clear_session))
                }
            }
        }
        return
    }
    var server by rememberSaveable { mutableStateOf(state.serverURL) }
    var username by rememberSaveable { mutableStateOf("") }
    // Secrets intentionally stay out of saved instance state and disk snapshots.
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var showPastePair by remember { mutableStateOf(false) }
    var pairLinkDraft by remember { mutableStateOf("") }
    LaunchedEffect(state.connection) { if (state.connection == ConnectionState.connected) password = "" }
    val busy = state.restoring || state.connection == ConnectionState.authenticating
    val usernameFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val canSignIn = !busy && server.isNotBlank() && username.isNotBlank() && password.isNotEmpty()
    val submit = {
        if (canSignIn) { keyboard?.hide(); signIn(server, username, password) }
    }
    LaunchedEffect(state.serverURL) { if (server.isBlank()) server = state.serverURL }
    var passwordVisible by remember { mutableStateOf(false) }
    val carMode = LocalCarMode.current
    val pairingAvailable = state.mfaChallenge == null && (ServerCapability.pairing !in state.workflow.unsupported ||
        runCatching { ServerUrl.normalize(server) }.getOrNull() != state.serverURL)
    LoginLayout(
        openAppearance = openAppearance,
        enterDemo = enterDemo,
        pairing = { split ->
            if (pairingAvailable && canScanQr) {
                OutlinedButton(onClick = scan, Modifier.fillMaxWidth(), enabled = !busy) {
                    Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.scan_pair))
                }
            }
            if (pairingAvailable && (!canScanQr || carMode || state.banner?.resource == R.string.scanner_failed)) {
                val showPairTitle = split && !canScanQr
                val height = if (carMode) 52.dp else 44.dp
                OutlinedButton(
                    onClick = { pairLinkDraft = ""; showPastePair = true },
                    modifier = Modifier.fillMaxWidth().then(if (showPairTitle) Modifier.heightIn(min = height) else Modifier.height(height)),
                    enabled = !busy,
                ) {
                    Icon(Icons.Rounded.ContentPaste, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    // Head units without Google Play services pair through the link dialog only.
                    if (showPairTitle) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(stringResource(R.string.scan_pair))
                            Text(stringResource(R.string.pair_by_link_only), style = MaterialTheme.typography.bodySmall)
                        }
                    } else {
                        Text(stringResource(R.string.paste_pair_link))
                    }
                }
            }
        },
        feedback = {
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.connecting))
            }
            state.authError?.let { Text(it.text(), color = MaterialTheme.colorScheme.error) }
        },
        form = {
            if (state.mfaChallenge == null) {
                OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text(stringResource(R.string.server_url)) }, leadingIcon = { Icon(Icons.Rounded.Link, null) }, shape = RoundedCornerShape(12.dp), singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { usernameFocus.requestFocus() }))
                OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth().focusRequester(usernameFocus), enabled = !busy,
                    label = { Text(stringResource(R.string.username)) }, leadingIcon = { Icon(Icons.Rounded.PersonOutline, null) }, shape = RoundedCornerShape(12.dp), singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }))
                OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth().focusRequester(passwordFocus), enabled = !busy,
                    label = { Text(stringResource(R.string.password)) }, leadingIcon = { Icon(Icons.Rounded.Lock, null) }, shape = RoundedCornerShape(12.dp), singleLine = true,
                    trailingIcon = { ActionIcon(if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, stringResource(if (passwordVisible) R.string.hide_password else R.string.show_password)) { passwordVisible = !passwordVisible } },
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }))
                Button(onClick = submit, Modifier.fillMaxWidth().height(if (carMode) 54.dp else 48.dp), enabled = canSignIn) { Text(stringResource(R.string.login)) }
            } else {
                Text(stringResource(R.string.two_factor), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.two_factor_hint))
                OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text(stringResource(R.string.two_factor_code)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), visualTransformation = PasswordVisualTransformation())
                Button(onClick = { verify(code); code = "" }, Modifier.fillMaxWidth().height(if (carMode) 54.dp else 48.dp), enabled = !busy && code.isNotBlank()) { Text(stringResource(R.string.verify)) }
                TextButton(onClick = cancelTwoFactor, enabled = !busy) { Text(stringResource(R.string.back_to_login)) }
            }
        },
    )
    if (showPastePair) {
        AppAlertDialog(
            onDismissRequest = { showPastePair = false },
            title = { Text(stringResource(R.string.paste_pair_link)) },
            text = {
                OutlinedTextField(
                    value = pairLinkDraft,
                    onValueChange = { pairLinkDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.paste_pair_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { showPastePair = false; pastePairing(pairLinkDraft.trim()) },
                    enabled = pairLinkDraft.isNotBlank(),
                ) { Text(stringResource(R.string.paste_pair_confirm)) }
            },
            dismissButton = { TextButton(onClick = { showPastePair = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun LoginLayout(
    openAppearance: () -> Unit,
    enterDemo: () -> Unit,
    pairing: @Composable (split: Boolean) -> Unit,
    feedback: @Composable () -> Unit,
    form: @Composable () -> Unit,
) {
    val carMode = LocalCarMode.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Measure the usable viewport before verticalScroll gives its content unbounded height.
        val split = maxWidth >= 840.dp && maxHeight <= 720.dp
        val verticalPadding = when {
            split -> 16.dp
            carMode -> 32.dp
            else -> 64.dp
        }
        Box(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = if (split) 64.dp else 24.dp, vertical = verticalPadding),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier.widthIn(max = if (split) 880.dp else 440.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (split) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LoginBrand()
                        pairing(true)
                        DemoButton(enterDemo)
                    }
                }
                // Keep the same form in composition when the keyboard changes the available height.
                PaperCard(Modifier.weight(1f)) {
                    if (!split) LoginBrand()
                    form()
                    if (!split) pairing(false)
                    feedback()
                    if (!split) DemoButton(enterDemo)
                }
            }
        }
        Box(Modifier.align(Alignment.TopEnd).padding(12.dp)) {
            ActionIcon(Icons.Rounded.Palette, stringResource(R.string.appearance), onClick = openAppearance)
        }
    }
}

@Composable
private fun LoginBrand() {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BrandMark(Modifier.size(64.dp))
        Text(stringResource(if (LocalCarMode.current) R.string.car_app_name else R.string.app_name),
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(stringResource(R.string.tagline), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DemoButton(enterDemo: () -> Unit) {
    TextButton(onClick = enterDemo, Modifier.fillMaxWidth()) { Text(stringResource(R.string.demo)) }
}
