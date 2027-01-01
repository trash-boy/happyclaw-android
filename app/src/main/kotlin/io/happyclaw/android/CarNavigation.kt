package io.happyclaw.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.happyclaw.design.CockpitTokens
import io.happyclaw.design.LocalCockpitColors
import io.happyclaw.design.LocalCockpitTypography
import io.happyclaw.domain.CarDestination

internal fun launchCarNavigation(
    destination: CarDestination,
    launch: (String) -> Unit,
    copy: (String) -> Unit,
    showToast: (Int) -> Unit,
    onMapUnavailable: (() -> Unit)? = null,
) {
    // Try the intent directly. Android package visibility can hide an installed receiver.
    try {
        launch(destination.geoUri)
        return
    } catch (_: RuntimeException) {
        // Includes ActivityNotFoundException, SecurityException and vendor launcher failures.
    }
    val message = try {
        copy(destination.query)
        R.string.car_navigation_copied
    } catch (_: RuntimeException) {
        R.string.car_navigation_copy_failed
    }
    onMapUnavailable?.invoke()
    try {
        showToast(message)
    } catch (_: RuntimeException) {
        // Some head units also restrict system notifications.
    }
}

internal fun hasGeoMapReceiver(packageManager: PackageManager?, destination: CarDestination): Boolean {
    val pm = packageManager ?: return false
    return runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(destination.geoUri))
        @Suppress("DEPRECATION")
        pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
    }.getOrDefault(false)
}

internal fun Context.hasGeoMapReceiver(destination: CarDestination): Boolean =
    hasGeoMapReceiver(packageManager, destination)

internal fun evaNavigationPhrase(destination: CarDestination): String =
    "Hi EVA，导航去 ${destination.name}"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EvaNavigationDialog(
    destination: CarDestination,
    hasContainerMap: Boolean,
    onCopyDestination: () -> Unit,
    onOpenContainerMap: () -> Unit,
    onDismiss: () -> Unit,
) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        EvaNavigationCard(
            destination = destination,
            hasContainerMap = hasContainerMap,
            onCopyDestination = onCopyDestination,
            onOpenContainerMap = onOpenContainerMap,
            onDismiss = onDismiss,
        )
    }
}

@Composable
internal fun EvaNavigationCard(
    destination: CarDestination,
    hasContainerMap: Boolean,
    onCopyDestination: () -> Unit,
    onOpenContainerMap: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalCockpitColors.current
    val cockpitType = LocalCockpitTypography.current
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("eva.nav.dialog"),
        shape = RoundedCornerShape(20.dp),
        color = colors.elevated,
        border = BorderStroke(CockpitTokens.borderWidth, colors.border),
    ) {
        Column(
            Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Rounded.RecordVoiceOver, contentDescription = null, tint = colors.accent)
                Text(stringResource(R.string.car_eva_dialog_title), style = cockpitType.cardTitle, color = colors.textPrimary)
            }
            Surface(
                Modifier.fillMaxWidth().testTag("eva.nav.phrase"),
                shape = RoundedCornerShape(14.dp),
                color = colors.canvas,
                border = BorderStroke(CockpitTokens.borderWidth, colors.accent),
            ) {
                Text(
                    evaNavigationPhrase(destination),
                    Modifier.padding(16.dp),
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = colors.textPrimary,
                )
            }
            Text(
                stringResource(R.string.car_eva_dialog_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary,
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 52.dp).testTag("eva.nav.close"),
                ) {
                    Text(stringResource(R.string.dismiss))
                }
                if (hasContainerMap) {
                    FilledTonalButton(
                        onClick = onOpenContainerMap,
                        modifier = Modifier.heightIn(min = 52.dp).testTag("eva.nav.map"),
                    ) {
                        Icon(Icons.Rounded.Map, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.car_eva_open_container_map))
                    }
                }
                Button(
                    onClick = onCopyDestination,
                    modifier = Modifier.heightIn(min = 52.dp).testTag("eva.nav.copy"),
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.car_eva_copy_place))
                }
            }
        }
    }
}
