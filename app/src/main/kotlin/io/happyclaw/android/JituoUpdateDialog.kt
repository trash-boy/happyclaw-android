package io.happyclaw.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.happyclaw.design.LocalHappyClawTokens

@Composable
internal fun JituoUpdateSettingsSection(
    updateState: JituoUpdateUiState,
    onCheckUpdate: () -> Unit,
) {
    val busy = updateState.manualCheck is JituoManualCheckStatus.Checking ||
        updateState.phase is JituoUpdatePhase.Downloading ||
        updateState.phase is JituoUpdatePhase.Verifying

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = onCheckUpdate,
            enabled = !busy,
            modifier = Modifier.heightIn(min = 52.dp),
        ) {
            Text(
                stringResource(
                    if (updateState.manualCheck is JituoManualCheckStatus.Checking) {
                        R.string.jituo_update_checking
                    } else {
                        R.string.jituo_update_check
                    },
                ),
                style = MaterialTheme.typography.titleSmall,
            )
        }
        when (val status = updateState.manualCheck) {
            JituoManualCheckStatus.UpToDate -> {
                Text(
                    stringResource(R.string.jituo_update_latest),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is JituoManualCheckStatus.Failed -> {
                Text(
                    updateFailureText(status.kind, status.detail),
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalHappyClawTokens.current.danger,
                )
            }
            JituoManualCheckStatus.Idle,
            JituoManualCheckStatus.Checking -> Unit
        }
    }
}

