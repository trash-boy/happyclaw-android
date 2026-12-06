package io.happyclaw.android

internal data class ComposerTrigger(val slash: Boolean, val query: String, val start: Int)
internal fun composerTrigger(text: String): ComposerTrigger? {
    val start = text.indexOfLast { it.isWhitespace() } + 1
    val token = text.substring(start)
    if (start == 0 && token.startsWith('/')) return ComposerTrigger(true, token.drop(1), start)
    if (token.startsWith('@') && !token.startsWith("@\"")) return ComposerTrigger(false, token.drop(1), start)
    return null
}
