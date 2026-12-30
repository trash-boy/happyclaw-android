package io.happyclaw.android

import android.view.KeyEvent
import io.happyclaw.kit.AudioTranscribeResponse
import io.happyclaw.kit.ChatMessage
import io.happyclaw.kit.HappyClawSocketEvent as Event
import io.happyclaw.kit.StreamEventPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CarIntercomControllerTest {
    @get:Rule val folder = TemporaryFolder()

    private class Voice : ReplySpeechEngine {
        override val maxLength = 4000
        var stops = 0
        var releases = 0
        val chunks = mutableListOf<String>()
        val finished = CompletableDeferred<Boolean>()
        override suspend fun awaitReady() = true
        override suspend fun speak(text: String): Boolean {
            chunks += text
            return finished.await()
        }
        override fun stop() { stops++ }
        override fun shutdown() { releases++ }
    }

    private inner class Fixture(scope: TestScope, owner: CoroutineScope = scope) {
        val api = CarDictationTest.DictationFakeService()
        var state = AppState(data = StateSnapshot(selectedWorkspaceJid = "ws", selectedSessionId = "s1"))
        val target = requireNotNull(state.composerKey())
        // Match AppStore's supervision so a failed upload reaches the awaiting dictation controller.
        private val storeScope = scope + SupervisorJob(scope.backgroundScope.coroutineContext.job)
        val store = WorkflowStore({ api }, { storeScope }, { state }, { state = it(state) }, {})
        val voice = Voice()
        val mic = TestAudioFocus()
        val playback = TestAudioFocus()
        val notices = mutableListOf<Int>()
        val speech = ReplySpeechController(owner, { voice }, playback.manager) { notices += it }
        val recorder = CarDictationTest.FakeCarAudioRecorder(folder.newFile().apply { writeBytes(ByteArray(3200)) })
        val buttons = mutableListOf<() -> Unit>()
        val playbackStates = mutableListOf<Boolean>()
        lateinit var transport: (IntercomMediaCommand) -> Unit
        var releases = 0
        var permission = true
        var prompts = 0
        val controller = CarIntercomController(store, target, owner, speech, recorder, mic.manager,
            { permission }, { prompts++ }, { notices += it }, { dispatch ->
                transport = dispatch
                buttons += { dispatch(IntercomMediaCommand.Toggle) }
                object : IntercomWindow {
                    override fun setPlaying(playing: Boolean) { playbackStates += playing }
                    override fun close() { releases++ }
                }
            }, StandardTestDispatcher(scope.testScheduler))
        fun enter() = controller.setActive(true)
        fun reply(text: String = "完整回复", run: String = "r1") = store.handle(Event.AgentReply(target, text, run))
    }

    @Test fun sendOnlyTranscriptThenReadLiveFinalOnceAndReleaseBeforeUploadAndAfterSpeech() = runTest {
        val f = Fixture(this)
        f.store.draft("保留草稿")
        f.api.beforeTranscribe = { assertEquals(1, f.mic.abandons) }
        f.api.transcribeResponse = AudioTranscribeResponse(text = "  我的提问  ")
        f.enter()
        f.enter()
        val toggle = f.buttons.single()
        toggle()
        assertEquals(CarDictationPhase.Recording, f.controller.recording.value.phase)
        assertEquals(1, f.mic.callbacks.size)
        toggle()
        toggle() // Repeated tap during finalization cannot re-enter capture.
        runCurrent()
        assertEquals(1, f.api.sendCalls)
        assertEquals("保留草稿", f.state.activeChat().draft)
        assertEquals("我的提问", f.state.activeChat().messages.single().content)
        f.store.handle(Event.StreamEvent(f.target, StreamEventPayload("text_delta", text = "流式"), "r1"))
        runCurrent()
        assertEquals(IntercomCaptions("我的提问", "流式"), f.state.activeChat().intercomCaptions())
        assertTrue(f.voice.chunks.isEmpty())
        f.reply()
        f.store.handle(Event.NewMessage(f.target, ChatMessage("persisted", f.target, "assistant", "AI", "完整回复",
            "2099-01-01T00:00:00Z", true, turnId = "r1", sourceKind = "sdk_final")))
        runCurrent()
        assertEquals(listOf("完整回复"), f.voice.chunks)
        assertEquals(IntercomCaptions("我的提问", "完整回复"), f.state.activeChat().intercomCaptions())
        assertEquals(1, f.playback.callbacks.size)
        f.voice.finished.complete(true)
        runCurrent()
        assertNull(f.controller.speaking.value)
        assertEquals(1, f.playback.abandons)
        f.controller.close()
        assertEquals(1, f.releases)
        assertEquals(1, f.voice.releases)
    }

    @Test fun bothInterruptAndTalkStopSpeechBeforeRecordingAndExitDiscardsCapture() = runTest {
        for (interrupt in listOf(true, false)) {
            val f = Fixture(this)
            f.enter()
            f.reply()
            runCurrent()
            assertNotNull(f.controller.speaking.value)
            if (interrupt) f.controller.interrupt() else f.controller.toggle()
            assertEquals(1, f.voice.stops)
            assertEquals(1, f.playback.abandons)
            assertEquals(CarDictationPhase.Recording, f.controller.recording.value.phase)
            f.voice.finished.complete(true)
            f.reply("收音中不播报", "r2")
            runCurrent()
            assertEquals(1, f.voice.chunks.size)
            f.controller.close()
            f.controller.close()
            f.buttons.single()()
            f.enter()
            assertEquals(1, f.recorder.startCalls)
            assertTrue(f.recorder.lastSession!!.cancelled)
            assertEquals(1, f.mic.abandons)
            assertEquals(1, f.releases)
            assertNull(f.api.lastAudioBytes)
        }
    }

    @Test fun focusDenialLossAndRecorderFailureDoNotSubmitOrResume() = runTest {
        val f = Fixture(this)
        f.enter()
        f.mic.grant = false
        f.controller.toggle()
        assertEquals(0, f.recorder.startCalls)
        assertEquals(R.string.car_focus_unavailable, f.notices.single())
        f.mic.grant = true
        f.recorder.startError = SecurityException()
        f.controller.toggle()
        assertEquals(2, f.mic.abandons)
        f.recorder.startError = null
        f.controller.toggle()
        f.mic.callbacks.last()(AUDIOFOCUS_LOSS_TRANSIENT)
        f.mic.callbacks.last()(AUDIOFOCUS_GAIN)
        assertTrue(f.recorder.lastSession!!.cancelled)
        assertEquals(3, f.mic.abandons)
        assertNull(f.api.lastAudioBytes)
        assertEquals(CarDictationPhase.Idle, f.controller.recording.value.phase)
        f.playback.grant = false
        f.reply()
        runCurrent()
        assertTrue(f.voice.chunks.isEmpty())
        assertNull(f.controller.speaking.value)
        assertEquals(R.string.car_focus_unavailable, f.notices.last())
        assertEquals(0, f.voice.releases)
        f.playback.grant = true
        f.reply("第二次", "r2")
        runCurrent()
        f.playback.callbacks.last()(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertNull(f.controller.speaking.value)
        assertEquals(2, f.playback.abandons)
        assertEquals(0, f.api.sendCalls)
        f.controller.close()
    }

    @Test fun historyOtherSessionsErrorsAndInterruptedMessagesStaySilentAndWindowLossReleasesSpeech() = runTest {
        val f = Fixture(this)
        f.reply("历史")
        f.enter()
        f.store.handle(Event.AgentReply("other", "别的会话", null))
        f.store.handle(Event.NewMessage(f.target, ChatMessage("partial", f.target, "assistant", "AI", "中断",
            "2026-01-01T00:00:00Z", true, sourceKind = "interrupt_partial")))
        f.store.handle(Event.StreamEvent(f.target, StreamEventPayload("text_delta", text = "失败")))
        f.store.handle(Event.AgentError(f.target, "error"))
        f.reply(" ", "blank")
        runCurrent()
        assertTrue(f.voice.chunks.isEmpty())
        f.store.handle(Event.NewMessage(f.target, ChatMessage("final", f.target, "assistant", "AI", "新消息",
            "2026-01-01T00:00:01Z", true, sourceKind = "sdk_final")))
        runCurrent()
        assertEquals(listOf("新消息"), f.voice.chunks)
        f.controller.setActive(false)
        f.buttons.single()()
        f.reply("失焦期间", "r3")
        f.enter()
        runCurrent()
        assertEquals(1, f.voice.chunks.size)
        assertEquals(0, f.recorder.startCalls)
        assertEquals(1, f.playback.abandons)
        assertEquals(1, f.releases)
        f.controller.close()
        assertEquals(2, f.releases)
    }

    @Test fun commandsFromReleasedSessionCannotOpenStopOrSubmitAfterReactivation() = runTest {
        val f = Fixture(this)
        f.enter()
        val old = f.transport
        f.controller.setActive(false)
        f.enter()
        old(IntercomMediaCommand.Play)
        assertEquals(0, f.recorder.startCalls)
        f.transport(IntercomMediaCommand.Toggle)
        old(IntercomMediaCommand.Pause)
        old(IntercomMediaCommand.Toggle)
        runCurrent()
        assertEquals(CarDictationPhase.Recording, f.controller.recording.value.phase)
        assertEquals(1, f.recorder.startCalls)
        assertNull(f.api.lastAudioBytes)
        f.controller.close()
        assertEquals(2, f.releases)
    }

    @Test fun cancellingRecorderStartOrFinalizationDropsDeferredSpeechAndAllowsRetry() = runTest {
        val f = Fixture(this)
        f.enter()
        f.recorder.startError = CancellationException("cancel start")
        assertThrows(CancellationException::class.java) { f.controller.toggle() }
        assertEquals(CarDictationPhase.Idle, f.controller.recording.value.phase)
        assertEquals(1, f.mic.abandons)
        f.recorder.startError = null
        f.controller.toggle()
        f.recorder.lastSession!!.beforeFinalize = { throw CancellationException("cancel finalize") }
        f.reply()
        f.controller.toggle()
        runCurrent()
        assertTrue(f.recorder.lastSession!!.cancelled)
        assertFalse(f.recorder.nextFile!!.exists())
        assertEquals(2, f.mic.abandons)
        assertEquals(CarDictationPhase.Idle, f.controller.recording.value.phase)
        assertTrue(f.notices.isEmpty())
        assertTrue(f.voice.chunks.isEmpty())
        assertNull(f.api.lastAudioBytes)
        f.controller.close()
    }

    @Test fun cancellingOwnerCleansUpWindowCaptureAndNativePlaybackWithoutExplicitClose() = runTest {
        for (record in listOf(true, false)) {
            val owner = this + SupervisorJob(coroutineContext.job)
            val f = Fixture(this, owner)
            f.enter()
            if (record) f.controller.toggle() else f.reply()
            runCurrent()
            owner.cancel()
            runCurrent()
            f.enter()
            f.buttons.single()()
            assertEquals(1, f.releases)
            assertEquals(CarDictationPhase.Idle, f.controller.recording.value.phase)
            assertNull(f.controller.speaking.value)
            assertNull(f.api.lastAudioBytes)
            if (record) {
                assertTrue(f.recorder.lastSession!!.cancelled)
                assertEquals(1, f.mic.abandons)
            } else {
                assertEquals(1, f.voice.releases)
                assertEquals(1, f.playback.abandons)
            }
        }
    }

    @Test fun permissionResultWaitsForWindowAndLateOrDeniedResultsNeverStart() = runTest {
        val f = Fixture(this)
        f.permission = false
        f.enter()
        f.controller.toggle()
        f.controller.toggle()
        assertEquals(1, f.prompts)
        f.controller.permissionResult(false)
        assertEquals(R.string.intercom_permission_denied, f.notices.single())
        f.controller.toggle()
        f.controller.setActive(false)
        f.controller.permissionResult(true)
        assertEquals(0, f.recorder.startCalls)
        f.enter()
        assertEquals(1, f.recorder.startCalls)
        f.controller.setActive(false)
        assertEquals(1, f.mic.abandons)
        f.enter()
        f.controller.toggle()
        f.controller.close()
        f.controller.permissionResult(true)
        assertEquals(1, f.recorder.startCalls)
    }

    @Test fun sessionChangesExitDuringUploadAndBlankTranscriptsPreventSending() = runTest {
        for (case in listOf("switch", "close", "empty", "reset")) {
            val f = Fixture(this)
            f.enter()
            f.api.beforeTranscribe = {
                when (case) {
                    "switch" -> f.state = f.state.copy(data = f.state.data.copy(selectedSessionId = "s2"))
                    "reset" -> f.store.reset()
                    "close" -> awaitCancellation()
                    "empty" -> f.api.transcribeResponse = AudioTranscribeResponse(text = "  ")
                }
            }
            f.controller.toggle()
            f.controller.toggle()
            runCurrent()
            f.controller.close()
            runCurrent()
            assertEquals(0, f.api.sendCalls)
            assertEquals(1, f.mic.abandons)
            assertNull(f.controller.question.value)
        }
    }

    @Test fun completingStreamReadsFinalTextAndMissingTtsCallbackCannotHoldFocusIndefinitely() = runTest {
        val f = Fixture(this)
        f.enter()
        f.store.handle(Event.RunStarted(f.target, "r1"))
        f.store.handle(Event.StreamEvent(f.target, StreamEventPayload("text_delta", text = "最终结果"), "r1"))
        f.store.handle(Event.RunFinished(f.target, "r1"))
        runCurrent()
        assertEquals(listOf("最终结果"), f.voice.chunks)
        advanceTimeBy(20_000L)
        runCurrent()
        assertNull(f.controller.speaking.value)
        assertEquals(1, f.playback.abandons)
        assertEquals(1, f.voice.releases)
        f.controller.close()
    }

    @Test fun closingDuringSpeechReleasesPlayerAndIgnoresQueuedSystemCallbacks() = runTest {
        val f = Fixture(this)
        f.enter()
        f.reply()
        runCurrent()
        f.controller.close()
        f.playback.callbacks.single()(AUDIOFOCUS_LOSS)
        f.buttons.single()()
        f.voice.finished.complete(true)
        runCurrent()
        assertNull(f.controller.speaking.value)
        assertEquals(1, f.playback.abandons)
        assertEquals(1, f.voice.releases)
        assertEquals(1, f.releases)
        assertEquals(0, f.recorder.startCalls)
    }

    @Test fun pauseNeverStartsOrSendsAndRepeatedTransportCommandsAreIdempotent() = runTest {
        val f = Fixture(this)
        f.enter()
        repeat(2) { f.transport(IntercomMediaCommand.Pause) }
        runCurrent()
        assertEquals(0, f.recorder.startCalls)
        assertEquals(listOf(false), f.playbackStates)
        repeat(2) { f.transport(IntercomMediaCommand.Play) }
        runCurrent()
        assertEquals(1, f.recorder.startCalls)
        assertTrue(f.playbackStates.last())
        repeat(2) { f.transport(IntercomMediaCommand.Pause) }
        advanceTimeBy(61_000)
        assertTrue(f.recorder.lastSession!!.cancelled)
        assertFalse(f.playbackStates.last())
        assertEquals(1, f.mic.abandons)
        assertNull(f.api.lastAudioBytes)
        assertEquals(0, f.api.sendCalls)
        f.reply()
        runCurrent()
        assertTrue(f.playbackStates.last())
        f.transport(IntercomMediaCommand.Play)
        assertNotNull(f.controller.speaking.value)
        f.transport(intercomKeyCommand(KeyEvent.KEYCODE_MEDIA_PAUSE))
        runCurrent()
        assertFalse(f.playbackStates.last())
        assertEquals(1, f.playback.abandons)
        assertEquals(1, f.recorder.startCalls)
        f.permission = false
        f.transport(intercomKeyCommand(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals(1, f.prompts)
        f.transport(IntercomMediaCommand.Pause)
        f.controller.permissionResult(true)
        assertEquals(1, f.recorder.startCalls)
        f.controller.close()
        f.transport(IntercomMediaCommand.Play)
        assertEquals(1, f.prompts)
    }

    @Test fun liveFinalWaitsForTranscriptionAndOnlyPlaysIfTheTurnIsStillCurrent() = runTest {
        for (outcome in listOf("empty", "error", "submitted", "deactivated", "closed", "switched", "paused")) {
            val f = Fixture(this)
            val finish = CompletableDeferred<Unit>()
            f.api.beforeTranscribe = { finish.await() }
            f.enter()
            f.controller.toggle()
            f.controller.toggle()
            runCurrent()
            assertNotNull(f.api.lastAudioBytes)
            f.reply("上一轮的回答", "previous")
            runCurrent()
            assertTrue(f.voice.chunks.isEmpty())
            assertNull(f.controller.speaking.value)
            when (outcome) {
                "empty" -> f.api.transcribeResponse = AudioTranscribeResponse(text = "  ")
                "error" -> f.api.transcribeError = IllegalStateException()
                "deactivated" -> { f.controller.setActive(false); f.enter() }
                "closed" -> f.controller.close()
                "switched" -> f.state = f.state.copy(data = f.state.data.copy(selectedSessionId = "s2"))
                "paused" -> f.transport(IntercomMediaCommand.Pause)
            }
            finish.complete(Unit)
            runCurrent()
            val expected = if (outcome == "empty" || outcome == "error") listOf("上一轮的回答") else emptyList()
            assertEquals(outcome, expected, f.voice.chunks)
            assertEquals(outcome, if (outcome == "submitted") 1 else 0, f.api.sendCalls)
            assertEquals(CarDictationPhase.Idle, f.controller.recording.value.phase)
            f.controller.close()
        }
    }

    @Test fun focusLossDiscardsDeferredSpeechAndPermissionDenialReturnsToIdle() = runTest {
        val f = Fixture(this)
        f.enter()
        f.controller.toggle()
        f.reply("被打断的回复")
        f.mic.callbacks.single()(AUDIOFOCUS_LOSS)
        runCurrent()
        assertEquals(CarDictationPhase.Idle, f.controller.recording.value.phase)
        assertTrue(f.playback.callbacks.isEmpty())
        f.permission = false
        f.controller.toggle()
        f.controller.permissionResult(false)
        runCurrent()
        assertTrue(f.voice.chunks.isEmpty())
        f.controller.toggle()
        f.reply("新的回复", "r2")
        runCurrent()
        assertTrue(f.voice.chunks.isEmpty())
        f.controller.permissionResult(false)
        runCurrent()
        assertEquals(listOf("新的回复"), f.voice.chunks)
        f.controller.close()
    }

    @Test fun unrelatedBurstCannotDropTargetFinalOrReplayInactiveHistory() = runTest {
        val f = Fixture(this)
        f.enter()
        repeat(32) { f.store.handle(Event.AgentReply("other-$it", "其他会话", "run-$it")) }
        f.reply()
        runCurrent()
        assertEquals(listOf("完整回复"), f.voice.chunks)
        f.controller.setActive(false)
        f.reply("失焦期间", "inactive")
        f.enter()
        runCurrent()
        assertEquals(listOf("完整回复"), f.voice.chunks)
        f.controller.close()
    }

    private fun Fixture.press(code: Int) {
        assertTrue(controller.mediaKey(code, KeyEvent.ACTION_DOWN, 0))
        assertTrue(controller.mediaKey(code, KeyEvent.ACTION_DOWN, 1))
        assertTrue(controller.mediaKey(code, KeyEvent.ACTION_UP, 0))
    }

    @Test fun dedicatedPlayPreservesSpeechAndRepeatedPlayNeverSubmitsRecording() = runTest {
        val f = Fixture(this)
        f.api.transcribeResponse = AudioTranscribeResponse(text = "未确认的录音")
        assertFalse(f.controller.mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_DOWN, 0))
        f.enter()
        f.reply()
        runCurrent()
        f.press(KeyEvent.KEYCODE_MEDIA_PLAY)
        runCurrent()
        assertNotNull(f.controller.speaking.value)
        assertEquals(0, f.voice.stops)
        assertEquals(0, f.recorder.startCalls)
        f.press(KeyEvent.KEYCODE_MEDIA_PAUSE)
        assertNull(f.controller.speaking.value)
        assertEquals(1, f.playback.abandons)
        f.press(KeyEvent.KEYCODE_MEDIA_PLAY)
        advanceTimeBy(1500)
        f.press(KeyEvent.KEYCODE_MEDIA_PLAY)
        runCurrent()
        assertEquals(CarDictationPhase.Recording, f.controller.recording.value.phase)
        assertEquals(1, f.recorder.startCalls)
        assertEquals(0, f.mic.abandons)
        f.press(KeyEvent.KEYCODE_MEDIA_PAUSE)
        runCurrent()
        assertTrue(f.recorder.lastSession!!.cancelled)
        assertNull(f.api.lastAudioBytes)
        assertEquals(0, f.api.sendCalls)
        f.controller.close()
        assertFalse(f.controller.mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_DOWN, 0))
        assertEquals(1, f.recorder.startCalls)
    }

    @Test fun combinedAndHeadsetKeysInterruptThenSendOnlyOnTheNextPress() = runTest {
        for (key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)) {
            val f = Fixture(this)
            f.api.transcribeResponse = AudioTranscribeResponse(text = "发送一次")
            f.enter()
            f.reply()
            runCurrent()
            f.press(key)
            runCurrent()
            assertEquals(1, f.voice.stops)
            assertEquals(CarDictationPhase.Recording, f.controller.recording.value.phase)
            assertNull(f.api.lastAudioBytes)
            f.press(key)
            runCurrent()
            assertEquals(1, f.recorder.startCalls)
            assertEquals(1, f.api.sendCalls)
            assertEquals(CarDictationPhase.Idle, f.controller.recording.value.phase)
            f.controller.close()
        }
    }

    @Test fun bothMediaRoutesConsumeReleaseAndRepeatsWithoutRedispatching() {
        val commands = mutableListOf<IntercomMediaCommand>()
        fun handle(key: Int, action: Int, repeat: Int = 0) = dispatchIntercomMediaKey(key, action, repeat) { commands += it }
        for (key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)) {
            assertTrue(handle(key, KeyEvent.ACTION_DOWN))
            assertTrue(handle(key, KeyEvent.ACTION_DOWN, 3))
            assertTrue(handle(key, KeyEvent.ACTION_UP))
        }
        assertFalse(handle(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN))
        assertFalse(handle(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_UP))
        assertEquals(listOf(IntercomMediaCommand.Play, IntercomMediaCommand.Pause,
            IntercomMediaCommand.Toggle, IntercomMediaCommand.Toggle), commands)
    }

    @Test fun mediaKeysAcceptOnlyInitialDownAndIgnoreUnrelatedKeys() {
        for (key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK)) {
            assertTrue(intercomMediaKey(key, KeyEvent.ACTION_DOWN, 0))
            assertFalse(intercomMediaKey(key, KeyEvent.ACTION_UP, 0))
            assertFalse(intercomMediaKey(key, KeyEvent.ACTION_DOWN, 1))
        }
        assertFalse(intercomMediaKey(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0))
        assertEquals(IntercomCaptions(), ChatSessionState().intercomCaptions())
    }
}
