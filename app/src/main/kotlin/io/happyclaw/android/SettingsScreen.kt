package io.happyclaw.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.happyclaw.design.*
import io.happyclaw.domain.*

internal const val APPEARANCE_TWO_PANE_BREAKPOINT_DP = 840f
internal const val PALETTE_THREE_COLUMN_MIN_WIDTH_DP = 560f

internal fun isAppearanceTwoPane(maxWidthDp: Float): Boolean =
    maxWidthDp >= APPEARANCE_TWO_PANE_BREAKPOINT_DP

internal fun appearancePaletteColumns(availableWidthDp: Float): Int =
    if (availableWidthDp >= PALETTE_THREE_COLUMN_MIN_WIDTH_DP) 3 else 2

internal fun HappyClawColorScheme.label() = when (this) {
    HappyClawColorScheme.orange -> R.string.theme_orange
    HappyClawColorScheme.teal -> R.string.theme_teal
    HappyClawColorScheme.neutral -> R.string.theme_neutral
    HappyClawColorScheme.paper -> R.string.theme_paper
    HappyClawColorScheme.midnight -> R.string.theme_midnight
    HappyClawColorScheme.ocean -> R.string.theme_ocean
    HappyClawColorScheme.iris -> R.string.theme_iris
}
internal fun HappyClawColorScheme.subtitleLabel() = when (this) {
    HappyClawColorScheme.orange -> R.string.theme_orange_subtitle
    HappyClawColorScheme.teal -> R.string.theme_teal_subtitle
    HappyClawColorScheme.neutral -> R.string.theme_neutral_subtitle
    HappyClawColorScheme.paper -> R.string.theme_paper_subtitle
    HappyClawColorScheme.midnight -> R.string.theme_midnight_subtitle
    HappyClawColorScheme.ocean -> R.string.theme_ocean_subtitle
    HappyClawColorScheme.iris -> R.string.theme_iris_subtitle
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

@Composable
internal fun <T> ChoicePicker(title: String, selected: T, choices: List<T>, label: @Composable (T) -> String, select: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Text(title, style = MaterialTheme.typography.labelLarge)
        Box {
            OutlinedButton(onClick = { expanded = true }, Modifier.fillMaxWidth()) { Text(label(selected)) }
            DropdownMenu(expanded, { expanded = false }) {
                choices.forEach { option ->
                    DropdownMenuItem(text = { Text(label(option)) }, onClick = { expanded = false; select(option) })
                }
            }
        }
    }
}

@Composable
internal fun AppearanceScreen(preferences: AppearancePreferences, update: (AppearancePreferences) -> Unit, back: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (isAppearanceTwoPane(maxWidth.value)) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier.widthIn(max = 1240.dp).fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    AppearanceHeader(back)
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Column(
                            Modifier.weight(0.38f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AppearancePreviewCard(preferences)
                        }
                        Column(
                            Modifier.weight(0.62f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            AppearanceControls(preferences, update)
                        }
                    }
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                AppearanceHeader(back)
                AppearancePreviewCard(preferences)
                AppearanceControls(preferences, update)
            }
        }
    }
}

