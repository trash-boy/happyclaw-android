package io.happyclaw.android

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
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
    val renderCode: @Composable (String, String?) -> Unit = { code, language ->
        Column(Modifier.fillMaxWidth().background(tokens.codeBackground, MaterialTheme.shapes.small).padding(10.dp)) {
            language?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            val scroll = if (preferences.wrapsCodeLines) Modifier else Modifier.horizontalScroll(rememberScrollState())
            Text(code, modifier = scroll.fillMaxWidth(), style = codeStyle, softWrap = preferences.wrapsCodeLines)
        }
    }
    Markdown(content, modifier = Modifier.fillMaxWidth(),
        colors = markdownColor(text = tokens.textPrimary, codeBackground = tokens.codeBackground, linkText = tokens.accent),
        typography = markdownTypography(code = codeStyle),
        components = markdownComponents(
            codeBlock = { MarkdownCodeBlock(it.content, it.node, renderCode) },
            codeFence = { MarkdownCodeFence(it.content, it.node, renderCode) },
        ))
}
