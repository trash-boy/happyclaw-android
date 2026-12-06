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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import io.happyclaw.domain.AppearancePreferences

@Composable
internal fun AppMessage.text(): String = if (detail == null) stringResource(resource) else stringResource(resource, detail)

@Composable
internal fun ServerLoginScreen(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit, openAppearance: () -> Unit) {
    LoginContent(state, scan, openAppearance, model::signIn, model::verify, model::cancelTwoFactor, model::enterDemo)
}

@Composable
internal fun LoginContent(state: AppState, scan: () -> Unit, openAppearance: () -> Unit,
    signIn: (String, String, String) -> Unit, verify: (String) -> Unit, cancelTwoFactor: () -> Unit, enterDemo: () -> Unit) {
    var server by rememberSaveable { mutableStateOf(state.serverURL) }
    var username by rememberSaveable { mutableStateOf("") }
    // Secrets intentionally stay out of saved instance state and disk snapshots.
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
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
    Box(Modifier.fillMaxSize().imePadding()) {
        Box(Modifier.align(Alignment.TopEnd).padding(12.dp)) {
            ActionIcon(Icons.Rounded.Palette, stringResource(R.string.appearance), onClick = openAppearance)
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 64.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        PaperCard(Modifier.widthIn(max = 440.dp).fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                BrandMark(Modifier.size(64.dp))
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(stringResource(R.string.tagline), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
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
                Button(onClick = submit, Modifier.fillMaxWidth().height(48.dp), enabled = canSignIn) { Text(stringResource(R.string.login)) }
                if (io.happyclaw.kit.ServerCapability.pairing !in state.workflow.unsupported ||
                    runCatching { io.happyclaw.kit.ServerUrl.normalize(server) }.getOrNull() != state.serverURL) {
                    OutlinedButton(onClick = scan, Modifier.fillMaxWidth(), enabled = !busy) { Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.scan_pair)) }
                }
            } else {
                Text(stringResource(R.string.two_factor), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.two_factor_hint))
                OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text(stringResource(R.string.two_factor_code)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), visualTransformation = PasswordVisualTransformation())
                Button(onClick = { verify(code); code = "" }, Modifier.fillMaxWidth(), enabled = !busy && code.isNotBlank()) { Text(stringResource(R.string.verify)) }
                TextButton(onClick = cancelTwoFactor, enabled = !busy) { Text(stringResource(R.string.back_to_login)) }
            }
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.connecting))
            }
            state.authError?.let { Text(it.text(), color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = enterDemo, Modifier.fillMaxWidth()) { Text(stringResource(R.string.demo)) }
        }
        }
    }
}
