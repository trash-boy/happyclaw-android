package io.happyclaw.android

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.m3.*
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import io.happyclaw.design.LocalHappyClawTokens
import io.happyclaw.domain.AppearancePreferences

internal val LocalChatAppearance = staticCompositionLocalOf { AppearancePreferences() }

@Composable
internal fun ChatMarkdown(content: String) {
    val tokens = LocalHappyClawTokens.current
    val preferences = LocalChatAppearance.current
    val codeStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, fontSize = preferences.codeFontSize.sp)
    val clipboard = LocalClipboardManager.current
    val renderCode: @Composable (String, String?) -> Unit = { code, language ->
        var copied by remember(code) { mutableStateOf(false) }
        LaunchedEffect(copied) { if (copied) { kotlinx.coroutines.delay(1800); copied = false } }
        Column(Modifier.fillMaxWidth().background(tokens.codeBackground, MaterialTheme.shapes.small)) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                MetaChip(language?.takeIf { it.isNotBlank() } ?: "code")
                Spacer(Modifier.weight(1f))
                ActionIcon(if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy, stringResource(if (copied) R.string.code_copied else R.string.copy_code)) { clipboard.setText(AnnotatedString(code)); copied = true }
            }
            val scroll = if (preferences.wrapsCodeLines) Modifier else Modifier.horizontalScroll(rememberScrollState())
            Box(Modifier.fillMaxWidth().padding(12.dp)) {
                Text(code, modifier = scroll.fillMaxWidth(), style = codeStyle, softWrap = preferences.wrapsCodeLines)
            }
        }
    }
    val bodyStyle = MaterialTheme.typography.bodyLarge.copy(
        fontFamily = if (LocalAssistantReading.current && preferences.useAnthropicSerif) FontFamily.Serif else MaterialTheme.typography.bodyLarge.fontFamily,
        lineHeight = MaterialTheme.typography.bodyLarge.fontSize * 1.65f)
    Markdown(remember(content) { io.happyclaw.kit.cjkFriendlyMarkdown(content) }, modifier = Modifier.fillMaxWidth(),
        colors = markdownColor(text = tokens.textPrimary, codeBackground = tokens.codeBackground, linkText = tokens.accent),
        typography = markdownTypography(text = bodyStyle, code = codeStyle),
        components = markdownComponents(
            codeBlock = { MarkdownCodeBlock(it.content, it.node, renderCode) },
            codeFence = { MarkdownCodeFence(it.content, it.node, renderCode) },
        ))
}
