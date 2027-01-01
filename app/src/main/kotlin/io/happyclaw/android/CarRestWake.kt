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

/** Freeze only the four highlights needed by the card and every playback of this interval. */
internal class RestSummary(val enteredAt: Long, val endedAt: Long, items: List<CarBriefingItem>) {
    val total = items.size
    val highlights = items.take(4)
    val more = total - highlights.size
}

internal fun Context.restWakeLines(summary: RestSummary): List<String> {
    if (summary.total == 0) return listOf(getString(R.string.rest_empty))
    return buildList {
        add(getString(R.string.rest_greeting, summary.total))
        summary.highlights.forEach { add(it.speech) }
        if (summary.more > 0) add(getString(R.string.rest_more, summary.more))
    }
}

/** One short, cancellable utterance sequence. Never hold focus while waiting for the TTS service. */
internal suspend fun playRestWake(
    focus: BriefingAudioFocus,
    createEngine: () -> ReplySpeechEngine,
    isCurrent: () -> Boolean = { true },
    canStart: () -> Boolean = { true },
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
        if (!isCurrent() || !canStart()) return null
        voice.setRate(0.9f)
        held = focus.request {
            try { voice.stop() } catch (error: Exception) { error.rethrowIfCancellation() }
            finally { playback.cancel() }
        }
        if (!held) return R.string.briefing_focus_unavailable
        focus.awaitSilence()
        playback.ensureActive()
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
