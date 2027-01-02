package io.happyclaw.android

import android.app.Activity
import io.happyclaw.kit.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarIntercomTest {
    private val ws = "web:main"
    private val key = "$ws#agent:s1"
    private inner class Harness(scope: CoroutineScope) {
        var app = AppState(data = StateSnapshot(selectedWorkspaceJid = ws, selectedSessionId = "s1"))
        val sent = mutableListOf<String>()
        val spoken = mutableListOf<String>()
        var response: suspend () -> MessageCreateResponse = {
            MessageCreateResponse(messageId = "u1", disposition = "started", runId = "run")
        }
        private val api = object : AppService by CarDictationTest.DictationFakeService() {
            override suspend fun send(ws: String, sid: String, text: String, images: List<OutgoingImageAttachment>,
                mode: FollowUpMode, clientId: String): MessageCreateResponse {
                sent += text
                return response()
            }
        }
        val store = WorkflowStore({ api }, { scope }, { app }, { app = it(app) }, {})
        val audio = CarAudioCoordinator(WindowPolicyCoordinator(CarRestSessionTest.Window())) {
            object : BriefingAudioFocus {
                override fun request(onLoss: () -> Unit) = true
                override fun abandon() {}
            }
        }
        val speech = ReplySpeechController(scope, {
            object : ReplySpeechEngine {
                override val maxLength = 4000
                override suspend fun awaitReady() = true
                override suspend fun speak(text: String): Boolean { spoken += text; awaitCancellation() }
                override fun stop() {}
                override fun shutdown() {}
            }
        }, audio.channel(CarAudioCoordinator.Session.ReplyReading)) { fail() }
        val intercom = CarIntercom(store, scope, audio)
        val mic = CarDictationSessionController(store, CarDictationTest.FakeCarAudioRecorder(), scope,
            { app.composerKey() }, { "zh" }, { fail() }, { fail() }, { fail(it) }, audio = audio, intercom = intercom)
        fun update() = intercom.update(app.composerKey(), speech)
        fun result() = store.handle(HappyClawSocketEvent.AgentReply(app.composerKey()!!, "**晴天**。适合出行。", "run"))
    }

    @Test fun systemTranscriptReadsTheMatchingFinalOnlyOnceAndMicInterruptsBeforePreflight() = runTest {
        val h = Harness(backgroundScope)
        h.mic.onVoiceInputTriggered(true, false, { target, epoch ->
            h.mic.onSystemSpeechResult(target, epoch, Activity.RESULT_OK, " 天气 ") { fail() }
        }, { _, _ -> fail() }, true)
        advanceTimeBy(2500); runCurrent()
        assertEquals(listOf("天气"), h.sent)
        h.store.handle(HappyClawSocketEvent.StreamEvent(key, StreamEventPayload("text_delta", "部分")))
        h.update(); runCurrent()
        assertTrue(h.spoken.isEmpty())
        h.result(); h.update(); h.update(); runCurrent()
        assertEquals(listOf("晴天。 适合出行。"), h.spoken)
        assertEquals(CarAudioCoordinator.Session.ReplyReading, h.audio.active)
        h.mic.onVoiceInputTriggered(false, true, { _, _ -> fail() }, { _, _ ->
            assertNull(h.audio.active)
            assertNull(h.speech.activeId.value)
        })
        h.result(); h.update(); runCurrent()
        assertEquals(1, h.spoken.size)
    }

    @Test fun emptyCancelReentryOfflineAndSwitchAwayAndBackCannotDispatchStaleText() = runTest {
        for (action in listOf("cancel", "reentry", "offline", "switch", "reset", "pause", "audio")) {
            val h = Harness(backgroundScope)
            val first = h.intercom.input(key)
            assertFalse(first("  "))
            assertTrue(first("旧句"))
            assertFalse(first("重复"))
            advanceTimeBy(2499)
            when (action) {
                "cancel" -> h.intercom.cancel()
                "reentry" -> assertTrue(h.intercom.input(key)("新句"))
                "offline" -> h.app = h.app.copy(offline = true)
                "switch" -> for (id in listOf("s2", "s1")) h.app = h.app.withSessionData(h.app.data.copy(selectedSessionId = id))
                "reset" -> h.store.reset()
                "pause" -> h.mic.onHostLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_PAUSE)
                "audio" -> h.audio.interrupt()
            }
            advanceTimeBy(1); runCurrent()
            assertTrue(action, h.sent.isEmpty())
            assertFalse(first("过期"))
            if (action == "reentry") {
                advanceTimeBy(2500); runCurrent()
                assertEquals(listOf("新句"), h.sent)
            } else assertEquals(action, IntercomState.Idle, h.intercom.state.value)
        }
    }

    @Test fun failedRejectedAndCancelledRequestsDisarmSpeech() = runTest {
        for (action in listOf("error", "reject", "cancel", "noId")) {
            val h = Harness(backgroundScope)
            h.response = {
                when (action) {
                    "error" -> throw IOException()
                    "reject" -> MessageCreateResponse(success = false)
                    "cancel" -> throw CancellationException()
                    else -> MessageCreateResponse(success = true)
                }
            }
            h.intercom.input(key)("测试")
            advanceTimeBy(2500); runCurrent()
            h.result(); h.update(); runCurrent()
            assertEquals(IntercomState.Idle, h.intercom.state.value)
            assertFalse(h.app.activeChat().sending)
            assertTrue(h.spoken.isEmpty())
        }
    }

    @Test fun unrelatedOrInterruptedRepliesAndLateHttpAfterStopStaySilent() = runTest {
        for (action in listOf("wrong", "partial", "automation", "stop", "switch", "newAudio", "late")) {
            val h = Harness(backgroundScope)
            val gate = CompletableDeferred<Unit>()
            h.response = { gate.await(); MessageCreateResponse(messageId = "u1", runId = "run") }
            h.intercom.input(key)("测试")
            advanceTimeBy(2500); runCurrent()
            when (action) {
                "stop" -> h.intercom.interrupt()
                "switch" -> h.app = h.app.withSessionData(h.app.data.copy(selectedSessionId = "s2"))
                "newAudio" -> h.audio.interrupt()
            }
            val message = ChatMessage("m", key, "assistant", "助手", "结果", "2026-02-01T10:00:00Z", true,
                turnId = if (action == "wrong") "other" else "run",
                sourceKind = when (action) {
                    "partial" -> "interrupt_partial"
                    "automation" -> "scheduled_task_result"
                    else -> "sdk_final"
                })
            h.store.handle(HappyClawSocketEvent.NewMessage(key, message))
            gate.complete(Unit); runCurrent(); h.update(); runCurrent()
            assertEquals(action, action == "late", h.spoken.isNotEmpty())
            h.intercom.interrupt()
            assertNull(h.audio.active)
        }
    }

    @Test fun queuedReceiptCannotReadPreviousRunAndAcceptsPersistedInputIdOrReleasedRun() = runTest {
        for (turn in listOf("u1", "newRun")) {
            val h = Harness(backgroundScope)
            h.response = { MessageCreateResponse(messageId = "u1", disposition = "queued", runId = "run") }
            h.intercom.input(key)("下一句")
            advanceTimeBy(2500); runCurrent()
            h.result(); h.update(); runCurrent()
            assertTrue(h.spoken.isEmpty())
            h.store.handle(HappyClawSocketEvent.FollowUpUpdate(key, emptyList(),
                FollowUpTransition("u1", "released", "newRun", "2026-01-01T00:00:00Z")))
            h.store.handle(HappyClawSocketEvent.RunStarted(key, "newRun"))
            h.store.handle(HappyClawSocketEvent.NewMessage(key, ChatMessage("final", key, "happyclaw-agent", "助手",
                "最新结论", "2099-01-01T00:00:00Z", true, turnId = turn, sourceKind = "sdk_final")))
            h.update(); runCurrent()
            assertEquals(listOf("最新结论"), h.spoken)
        }
    }

    @Test fun stopGenerationOrManualSendDisarmsThePreviousReply() = runTest {
        for (stop in listOf(true, false)) {
            val h = Harness(backgroundScope)
            h.intercom.input(key)("第一句")
            advanceTimeBy(2500); runCurrent()
            if (stop) h.store.stop() else h.store.send("另一句")
            h.result(); h.update(); runCurrent()
            assertTrue(h.spoken.isEmpty())
            assertEquals(IntercomState.Idle, h.intercom.state.value)
        }
    }

    @Test fun firstMessageFollowsOnlyItsOwnPromotedWorkspaceDraft() = runTest {
        val h = Harness(backgroundScope)
        h.app = h.app.withSessionData(h.app.data.copy(selectedSessionId = null))
        h.intercom.input(h.app.composerKey()!!)("早上好")
        advanceTimeBy(2500); runCurrent()
        assertEquals("$ws#agent:created", h.app.composerKey())
        h.result(); h.update(); runCurrent()
        assertEquals(1, h.spoken.size)
    }
}
