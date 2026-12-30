package io.happyclaw.android

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun JituoUpdateHost(updates: JituoUpdates) {
    val context = LocalContext.current
    // Settings can pause the Activity before Compose sees AwaitingPermission.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, updates) {
        lifecycle.addObserver(updates)
        onDispose { lifecycle.removeObserver(updates) }
    }
    val state by updates.state.collectAsStateWithLifecycle()
    when (val value = state) {
        UpdateState.Idle -> Unit
        is UpdateState.Blocked -> {
            val later = { updates.postpone(value) }
            InsetDialog(later) {
                UpdateBlockedPrompt(
                    value.reason,
                    retry = { updates.retryPermission(value) },
                    browse = {
                        // SafeUriHandler consumes launch failures. Let the updater handle them here.
                        val failure = updates.downloadInBrowser(value) { url ->
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                            true
                        }
                        if (failure != null) Toast.makeText(context, failure.message, Toast.LENGTH_LONG).show()
                    },
                    later = later,
                )
            }
        }
        is UpdateState.Checking -> if (value.manual) InsetDialog(updates::dismiss) {
            UpdateProgress(null, updates::dismiss)
        }
        is UpdateState.Notice -> LifecycleResumeEffect(value) {
            Toast.makeText(context, value.message, Toast.LENGTH_LONG).show()
            updates.dismiss()
            onPauseOrDispose {}
        }
        is UpdateState.Available -> InsetDialog(updates::dismiss) {
            UpdatePrompt(value.manifest, updates::startDownload, updates::dismiss)
        }
        is UpdateState.Downloading -> InsetDialog(updates::dismiss) {
            UpdateProgress(value, updates::dismiss)
        }
        is UpdateState.Ready, is UpdateState.AwaitingPermission -> {
            val ready = if (value is UpdateState.AwaitingPermission) value.ready else value as UpdateState.Ready
            // Keep the launcher registered while Settings is open, with a fresh key on retry.
            key(ready.file, ready.attempt) {
                val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                    updates.onPermissionResult(ready)
                }
                if (value is UpdateState.Ready) LifecycleResumeEffect(ready) {
                    updates.installWhenResumed(
                        ready,
                        canInstall = { context.packageManager.canRequestPackageInstalls() },
                        requestPermission = {
                            launcher.launch(Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.fromParts("package", context.packageName, null),
                            ))
                        },
                        install = { file ->
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                            context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, "application/vnd.android.package-archive")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            })
                        },
                    )
                    onPauseOrDispose {}
                }
            }
        }
    }
}

@Composable
internal fun UpdateBlockedPrompt(reason: InstallBlock, retry: () -> Unit, browse: () -> Unit, later: () -> Unit) {
    val message = when (reason) {
        InstallBlock.PermissionDenied -> R.string.car_update_permission_denied
        InstallBlock.SettingsUnavailable -> R.string.car_update_no_settings
        InstallBlock.InstallerUnavailable -> R.string.car_update_no_installer
        InstallBlock.CacheEvicted -> R.string.car_update_evicted
    }
    Surface(Modifier.widthIn(max = 560.dp), shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(message), modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.titleLarge)
            if (reason == InstallBlock.PermissionDenied || reason == InstallBlock.SettingsUnavailable) {
                Button(
                    onClick = retry,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag("jituo_update_retry_permission"),
                ) {
                    Text(stringResource(R.string.car_update_retry_permission), style = MaterialTheme.typography.titleLarge)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val button = Modifier.weight(1f).heightIn(min = 64.dp)
                val padding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                OutlinedButton(onClick = browse, modifier = button.testTag("jituo_update_browser"), contentPadding = padding) {
                    Text(stringResource(R.string.car_update_browser), style = MaterialTheme.typography.titleLarge)
                }
                OutlinedButton(onClick = later, modifier = button.testTag("jituo_update_postpone"), contentPadding = padding) {
                    Text(stringResource(R.string.car_update_postpone), style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}

@Composable
internal fun UpdatePrompt(manifest: JituoManifest, download: () -> Unit, dismiss: () -> Unit) {
    Surface(Modifier.widthIn(max = 560.dp), shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.car_update_available), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.car_update_version, manifest.versionName, manifest.versionCode),
                    style = MaterialTheme.typography.titleLarge)
                Text(manifest.notes, style = MaterialTheme.typography.bodyLarge)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val button = Modifier.weight(1f).heightIn(min = 64.dp)
                val padding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                OutlinedButton(onClick = dismiss, modifier = button.testTag("jituo_update_later"), contentPadding = padding) {
                    Text(stringResource(R.string.car_update_later), style = MaterialTheme.typography.titleLarge)
                }
                Button(onClick = download, modifier = button.testTag("jituo_update_download"), contentPadding = padding) {
                    Text(stringResource(R.string.car_update_now), style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}

@Composable
internal fun UpdateProgress(value: UpdateState.Downloading?, cancel: () -> Unit) {
    Surface(Modifier.widthIn(max = 560.dp), shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val title = if (value == null) R.string.car_update_checking else R.string.car_update_downloading
            Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
            if (value != null && value.total > 0) {
                val fraction = (value.bytes.toFloat() / value.total).coerceIn(0f, 1f)
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                Text(if (value.bytes == value.total) stringResource(R.string.car_update_verifying)
                    else stringResource(R.string.car_update_progress, (fraction * 100).toInt()))
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (value != null) Text(stringResource(R.string.car_update_bytes, value.bytes / 1024))
            }
            OutlinedButton(
                onClick = cancel,
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).testTag("jituo_update_cancel"),
            ) {
                Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleLarge)
            }
        }
    }
}
