package io.happyclaw.android

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.happyclaw.design.HappyClawSwitch
import io.happyclaw.kit.*

private tailrec fun Context.activity(): Activity? = when (this) { is Activity -> this; is ContextWrapper -> baseContext.activity(); else -> null }

/** The activity and each secure dialog have separate windows but share the application clipboard. */
@Composable
internal fun VaultClipboardFocus(clipboard: VaultClipboard? = LocalContext.current.vaultClipboard) {
    if (clipboard == null) return
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(clipboard, view, lifecycle) {
        val stop = view.observeWindowFocus { focused -> if (focused) clipboard.checkExpired() }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && view.hasWindowFocus()) clipboard.checkExpired()
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState == Lifecycle.State.STARTED && view.hasWindowFocus()) clipboard.checkExpired()
        onDispose {
            lifecycle.removeObserver(observer)
            stop()
        }
    }
}

/** No plaintext goes through Compose saved state, AppState, or a persistence repository. */
@Composable
internal fun VaultScreen(model: AppViewModel, identity: Long, back: () -> Unit) {
    val store = remember(identity) { model.vaultStore() }
    val state by store.state.collectAsState()
    val appState by model.state.collectAsState()
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var audit by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<CredentialEntry?>(null) }
    var deleteApp by remember { mutableStateOf<CredentialApp?>(null) }
    var deleteEntry by remember { mutableStateOf<CredentialEntry?>(null) }
    DisposableEffect(store, lifecycle, view) {
        val window = context.activity()?.window
        val wasSecure = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_SECURE) == WindowManager.LayoutParams.FLAG_SECURE
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // Observe every transition synchronously, including a loss and regain in one frame.
        val stop = view.observeWindowFocus { focused ->
            store.onWindowFocusChanged(focused && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { store.pauseLogin(); editor = null; editing = null }
            if (event == Lifecycle.Event.ON_START) {
                store.resumeLogin()
                store.onWindowFocusChanged(view.hasWindowFocus())
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            stop()
            store.pauseLogin()
            if (!wasSecure) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    LaunchedEffect(store) { store.load() }
    val goBack = { store.hideAll(); editor = null; if (state.login != null) { if (state.login?.done == true || state.login?.sessionId == null) store.dismissLogin() else store.cancelLogin(); Unit } else if (audit) audit = false else if (state.selected != null) store.select(null) else back() }
    BackHandler(onBack = goBack)
    VaultContent(state, audit, back = goBack, refresh = { if (audit) store.audit() else if (state.selected != null) store.select(state.selected) else store.load() },
        select = { store.select(it) }, add = { editing = null; editor = if (state.selected == null) "app" else "entry" },
        bulk = { store.hideAll(); editor = "bulk" }, auditOpen = { store.hideAll(); audit = true; store.audit() }, more = { store.audit(true) },
        deleteApp = { deleteApp = it }, deleteEntry = { deleteEntry = it }, edit = { editing = it; store.hideAll(); editor = "entry" },
        reveal = { if (it.id in store.state.value.revealed) store.hide(it.id) else store.reveal(it.id) },
        copy = { store.state.value.revealed[it.id]?.let { value -> context.vaultClipboard?.copy(value) } },
        login = { store.startLogin() }, sync = { store.sync(it) }, answer = { id, value -> store.answerLogin(id, value) },
        cancelLogin = { if (state.login?.done == true || state.login?.sessionId == null) store.dismissLogin() else store.cancelLogin() }, retryLogin = { store.retryLogin() },
        selectLoginMethod = store::selectLoginMethod, confirmLoginMethod = { store.confirmLoginMethod() },
        demoSms = if (appState.isDemo) ({ store.demoSms() }) else null)
    when (editor) {
        "app" -> VaultAppEditor({ editor = null }) { name, slug, url, notes -> store.create(name, slug, url, notes); editor = null }
        "entry" -> VaultEntryEditor(editing, { editor = null; editing = null }) { key, value, expose, env, expiryAlert -> store.save(editing, key, value, expose, env, expiryAlert); editor = null; editing = null }
        "bulk" -> state.selected?.let { app ->
            key(store, app.id) {
                VaultBulkEditor(app, { editor = null }) { update, confirmed ->
                    if (editor == "bulk") {
                        editor = null
                        store.bulk(update, confirmed)
                    }
                }
            }
        }
    }
    if (deleteApp != null || deleteEntry != null) AppAlertDialog(secure = true, onDismissRequest = { deleteApp = null; deleteEntry = null },
        title = { VaultDialogTitle(R.string.vault_delete_title) }, text = { Text(stringResource(R.string.vault_delete_message, deleteApp?.name ?: deleteEntry?.key.orEmpty())) },
        confirmButton = { TextButton(onClick = { deleteApp?.let { store.delete(it) }; deleteEntry?.let { store.delete(it) }; deleteApp = null; deleteEntry = null }) { Text(stringResource(R.string.vault_delete)) } },
        dismissButton = { TextButton(onClick = { deleteApp = null; deleteEntry = null }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun VaultContent(state: VaultState, audit: Boolean = false, back: () -> Unit = {}, refresh: () -> Unit = {},
    select: (CredentialApp) -> Unit = {}, add: () -> Unit = {}, bulk: () -> Unit = {}, auditOpen: () -> Unit = {}, more: () -> Unit = {},
    deleteApp: (CredentialApp) -> Unit = {}, deleteEntry: (CredentialEntry) -> Unit = {}, edit: (CredentialEntry) -> Unit = {},
    reveal: (CredentialEntry) -> Unit = {}, copy: (CredentialEntry) -> Unit = {},
    login: () -> Unit = {}, sync: (CredentialSource) -> Unit = {}, answer: (String, String) -> Unit = { _, _ -> },
    cancelLogin: () -> Unit = {}, retryLogin: () -> Unit = {}, demoSms: (() -> Unit)? = null,
    selectLoginMethod: (String) -> Unit = {}, confirmLoginMethod: () -> Unit = {},
    windowFocused: Boolean = LocalWindowInfo.current.isWindowFocused,
) {
    if (state.login != null) {
        VaultLoginContent(state, answer, cancelLogin, retryLogin, demoSms, selectLoginMethod, confirmLoginMethod, windowFocused)
        return
    }
    var query by remember { mutableStateOf("") }
    val showingApps = !audit && state.selected == null
    Column(Modifier.fillMaxSize().padding(16.dp).centeredListWidth(showingApps), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ActionIcon(Icons.Rounded.ArrowBack, stringResource(R.string.back), onClick = back)
            Text(if (audit) stringResource(R.string.vault_audit) else state.selected?.name ?: stringResource(R.string.vault_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            ActionIcon(Icons.Rounded.Refresh, stringResource(R.string.platform_refresh), enabled = !state.busy, onClick = refresh)
        }
        if (state.unsupported) { Text(stringResource(R.string.server_unsupported)); return@Column }
        state.notice?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.primary) }
        state.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!audit) Row {
            TextButton(onClick = add, enabled = !state.busy) { Text(stringResource(if (state.selected == null) R.string.vault_create_app else R.string.vault_add_entry)) }
            if (state.selected != null) TextButton(onClick = bulk, enabled = !state.busy, modifier = Modifier.testTag("vault_bulk_open")) { Text(stringResource(R.string.vault_bulk)) }
            TextButton(onClick = auditOpen, enabled = !state.busy) { Text(stringResource(R.string.vault_audit)) }
        }
        if (showingApps) SearchField(query, { query = it }, stringResource(R.string.vault_search))
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (audit) {
                items(state.audit.items, key = { it.id }) { item ->
                    PaperCard(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) { Text(item.action, style = MaterialTheme.typography.titleMedium); Text(listOfNotNull(item.entry_key, item.actor, absoluteTime(item.created_at)).joinToString("\n")) }
                }
                if (state.audit.nextCursor != null) item { TextButton(onClick = more, enabled = !state.busy) { Text(stringResource(R.string.vault_more)) } }
            } else if (state.selected == null) {
                items(state.apps.expiryFirst().filter { it.name.contains(query, true) || it.slug.contains(query, true) }, key = { it.id }) { app ->
                    PaperCard(Modifier.fillMaxWidth(), onClick = { if (!state.busy) select(app) }) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Surface(shape = androidx.compose.foundation.shape.CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                                Text(app.icon?.takeIf { !it.contains("://") }?.take(4) ?: app.name.take(1), Modifier.padding(14.dp))
                            }
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(app.name, style = MaterialTheme.typography.titleMedium); Text(app.slug)
                                Text(stringResource(R.string.vault_entry_count, app.entries.size), style = MaterialTheme.typography.bodySmall)
                                VaultExpiry(app.expired, app.expiring_soon, app.expires_at)
                                Text(relativeTime(app.updated_at), style = MaterialTheme.typography.bodySmall)
                            }
                            ActionIcon(Icons.Rounded.DeleteOutline, stringResource(R.string.vault_delete), enabled = !state.busy) { deleteApp(app) }
                        }
                    }
                }
            } else {
                if (state.selected.login_helper != null && !state.loginUnsupported) item {
                    Button(onClick = login, enabled = !state.busy && !state.loginWorking) { Text(stringResource(R.string.vault_login_again)) }
                }
                if (!state.sourcesUnsupported && state.selected.sources.isNotEmpty()) item {
                    VaultSources(state.selected.sources, state.busy, sync)
                }
                state.selected.url?.let { url -> item { Text(url, style = MaterialTheme.typography.bodySmall) } }
                if (state.selected.notes.isNotEmpty()) item { Text(state.selected.notes) }
                items(state.selected.entries, key = { it.id }) { entry ->
                    PaperCard(Modifier.fillMaxWidth()) {
                        Text(entry.key, style = MaterialTheme.typography.titleMedium)
                        VaultExpiry(entry.expired, entry.expiring_soon, entry.expires_at)
                        if (entry.automaticallyRenews) Text(stringResource(R.string.vault_expiry_auto_renew), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        if (entry.source_id != null) Text(stringResource(R.string.vault_from_file), style = MaterialTheme.typography.labelMedium)
                        entry.source_key?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (entry.source_missing) Text(stringResource(R.string.vault_source_missing), color = MaterialTheme.colorScheme.error)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // The last collected state can lag the view's focus callback.
                            val value = if (windowFocused) state.revealed[entry.id] else null
                            Text(value ?: "••••", Modifier.weight(1f))
                            ActionIcon(if (value != null) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, stringResource(R.string.vault_reveal), enabled = !state.busy) { reveal(entry) }
                            ActionIcon(Icons.Rounded.ContentCopy, stringResource(R.string.vault_copy), enabled = value != null && !state.busy) { copy(entry) }
                        }
                        Text(stringResource(if (entry.expose_to_agents) R.string.vault_exposed else R.string.vault_private), style = MaterialTheme.typography.bodySmall)
                        entry.env_var_name?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Row {
                            TextButton(onClick = { edit(entry) }, enabled = !state.busy) { Text(stringResource(R.string.vault_edit)) }
                            TextButton(onClick = { deleteEntry(entry) }, enabled = !state.busy) { Text(stringResource(R.string.vault_delete)) }
                        }
                    }
                }
            }
        }
    }
}

