package io.happyclaw.android

import androidx.compose.foundation.layout.*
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
import io.happyclaw.design.LocalHappyClawBrandAccent
import io.happyclaw.domain.AppearancePreferences

@Composable
internal fun AppMessage.text(): String = if (detail == null) stringResource(resource) else stringResource(resource, detail)

@Composable
internal fun ServerLoginScreen(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit, openAppearance: () -> Unit) {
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
        if (canSignIn) { keyboard?.hide(); model.signIn(server, username, password) }
    }
    LaunchedEffect(state.serverURL) { if (server.isBlank()) server = state.serverURL }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLarge, color = LocalHappyClawBrandAccent.current)
        Text(stringResource(R.string.tagline), style = MaterialTheme.typography.bodyMedium)
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (state.mfaChallenge == null) {
                OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text(stringResource(R.string.server_url)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { usernameFocus.requestFocus() }))
                OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth().focusRequester(usernameFocus), enabled = !busy,
                    label = { Text(stringResource(R.string.username)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }))
                OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth().focusRequester(passwordFocus), enabled = !busy,
                    label = { Text(stringResource(R.string.password)) }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }))
                Button(onClick = submit, Modifier.fillMaxWidth(), enabled = canSignIn) { Text(stringResource(R.string.login)) }
                OutlinedButton(onClick = scan, Modifier.fillMaxWidth(), enabled = !busy) { Text(stringResource(R.string.scan_pair)) }
            } else {
                Text(stringResource(R.string.two_factor), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.two_factor_hint))
                OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text(stringResource(R.string.two_factor_code)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), visualTransformation = PasswordVisualTransformation())
                Button(onClick = { model.verify(code); code = "" }, Modifier.fillMaxWidth(), enabled = !busy && code.isNotBlank()) { Text(stringResource(R.string.verify)) }
                TextButton(onClick = model::cancelTwoFactor, enabled = !busy) { Text(stringResource(R.string.back_to_login)) }
            }
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.connecting))
            }
            state.authError?.let { Text(it.text(), color = MaterialTheme.colorScheme.error) }
            ChoicePicker(stringResource(R.string.theme), appearance.colorScheme, io.happyclaw.domain.HappyClawColorScheme.entries,
                { stringResource(it.label()) }) { chosen -> model.updateAppearance(appearance.copy(colorScheme = chosen, lightColorScheme = chosen, darkColorScheme = chosen)) }
            TextButton(onClick = openAppearance) { Text(stringResource(R.string.appearance)) }
            Button(onClick = model::enterDemo, Modifier.fillMaxWidth()) { Text(stringResource(R.string.demo)) }
        }
    }
}
