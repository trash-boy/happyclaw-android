package io.happyclaw.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import io.happyclaw.design.HappyClawSwitch
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.happyclaw.design.*
import io.happyclaw.domain.*

internal fun HappyClawColorScheme.label() = when (this) {
    HappyClawColorScheme.orange -> R.string.theme_orange
    HappyClawColorScheme.teal -> R.string.theme_teal
    HappyClawColorScheme.neutral -> R.string.theme_neutral
    HappyClawColorScheme.paper -> R.string.theme_paper
    HappyClawColorScheme.midnight -> R.string.theme_midnight
    HappyClawColorScheme.ocean -> R.string.theme_ocean
    HappyClawColorScheme.iris -> R.string.theme_iris
}
private fun HappyClawAppearanceMode.label() = when (this) {
    HappyClawAppearanceMode.system -> R.string.mode_system
    HappyClawAppearanceMode.light -> R.string.mode_light
    HappyClawAppearanceMode.dark -> R.string.mode_dark
}
private fun HCFontFamily.label() = when (this) {
    HCFontFamily.system -> R.string.font_system
    HCFontFamily.rounded -> R.string.font_rounded
    HCFontFamily.serif -> R.string.font_serif
    HCFontFamily.mono -> R.string.font_mono
}
private fun HCTextSizeScale.label() = when (this) {
    HCTextSizeScale.compact -> R.string.size_compact
    HCTextSizeScale.standard -> R.string.size_standard
    HCTextSizeScale.comfortable -> R.string.size_comfortable
    HCTextSizeScale.large -> R.string.size_large
    HCTextSizeScale.extraLarge -> R.string.size_extra_large
}
private fun HCBrandAccentPreset.label() = when (this) {
    HCBrandAccentPreset.themeDefault -> R.string.accent_default
    HCBrandAccentPreset.amber -> R.string.accent_amber
    HCBrandAccentPreset.cobalt -> R.string.accent_cobalt
    HCBrandAccentPreset.violet -> R.string.accent_violet
    HCBrandAccentPreset.coral -> R.string.accent_coral
    HCBrandAccentPreset.emerald -> R.string.accent_emerald
}