/** A secure dialog may be the first window to regain clipboard access. */
@Composable
private fun VaultDialogTitle(title: Int) {
    VaultClipboardFocus()
    Text(stringResource(title))
}

@Composable
private fun VaultAppEditor(dismiss: () -> Unit, save: (String, String, String?, String) -> Unit) {
    var name by remember { mutableStateOf("") }; var slug by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }; var notes by remember { mutableStateOf("") }
    val valid = name.isNotBlank() && name.length <= 128 && Regex("[a-z0-9][a-z0-9_-]{0,63}").matches(slug) && (url.isBlank() || runCatching { java.net.URI(url).let { it.scheme in listOf("https", "http") && it.host != null } }.getOrDefault(false))
    VaultDialog(R.string.vault_create_app, dismiss, valid, { save(name.trim(), slug, url.takeIf { it.isNotBlank() }, notes) }) {
        VaultField(name, { name = it; slug = CredentialInput.slug(it) }, R.string.vault_name)
        VaultField(slug, { slug = it }, R.string.vault_slug)
        VaultField(url, { url = it }, R.string.vault_url)
        VaultField(notes, { notes = it }, R.string.vault_notes)
    }
}
@Composable
internal fun VaultEntryEditor(entry: CredentialEntry?, dismiss: () -> Unit, save: (String, String?, Boolean, String?, String?) -> Unit) {
    var key by remember { mutableStateOf(entry?.key.orEmpty()) }; var value by remember { mutableStateOf("") }
    var changeValue by remember { mutableStateOf(entry == null) }
    var expose by remember { mutableStateOf(entry?.expose_to_agents ?: false) }; var env by remember { mutableStateOf(entry?.env_var_name.orEmpty()) }
    // Null means untouched: sending "auto" would override the server's implicit pairing.
    var expiryAlert by remember { mutableStateOf<String?>(null) }
    val valid = key.isNotBlank() && key.length <= 128 && key.none { it.code < 32 || it.code == 127 } && value.length <= 32768 && CredentialInput.validEnvName(env)
    VaultDialog(if (entry == null) R.string.vault_add_entry else R.string.vault_edit, dismiss, valid, { save(key.trim(), if (changeValue) value else null, expose, env.takeIf { it.isNotEmpty() }, expiryAlert) }) {
        OutlinedTextField(key, { key = it }, label = { Text(stringResource(R.string.vault_key)) }, enabled = entry == null, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (entry != null) Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(changeValue, { changeValue = it }); Text(stringResource(R.string.vault_change_value)) }
        if (changeValue) OutlinedTextField(value, { value = it }, label = { Text(stringResource(R.string.vault_value)) }, visualTransformation = PasswordVisualTransformation(), keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password, autoCorrectEnabled = false), modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.vault_exposed), Modifier.weight(1f)); HappyClawSwitch(expose, { expose = it }) }
        if (entry?.supportsExpiryAlert == true) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.vault_expiry_alert), Modifier.weight(1f))
                HappyClawSwitch((expiryAlert ?: entry.expiry_alert_effective) != "off", { expiryAlert = if (it) "auto" else "off" })
            }
            if (expiryAlert == null && entry.automaticallyRenews) Text(stringResource(R.string.vault_expiry_auto_renew), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        VaultField(env, { env = it }, R.string.vault_env)
        if (!CredentialInput.validEnvName(env)) Text(stringResource(R.string.vault_env_invalid), color = MaterialTheme.colorScheme.error)
    }
}
/** Invalidate a rendered Save or Confirm action as soon as the draft changes. */
internal class VaultBulkDraft(private val app: CredentialApp) {
    var text by mutableStateOf("")
        private set
    var update by mutableStateOf<VaultBulkUpdate?>(null)
        private set
    var confirming by mutableStateOf(false)
        private set

