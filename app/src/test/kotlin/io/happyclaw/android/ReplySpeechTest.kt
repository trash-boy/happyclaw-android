package io.happyclaw.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReplySpeechTest {
    private class Voice(override val maxLength: Int = 4000) : ReplySpeechEngine {
        val ready = CompletableDeferred<Boolean>()
        val chunks = mutableListOf<String>()
        val results = mutableListOf<CompletableDeferred<Boolean>>()
        val cleanup = mutableListOf<String>()
        var broken = false
        override suspend fun awaitReady() = ready.await()
        override suspend fun speak(text: String): Boolean {
            check(!broken)
            chunks += text
            val result = CompletableDeferred<Boolean>()
            results += result
            return result.await()
        }
        override fun stop() { cleanup += "stop"; check(!broken) }
        override fun shutdown() { cleanup += "shutdown"; check(!broken) }
    }

    @Test fun lazyStartSwitchAndStopIgnoreLateResultsEvenWhenAnIdIsReused() = runTest {
        val voice = Voice()
        var created = 0
        val speech = ReplySpeechController(this, { created++; voice }) { fail("Unexpected error") }
        speech.toggle("blank", "  \n ")
        runCurrent()
        assertNull(speech.activeId.value)
        assertEquals(0, created)
        speech.toggle("a", "first")
        runCurrent()
        assertEquals("a", speech.activeId.value)
        assertTrue(voice.chunks.isEmpty())
        speech.toggle("b", "second")
        voice.ready.complete(true)
        runCurrent()
        assertEquals(listOf("second"), voice.chunks)
        speech.toggle("a", "first")
        runCurrent()
        speech.toggle("b", "second again")
        runCurrent()
        assertEquals(listOf("second", "first", "second again"), voice.chunks)
        voice.results[0].complete(true)
        voice.results[1].complete(false)
        runCurrent()
        assertEquals("b", speech.activeId.value)
        speech.toggle("b", "second again")
        voice.results.last().complete(false)
        runCurrent()
        assertNull(speech.activeId.value)
        assertEquals(4, voice.cleanup.count { it == "stop" })
        assertEquals(1, created)
        speech.dispose()
        assertEquals(listOf("stop", "shutdown"), voice.cleanup.takeLast(2))
    }

    @Test fun reattachingObserversSeeCurrentPlaybackWithoutRestartingIt() = runTest {
        val voice = Voice().apply { ready.complete(true) }
        val speech = ReplySpeechController(this, { voice }) { fail("Unexpected error") }
        val first = mutableListOf<String?>()
        val observer = backgroundScope.launch { speech.activeId.toList(first) }
        runCurrent()
        speech.toggle("a", "first")
        runCurrent()
        observer.cancel()
        speech.toggle("b", "second")
        runCurrent()

        val next = mutableListOf<String?>()
        backgroundScope.launch { speech.activeId.toList(next) }
        runCurrent()
        voice.results.first().complete(false)
        runCurrent()
        assertEquals(listOf(null, "a"), first)
        assertEquals(listOf("b"), next)
        assertEquals(listOf("first", "second"), voice.chunks)
        voice.results.last().complete(true)
        runCurrent()
        assertEquals(listOf("b", null), next)
        speech.dispose()
    }

    @Test fun stopBeforeDispatchOrBetweenChunksNeverStartsTheNextUtterance() = runTest {
        val voice = Voice(maxLength = 2).apply { ready.complete(true) }
        var created = 0
        val speech = ReplySpeechController(this, { created++; voice }) { fail("Unexpected error") }
        speech.toggle("a", "cancel")
        speech.toggle("a", "cancel")
        runCurrent()
        assertNull(speech.activeId.value)
        assertEquals(0, created)
        speech.toggle("a", "开始结束")
        runCurrent()
        voice.results.single().complete(true)
        speech.toggle("a", "开始结束")
        runCurrent()
        assertEquals(listOf("开始"), voice.chunks)
        assertNull(speech.activeId.value)
        speech.dispose()
    }

    @Test fun readsLongRepliesSequentiallyWithoutCuttingEmojiOrDroppingTheEnd() = runTest {
        val voice = Voice(maxLength = 5).apply { ready.complete(true) }
        val speech = ReplySpeechController(this, { voice }) { fail("Unexpected error") }
        val text = "早上好。abcd🚙天气晴。"
        speech.toggle("reply", text)
        runCurrent()
        val expected = listOf("早上好。", "abcd", "🚙天气晴", "。")
        expected.forEachIndexed { index, chunk ->
            assertEquals("reply", speech.activeId.value)
            assertEquals(index + 1, voice.chunks.size)
            assertEquals(chunk, voice.chunks.last())
            voice.results.last().complete(true)
            runCurrent()
        }
        assertEquals(text, voice.chunks.joinToString(""))
        assertNull(speech.activeId.value)
        speech.dispose()
        assertEquals(listOf("stop", "shutdown"), voice.cleanup)
    }

    @Test fun lifecycleReleasesDuringInitAndPlaybackAndResumeDoesNotAutoplay() = runTest {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val voices = mutableListOf<Voice>()
        val speech = ReplySpeechController(this, { Voice().also { voices += it } }) { fail("Unexpected error") }
        owner.lifecycle.addObserver(speech)
        speech.toggle("a", "pending")
        runCurrent()
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        voices.single().ready.complete(true)
        speech.toggle("b", "background")
        runCurrent()
        assertTrue(voices.single().chunks.isEmpty())
        assertEquals(listOf("stop", "shutdown"), voices.single().cleanup)
        assertNull(speech.activeId.value)
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        runCurrent()
        assertEquals(1, voices.size)
        speech.toggle("a", "fresh")
        runCurrent()
        val fresh = voices.last()
        fresh.ready.complete(true)
        runCurrent()
        assertEquals(listOf("fresh"), fresh.chunks)
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        fresh.results.single().complete(false)
        speech.dispose()
        speech.toggle("b", "after disposal")
        runCurrent()
        assertEquals(2, voices.size)
        assertEquals(listOf("stop", "shutdown"), fresh.cleanup)
        assertNull(speech.activeId.value)
    }

    @Test fun carFocusDenialKeepsReadyEngineForRetryAndOnlyEngineErrorsRequireShutdown() = runTest {
        val voice = Voice().apply { ready.complete(true) }
        val focus = TestAudioFocus().apply { grant = false }
        val notices = mutableListOf<Int>()
        var created = 0
        val speech = ReplySpeechController(this, { created++; voice }, focus.manager) { notices += it }
        speech.toggle("a", "暂时无法播报")
        runCurrent()
        assertNull(speech.activeId.value)
        assertEquals(listOf(R.string.car_focus_unavailable), notices)
        assertTrue(voice.chunks.isEmpty())
        assertTrue(voice.cleanup.isEmpty())
        assertEquals(1, focus.abandons)

        focus.grant = true
        focus.loseImmediately = true
        speech.toggle("a", "立即失焦")
        runCurrent()
        assertNull(speech.activeId.value)
        assertEquals(1, notices.size)
        assertEquals(2, focus.abandons)
        focus.loseImmediately = false
        speech.toggle("a", "再次播报")
        runCurrent()
        assertEquals(1, created)
        assertEquals(listOf("再次播报"), voice.chunks)
        voice.results.single().complete(false)
        runCurrent()
        assertEquals(listOf(R.string.car_focus_unavailable, R.string.reply_speech_unavailable), notices)
        assertEquals(3, focus.abandons)
        assertEquals(1, voice.cleanup.count { it == "shutdown" })
        speech.dispose()
    }

    @Test fun missingEngineTimeoutRejectedSpeechAndExceptionsClearStateAndAllowRetry() = runTest {
        var errors = 0
        var next: Voice? = null
        val speech = ReplySpeechController(this, { checkNotNull(next) }) { errors++ }
        speech.toggle("a", "no engine")
        runCurrent()
        assertNull(speech.activeId.value)
        assertEquals(1, errors)
        val failedInit = Voice().apply { ready.complete(false) }
        val timeout = Voice()
        val rejected = Voice(maxLength = 2).apply { ready.complete(true) }
        val broken = Voice().apply { ready.complete(true); this.broken = true }
        val badLimit = Voice(maxLength = 0).apply { ready.complete(true) }
        listOf(failedInit, timeout, rejected, broken, badLimit).forEachIndexed { index, voice ->
            next = voice
            speech.toggle("a", "long reply")
            runCurrent()
            if (voice === rejected) voice.results.single().complete(false)
            advanceUntilIdle()
            assertNull(speech.activeId.value)
            assertEquals(index + 2, errors)
            assertEquals(listOf("stop", "shutdown"), voice.cleanup)
        }
        timeout.ready.complete(true)
        runCurrent()
        assertTrue(timeout.chunks.isEmpty())
        assertEquals(listOf("lo"), rejected.chunks)
        val working = Voice().apply { ready.complete(true) }
        next = working
        speech.toggle("a", "retry")
        runCurrent()
        assertEquals(listOf("retry"), working.chunks)
        speech.dispose()
        working.results.single().complete(false)
        runCurrent()
        assertNull(speech.activeId.value)
        assertEquals(6, errors)
        assertEquals(listOf("stop", "shutdown"), working.cleanup)
    }
}