@Composable
internal fun JituoUpdateDialog(
    phase: JituoUpdatePhase,
    onUpdate: () -> Unit,
    onCancelDownload: () -> Unit,
    onRetryInstall: () -> Unit,
    onDismiss: () -> Unit,
) {
    val manifest = when (phase) {
        JituoUpdatePhase.Hidden -> return
        is JituoUpdatePhase.Prompt -> phase.manifest
        is JituoUpdatePhase.Downloading -> phase.manifest
        is JituoUpdatePhase.Verifying -> phase.manifest
        is JituoUpdatePhase.ReadyToInstall -> phase.manifest
        is JituoUpdatePhase.AwaitingInstallPermission -> phase.manifest
        is JituoUpdatePhase.InstallerLaunched -> phase.manifest
        is JituoUpdatePhase.FallbackBrowserOpened -> phase.manifest
        is JituoUpdatePhase.Error -> phase.manifest
    }
    val transferActive = phase is JituoUpdatePhase.Downloading || phase is JituoUpdatePhase.Verifying

    Dialog(
        onDismissRequest = { if (!transferActive) onDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = !transferActive,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val compactHeight = maxHeight < 460.dp
            val outerPad = if (compactHeight) 12.dp else 24.dp
            val innerPad = if (compactHeight) 16.dp else 24.dp
            val spacing = if (compactHeight) 10.dp else 16.dp
            Surface(
                modifier = Modifier
                    .padding(outerPad)
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .heightIn(max = (maxHeight - outerPad * 2).coerceAtLeast(240.dp)),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
                shadowElevation = 8.dp,
            ) {
                Column(
                    modifier = Modifier.padding(innerPad),
                    verticalArrangement = Arrangement.spacedBy(spacing),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            Icons.Rounded.SystemUpdate,
                            contentDescription = null,
                            modifier = Modifier.size(if (compactHeight) 28.dp else 32.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                stringResource(R.string.jituo_update_title),
                                style = if (compactHeight) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                stringResource(R.string.jituo_update_version, manifest.versionName, manifest.versionCode),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }

                    Text(
                        stringResource(R.string.jituo_update_current_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    // Weight(1f, fill = false) keeps the scrollable notes bounded so car action buttons are never clipped.
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                        shape = RoundedCornerShape(16.dp),
                        color = LocalHappyClawTokens.current.elevated,
                    ) {
                        val notes = manifest.notes.ifBlank { stringResource(R.string.jituo_update_notes_default) }
                        Text(
                            notes,
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(if (compactHeight) 12.dp else 16.dp),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }

                when (phase) {
                    is JituoUpdatePhase.Prompt -> {
                        CarDialogButtonRow(
                            primaryLabel = stringResource(R.string.jituo_update_now),
                            onPrimary = onUpdate,
                            secondaryLabel = stringResource(R.string.jituo_update_later),
                            onSecondary = onDismiss,
                        )
                    }
                    is JituoUpdatePhase.Downloading -> {
                        val fraction = phase.progress.fraction
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                stringResource(R.string.jituo_update_downloading),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            if (fraction != null) {
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    modifier = Modifier.fillMaxWidth().height(8.dp),
                                )
                                Text(
                                    stringResource(
                                        R.string.jituo_update_progress_percent,
                                        (fraction * 100f).toInt().coerceIn(0, 100),
                                        formatUpdateByteSize(phase.progress.downloadedBytes),
                                        formatUpdateByteSize(phase.progress.totalBytes),
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(8.dp))
                                Text(
                                    stringResource(
                                        R.string.jituo_update_progress_bytes,
                                        formatUpdateByteSize(phase.progress.downloadedBytes),
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            OutlinedButton(
                                onClick = onCancelDownload,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                            ) {
                                Text(stringResource(R.string.jituo_update_cancel), style = MaterialTheme.typography.titleMedium)
                            }
                        }
                    }
                    is JituoUpdatePhase.Verifying -> {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                stringResource(R.string.jituo_update_verifying),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(8.dp))
                        }
                    }
                    is JituoUpdatePhase.ReadyToInstall -> {
                        CarDialogButtonRow(
                            primaryLabel = stringResource(R.string.jituo_update_install_again),
                            onPrimary = onRetryInstall,
                            secondaryLabel = stringResource(R.string.jituo_update_close),
                            onSecondary = onDismiss,
                        )
                    }
                    is JituoUpdatePhase.AwaitingInstallPermission -> {
                        Text(
                            stringResource(R.string.jituo_update_awaiting_permission),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    is JituoUpdatePhase.InstallerLaunched -> {
                        Text(
                            stringResource(R.string.jituo_update_installer_launched),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        CarDialogButtonRow(
                            primaryLabel = stringResource(R.string.jituo_update_install_again),
                            onPrimary = onRetryInstall,
                            secondaryLabel = stringResource(R.string.jituo_update_close),
                            onSecondary = onDismiss,
                        )
                    }
                    is JituoUpdatePhase.FallbackBrowserOpened -> {
                        Text(
                            stringResource(R.string.jituo_update_fallback_browser),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Button(
                            onClick = onDismiss,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                        ) {
                            Text(stringResource(R.string.jituo_update_close), style = MaterialTheme.typography.titleMedium)
                        }
                    }
                    is JituoUpdatePhase.Error -> {
                        Text(
                            updateFailureText(phase.kind, phase.detail),
                            style = MaterialTheme.typography.bodyLarge,
                            color = LocalHappyClawTokens.current.danger,
                        )
                        CarDialogButtonRow(
                            primaryLabel = stringResource(R.string.jituo_update_retry),
                            onPrimary = onUpdate,
                            secondaryLabel = stringResource(R.string.jituo_update_close),
                            onSecondary = onDismiss,
                        )
                    }
                    JituoUpdatePhase.Hidden -> Unit
                }
                }
            }
        }
    }
}

@Composable
private fun CarDialogButtonRow(
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String,
    onSecondary: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(
            onClick = onSecondary,
            modifier = Modifier.weight(1f).heightIn(min = 56.dp),
        ) {
            Text(secondaryLabel, style = MaterialTheme.typography.titleMedium)
        }
        Button(
            onClick = onPrimary,
            modifier = Modifier.weight(1f).heightIn(min = 56.dp),
        ) {
            Text(primaryLabel, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun updateFailureText(kind: UpdateFailureKind, detail: String?): String = when (kind) {
    UpdateFailureKind.InvalidManifestUrl -> stringResource(R.string.jituo_update_error_invalid_url)
    UpdateFailureKind.InvalidManifestPayload -> stringResource(R.string.jituo_update_error_manifest)
    UpdateFailureKind.NonHttpsApkUrl -> stringResource(R.string.jituo_update_error_apk_url)
    UpdateFailureKind.NetworkError -> stringResource(R.string.jituo_update_error_network)
    UpdateFailureKind.HttpError -> stringResource(R.string.jituo_update_error_http, detail.orEmpty())
    UpdateFailureKind.Sha256Mismatch -> stringResource(R.string.jituo_update_error_sha256)
    UpdateFailureKind.InstallFailed -> stringResource(R.string.jituo_update_error_install)
}