@Composable
private fun AppearanceHeader(back: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        ActionIcon(Icons.Rounded.ArrowBack, stringResource(R.string.back), onClick = back)
        Text(stringResource(R.string.appearance), style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun AppearancePreviewCard(preferences: AppearancePreferences, modifier: Modifier = Modifier) {
    val tokens = LocalHappyClawTokens.current
    val accent = LocalHappyClawBrandAccent.current
    val activeScheme = preferences.resolvedScheme(tokens.isDark)
    val borderColor = tokens.border.copy(alpha = activeScheme.borderOpacity.toFloat())
    Surface(
        modifier = modifier.fillMaxWidth().testTag(if (tokens.isDark) "appearance.preview.dark" else "appearance.preview.light"),
        shape = RoundedCornerShape(activeScheme.cardCornerRadius.dp),
        color = tokens.elevated,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.preview_title),
                    modifier = Modifier.weight(1f),
                    color = accent,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                MetaChip(stringResource(activeScheme.label()))
            }
            Text(
                stringResource(activeScheme.subtitleLabel()),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.textSecondary,
            )
            Surface(
                color = tokens.userBubble,
                contentColor = tokens.textPrimary,
                shape = RoundedCornerShape(activeScheme.bubbleCornerRadius.dp),
                border = userBubbleBorder(tokens),
            ) {
                Text(stringResource(R.string.preview_user), Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
            }
            Text(stringResource(R.string.preview_reply), style = MaterialTheme.typography.bodyMedium)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = tokens.codeBackground,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, borderColor.copy(alpha = 0.7f)),
            ) {
                val codeModifier = if (preferences.wrapsCodeLines) {
                    Modifier.fillMaxWidth().padding(12.dp)
                } else {
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(12.dp)
                }
                Text(
                    stringResource(R.string.preview_code),
                    modifier = codeModifier,
                    fontFamily = FontFamily.Monospace,
                    fontSize = preferences.codeFontSize.sp,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppearanceModePicker(selected: HappyClawAppearanceMode, select: (HappyClawAppearanceMode) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.appearance_mode), style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            HappyClawAppearanceMode.entries.forEachIndexed { index, mode ->
                SegmentedButton(
                    selected = selected == mode,
                    modifier = Modifier.testTag("appearance.mode.${mode.name}"),
                    onClick = { select(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index, HappyClawAppearanceMode.entries.size),
                ) {
                    Text(stringResource(mode.label()), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CockpitHandednessPicker(selected: CockpitHandedness, select: (CockpitHandedness) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.car_handedness_label), style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            CockpitHandedness.entries.forEachIndexed { index, mode ->
                val textRes = when (mode) {
                    CockpitHandedness.DriverLeft -> R.string.car_handedness_driver_left
                    CockpitHandedness.PassengerRight -> R.string.car_handedness_passenger_right
                }
                SegmentedButton(
                    selected = selected == mode,
                    modifier = Modifier.testTag("appearance.handedness.${mode.name}"),
                    onClick = { select(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index, CockpitHandedness.entries.size),
                ) {
                    Text(stringResource(textRes), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun AppearanceControls(preferences: AppearancePreferences, update: (AppearancePreferences) -> Unit) {
    val p = preferences
    val isDark = LocalHappyClawTokens.current.isDark
    AppearanceModePicker(p.appearanceMode) { update(p.copy(appearanceMode = it)) }
    if (LocalCarMode.current) {
        SettingSwitch(stringResource(R.string.car_auto_night), p.carAutoNight, Modifier.testTag("appearance.autoNight")) { update(p.copy(carAutoNight = it)) }
        CockpitHandednessPicker(p.cockpitHandedness) { update(p.copy(cockpitHandedness = it)) }
    }
    SettingSwitch(stringResource(R.string.separate_themes), p.separateLightDarkThemes) { enabled ->
        update(p.copy(
            separateLightDarkThemes = enabled,
            lightColorScheme = if (enabled && p.lightColorScheme == p.darkColorScheme) p.colorScheme else p.lightColorScheme,
            darkColorScheme = if (enabled && p.lightColorScheme == p.darkColorScheme) HappyClawColorScheme.midnight else p.darkColorScheme,
        ))
    }
    if (p.separateLightDarkThemes) {
        PalettePicker(R.string.light_theme, p.lightColorScheme, false) { update(p.copy(lightColorScheme = it, colorScheme = it)) }
        PalettePicker(R.string.dark_theme, p.darkColorScheme, true) { update(p.copy(darkColorScheme = it)) }
    } else {
        PalettePicker(R.string.theme, p.colorScheme, isDark) {
            update(p.copy(colorScheme = it, lightColorScheme = it, darkColorScheme = it))
        }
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

@Composable
private fun PalettePicker(title: Int, selected: HappyClawColorScheme, dark: Boolean, choose: (HappyClawColorScheme) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = appearancePaletteColumns(maxWidth.value)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HappyClawColorScheme.entries.chunked(columns).forEach { rowSchemes ->
                    Row(
                        Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rowSchemes.forEach { scheme ->
                            PaletteCard(
                                scheme = scheme,
                                selected = selected == scheme,
                                dark = dark,
                                onClick = { choose(scheme) },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                        repeat(columns - rowSchemes.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PaletteCard(
    scheme: HappyClawColorScheme,
    selected: Boolean,
    dark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalHappyClawTokens.current
    val preview = HappyClawColorTokens.resolve(scheme, dark)
    val borderColor = if (selected) tokens.accent else tokens.border
    val borderWidth = if (selected) 2.dp else 1.dp
    Surface(
        onClick = onClick,
        modifier = modifier.semantics { this.selected = selected },
        shape = RoundedCornerShape(12.dp),
        color = if (selected) tokens.accentSoft else tokens.elevated,
        border = BorderStroke(borderWidth, borderColor),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    PaletteSwatch(preview.canvas, preview.border)
                    PaletteSwatch(preview.accent, preview.border.copy(alpha = 0.35f))
                    PaletteSwatch(preview.codeBackground, preview.border)
                }
                if (selected) {
                    Icon(
                        Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = tokens.accent,
                    )
                }
            }
            Text(
                stringResource(scheme.label()),
                style = MaterialTheme.typography.titleSmall,
                color = tokens.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(scheme.subtitleLabel()),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PaletteSwatch(fill: Color, stroke: Color) {
    Box(
        Modifier
            .size(18.dp)
            .background(fill, CircleShape)
            .border(1.dp, stroke, CircleShape),
    )
}

@Composable
private fun SettingSwitch(title: String, selected: Boolean, modifier: Modifier = Modifier, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        HappyClawSwitch(selected, change, modifier)
    }
}

@Composable
internal fun AccountScreen(state: AppState, logout: () -> Unit, scan: () -> Unit, back: () -> Unit, canScanQr: Boolean = true, pastePairing: (String) -> Unit = {}, checkUpdates: (() -> Unit)? = null) {
    var confirmLogout by remember { mutableStateOf(false) }
    var showPastePair by remember { mutableStateOf(false) }
    var pairLinkDraft by remember { mutableStateOf("") }
    val context = LocalContext.current
    var preferBuiltIn by remember {
        mutableStateOf(if (BuildConfig.JITUO) CarDictationPreferences.preferBuiltInRecording(context) else null)
    }
    var intercom by remember { mutableStateOf(CarDictationPreferences.autoSendAndSpeakVoice(context)) }
    AccountContent(
        state = state,
        intercom = intercom,
        onIntercomChange = {
            intercom = it
            CarDictationPreferences.setAutoSendAndSpeakVoice(context, it)
        },
        back = back,
        scan = scan.takeIf { canScanQr },
        openPaste = { pairLinkDraft = ""; showPastePair = true },
        requestLogout = { confirmLogout = true },
        carPreferBuiltIn = preferBuiltIn,
        checkUpdates = checkUpdates,
        onPreferBuiltInChange = { enabled ->
            preferBuiltIn = enabled
            CarDictationPreferences.setPreferBuiltInRecording(context, enabled)
        },
    )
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
internal fun AccountContent(
    state: AppState,
    back: () -> Unit,
    scan: (() -> Unit)?,
    openPaste: () -> Unit,
    requestLogout: () -> Unit,
    carPreferBuiltIn: Boolean?,
    onPreferBuiltInChange: (Boolean) -> Unit,
    checkUpdates: (() -> Unit)? = null,
    intercom: Boolean = false,
    onIntercomChange: (Boolean) -> Unit = {},
) {
    val tokens = LocalHappyClawTokens.current
    Box(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(if (LocalCarMode.current) 12.dp else 16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ActionIcon(Icons.Rounded.ArrowBack, stringResource(R.string.back), onClick = back)
                Text(stringResource(R.string.settings), style = MaterialTheme.typography.titleLarge)
            }
            AccountSection(R.string.account_info, Icons.Rounded.PersonOutline) {
                val user = state.currentUser
                val name = user?.displayName?.takeIf { it.isNotBlank() } ?: user?.username
                AccountRow(R.string.current_account, name.orEmpty().ifBlank { stringResource(R.string.not_logged_in) })
                AccountRow(R.string.role, user?.role.orEmpty().ifBlank { stringResource(R.string.not_set) })
            }
            AccountSection(R.string.account_server, Icons.Rounded.Dns) {
                AccountRow(R.string.server_url, state.serverURL.ifBlank { stringResource(R.string.not_set) })
                AccountRow(
                    R.string.connection_mode,
                    stringResource(if (state.isDemo) R.string.demo_mode else R.string.real_server),
                    indicator = tokens.accent,
                )
                if (!state.isDemo) {
                    AccountRow(
                        R.string.websocket,
                        stringResource(if (state.wsConnected) R.string.connected else R.string.reconnecting),
                        indicator = if (state.wsConnected) tokens.success else tokens.warning,
                    )
                }
                state.platform.serverVersion?.display?.takeIf { it.isNotBlank() }?.let { AccountRow(R.string.server_version, it) }
                val version = if (BuildConfig.JITUO) {
                    stringResource(R.string.car_settings_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toString())
                } else BuildConfig.VERSION_NAME
                AccountRow(R.string.version, version)
                if (LocalCarMode.current) {
                    val window = LocalConfiguration.current
                    Text(
                        stringResource(R.string.car_viewport, window.screenWidthDp, window.screenHeightDp, window.densityDpi),
                        Modifier.fillMaxWidth().testTag("settings.viewport"),
                        style = MaterialTheme.typography.bodyMedium, color = tokens.textSecondary,
                    )
                }
                if (checkUpdates != null) {
                    OutlinedButton(
                        onClick = checkUpdates,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).testTag("jituo_update_check"),
                    ) {
                        Text(stringResource(R.string.car_update_check), style = MaterialTheme.typography.titleMedium)
                    }
                } else if (BuildConfig.JITUO) {
                    Text(
                        stringResource(R.string.car_update_unconfigured),
                        modifier = Modifier.fillMaxWidth().testTag("jituo_update_unconfigured"),
                        color = tokens.textSecondary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            AccountSection(R.string.account_actions, Icons.Rounded.Link) {
                if (scan != null) {
                    OutlinedButton(onClick = scan, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.scan_pair))
                    }
                }
                if (scan == null || carPreferBuiltIn != null || state.banner?.resource == R.string.scanner_failed) {
                    OutlinedButton(onClick = openPaste, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.ContentPaste, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.paste_pair_link))
                    }
                }
                if (carPreferBuiltIn != null) {
                    SettingSwitch(stringResource(R.string.car_voice_prefer_builtin), carPreferBuiltIn,
                        Modifier.testTag("settings.preferBuiltIn"), onPreferBuiltInChange)
                    if (BuildConfig.JITUO && !state.isDemo) SettingSwitch(stringResource(R.string.car_intercom_setting), intercom,
                        Modifier.testTag("settings.autoSendAndSpeakVoice"), onIntercomChange)
                }
                Button(
                    onClick = requestLogout,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = tokens.danger.copy(alpha = 0.1f), contentColor = tokens.danger),
                ) {
                    Text(stringResource(if (state.isDemo) R.string.exit_demo else R.string.logout))
                }
            }
        }
    }
}

@Composable
private fun AccountSection(title: Int, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    PaperCard(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(20.dp), tint = LocalHappyClawBrandAccent.current)
            Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        }
        content()
    }
}

@Composable
private fun AccountRow(label: Int, value: String, indicator: Color? = null) {
    val tokens = LocalHappyClawTokens.current
    Row(
        // Keep the tagged app version independently readable from the localized row label.
        Modifier.fillMaxWidth().semantics(mergeDescendants = label != R.string.version) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(label), color = tokens.textSecondary, style = MaterialTheme.typography.bodyMedium)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            if (indicator == null) {
                Text(value, modifier = if (label == R.string.version) Modifier.testTag("settings.version") else Modifier,
                    color = tokens.textPrimary, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
            } else {
                Row(
                    Modifier.background(indicator.copy(alpha = 0.12f), RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(8.dp).background(indicator, CircleShape))
                    Text(value, color = tokens.textPrimary, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