internal const val CHOICE_PICKER_INLINE_LIMIT = 4

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <T> ChoicePicker(title: String, selected: T, choices: List<T>, label: @Composable (T) -> String, select: (T) -> Unit) {
    val tokens = LocalHappyClawTokens.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        if (choices.size <= CHOICE_PICKER_INLINE_LIMIT) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                choices.forEach { option ->
                    val isSelected = option == selected
                    FilterChip(
                        selected = isSelected,
                        onClick = { select(option) },
                        label = { Text(label(option), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = if (isSelected) {
                            {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                                )
                            }
                        } else null,
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = tokens.elevated,
                            labelColor = tokens.textSecondary,
                            selectedContainerColor = tokens.accentSoft,
                            selectedLabelColor = tokens.textPrimary,
                            selectedLeadingIconColor = tokens.accent,
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = isSelected,
                            borderColor = tokens.border.copy(alpha = 0.8f),
                            selectedBorderColor = tokens.accent.copy(alpha = 0.6f),
                        ),
                    )
                }
            }
        } else {
            var expanded by remember { mutableStateOf(false) }
            Box {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = tokens.elevated,
                    border = BorderStroke(
                        1.dp,
                        if (expanded) tokens.accent.copy(alpha = 0.7f) else tokens.border.copy(alpha = 0.8f),
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .clickable(role = Role.DropdownList, onClick = { expanded = true })
                            .widthIn(min = 180.dp, max = 320.dp)
                            .heightIn(min = 44.dp)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = label(selected),
                            modifier = Modifier.weight(1f, fill = false).padding(end = 8.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = tokens.textSecondary,
                        )
                    }
                }
                DropdownMenu(expanded, { expanded = false }) {
                    choices.forEach { option ->
                        val isSelected = option == selected
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = label(option),
                                    color = if (isSelected) tokens.accent else tokens.textPrimary,
                                )
                            },
                            trailingIcon = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = tokens.accent,
                                    )
                                }
                            } else null,
                            onClick = { expanded = false; select(option) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun AppearanceScreen(preferences: AppearancePreferences, update: (AppearancePreferences) -> Unit, back: () -> Unit) {
    val p = preferences
    val isDark = LocalHappyClawTokens.current.isDark
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ActionIcon(Icons.Rounded.ArrowBack, stringResource(R.string.back), onClick = back)
        Text(stringResource(R.string.appearance), style = MaterialTheme.typography.titleLarge)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.preview_title), color = LocalHappyClawBrandAccent.current, style = MaterialTheme.typography.titleLarge)
                Surface(color = LocalHappyClawTokens.current.userBubble, shape = MaterialTheme.shapes.large) {
                    Text(stringResource(R.string.preview_user), Modifier.padding(12.dp))
                }
                Text(stringResource(R.string.preview_reply))
                Box(Modifier.fillMaxWidth().background(LocalHappyClawTokens.current.codeBackground).padding(12.dp)) {
                    val codeModifier = if (p.wrapsCodeLines) Modifier.fillMaxWidth() else Modifier.horizontalScroll(rememberScrollState())
                    Text(stringResource(R.string.preview_code), codeModifier, fontFamily = FontFamily.Monospace, fontSize = p.codeFontSize.sp)
                }
            }
        }
        ChoicePicker(stringResource(R.string.appearance_mode), p.appearanceMode, HappyClawAppearanceMode.entries, { stringResource(it.label()) }) { update(p.copy(appearanceMode = it)) }
        SettingSwitch(stringResource(R.string.separate_themes), p.separateLightDarkThemes) { enabled ->
            update(p.copy(separateLightDarkThemes = enabled,
                lightColorScheme = if (enabled && p.lightColorScheme == p.darkColorScheme) p.colorScheme else p.lightColorScheme,
                darkColorScheme = if (enabled && p.lightColorScheme == p.darkColorScheme) HappyClawColorScheme.midnight else p.darkColorScheme))
        }
        if (p.separateLightDarkThemes) {
            PalettePicker(R.string.light_theme, p.lightColorScheme, false) { update(p.copy(lightColorScheme = it, colorScheme = it)) }
            PalettePicker(R.string.dark_theme, p.darkColorScheme, true) { update(p.copy(darkColorScheme = it)) }
        } else PalettePicker(R.string.theme, p.colorScheme, LocalHappyClawTokens.current.isDark) {
            update(p.copy(colorScheme = it, lightColorScheme = it, darkColorScheme = it))
        }
        ChoicePicker(stringResource(R.string.font), p.fontFamily, HCFontFamily.entries, { stringResource(it.label()) }) { update(p.copy(fontFamily = it, useAnthropicSerif = it == HCFontFamily.serif)) }
        TextButton(onClick = {
            val recommended = p.resolvedScheme(isDark).recommendedFontFamily
            update(p.copy(fontFamily = recommended, useAnthropicSerif = recommended == HCFontFamily.serif))
        }) { Text(stringResource(R.string.recommended_font)) }
        ChoicePicker(stringResource(R.string.text_size), p.textSize, HCTextSizeScale.entries, { stringResource(it.label()) }) { update(p.copy(textSize = it)) }
        ChoicePicker(stringResource(R.string.accent), p.brandAccentPreset, HCBrandAccentPreset.entries, { stringResource(it.label()) }) { update(p.copy(brandAccentPreset = it)) }
        SettingSwitch(stringResource(R.string.wrap_code), p.wrapsCodeLines) { update(p.copy(wrapsCodeLines = it)) }
        Text(stringResource(R.string.code_font_size, p.codeFontSize.toInt()))
        Slider(value = p.codeFontSize.toFloat(), onValueChange = { update(p.copy(codeFontSize = it.toInt().toDouble())) }, valueRange = 10f..24f, steps = 13)
    }
}

