package io.happyclaw.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.domain.AppearancePreferences

@Composable
internal fun AppMessage.text(): String = if (detail == null) stringResource(resource) else stringResource(resource, detail)

@Composable
internal fun ServerLoginScreen(model: AppViewModel, state: AppState, appearance: AppearancePreferences, scan: () -> Unit, openAppearance: () -> Unit, canScanQr: Boolean = true) {
    LoginContent(state, scan, openAppearance, model::signIn, model::verify, model::cancelTwoFactor, model::enterDemo, canScanQr, model::incomingURL)
}

internal fun useCarTwoColumnLogin(jituo: Boolean, widthDp: Float, heightDp: Float): Boolean =
    jituo && widthDp >= 720f && widthDp > heightDp

internal data class CarLoginLayoutSpec(
    val twoColumn: Boolean,
    val compactHeight: Boolean,
    val outerStartPaddingDp: Int,
    val outerEndPaddingDp: Int,
    val outerVerticalPaddingDp: Int,
    val cardHorizontalPaddingDp: Int,
    val cardVerticalPaddingDp: Int,
    val columnSpacingDp: Int,
    val itemSpacingDp: Int,
    val logoSizeDp: Int,
    val primaryButtonHeightDp: Int,
    val secondaryButtonMinHeightDp: Int,
    val horizontalBrandHeader: Boolean,
    val sideBySidePairing: Boolean,
    val sideBySideCredentials: Boolean,
    val appearanceButtonPaddingDp: Int,
)

internal fun carLoginLayoutSpec(jituo: Boolean, widthDp: Float, heightDp: Float): CarLoginLayoutSpec {
    val twoColumn = useCarTwoColumnLogin(jituo, widthDp, heightDp)
    val compactHeight = twoColumn && heightDp < 440f
    return if (compactHeight) {
        CarLoginLayoutSpec(
            twoColumn = true,
            compactHeight = true,
            outerStartPaddingDp = 16,
            outerEndPaddingDp = 56,
            outerVerticalPaddingDp = 6,
            cardHorizontalPaddingDp = 14,
            cardVerticalPaddingDp = 8,
            columnSpacingDp = 16,
            itemSpacingDp = 6,
            logoSizeDp = 36,
            primaryButtonHeightDp = 48,
            secondaryButtonMinHeightDp = 48,
            horizontalBrandHeader = true,
            sideBySidePairing = true,
            sideBySideCredentials = true,
            appearanceButtonPaddingDp = 4,
        )
    } else {
        CarLoginLayoutSpec(
            twoColumn = twoColumn,
            compactHeight = false,
            outerStartPaddingDp = 64,
            outerEndPaddingDp = 64,
            outerVerticalPaddingDp = 16,
            cardHorizontalPaddingDp = 20,
            cardVerticalPaddingDp = 20,
            columnSpacingDp = 24,
            itemSpacingDp = 10,
            logoSizeDp = 56,
            primaryButtonHeightDp = 52,
            secondaryButtonMinHeightDp = 48,
            horizontalBrandHeader = false,
            sideBySidePairing = false,
            sideBySideCredentials = false,
            appearanceButtonPaddingDp = 12,
        )
    }
}