    fun edit(value: String) {
        confirming = false
        text = value
        update = VaultBulkUpdate.parse(app, value)
    }

    fun cancelDeletion() {
        // Give the unchanged text a fresh review identity so a queued Confirm from
        // the dismissed dialog cannot authorize a later Save of the same draft.
        if (confirming) edit(text)
    }

    fun submit(reviewed: VaultBulkUpdate?, confirmed: Boolean, save: (VaultBulkUpdate, Boolean) -> Unit) {
        // An IME edit or a second tap can arrive before the next composition.
        if (reviewed == null || reviewed !== update || confirmed != confirming) return
        if (reviewed.requiresConfirmation && !confirmed) {
            confirming = true
            return
        }
        update = null
        confirming = false
        text = ""
        save(reviewed, confirmed)
    }
}

@Composable
private fun VaultBulkEditor(app: CredentialApp, dismiss: () -> Unit, save: (VaultBulkUpdate, Boolean) -> Unit) {
    val draft = remember(app) { VaultBulkDraft(app) }
    val update = draft.update
    val summary = update?.let { stringResource(R.string.vault_bulk_summary, it.added, it.modified, it.deleted) }
    if (draft.confirming && update != null) {
        AppAlertDialog(secure = true, onDismissRequest = draft::cancelDeletion,
            title = { VaultDialogTitle(R.string.vault_bulk_confirm_title) },
            text = {
                Text(stringResource(R.string.vault_bulk_confirm_message, app.name, summary.orEmpty(), update.deleted),
                    Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                TextButton(onClick = { draft.submit(update, confirmed = true, save = save) }, modifier = Modifier.testTag("vault_bulk_confirm")) {
                    Text(stringResource(R.string.vault_bulk_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = draft::cancelDeletion, modifier = Modifier.testTag("vault_bulk_cancel_deletion")) {
                    Text(stringResource(R.string.cancel))
                }
            })
        return
    }
    VaultDialog(R.string.vault_bulk, dismiss, update != null, {
        draft.submit(update, confirmed = false, save = save)
    }) {
        Text(stringResource(R.string.vault_bulk_warning), color = MaterialTheme.colorScheme.error)
        if (summary != null) Text(summary, style = MaterialTheme.typography.titleMedium)
        val invalid = draft.text.isNotBlank() && update == null
        VaultBulkField(draft.text, invalid, draft::edit)
        if (invalid) Text(stringResource(R.string.vault_bulk_invalid), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
internal fun VaultBulkField(text: String, invalid: Boolean, change: (String) -> Unit) {
    OutlinedTextField(text, change, label = { Text(stringResource(R.string.vault_bulk_format)) },
        visualTransformation = sensitiveTransformation(rememberSensitiveWindowFocus().value),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(autoCorrectEnabled = false),
        modifier = Modifier.testTag("vault_bulk_input").fillMaxWidth().heightIn(min = 180.dp), isError = invalid)
}
@Composable
private fun VaultField(value: String, change: (String) -> Unit, label: Int) {
    OutlinedTextField(value, change, label = { Text(stringResource(label)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
}
@Composable
private fun VaultDialog(title: Int, dismiss: () -> Unit, valid: Boolean, save: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    AppAlertDialog(secure = true, onDismissRequest = dismiss, title = { VaultDialogTitle(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp), content = content) },
        confirmButton = { TextButton(onClick = save, enabled = valid, modifier = Modifier.testTag("vault_editor_save")) { Text(stringResource(R.string.vault_save)) } },
        dismissButton = { TextButton(onClick = dismiss, modifier = Modifier.testTag("vault_editor_cancel")) { Text(stringResource(R.string.cancel)) } })
}