@Composable
private fun PalettePicker(title: Int, selected: HappyClawColorScheme, dark: Boolean, choose: (HappyClawColorScheme) -> Unit) {
    Column {
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
        HappyClawColorScheme.entries.forEach { scheme ->
            val colors = HappyClawColorTokens.resolve(scheme, dark)
            OutlinedCard(onClick = { choose(scheme) }, Modifier.fillMaxWidth().padding(top = 6.dp)) {
                Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    RadioButton(selected == scheme, onClick = null)
                    Box(Modifier.size(18.dp).background(colors.canvas, CircleShape))
                    Box(Modifier.size(18.dp).background(colors.accent, CircleShape))
                    Text(stringResource(scheme.label()), Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun SettingSwitch(title: String, selected: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f)); HappyClawSwitch(selected, change)
    }
}

@Composable
internal fun AccountScreen(state: AppState, logout: () -> Unit, scan: () -> Unit, back: () -> Unit, canScanQr: Boolean = true, pastePairing: (String) -> Unit = {}) {
    var confirmLogout by remember { mutableStateOf(false) }
    var showPastePair by remember { mutableStateOf(false) }
    var pairLinkDraft by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ActionIcon(Icons.Rounded.ArrowBack, stringResource(R.string.back), onClick = back)
        Text(stringResource(R.string.settings), style = MaterialTheme.typography.titleLarge)
        AccountRow(R.string.current_account, state.currentUser?.displayName ?: state.currentUser?.username ?: stringResource(R.string.not_logged_in))
        AccountRow(R.string.role, state.currentUser?.role.orEmpty())
        AccountRow(R.string.server_url, state.serverURL.ifEmpty { stringResource(R.string.not_set) })
        AccountRow(R.string.connection_mode, stringResource(if (state.isDemo) R.string.demo_mode else R.string.real_server))
        if (!state.isDemo) AccountRow(R.string.websocket, stringResource(if (state.wsConnected) R.string.connected else R.string.reconnecting))
        if (canScanQr) OutlinedButton(onClick = scan) { Text(stringResource(R.string.scan_pair)) }
        if (!canScanQr || BuildConfig.JITUO || state.banner?.resource == R.string.scanner_failed) OutlinedButton(onClick = { pairLinkDraft = ""; showPastePair = true }) { Text(stringResource(R.string.paste_pair_link)) }
        state.platform.serverVersion?.display?.takeIf { it.isNotBlank() }?.let { AccountRow(R.string.server_version, it) }
        AccountRow(R.string.version, BuildConfig.VERSION_NAME)
        Button(onClick = { confirmLogout = true }) { Text(stringResource(if (state.isDemo) R.string.exit_demo else R.string.logout)) }
    }
    if (showPastePair) AppAlertDialog(
        onDismissRequest = { showPastePair = false },
        title = { Text(stringResource(R.string.paste_pair_link)) },
        text = { OutlinedTextField(pairLinkDraft, { pairLinkDraft = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.paste_pair_hint)) }, singleLine = true) },
        confirmButton = { TextButton(onClick = { showPastePair = false; pastePairing(pairLinkDraft.trim()) }, enabled = pairLinkDraft.isNotBlank()) { Text(stringResource(R.string.paste_pair_confirm)) } },
        dismissButton = { TextButton(onClick = { showPastePair = false }) { Text(stringResource(R.string.cancel)) } },
    )
    if (confirmLogout) AppAlertDialog(onDismissRequest = { confirmLogout = false },
        title = { Text(stringResource(if (state.isDemo) R.string.exit_demo_title else R.string.logout_title)) },
        text = { Text(stringResource(if (state.isDemo) R.string.exit_demo_message else R.string.logout_message)) },
        confirmButton = { TextButton(onClick = { confirmLogout = false; logout() }) { Text(stringResource(if (state.isDemo) R.string.exit_demo else R.string.logout)) } },
        dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun AccountRow(label: Int, value: String) {
    Column { Text(stringResource(label), style = MaterialTheme.typography.labelLarge); Text(value) }
}
