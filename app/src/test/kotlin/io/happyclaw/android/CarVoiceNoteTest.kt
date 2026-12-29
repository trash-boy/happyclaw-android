package io.happyclaw.android

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.Lifecycle
import io.happyclaw.kit.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CarVoiceNoteTest {
    @get:Rule val folder = TemporaryFolder()

    private class Session(test: TestScope, file: File, demo: Boolean = false, speechEngine: CarOnDeviceSpeech? = null) {
        val speech = CarDictationTest.DictationFakeService()
        val recorder = CarDictationTest.FakeCarAudioRecorder(file)
        val messages = mutableListOf<Int>()
        val created = mutableListOf<Pair<String, WorkspaceMemoryItem>>()
        val drafts = mutableListOf<String>()
        var create: suspend (WorkspaceMemoryItem) -> WorkspaceMemoryItem = { it }
        private val api = object : AppService by speech {
            override suspend fun createMemory(ws: String, kind: MemoryKind, title: String, content: String): WorkspaceMemoryItem {
                val entry = WorkspaceMemoryItem("new-${created.size}", kind, title, content)
                created += ws to entry
                return create(entry)
            }
            override suspend fun saveMemory(ws: String, item: WorkspaceMemoryItem, title: String, content: String): WorkspaceMemoryItem =
                error("A note must never edit an existing entry")
        }
        val original = WorkspaceMemoryItem("existing", MemoryKind.fact, "Title", "Preserve me")
        var state = AppState(identity = 3, isDemo = demo, data = StateSnapshot(selectedWorkspaceJid = "ws"),
            platform = PlatformState(memories = listOf(original), memoryWorkspace = "ws"))
        var expired = false
        // Match AppStore's supervised session. The test owns its lifetime, but only the
        // controller awaiting the transcription should receive a failed async result.
        private val sessionScope = CoroutineScope(
            StandardTestDispatcher(test.testScheduler) + SupervisorJob(test.backgroundScope.coroutineContext.job)
        )
        val store = WorkflowStore({ api }, { sessionScope }, { state }, { state = it(state) }, { expired = true })
        val platform = PlatformStore({ api }, { test }, { state }, { state = it(state) }, { expired = true })
        val controller = CarDictationSessionController(store, recorder, test, { state.composerKey() }, { "zh" },
            {}, { messages += it }, { fail(it) }, ioDispatcher = StandardTestDispatcher(test.testScheduler),
            saveNote = { transcript -> platform.saveVoiceNote("ws", 3, transcript) { drafts += it } },
            offlineSpeech = speechEngine)
        val ui get() = controller.uiState.value

        fun start() {
            controller.requestRecording(requireNotNull(state.composerKey()), store.generation)
            controller.onDialogFocusChanged(true)
        }
    }

    private fun audio() = folder.newFile().apply { writeBytes(Pcm16WavCodec.encodeWav(ByteArray(3_200) { 1 })) }

    @Test fun manualFinishWaitsFiveVisibleSecondsAndCreatesOnceWithoutTouchingChat() = runTest {
        val file = audio()
        val h = Session(this, file)
        h.store.draft("已有草稿")
        h.speech.transcribeResponse = AudioTranscribeResponse(text = "  明天开会\n带上资料  ")
        h.start()
        h.start()
        assertEquals(1, h.recorder.startCalls)
        assertTrue(h.ui.voiceNote)
        assertEquals(CarDictationPhase.Recording, h.ui.phase)
        h.controller.stopAndTranscribe()
        assertEquals(CarDictationPhase.Transcribing, h.ui.phase)
        runCurrent()
        assertFalse(file.exists())
        assertEquals(CarDictationPhase.Confirming, h.ui.phase)
        assertEquals("明天开会\n带上资料", h.ui.transcript)
        assertEquals(5, h.ui.remainingSeconds)
        advanceTimeBy(6_000)
        assertTrue(h.created.isEmpty())
        h.controller.onConfirmationShown()
        h.controller.onConfirmationShown()
        h.recorder.lastOnMaxDuration()
        for (remaining in 4 downTo 1) {
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(remaining, h.ui.remainingSeconds)
        }
        advanceTimeBy(999)
        assertTrue(h.created.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        h.controller.saveNow()
        assertEquals(CarDictationUiState(), h.ui)
        val (ws, entry) = h.created.single()
        assertEquals("ws", ws)
        assertEquals("明天开会", entry.title)
        assertEquals("明天开会\n带上资料", entry.content)
        assertEquals(listOf(entry, h.original), h.state.platform.memories)
        assertEquals(R.string.car_note_saved, h.state.banner?.resource)
        assertTrue(h.drafts.isEmpty())
        assertEquals("已有草稿", h.state.activeChat().draft)
        assertEquals(0, h.speech.sendCalls)
    }

    @Test fun autoStopAndSaveNowDuringLastTickAreSingleShotEvenWhileWriteSuspends() = runTest {
        val file = audio()
        val h = Session(this, file)
        val gate = CompletableDeferred<Unit>()
        h.create = { gate.await(); it }
        h.start()
        h.controller.saveNow()
        advanceTimeBy(60_000)
        runCurrent()
        assertFalse(file.exists())
        assertEquals(CarDictationPhase.Confirming, h.ui.phase)
        h.controller.onConfirmationShown()
        advanceTimeBy(4_999)
        assertTrue(h.created.isEmpty())
        h.controller.saveNow()
        h.controller.saveNow()
        assertEquals(1, h.created.size)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, h.created.size)
        assertEquals(2, h.state.platform.memories.size)
    }

    @Test fun cancelRecordingUploadOrLastMillisecondAndFocusLossNeverSave() = runTest {
        for (stop in listOf("record", "upload", "undo", "focus", "pause", "workspace", "account")) {
            val file = audio()
            val h = Session(this, file)
            val gate = CompletableDeferred<Unit>()
            if (stop == "upload") h.speech.beforeTranscribe = { withContext(NonCancellable) { gate.await() } }
            h.start()
            if (stop != "record") {
                h.controller.stopAndTranscribe()
                runCurrent()
                assertFalse(file.exists())
                if (stop != "upload") {
                    assertEquals(CarDictationPhase.Confirming, h.ui.phase)
                    h.controller.onConfirmationShown()
                    advanceTimeBy(4_999)
                }
            }
            when (stop) {
                "pause" -> h.controller.onHostLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                "focus" -> h.controller.onDialogFocusChanged(false)
                "workspace" -> h.state = h.state.copy(data = StateSnapshot(selectedWorkspaceJid = "other"))
                "account" -> h.store.reset()
                else -> h.controller.cancel()
            }
            gate.complete(Unit)
            h.recorder.lastOnMaxDuration()
            advanceUntilIdle()
            assertFalse(stop, file.exists())
            assertEquals(stop, CarDictationUiState(), h.ui)
            assertTrue(stop, h.created.isEmpty() && h.drafts.isEmpty())
            assertEquals(listOf(h.original), h.state.platform.memories)
            if (stop == "record") assertNull(h.speech.lastAudioBytes)
        }
    }

    @Test fun cancelledUploadAndLateRecorderCallbacksCannotAffectTheNextNote() = runTest {
        val first = audio()
        val h = Session(this, first)
        val gate = CompletableDeferred<Unit>()
        h.speech.beforeTranscribe = { withContext(NonCancellable) { gate.await() } }
        h.start()
        val oldStop = h.recorder.lastOnMaxDuration
        val oldFailure = requireNotNull(h.recorder.lastOnRecordingFailed)
        h.controller.stopAndTranscribe()
        runCurrent()
        assertNotNull(h.speech.lastAudioBytes)
        h.controller.cancel()
        assertFalse(first.exists())

        val second = audio()
        h.recorder.nextFile = second
        h.start()
        oldStop()
        oldFailure(RecordingSilencedException())
        gate.complete(Unit)
        runCurrent()
        assertEquals(CarDictationPhase.Recording, h.ui.phase)
        assertTrue(second.exists())
        assertTrue(h.created.isEmpty() && h.drafts.isEmpty() && h.messages.isEmpty())

        h.speech.transcribeResponse = AudioTranscribeResponse(text = "第二条")
        h.controller.stopAndTranscribe()
        runCurrent()
        assertFalse(second.exists())
        assertEquals("第二条", h.ui.transcript)
        h.controller.saveNow()
        advanceUntilIdle()
        assertEquals("第二条", h.created.single().second.content)
    }

    @Test fun cancelDeletesFinalizedWavEvenBeforeQueuedReadCanResume() = runTest {
        val file = audio()
        val h = Session(this, file)
        val reads = ArrayDeque<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { reads.addLast(block) }
        }
        val controller = CarDictationSessionController(h.store, h.recorder, this, { h.state.composerKey() },
            { "zh" }, { fail() }, { fail() }, { fail(it) }, ioDispatcher = io, saveNote = { fail() })
        controller.requestRecording(requireNotNull(h.state.composerKey()), h.store.generation)
        controller.onDialogFocusChanged(true)
        controller.stopAndTranscribe()
        runCurrent()
        assertTrue(file.exists())
        assertEquals(1, reads.size)
        controller.cancel()
        assertFalse(file.exists())
        reads.removeFirst().run()
        advanceUntilIdle()
        assertNull(h.speech.lastAudioBytes)
        assertEquals(CarDictationUiState(), controller.uiState.value)
    }

    @Test fun blankShortFailedAndDeniedRecordingsDoNotOfferConfirmation() = runTest {
        for (case in listOf("blank", "short", "error", "denied", "stale")) {
            val file = audio()
            val h = Session(this, file)
            when (case) {
                "short" -> h.recorder.pcmBytes = 0
                "blank" -> h.speech.transcribeResponse = AudioTranscribeResponse(text = " \n ")
                "error" -> h.speech.transcribeError = IOException()
            }
            when (case) {
                "denied" -> h.controller.onPermissionDenied()
                "stale" -> h.controller.requestRecording("ws#draft", h.store.generation + 1)
                else -> {
                    h.start()
                    h.controller.stopAndTranscribe()
                    advanceUntilIdle()
                    assertFalse(file.exists())
                }
            }
            if (case == "denied" || case == "stale") assertEquals(0, h.recorder.startCalls)
            assertEquals(CarDictationUiState(), h.ui)
            assertTrue(h.created.isEmpty() && h.drafts.isEmpty())
            assertEquals(1, h.messages.size)
        }
    }

    @Test fun failedTranscriptionLeavesTheSameSessionReadyForAnotherNote() = runTest {
        val first = audio()
        val h = Session(this, first)
        h.speech.transcribeError = IOException("ASR unavailable")
        h.start()
        h.controller.stopAndTranscribe()
        advanceUntilIdle()
        assertEquals(listOf(R.string.car_voice_transcribe_failed), h.messages)
        assertFalse(first.exists())
        assertEquals(CarDictationUiState(), h.ui)
        assertTrue(h.created.isEmpty() && h.drafts.isEmpty())

        val second = audio()
        h.recorder.nextFile = second
        h.speech.transcribeError = null
        h.speech.transcribeResponse = AudioTranscribeResponse(text = "重新录制")
        h.start()
        h.controller.stopAndTranscribe()
        runCurrent()
        assertFalse(second.exists())
        assertEquals(CarDictationPhase.Confirming, h.ui.phase)
        assertEquals(5, h.ui.remainingSeconds)
        assertTrue(h.created.isEmpty())
        h.controller.saveNow()
        advanceUntilIdle()
        assertEquals("重新录制", h.created.single().second.content)
        assertTrue(h.drafts.isEmpty())
    }

    @Test fun demoOnDeviceSpeechCanFinishCancelOrTimeOutWithoutEverUploading() = runTest {
        val engine = object : CarOnDeviceSpeech {
            lateinit var deliver: (String?) -> Unit
            var finishes = 0
            var cancellations = 0
            override fun start(result: (String?) -> Unit) { deliver = result }
            override fun finish() { finishes++ }
            override fun cancel() { cancellations++ }
        }
        val h = Session(this, audio(), demo = true, speechEngine = engine)
        h.start()
        assertEquals(CarDictationPhase.Recording, h.ui.phase)
        val late = engine.deliver
        h.controller.cancel()
        h.start()
        late("stale")
        assertEquals(CarDictationPhase.Recording, h.ui.phase)
        engine.deliver(null)
        assertEquals(CarDictationPhase.Idle, h.ui.phase)
        h.start()
        h.controller.stopAndTranscribe()
        advanceUntilIdle()
        assertEquals(CarDictationPhase.Idle, h.ui.phase)
        assertNull(h.state.banner)
        h.start()
        h.controller.stopAndTranscribe()
        assertEquals(CarDictationPhase.Transcribing, h.ui.phase)
        engine.deliver("  离线速记  ")
        assertEquals("离线速记", h.ui.transcript)
        assertEquals(2, engine.finishes)
        assertEquals(4, engine.cancellations)
        h.controller.saveNow()
        assertEquals("离线速记", h.state.platform.memories.first().content)
        assertNull(h.speech.lastAudioBytes)
        assertEquals(0, h.recorder.startCalls)
        assertTrue(h.created.isEmpty() && h.drafts.isEmpty())
    }

    @Test fun demoFixtureUsesSameUndoAndPersistsOnlyInSelectedDemoWorkspace() = runTest {
        val h = Session(this, audio(), demo = true)
        h.controller.previewDemoNote(" ")
        assertEquals(CarDictationUiState(), h.ui)
        h.controller.previewDemoNote("撤销示例")
        h.controller.onConfirmationShown()
        advanceTimeBy(4_999)
        h.controller.cancel()
        h.controller.previewDemoNote("演示速记")
        h.controller.previewDemoNote("重复点击")
        assertTrue(h.ui.demo)
        assertEquals("演示速记", h.ui.transcript)
        h.controller.onConfirmationShown()
        advanceTimeBy(1_000)
        runCurrent()
        assertNull(h.state.banner)
        advanceUntilIdle()
        assertEquals(R.string.car_note_demo_saved, h.state.banner?.resource)
        assertEquals(0, h.recorder.startCalls)
        assertNull(h.speech.lastAudioBytes)
        assertTrue(h.created.isEmpty() && h.drafts.isEmpty())
        h.platform.memories("示例")
        advanceUntilIdle()
        assertFalse(h.state.platform.memories.any { it.content == "撤销示例" })
        for (ws in listOf("other", "ws")) {
            h.state = h.state.copy(data = StateSnapshot(selectedWorkspaceJid = ws))
            h.platform.memories("演示速记")
            advanceUntilIdle()
            assertEquals(ws == "ws", h.state.platform.memories.any { it.content == "演示速记" })
        }
    }

    @Test fun unsupportedOfflineInvalidOrFailedWritesKeepLocalCopyWithoutRetry() = runTest {
        for (case in listOf("unsupported", "offline", "known", "failed", "network", "invalid", "conflict", "unrelated")) {
            val h = Session(this, audio())
            h.create = {
                when (case) {
                    "unsupported" -> throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.memoryActions)
                    "failed" -> throw HappyClawApiError.ServerError(500, "failed")
                    "network" -> throw IOException()
                    "invalid" -> it.copy(id = " ")
                    "conflict" -> it.copy(id = h.original.id)
                    "unrelated" -> it.copy(content = "other transcript")
                    else -> error("Unexpected request")
                }
            }
            h.start()
            h.controller.stopAndTranscribe()
            runCurrent()
            if (case == "known") h.store.unsupported(HappyClawApiError.UnsupportedEndpoint(ServerCapability.memory))
            if (case == "offline") h.state = h.state.copy(offline = true)
            assertTrue(h.drafts.isEmpty())
            h.controller.saveNow()
            advanceUntilIdle()
            assertEquals(case, if (case in listOf("known", "offline")) 0 else 1, h.created.size)
            assertEquals(listOf("默认转写"), h.drafts)
            assertEquals(listOf(h.original), h.state.platform.memories)
            assertEquals(R.string.car_note_local, h.state.banner?.resource)
            assertEquals("", h.state.activeChat().draft)
            if (case == "unsupported") {
                assertTrue(ServerCapability.memoryActions in h.state.workflow.unsupported)
                assertFalse(ServerCapability.memory in h.state.workflow.unsupported)
                h.platform.saveVoiceNote("ws", 3, "第二条") { h.drafts += it }
                assertEquals(1, h.created.size)
                assertEquals(listOf("默认转写", "第二条"), h.drafts)
            }
        }
    }

    @Test fun staleInputsCancellationAndAuthExpiryNeverFallBackAndDiskFailureDoesNotClaimSuccess() = runTest {
        val h = Session(this, audio())
        assertNull(h.platform.saveVoiceNote("other", 3, "note") { fail() })
        assertNull(h.platform.saveVoiceNote("ws", 2, "note") { fail() })
        assertNull(h.platform.saveVoiceNote("ws", 3, " ") { fail() })
        assertTrue(h.created.isEmpty())
        h.create = { throw CancellationException() }
        h.platform.saveVoiceNote("ws", 3, "note") { fail() }
        h.create = { throw HappyClawApiError.Unauthorized() }
        h.platform.saveVoiceNote("ws", 3, "note") { fail() }
        assertTrue(h.expired)
        assertNull(h.state.banner)
        h.create = { throw IOException() }
        h.platform.saveVoiceNote("ws", 3, "note") { throw IOException() }
        assertEquals(R.string.car_note_failed, h.state.banner?.resource)
    }

    @Test fun oldIdentityCannotPublishAFailedOrSuccessfulInFlightWrite() = runTest {
        for (failed in listOf(true, false)) {
            val h = Session(this, audio())
            val gate = CompletableDeferred<Unit>()
            h.create = { gate.await(); if (failed) throw IOException() else it }
            h.platform.saveVoiceNote("ws", 3, "旧账号") { h.drafts += it }
            assertEquals(1, h.created.size)
            h.state = h.state.copy(identity = 4)
            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(h.drafts.isEmpty())
            assertNull(h.state.banner)
            assertEquals(listOf(h.original), h.state.platform.memories)
        }
    }

    @Test fun localDraftsSurviveReopenAndSeparateServersAccountsAndWorkspaces() = runBlocking {
        val file = Files.createTempDirectory(folder.root.toPath(), "notes").resolve("test.preferences_pb").toFile()
        var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val first = PreferenceDataStoreFactory.create(scope = scope) { file }
            val notes = VoiceNoteDrafts(first, "host", "user", "ws")
            notes.append("第一条")
            notes.append("第二条")
            scope.coroutineContext.job.cancelAndJoin()
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val reopened = PreferenceDataStoreFactory.create(scope = scope) { file }
            assertEquals(listOf("第二条", "第一条"), VoiceNoteDrafts(reopened, "host", "user", "ws").notes.first())
            assertTrue(VoiceNoteDrafts(reopened, "other", "user", "ws").notes.first().isEmpty())
            assertTrue(VoiceNoteDrafts(reopened, "host", "other", "ws").notes.first().isEmpty())
            assertTrue(VoiceNoteDrafts(reopened, "host", "user", "other").notes.first().isEmpty())
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }
}
