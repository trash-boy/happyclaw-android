package io.happyclaw.android

import io.happyclaw.kit.AutomationRunRecord
import io.happyclaw.kit.WorkItem
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarRestWakeTest {
    private class Focus : BriefingAudioFocus {
        val losses = mutableListOf<() -> Unit>()
        var allowed = true
        var releases = 0
        override fun request(onLoss: () -> Unit): Boolean { losses += onLoss; return allowed }
        override fun abandon() { releases++ }
    }

    private class Voice : ReplySpeechEngine {
        override val maxLength = 4000
        var ready = true
        var stopped = false
        var released = false
        var slow = false
        var fail = false
        val spoken = mutableListOf<String>()
        override suspend fun awaitReady() = ready
        override fun setRate(rate: Float) = rate == 0.9f
        override suspend fun speak(text: String): Boolean {
            spoken += text
            if (slow) awaitCancellation()
            check(!fail)
            return true
        }
        override fun stop() { stopped = true; check(!fail) }
        override fun shutdown() { released = true }
    }

    @Test fun socketSnapshotPrioritizesPendingWorkWithoutMarkingRunsRead() {
        val timestamp = "1970-01-01T00:00:01Z"
        val work = WorkItem("a", "审批", "waiting_human", updatedAt = timestamp)
        val run = AutomationRunRecord("r", "success", finishedAt = timestamp, summary = "完成")
        val state = AppState(workflow = WorkflowState(workItems = listOf(work)),
            platform = PlatformState(runs = mapOf("task" to listOf(run))))
        assertEquals(listOf("审批", "定时任务"), state.restBriefing(0, 1000).map { it.title })
        assertTrue(state.restBriefing(1000, 2000).isEmpty())
        assertNull(state.platform.runs.getValue("task").single().readAt)
        assertTrue(AppState().restBriefing(0, 1000).isEmpty())
    }

    @Test fun greetingPrecedesCardsAndFailuresAlwaysReleaseEngineAndGrantedFocus() = runTest {
        for (case in listOf("success", "empty", "denied", "failed", "unready", "timeout")) {
            val focus = Focus().apply { allowed = case != "denied" }
            val voice = Voice().apply { ready = case != "unready"; fail = case == "failed"; slow = case == "timeout" }
            val text = if (case == "empty") emptyList() else listOf("问候", "审批", "摘要")
            val result = playRestWake(focus, { voice }) { text }
            when (case) {
                "success", "empty" -> { assertNull(result); assertEquals(text, voice.spoken) }
                "denied" -> { assertEquals(R.string.briefing_focus_unavailable, result); assertTrue(voice.spoken.isEmpty()) }
                else -> assertEquals(R.string.reply_speech_unavailable, result)
            }
            assertEquals(case != "empty", voice.released && voice.stopped)
            assertEquals(if (case in listOf("empty", "denied", "unready")) 0 else 1, focus.releases)
        }
    }

    @Test fun changedIdentityDuringEngineStartupNeverRequestsFocusOrSpeaks() = runTest {
        val focus = Focus()
        val voice = Voice()
        var current = true
        playRestWake(focus, { current = false; voice }, isCurrent = { current }) { listOf("旧账号") }
        assertTrue(voice.released && voice.spoken.isEmpty())
        assertTrue(focus.losses.isEmpty())
    }

    @Test fun oldFocusLossCannotCancelReplacementAndCancellationDoesNotAdvance() = runTest {
        val focus = Focus()
        val first = Voice().apply { slow = true }
        val next = Voice().apply { slow = true }
        fun play(voice: Voice) = launch { playRestWake(focus, { voice }) { listOf("问候", "不应播报") } }
        val old = play(first)
        runCurrent()
        old.cancelAndJoin()
        assertTrue(first.stopped && first.released)
        val current = play(next)
        runCurrent()
        focus.losses.first()()
        assertTrue(current.isActive)
        focus.losses.last()()
        current.join()
        assertTrue(current.isCancelled && next.released && next.stopped)
        assertEquals(listOf("问候"), next.spoken)
        assertEquals(2, focus.releases)
        val cancelled = launch { playRestWake(focus, { error("must not start") }) { throw CancellationException() } }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertEquals(2, focus.losses.size)
    }
}
