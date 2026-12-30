package io.happyclaw.android

import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import io.happyclaw.kit.MemoryKind
import io.happyclaw.kit.Pcm16WavCodec
import io.happyclaw.kit.WorkspaceMemoryItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidCarVoiceNoteTest {
    @get:Rule val folder = TemporaryFolder()

    private class FakeRecognizer : OnDeviceSpeechRecognizer {
        val events = mutableListOf<String>()
        var listener: RecognitionListener? = null
        var lastIntent: Intent? = null
        var failStartListening: Throwable? = null
        var failCancel: Throwable? = null
        var failDestroy: Throwable? = null

        override fun setRecognitionListener(listener: RecognitionListener) {
            events += "setListener"
            this.listener = listener
        }

        override fun startListening(intent: Intent) {
            events += "startListening"
            lastIntent = intent
            failStartListening?.let { throw it }
        }

        override fun stopListening() {
            events += "stopListening"
        }

        override fun cancel() {
            events += "cancel"
            failCancel?.let { throw it }
        }

        override fun destroy() {
            events += "destroy"
            failDestroy?.let { throw it }
        }
    }

    private fun resultsBundle(vararg items: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, ArrayList(items.toList()))
    }

    @Test fun api31AvailabilityGateChecksSdkAvailabilityAndSwallowsPlatformFailures() {
        var availabilityChecks = 0
        var recognizerCreations = 0

        for (sdk in listOf(28, 30)) {
            assertNull(
                onDeviceSpeech(
                    sdkInt = sdk,
                    isAvailable = { availabilityChecks++; true },
                    createRecognizer = { recognizerCreations++; FakeRecognizer() },
                )
            )
        }
        assertEquals(0, availabilityChecks)
        assertEquals(0, recognizerCreations)

        for (sdk in listOf(31, 35)) {
            assertNull(
                onDeviceSpeech(
                    sdkInt = sdk,
                    isAvailable = { availabilityChecks++; false },
                    createRecognizer = { recognizerCreations++; FakeRecognizer() },
                )
            )
        }
        assertEquals(2, availabilityChecks)
        assertEquals(0, recognizerCreations)

        assertNull(
            onDeviceSpeech(
                sdkInt = 31,
                isAvailable = { availabilityChecks++; throw SecurityException("speech unavailable") },
                createRecognizer = { recognizerCreations++; FakeRecognizer() },
            )
        )
        assertEquals(3, availabilityChecks)
        assertEquals(0, recognizerCreations)

        val speech = onDeviceSpeech(
            sdkInt = 31,
            isAvailable = { availabilityChecks++; true },
            createRecognizer = { recognizerCreations++; FakeRecognizer() },
        )
        assertTrue(speech is AndroidOnDeviceSpeech)
        assertEquals(4, availabilityChecks)
        assertEquals(0, recognizerCreations)

        // Direct Context overload must degrade safely on host JVM / unavailable platform.
        assertNull(onDeviceSpeech(ContextWrapper(null)))
    }

    @Test fun startBuildsFreeFormIntentDeliversResultsAndErrorsAndReleasesOnce() {
        val fake = FakeRecognizer()
        val speech = requireNotNull(
            onDeviceSpeech(
                sdkInt = 31,
                isAvailable = { true },
                createRecognizer = { fake },
            )
        )

        // Safe no-ops before start.
        speech.finish()
        speech.cancel()
        assertTrue(fake.events.isEmpty())

        val delivered = mutableListOf<String?>()
        speech.start { delivered += it }

        assertEquals(listOf("setListener", "startListening"), fake.events)
        val intent = requireNotNull(fake.lastIntent)
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, intent.action)
        assertEquals(
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL),
        )
        assertEquals(1, intent.getIntExtra(RecognizerIntent.EXTRA_MAX_RESULTS, -1))

        val listener = requireNotNull(fake.listener)
        listener.onReadyForSpeech(null)
        listener.onBeginningOfSpeech()
        listener.onRmsChanged(1.5f)
        listener.onBufferReceived(byteArrayOf(1, 2))
        listener.onEndOfSpeech()
        listener.onPartialResults(resultsBundle("中间结果"))
        listener.onEvent(0, null)
        assertTrue(delivered.isEmpty())

        listener.onResults(resultsBundle("买牛奶", "备选"))
        listener.onResults(resultsBundle())
        listener.onResults(Bundle())
        listener.onResults(null)
        listener.onError(SpeechRecognizer.ERROR_NO_MATCH)
        listener.onError(SpeechRecognizer.ERROR_AUDIO)
        assertEquals(listOf("买牛奶", null, null, null, null, null), delivered)

        speech.finish()
        speech.cancel()
        speech.cancel()
        speech.finish()
        assertEquals(
            listOf("setListener", "startListening", "stopListening", "cancel", "destroy"),
            fake.events,
        )
    }

    @Test fun cancelIsolatesCleanupFailuresAndStartFailureOrRestartNeverLeaksRecognizer() {
        val failingCancel = FakeRecognizer().apply {
            failCancel = IllegalStateException("binder dead")
            failDestroy = IllegalStateException("destroy binder dead")
        }
        val speechWithCancelError = requireNotNull(
            onDeviceSpeech(sdkInt = 31, isAvailable = { true }, createRecognizer = { failingCancel })
        )
        speechWithCancelError.start {}
        assertNull(runCatching { speechWithCancelError.cancel() }.exceptionOrNull())
        speechWithCancelError.cancel()
        assertEquals(listOf("setListener", "startListening", "cancel", "destroy"), failingCancel.events)

        val failingStart = FakeRecognizer().apply { failStartListening = SecurityException("no mic") }
        val speechWithStartError = requireNotNull(
            onDeviceSpeech(sdkInt = 31, isAvailable = { true }, createRecognizer = { failingStart })
        )
        assertTrue(runCatching { speechWithStartError.start {} }.exceptionOrNull() is SecurityException)
        speechWithStartError.cancel()
        assertEquals(listOf("setListener", "startListening", "cancel", "destroy"), failingStart.events)

        val first = FakeRecognizer()
        val second = FakeRecognizer()
        var creates = 0
        val restartable = requireNotNull(
            onDeviceSpeech(
                sdkInt = 31,
                isAvailable = { true },
                createRecognizer = { if (creates++ == 0) first else second },
            )
        )
        restartable.start {}
        restartable.start {}
        assertEquals(listOf("setListener", "startListening", "cancel", "destroy"), first.events)
        assertEquals(listOf("setListener", "startListening"), second.events)
        restartable.cancel()
        assertEquals(listOf("setListener", "startListening", "cancel", "destroy"), second.events)
    }

    @Test fun controllerDemoVoiceNoteRunsRealAndroidOnDeviceSpeechForResultErrorAndCancel() = runTest {
        val createdRecognizers = mutableListOf<FakeRecognizer>()
        val engine = requireNotNull(
            onDeviceSpeech(
                sdkInt = 31,
                isAvailable = { true },
                createRecognizer = { FakeRecognizer().also { createdRecognizers += it } },
            )
        )
        val audioFile = folder.newFile().apply {
            writeBytes(Pcm16WavCodec.encodeWav(ByteArray(3_200) { 1 }))
        }
        val speech = CarDictationTest.DictationFakeService()
        val recorder = CarDictationTest.FakeCarAudioRecorder(audioFile)
        val messages = mutableListOf<Int>()
        val serverCreates = mutableListOf<String>()
        val drafts = mutableListOf<String>()
        val api = object : AppService by speech {
            override suspend fun createMemory(
                ws: String,
                kind: MemoryKind,
                title: String,
                content: String,
            ): WorkspaceMemoryItem {
                serverCreates += content
                error("Demo mode must not call server createMemory")
            }
        }
        var state = AppState(
            identity = 7,
            isDemo = true,
            data = StateSnapshot(selectedWorkspaceJid = "ws"),
        )
        val sessionScope = CoroutineScope(
            StandardTestDispatcher(testScheduler) + SupervisorJob(backgroundScope.coroutineContext.job)
        )
        val workflow = WorkflowStore({ api }, { sessionScope }, { state }, { state = it(state) }, {})
        val platform = PlatformStore({ api }, { this }, { state }, { state = it(state) }, {})
        val controller = CarDictationSessionController(
            store = workflow,
            recorder = recorder,
            scope = this,
            currentTarget = { state.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = {},
            onNotifyMessage = { messages += it },
            onNotifyDetail = { fail(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            saveNote = { transcript -> platform.saveVoiceNote("ws", 7, transcript) { drafts += it } },
            offlineSpeech = engine,
        )

        fun startNote() {
            controller.requestRecording(requireNotNull(state.composerKey()), workflow.generation)
            controller.onDialogFocusChanged(true)
        }

        // 1. Success path: finish -> stopListening -> onResults -> Confirming -> saveNow.
        startNote()
        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
        val first = createdRecognizers.single()
        controller.stopAndTranscribe()
        assertEquals(CarDictationPhase.Transcribing, controller.uiState.value.phase)
        assertTrue("stopListening" in first.events)
        requireNotNull(first.listener).onResults(resultsBundle("  到家记得关窗户  ", "忽略备选"))
        assertEquals(CarDictationPhase.Confirming, controller.uiState.value.phase)
        assertEquals("到家记得关窗户", controller.uiState.value.transcript)
        assertTrue(controller.uiState.value.demo)
        assertEquals(listOf("setListener", "startListening", "stopListening", "cancel", "destroy"), first.events)
        controller.saveNow()
        advanceUntilIdle()
        assertEquals("到家记得关窗户", state.platform.memories.first().content)
        assertEquals(R.string.car_note_demo_saved, state.banner?.resource)

        // 2. Error callback path: onError -> cancel & destroy -> Idle + empty notice.
        startNote()
        val second = createdRecognizers[1]
        requireNotNull(second.listener).onError(SpeechRecognizer.ERROR_NO_MATCH)
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertEquals(listOf(R.string.car_voice_empty), messages)
        assertEquals(listOf("setListener", "startListening", "cancel", "destroy"), second.events)

        // 3. Cancel path + late callback: cancel & destroy immediately, ignore late onResults.
        startNote()
        val third = createdRecognizers[2]
        controller.cancel()
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertEquals(listOf("setListener", "startListening", "cancel", "destroy"), third.events)
        requireNotNull(third.listener).onResults(resultsBundle("迟到的识别"))
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertFalse(state.platform.memories.any { it.content == "迟到的识别" })

        // 4. Binder-dead recognizer failure during cancel still destroys recognizer and resets controller to Idle.
        startNote()
        val fourth = createdRecognizers[3].apply { failCancel = IllegalStateException("binder dead") }
        controller.cancel()
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertEquals(listOf("setListener", "startListening", "cancel", "destroy"), fourth.events)
        requireNotNull(fourth.listener).onResults(resultsBundle("崩溃后迟到"))
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertFalse(state.platform.memories.any { it.content == "崩溃后迟到" })

        assertEquals(0, recorder.startCalls)
        assertNull(speech.lastAudioBytes)
        assertTrue(serverCreates.isEmpty())
        assertTrue(drafts.isEmpty())
    }
}
