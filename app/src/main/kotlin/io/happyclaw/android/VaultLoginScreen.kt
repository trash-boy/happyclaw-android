package io.happyclaw.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.autofill.AutofillNode
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalAutofill
import androidx.compose.ui.platform.LocalAutofillTree
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.kit.*

@Composable
internal fun VaultExpiry(expired: Boolean, soon: Boolean, date: String?) {
    if (!expired && !soon) {
        date?.let { Text(stringResource(R.string.vault_expiry_date, absoluteTime(it)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        return
    }
    val tokens = LocalHappyClawTokens.current
    Surface(
        color = if (expired) MaterialTheme.colorScheme.errorContainer else tokens.warning.copy(alpha = tokens.accentSoft.alpha),
        contentColor = if (expired) MaterialTheme.colorScheme.onErrorContainer else tokens.textPrimary,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(stringResource(if (expired) R.string.vault_expired else R.string.vault_expiring, date?.let { absoluteTime(it) }.orEmpty()), Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun VaultSources(sources: List<CredentialSource>, busy: Boolean, sync: (CredentialSource) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.vault_sources), style = MaterialTheme.typography.titleMedium)
        sources.forEach { source ->
            PaperCard(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    // Keep both the root and filename visible even on narrow screens.
                    val limit = (maxWidth.value / 8).toInt().coerceAtLeast(16)
                    val path = if (source.path.length > limit) source.path.take(limit / 2) + "…" + source.path.takeLast(limit / 2) else source.path
                    Text(path, maxLines = 1, style = MaterialTheme.typography.bodyMedium)
                }
                Text(source.format, style = MaterialTheme.typography.labelMedium)
                Text(source.last_synced_at?.let { stringResource(R.string.vault_source_synced, relativeTime(it)) } ?: stringResource(R.string.vault_source_never), style = MaterialTheme.typography.bodySmall)
                source.last_error?.let { Text(stringResource(R.string.vault_source_error, it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                TextButton(onClick = { sync(source) }, enabled = !busy) { Text(stringResource(R.string.vault_source_sync)) }
            }
        }
    }
}

/** Full screen content inherits the secure window. Inputs use ephemeral Compose state only. */
@Composable
internal fun VaultLoginContent(state: VaultState, answer: (String, String) -> Unit = { _, _ -> }, cancel: () -> Unit = {}, retry: () -> Unit = {}, demoSms: (() -> Unit)? = null,
    selectMethod: (String) -> Unit = {}, start: () -> Unit = {}, windowFocused: Boolean = LocalWindowInfo.current.isWindowFocused) {
    val login = state.login ?: return
    val uriHandler = LocalUriHandler.current
    Column(Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.weight(1f).widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.vault_login_again), style = MaterialTheme.typography.titleLarge)
            state.selected?.name?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            if (login.choosingMethod) {
                LoginMethodPicker(login.methods, login.selectedMethod, !state.loginWorking, selectMethod)
                Button(onClick = start, enabled = !state.loginWorking && login.methods.any { it.id == login.selectedMethod }) { Text(stringResource(R.string.vault_login_start)) }
            } else if (login.sessionId == null && !state.loginNetworkError && !state.loginUnsupported) Text(stringResource(R.string.vault_login_wait))
            login.statuses.forEach { Text(it, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyMedium) }
            if (login.prompts.isEmpty()) login.qr?.let { qr ->
                LoginImage(qr.image, qr.data, stringResource(R.string.vault_login_qr_hint))
                Text(stringResource(R.string.vault_login_qr_hint), style = MaterialTheme.typography.titleMedium)
                qr.data?.takeIf(::isWebLoginUrl)?.let { url ->
                    TextButton(onClick = { runCatching { uriHandler.openUri(url) } }) { Text(stringResource(R.string.vault_login_open)) }
                }
                demoSms?.let { TextButton(onClick = it) { Text(stringResource(R.string.vault_login_demo_sms)) } }
            }
            login.prompts.firstOrNull()?.let { prompt ->
                key(login.appId, login.sessionId) {
                    LoginPrompt(prompt, state.loginWorking, windowFocused) { value -> prompt.id?.let { answer(it, value) } }
                }
            }
            login.result?.let { keys ->
                Text(stringResource(R.string.vault_login_success), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.vault_login_keys, keys.joinToString("、")))
                login.expiresAt?.let { Text(stringResource(R.string.vault_login_expiry, absoluteTime(it))) }
            }
            login.error?.let { Text(stringResource(R.string.vault_login_error, it), color = MaterialTheme.colorScheme.error) }
            login.errorCode?.let { Text(stringResource(R.string.vault_login_error_code, it), color = MaterialTheme.colorScheme.error) }
            login.errorHint?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (state.loginUnsupported) Text(stringResource(R.string.server_unsupported))
            if (state.loginNetworkError) Text(stringResource(R.string.vault_login_reconnect), color = MaterialTheme.colorScheme.error)
            state.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            if (login.submitted) Text(stringResource(R.string.vault_login_submitted), style = MaterialTheme.typography.bodyMedium)
            if (state.loginWorking || login.submitted || (login.sessionId == null && !login.choosingMethod && !state.loginNetworkError && !state.loginUnsupported)) LinearProgressIndicator(Modifier.fillMaxWidth())
            if ((login.error != null || state.loginNetworkError) && !state.loginUnsupported) Button(onClick = retry, enabled = !state.loginWorking) { Text(stringResource(R.string.vault_login_retry)) }
        }
        TextButton(onClick = cancel, enabled = !state.loginWorking) { Text(stringResource(if (login.choosingMethod) R.string.cancel else if (login.done || state.loginUnsupported || login.sessionId == null) R.string.vault_login_done else R.string.cancel)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LoginMethodPicker(methods: List<CredentialLoginMethod>, selected: String?, enabled: Boolean, select: (String) -> Unit) {
    Text(stringResource(R.string.vault_login_method), style = MaterialTheme.typography.titleMedium)
    // Wrap up to eight server methods into readable segments on narrow phones.
    methods.chunked(2).forEach { row ->
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            row.forEachIndexed { index, method ->
                SegmentedButton(selected = selected == method.id, onClick = { select(method.id) }, enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(index, row.size)) { Text(method.label) }
            }
        }
    }
}

internal enum class LoginInput { Phone, Code, Cookie, Password, Text }
internal fun loginInput(prompt: CredentialLoginEvent): LoginInput = when {
    prompt.kind == "password" && prompt.id == "cookie" -> LoginInput.Cookie
    prompt.kind == "password" -> LoginInput.Password
    prompt.kind == "code" -> LoginInput.Code
    prompt.kind == "text" && prompt.id == "phone" -> LoginInput.Phone
    else -> LoginInput.Text
}
internal fun offersSmsAutofill(prompt: CredentialLoginEvent): Boolean = prompt.kind == "code" && prompt.id in setOf("sms_code", "verify_code")

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun LoginPrompt(prompt: CredentialLoginEvent, working: Boolean, windowFocused: Boolean, submit: (String) -> Unit) {
    val inputKind = loginInput(prompt)
    val clipboard = LocalClipboardManager.current
    var input by remember(prompt.seq) { mutableStateOf("") }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, prompt.seq) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event -> if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) input = "" }
        lifecycle.addObserver(observer)
        onDispose { input = ""; lifecycle.removeObserver(observer) }
    }
    Text(prompt.label.orEmpty(), style = MaterialTheme.typography.titleMedium)
    prompt.image?.let { LoginImage(it, null, prompt.label.orEmpty()) }
    if (prompt.kind == "choice") {
        prompt.options.forEach { option ->
            OutlinedButton(onClick = { submit(option) }, enabled = !working, modifier = Modifier.fillMaxWidth()) { Text(option) }
        }
    } else {
        val autofill = LocalAutofill.current
        val autofillTree = LocalAutofillTree.current
        val fillEnabled = rememberUpdatedState(!working)
        val node = remember(prompt.seq) { AutofillNode(autofillTypes = listOf(AutofillType.SmsOtpCode), onFill = { if (fillEnabled.value && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) input = it.take(32768) }) }
        val otp = offersSmsAutofill(prompt)
        DisposableEffect(node, otp) {
            if (otp) autofillTree += node
            onDispose { if (otp) { autofill?.cancelAutofillForNode(node); autofillTree.children.remove(node.id) } }
        }
        val fieldModifier = if (!otp) Modifier else Modifier.onGloballyPositioned { node.boundingBox = it.boundsInWindow() }
            .onFocusChanged { if (it.isFocused && !working) autofill?.requestAutofillForNode(node) else autofill?.cancelAutofillForNode(node) }
        OutlinedTextField(input, { input = it.take(32768) }, label = { Text(prompt.label.orEmpty()) }, enabled = !working,
            singleLine = inputKind != LoginInput.Cookie, minLines = if (inputKind == LoginInput.Cookie) 4 else 1,
            maxLines = if (inputKind == LoginInput.Cookie) 8 else 1, modifier = Modifier.testTag("vault_login_input").fillMaxWidth().then(fieldModifier),
            visualTransformation = sensitiveTransformation(windowFocused, inputKind != LoginInput.Password && inputKind != LoginInput.Cookie),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = when (inputKind) {
                LoginInput.Password, LoginInput.Cookie -> KeyboardType.Password
                LoginInput.Code -> KeyboardType.NumberPassword
                LoginInput.Phone -> KeyboardType.Phone
                LoginInput.Text -> KeyboardType.Text
            }))
        if (inputKind == LoginInput.Cookie) TextButton(onClick = { input = clipboard.getText()?.text.orEmpty().take(32768) },
            modifier = Modifier.testTag("vault_login_paste_cookie"), enabled = !working) { Text(stringResource(R.string.vault_login_paste_cookie)) }
        Button(onClick = { val value = input; input = ""; submit(value) }, modifier = Modifier.testTag("vault_login_submit"),
            enabled = input.isNotEmpty() && !working) { Text(stringResource(R.string.vault_login_submit)) }
    }
}

