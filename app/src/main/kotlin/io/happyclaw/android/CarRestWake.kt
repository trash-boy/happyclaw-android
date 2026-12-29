package io.happyclaw.android

import android.content.Context
import io.happyclaw.domain.CarBriefingItem
import io.happyclaw.domain.CarCommuteBriefingBuilder
import io.happyclaw.kit.rethrowIfCancellation
import kotlinx.coroutines.*

internal fun AppState.restBriefing(start: Long, end: Long) = CarCommuteBriefingBuilder.duringRest(
    start, end, workflow.workItems, data.automations, platform.runs,
    workflow.chats.values.asSequence().flatMap { it.messages }.asIterable(),
)

/** Keep the transient interruption short even after a busy lunch break. */
internal fun Context.restWakeLines(items: List<CarBriefingItem>): List<String> {
    if (items.isEmpty()) return listOf(getString(R.string.rest_empty))
    val highlights = items.take(4)
    return buildList {
        add(getString(R.string.rest_greeting, items.size))
        highlights.forEach { add(it.speech) }
        if (items.size > highlights.size) add(getString(R.string.rest_more, items.size - highlights.size))
    }
}

/** One short, cancellable utterance sequence. Never hold focus while waiting for the TTS service. */
internal suspend fun playRestWake(
    focus: BriefingAudioFocus,
    createEngine: () -> ReplySpeechEngine,
    isCurrent: () -> Boolean = { true },
    lines: suspend () -> List<String>,
): Int? {
    var engine: ReplySpeechEngine? = null
    var held = false
    val playback = currentCoroutineContext().job
    try {
        val text = lines()
        playback.ensureActive()
        if (!isCurrent() || text.isEmpty()) return null
        val voice = createEngine().also { engine = it }
        check(withTimeoutOrNull(5_000) { voice.awaitReady() } == true)
        playback.ensureActive()
        if (!isCurrent()) return null
        voice.setRate(0.9f)
        held = focus.request { playback.cancel() }
        if (!held) return R.string.briefing_focus_unavailable
        check(withTimeoutOrNull(90_000) {
            for (line in text) {
                ensureActive()
                if (!isCurrent()) break
                check(voice.speak(line))
            }
            true
        } == true)
        return null
    } catch (error: Exception) {
        error.rethrowIfCancellation()
        playback.ensureActive()
        return R.string.reply_speech_unavailable
    } finally {
        try {
            try { engine?.stop() } finally { engine?.shutdown() }
        } catch (error: Exception) {
            error.rethrowIfCancellation()
        } finally {
            if (held) try { focus.abandon() } catch (error: Exception) { error.rethrowIfCancellation() }
        }
    }
}