@Composable
internal fun LoginContent(state: AppState, scan: () -> Unit, openAppearance: () -> Unit,
    signIn: (String, String, String) -> Unit, verify: (String) -> Unit, cancelTwoFactor: () -> Unit, enterDemo: () -> Unit,
    canScanQr: Boolean = true, pastePairing: (String) -> Unit = {}, jituo: Boolean = BuildConfig.JITUO) {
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
    val pairingAvailable = io.happyclaw.kit.ServerCapability.pairing !in state.workflow.unsupported ||
        runCatching { io.happyclaw.kit.ServerUrl.normalize(server) }.getOrNull() != state.serverURL
    val showPasteFallback = !canScanQr || jituo || state.banner?.resource == R.string.scanner_failed
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val layout = carLoginLayoutSpec(jituo, maxWidth.value, maxHeight.value)
        if (layout.twoColumn) {
            Box(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = layout.outerStartPaddingDp.dp,
                        end = layout.outerEndPaddingDp.dp,
                        top = layout.outerVerticalPaddingDp.dp,
                        bottom = layout.outerVerticalPaddingDp.dp,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    modifier = Modifier.widthIn(max = 920.dp).fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = LocalHappyClawTokens.current.elevated,
                    border = BorderStroke(1.dp, LocalHappyClawTokens.current.border.copy(alpha = .6f)),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(
                            horizontal = layout.cardHorizontalPaddingDp.dp,
                            vertical = layout.cardVerticalPaddingDp.dp,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(layout.columnSpacingDp.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            Modifier.weight(0.9f),
                            horizontalAlignment = if (layout.horizontalBrandHeader) Alignment.Start else Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                        ) {
                            if (layout.horizontalBrandHeader) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    BrandMark(Modifier.size(layout.logoSizeDp.dp))
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            stringResource(R.string.car_app_name),
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            stringResource(R.string.tagline),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            } else {
                                BrandMark(Modifier.size(layout.logoSizeDp.dp))
                                Text(
                                    stringResource(R.string.car_app_name),
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    stringResource(R.string.tagline),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (busy) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(
                                    stringResource(R.string.connecting),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            state.authError?.let {
                                Text(
                                    it.text(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = if (layout.compactHeight) 2 else Int.MAX_VALUE,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (state.mfaChallenge == null) {
                                val showScan = pairingAvailable && canScanQr
                                val showPaste = pairingAvailable && showPasteFallback
                                if (layout.sideBySidePairing && showScan && showPaste) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        OutlinedButton(
                                            onClick = scan,
                                            Modifier.weight(1.15f).heightIn(min = layout.secondaryButtonMinHeightDp.dp),
                                            enabled = !busy,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        ) {
                                            Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.scan_pair), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        OutlinedButton(
                                            onClick = { pairLinkDraft = ""; showPastePair = true },
                                            Modifier.weight(0.85f).heightIn(min = layout.secondaryButtonMinHeightDp.dp),
                                            enabled = !busy,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        ) {
                                            Icon(Icons.Rounded.ContentPaste, null, Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.paste_pair_link), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                } else {
                                    if (showScan) {
                                        OutlinedButton(
                                            onClick = scan,
                                            Modifier.fillMaxWidth().heightIn(min = layout.secondaryButtonMinHeightDp.dp),
                                            enabled = !busy,
                                        ) {
                                            Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(18.dp))
                                            Spacer(Modifier.width(8.dp))
                                            Text(stringResource(R.string.scan_pair), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    if (showPaste) {
                                        OutlinedButton(
                                            onClick = { pairLinkDraft = ""; showPastePair = true },
                                            Modifier.fillMaxWidth().heightIn(min = layout.secondaryButtonMinHeightDp.dp),
                                            enabled = !busy,
                                        ) {
                                            Icon(Icons.Rounded.ContentPaste, null, Modifier.size(18.dp))
                                            Spacer(Modifier.width(8.dp))
                                            Text(stringResource(R.string.paste_pair_link), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                            TextButton(
                                onClick = enterDemo,
                                Modifier.fillMaxWidth().heightIn(min = layout.secondaryButtonMinHeightDp.dp),
                                contentPadding = if (layout.compactHeight) PaddingValues(horizontal = 8.dp, vertical = 4.dp) else ButtonDefaults.TextButtonContentPadding,
                            ) {
                                Text(stringResource(R.string.demo), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Column(
                            Modifier.weight(1.1f),
                            verticalArrangement = Arrangement.spacedBy(layout.itemSpacingDp.dp),
                        ) {
                            if (state.mfaChallenge == null) {
                                OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), enabled = !busy,
                                    label = { Text(stringResource(R.string.server_url), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    leadingIcon = { Icon(Icons.Rounded.Link, null) }, shape = RoundedCornerShape(12.dp), singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
                                    keyboardActions = KeyboardActions(onNext = { usernameFocus.requestFocus() }))
                                if (layout.sideBySideCredentials) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        OutlinedTextField(username, { username = it }, Modifier.weight(1f).focusRequester(usernameFocus), enabled = !busy,
                                            label = { Text(stringResource(R.string.username), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                            leadingIcon = { Icon(Icons.Rounded.PersonOutline, null) }, shape = RoundedCornerShape(12.dp), singleLine = true,
                                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                                            keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }))
                                        OutlinedTextField(password, { password = it }, Modifier.weight(1f).focusRequester(passwordFocus), enabled = !busy,
                                            label = { Text(stringResource(R.string.password), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                            leadingIcon = { Icon(Icons.Rounded.Lock, null) }, shape = RoundedCornerShape(12.dp), singleLine = true,
                                            trailingIcon = { ActionIcon(if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, stringResource(if (passwordVisible) R.string.hide_password else R.string.show_password)) { passwordVisible = !passwordVisible } },
                                            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                                            keyboardActions = KeyboardActions(onDone = { submit() }))
                                    }
                                } else {
                                    OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth().focusRequester(usernameFocus), enabled = !busy,
                                        label = { Text(stringResource(R.string.username)) }, leadingIcon = { Icon(Icons.Rounded.PersonOutline, null) }, shape = RoundedCornerShape(12.dp), singleLine = true,
                                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                                        keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }))
                                    OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth().focusRequester(passwordFocus), enabled = !busy,
                                        label = { Text(stringResource(R.string.password)) }, leadingIcon = { Icon(Icons.Rounded.Lock, null) }, shape = RoundedCornerShape(12.dp), singleLine = true,
                                        trailingIcon = { ActionIcon(if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, stringResource(if (passwordVisible) R.string.hide_password else R.string.show_password)) { passwordVisible = !passwordVisible } },
                                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                                        keyboardActions = KeyboardActions(onDone = { submit() }))
                                }
                                Button(onClick = submit, Modifier.fillMaxWidth().height(layout.primaryButtonHeightDp.dp), enabled = canSignIn) {
                                    Text(stringResource(R.string.login))
                                }
                            } else {
                                Text(
                                    stringResource(R.string.two_factor),
                                    style = if (layout.compactHeight) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                                )
                                Text(
                                    stringResource(R.string.two_factor_hint),
                                    style = if (layout.compactHeight) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                                )
                                OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), enabled = !busy,
                                    label = { Text(stringResource(R.string.two_factor_code)) }, singleLine = true,
                                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), visualTransformation = PasswordVisualTransformation())
                                if (layout.compactHeight) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = { verify(code); code = "" },
                                            Modifier.weight(1f).height(layout.primaryButtonHeightDp.dp),
                                            enabled = !busy && code.isNotBlank(),
                                        ) {
                                            Text(stringResource(R.string.verify), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        TextButton(
                                            onClick = cancelTwoFactor,
                                            Modifier.weight(1f).heightIn(min = layout.secondaryButtonMinHeightDp.dp),
                                            enabled = !busy,
                                        ) {
                                            Text(stringResource(R.string.back_to_login), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                } else {
                                    Button(onClick = { verify(code); code = "" }, Modifier.fillMaxWidth().height(layout.primaryButtonHeightDp.dp), enabled = !busy && code.isNotBlank()) {
                                        Text(stringResource(R.string.verify))
                                    }
                                    TextButton(onClick = cancelTwoFactor, Modifier.fillMaxWidth().heightIn(min = layout.secondaryButtonMinHeightDp.dp), enabled = !busy) {
                                        Text(stringResource(R.string.back_to_login))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Box(Modifier.align(Alignment.TopEnd).padding(layout.appearanceButtonPaddingDp.dp)) {
                ActionIcon(Icons.Rounded.Palette, stringResource(R.string.appearance), onClick = openAppearance)
            }
        } else {
            Box(Modifier.align(Alignment.TopEnd).padding(12.dp)) {
                ActionIcon(Icons.Rounded.Palette, stringResource(R.string.appearance), onClick = openAppearance)
            }
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = if (jituo) 32.dp else 64.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            PaperCard(Modifier.widthIn(max = 440.dp).fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    BrandMark(Modifier.size(64.dp))
                    Text(stringResource(if (jituo) R.string.car_app_name else R.string.app_name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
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
                    Button(onClick = submit, Modifier.fillMaxWidth().height(if (jituo) 54.dp else 48.dp), enabled = canSignIn) { Text(stringResource(R.string.login)) }
                    if (pairingAvailable && canScanQr) {
                        OutlinedButton(onClick = scan, Modifier.fillMaxWidth(), enabled = !busy) { Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.scan_pair)) }
                    }
                    if (pairingAvailable && showPasteFallback) {
                        OutlinedButton(onClick = { pairLinkDraft = ""; showPastePair = true }, Modifier.fillMaxWidth().height(if (jituo) 52.dp else 44.dp), enabled = !busy) {
                            Icon(Icons.Rounded.ContentPaste, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.paste_pair_link))
                        }
                    }
                } else {
                    Text(stringResource(R.string.two_factor), style = MaterialTheme.typography.titleLarge)
                    Text(stringResource(R.string.two_factor_hint))
                    OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), enabled = !busy,
                        label = { Text(stringResource(R.string.two_factor_code)) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), visualTransformation = PasswordVisualTransformation())
                    Button(onClick = { verify(code); code = "" }, Modifier.fillMaxWidth().height(if (jituo) 54.dp else 48.dp), enabled = !busy && code.isNotBlank()) { Text(stringResource(R.string.verify)) }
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