internal fun isWebLoginUrl(data: String): Boolean = runCatching {
    java.net.URI(data).let { it.scheme?.lowercase() in listOf("http", "https") && !it.host.isNullOrEmpty() && it.rawUserInfo == null }
}.getOrDefault(false)

@Composable
private fun LoginImage(image: String?, data: String?, description: String) {
    val bitmap = remember(image, data) { loginBitmap(image, data) }
    if (bitmap == null) Text(stringResource(R.string.vault_login_image_error), color = MaterialTheme.colorScheme.error)
    else Image(bitmap, description, Modifier.widthIn(max = 320.dp).fillMaxWidth().aspectRatio(1f).background(Color.White).padding(8.dp), filterQuality = androidx.compose.ui.graphics.FilterQuality.None)
}

internal fun loginBitmap(image: String?, data: String?): ImageBitmap? = runCatching {
    if (image != null) {
        require(image.startsWith("data:image/") && image.length <= 700_000)
        val bytes = Base64.decode(image.substringAfter(";base64,"), Base64.DEFAULT)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        require(options.outWidth in 1..4096 && options.outHeight in 1..4096)
        checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)).asImageBitmap()
    } else {
        val matrix = QRCodeWriter().encode(checkNotNull(data), BarcodeFormat.QR_CODE, 768, 768,
            mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 4))
        val pixels = IntArray(matrix.width * matrix.height) { index -> if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
        Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
}.getOrNull()
