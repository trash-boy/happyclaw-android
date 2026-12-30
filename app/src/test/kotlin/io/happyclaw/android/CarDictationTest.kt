package io.happyclaw.android

import android.media.AudioRecord
import androidx.lifecycle.Lifecycle
import io.happyclaw.kit.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarDictationTest {
    private val stores = mutableListOf<AppStore>()
    private val controllerScopes = mutableListOf<CoroutineScope>()
    private lateinit var tempDir: File
    private lateinit var api: DictationFakeService
    private companion object {
        const val ws = "web:main"
    }
    private val key = "$ws#agent:s1"

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("car_dictation_test_").toFile()
        api = DictationFakeService()
    }

    @After
    fun tearDown() {
        controllerScopes.forEach { it.cancel() }
        controllerScopes.clear()
        stores.forEach { it.close() }
        stores.clear()
        tempDir.deleteRecursively()
    }

    private fun TestScope.newControllerScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)).also { controllerScopes += it }

    private fun TestScope.newStore(
        credentials: MemoryCredentials = MemoryCredentials(),
        audio: CarAudioCoordinator = CarAudioCoordinator(),
        serviceFactory: (String, String?) -> AppService = { _, _ -> api },
    ): AppStore =
        AppStore(
            credentials = credentials,
            appearanceRepository = MemoryAppearance(),
            serviceFactory = serviceFactory,
            audio = audio,
            snapshots = MemorySnapshots(),
            socketFactory = {
                object : AppSocket {
                    override val events = MutableSharedFlow<HappyClawSocketEvent>()
                    override fun close() {}
                }
            },
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
            autoRestore = false,
            networkMonitor = object : NetworkMonitor {
                override val available = MutableStateFlow(true)
            },
            streamClock = { testScheduler.currentTime },
        ).also { stores += it }

    private suspend fun TestScope.signedInStore(audio: CarAudioCoordinator = CarAudioCoordinator()): AppStore {
        val store = newStore(audio = audio)
        store.signIn("https://claw.example", "alice", "pw")
        advanceUntilIdle()
        return store
    }

    // Existing recording scenarios assume the dialog has already acquired input focus.
    private fun CarDictationSessionController.startRecording(target: String, generation: Long) {
        requestRecording(target, generation)
        onDialogFocusChanged(true)
    }

    private fun createTempAudioFile(pcmSize: Int = 3_200): File {
        val file = File.createTempFile(CAR_DICTATION_TEMP_PREFIX, CAR_DICTATION_TEMP_SUFFIX, tempDir)
        file.writeBytes(Pcm16WavCodec.encodeWav(ByteArray(pcmSize) { 1 }))
        return file
    }

    @Test
    fun engineResolutionUsesServerRecordingWhenSystemSpeechMissingOrBuiltInPreferred() {
        assertEquals(
            CarDictationEngine.ServerRecording,
            resolveCarDictationEngine(hasSystemSpeechRecognizer = false, preferBuiltInRecording = false),
        )
        assertEquals(
            CarDictationEngine.ServerRecording,
            resolveCarDictationEngine(hasSystemSpeechRecognizer = false, preferBuiltInRecording = true),
        )
        assertEquals(
            CarDictationEngine.ServerRecording,
            resolveCarDictationEngine(hasSystemSpeechRecognizer = true, preferBuiltInRecording = true),
        )
        assertEquals(
            CarDictationEngine.SystemSpeech,
            resolveCarDictationEngine(hasSystemSpeechRecognizer = true, preferBuiltInRecording = false),
        )
        assertEquals(
            CarDictationEngine.DemoFallback,
            resolveCarDictationEngine(hasSystemSpeechRecognizer = true, preferBuiltInRecording = false, isDemo = true),
        )
        assertEquals(
            CarDictationEngine.DemoFallback,
            resolveCarDictationEngine(hasSystemSpeechRecognizer = false, preferBuiltInRecording = true, isDemo = true),
        )
    }

    @Test
    fun formatDictationDurationPadsMinutesAndSeconds() {
        assertEquals("00:00 / 01:00", formatDictationDuration(0, 60))
        assertEquals("00:12 / 01:00", formatDictationDuration(12, 60))
        assertEquals("01:00 / 01:00", formatDictationDuration(60, 60))
        assertEquals("00:00 / 01:00", formatDictationDuration(-3, 60))
    }

    @Test fun recordingReservesAudioBeforeDialogFocusAndSignOutCancelsCapture() = runTest {
        val focus = FakeSpeechFocus()
        val audio = CarAudioCoordinator(focus)
        val store = signedInStore(audio)
        assertSame(store.workflows.audio, store.platforms.audio)
        val file = createTempAudioFile()
        val recorder = FakeCarAudioRecorder(file)
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        val voice = PendingSpeech()
        val reply = ReplySpeechController(this, { voice }, store.workflows.audio) {}
        reply.toggle("a", "消息"); runCurrent()
        assertTrue(voice.started)
        controller.requestRecording(key, store.workflows.generation - 1)
        assertEquals("a", reply.activeId.value)
        assertEquals(0, focus.releases)
        controller.requestRecording(key, store.workflows.generation)
        assertNull(reply.activeId.value)
        assertEquals(1, voice.shutdowns)
        assertEquals(1, focus.releases)
        assertEquals(0, recorder.startCalls)
        assertTrue(audio.recordingActive)
        reply.toggle("b", "等待中")
        assertNull(reply.activeId.value)
        controller.onDialogFocusChanged(true)
        assertEquals(1, recorder.startCalls)
        reply.toggle("b", "录音中")
        assertEquals(1, focus.requests)
        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
        store.signOut()
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertFalse(audio.recordingActive)
        assertEquals(1, recorder.lastSession!!.cancelCalls)
        assertFalse(file.exists())
        voice.result.complete(true); runCurrent()
        assertNull(reply.activeId.value)
        assertEquals(listOf(R.string.car_voice_changed), messages)
    }

    @Test fun briefingStopsForSystemRecognizerAndLogoutStopsFreshPlaybackBeforeDispatch() = runTest {
        val focus = FakeSpeechFocus()
        val audio = CarAudioCoordinator(focus)
        val store = signedInStore(audio)
        val controller = interruptionController(store, FakeCarAudioRecorder(), mutableListOf())
        val voice = PendingSpeech()
        val player = CarBriefingPlayer(listOf(io.happyclaw.domain.CarBriefingItem("今日", "晨报")), this,
            store.platforms.audio) { voice }
        player.toggle(); runCurrent()
        var launches = 0
        controller.onVoiceInputTriggered(true, false, { _, _ ->
            assertTrue(audio.recordingActive)
            assertFalse(player.state.value.playing)
            assertEquals(1, voice.shutdowns)
            assertEquals(1, focus.releases)
            launches++
        }, { _, _ -> fail() })
        assertEquals(1, launches)
        controller.onSystemSpeechFinished()
        assertFalse(audio.recordingActive)
        player.toggle()
        assertTrue(player.state.value.playing)
        store.signOut()
        assertFalse(player.state.value.playing)
        assertEquals(2, focus.releases)
        runCurrent()
        assertEquals(1, voice.shutdowns)
    }

    @Test fun signOutWhileReleasingPlaybackFocusPreventsBothDictationLaunches() = runTest {
        for (systemSpeech in listOf(false, true)) {
            val focus = FakeSpeechFocus()
            lateinit var store: AppStore
            val audio = CarAudioCoordinator(object : SpeechAudioFocus by focus {
                override fun abandon() {
                    focus.abandon()
                    store.signOut()
                }
            })
            store = signedInStore(audio)
            val recorder = FakeCarAudioRecorder()
            val controller = interruptionController(store, recorder, mutableListOf())
            val voice = PendingSpeech()
            val reply = ReplySpeechController(this, { voice }, audio) { fail() }
            reply.toggle("id", "回复"); runCurrent()
            assertTrue(voice.started)
            controller.onVoiceInputTriggered(systemSpeech, false,
                { _, _ -> fail("Signed-out session launched system speech") }, controller::requestRecording)
            assertNull(reply.activeId.value)
            assertEquals(1, voice.shutdowns)
            assertEquals(1, focus.releases)
            assertFalse(audio.recordingActive)
            assertEquals(CarDictationUiState(), controller.uiState.value)
            controller.onDialogFocusChanged(true)
            assertEquals(0, recorder.startCalls)
            runCurrent()
        }
    }

    @Test fun signOutDuringRouteRegistrationPreventsPendingBriefingFromStarting() = runTest {
        val focus = FakeSpeechFocus()
        val routes = FakeRoutes()
        lateinit var store: AppStore
        val audio = CarAudioCoordinator(focus) { onNoisy ->
            store.signOut()
            routes.listen(onNoisy)
        }
        store = signedInStore(audio)
        val voice = PendingSpeech()
        val player = CarBriefingPlayer(listOf(io.happyclaw.domain.CarBriefingItem("今日", "晨报")), this,
            store.platforms.audio) { voice }
        player.startAutomatically()
        runCurrent()
        assertFalse(player.state.value.playing)
        assertFalse(voice.started)
        assertEquals(1, focus.releases)
        assertEquals(1, routes.removed)
        player.dispose()
    }

    @Test fun screenScopeCancellationReleasesAudioEvenBeforeRecordingJobsAreDispatched() = runTest {
        val audio = CarAudioCoordinator()
        val store = signedInStore(audio)
        val messages = mutableListOf<Int>()
        for (phase in listOf(CarDictationPhase.AwaitingFocus, CarDictationPhase.Recording, CarDictationPhase.Transcribing)) {
            val scope = newControllerScope()
            val recorder = FakeCarAudioRecorder()
            val controller = interruptionController(store, recorder, messages, scope = scope)
            controller.requestRecording(key, store.workflows.generation)
            if (phase != CarDictationPhase.AwaitingFocus) {
                recorder.nextFile = createTempAudioFile()
                controller.onDialogFocusChanged(true)
            }
            if (phase == CarDictationPhase.Transcribing) controller.stopAndTranscribe()
            assertEquals(phase, controller.uiState.value.phase)
            assertTrue(audio.recordingActive)
            scope.cancel(); runCurrent()
            assertEquals(CarDictationUiState(), controller.uiState.value)
            assertFalse(audio.recordingActive)
            if (phase != CarDictationPhase.AwaitingFocus) {
                assertEquals(1, recorder.lastSession!!.cancelCalls)
                assertFalse(recorder.nextFile!!.exists())
            }
            controller.onVoiceInputTriggered(true, false, { _, _ -> fail() }, { _, _ -> fail() })
            assertTrue(audio.startPlayback(this) { fail() })
            audio.release(this)
        }
        assertTrue(messages.isEmpty())
        assertNull(api.lastAudioBytes)
    }

    @Test fun cancelledSystemAndBuiltInLaunchReleaseReservationWithoutKeyboardFallback() = runTest {
        val audio = CarAudioCoordinator()
        val store = signedInStore(audio)
        val cancelled = CancellationException("launch cancelled")
        val recorder = FakeCarAudioRecorder(startError = cancelled)
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            controller.onVoiceInputTriggered(true, false, { _, _ -> throw cancelled }, { _, _ -> fail() })
        })
        assertFalse(audio.recordingActive)
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            controller.startRecording(key, store.workflows.generation)
        })
        assertFalse(audio.recordingActive)
        assertEquals(CarDictationUiState(), controller.uiState.value)
        assertTrue(messages.isEmpty())
        recorder.startError = null
        recorder.nextFile = createTempAudioFile()
        controller.startRecording(key, store.workflows.generation)
        assertTrue(audio.recordingActive)
        controller.cancel()
        assertFalse(audio.recordingActive)
    }

    @Test
    fun successfulRecordingTranscribesAppendsToDraftWithoutSendingAndDeletesTempFile() = runTest {
        val store = signedInStore()
        store.workflows.draft("帮我查一下")
        val tempFile = createTempAudioFile(3_200)
        val recorder = FakeCarAudioRecorder(nextFile = tempFile, pcmBytes = 3_200)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val messages = mutableListOf<Int>()
        var keyboardFallbacks = 0
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = { keyboardFallbacks++ },
            onNotifyMessage = { messages += it },
            onNotifyDetail = {},
            ioDispatcher = dispatcher,
        )

        api.transcribeResponse = AudioTranscribeResponse(text = "  明天北京天气  ", model = "qwen3-asr", durationMs = 240)
        assertTrue(controller.preflightBuiltInRecording())
        controller.startRecording(key, store.workflows.generation)
        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
        assertTrue(tempFile.exists())

        controller.stopAndTranscribe()
        assertEquals(CarDictationPhase.Transcribing, controller.uiState.value.phase)
        advanceUntilIdle()

        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertEquals("帮我查一下 明天北京天气", store.state.value.activeChat().draft)
        assertEquals(0, api.sendCalls)
        assertEquals("zh", api.lastLanguage)
        assertEquals("dictation.wav", api.lastFileName)
        assertEquals("audio/wav", api.lastMimeType)
        assertTrue(api.lastAudioBytes!!.size > Pcm16WavCodec.WAV_HEADER_SIZE)
        assertFalse("Temp audio file must be deleted after upload", tempFile.exists())
        assertEquals(0, keyboardFallbacks)
        assertTrue(messages.isEmpty())
    }

    @Test
    fun maxDurationSafetyCapAutoStopsRecordsAndCleansTempFile() = runTest {
        val store = signedInStore()
        val tempFile = createTempAudioFile(4_000)
        val recorder = FakeCarAudioRecorder(nextFile = tempFile, pcmBytes = 4_000)
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = {},
            onNotifyMessage = {},
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        api.transcribeResponse = AudioTranscribeResponse(text = "到达六十秒上限")

        controller.startRecording(key, store.workflows.generation)
        advanceTimeBy(59_000L)
        runCurrent()
        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
        assertEquals(59, controller.uiState.value.elapsedSeconds)

        advanceTimeBy(1_000L)
        advanceUntilIdle()

        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertEquals("到达六十秒上限", store.state.value.activeChat().draft)
        assertFalse("Temp audio file must be cleaned up after max-duration auto-stop", tempFile.exists())
        assertEquals(0, api.sendCalls)
    }

    @Test
    fun cancellingWhileRecordingOrTranscribingDeletesTempFileAndDoesNotAppend() = runTest {
        val store = signedInStore()
        val dispatcher = StandardTestDispatcher(testScheduler)

        // 1. Cancel while recording
        val recFile = createTempAudioFile(3_200)
        val recorder1 = FakeCarAudioRecorder(nextFile = recFile, pcmBytes = 3_200)
        val controller1 = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder1,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = {},
            onNotifyMessage = {},
            onNotifyDetail = {},
            ioDispatcher = dispatcher,
        )
        controller1.startRecording(key, store.workflows.generation)
        assertTrue(recFile.exists())
        controller1.cancel()
        advanceUntilIdle()
        assertEquals(CarDictationPhase.Idle, controller1.uiState.value.phase)
        assertTrue(recorder1.lastSession!!.cancelled)
        assertFalse("Temp audio file must be deleted when cancelled while recording", recFile.exists())
        assertEquals("", store.state.value.activeChat().draft)

        // 2. Cancel while transcribing
        val uploadFile = createTempAudioFile(3_200)
        val gate = CompletableDeferred<Unit>()
        api.beforeTranscribe = { gate.await() }
        val recorder2 = FakeCarAudioRecorder(nextFile = uploadFile, pcmBytes = 3_200)
        val controller2 = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder2,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = {},
            onNotifyMessage = {},
            onNotifyDetail = {},
            ioDispatcher = dispatcher,
        )
        controller2.startRecording(key, store.workflows.generation)
        controller2.stopAndTranscribe()
        runCurrent()
        assertEquals(CarDictationPhase.Transcribing, controller2.uiState.value.phase)
        controller2.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(CarDictationPhase.Idle, controller2.uiState.value.phase)
        assertFalse("Temp audio file must be deleted when cancelled while transcribing", uploadFile.exists())
        assertEquals("", store.state.value.activeChat().draft)

        // 3. Cancel immediately after stopAndTranscribe() before transcribeJob runs
        val preStartFile = createTempAudioFile(3_200)
        val recorder3 = FakeCarAudioRecorder(nextFile = preStartFile, pcmBytes = 3_200)
        val controller3 = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder3,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = {},
            onNotifyMessage = {},
            onNotifyDetail = {},
            ioDispatcher = dispatcher,
        )
        controller3.startRecording(key, store.workflows.generation)
        controller3.stopAndTranscribe()
        controller3.cancel()
        advanceUntilIdle()

        assertEquals(CarDictationPhase.Idle, controller3.uiState.value.phase)
        assertTrue(recorder3.lastSession!!.cancelled)
        assertFalse("Temp audio file must be deleted when cancelled before finalize starts", preStartFile.exists())
        assertEquals("", store.state.value.activeChat().draft)
    }

    @Test
    fun shortRecordingBelowThresholdNotifiesEmptyAndDeletesTempFileWithoutUploading() = runTest {
        val store = signedInStore()
        val shortFile = createTempAudioFile(200)
        val recorder = FakeCarAudioRecorder(nextFile = shortFile, pcmBytes = 200)
        val messages = mutableListOf<Int>()
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = {},
            onNotifyMessage = { messages += it },
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        controller.startRecording(key, store.workflows.generation)
        controller.stopAndTranscribe()
        advanceUntilIdle()

        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertFalse("Short recording temp file must be deleted", shortFile.exists())
        assertNull("Short recording should not upload audio", api.lastAudioBytes)
        assertEquals(listOf(R.string.car_voice_empty), messages)
        assertEquals("", store.state.value.activeChat().draft)
    }

    @Test
    fun demoModeAndOfflineFallBackToKeyboardWithoutStartingRecorder() = runTest {
        val store = newStore()
        store.enterDemoMode()
        advanceUntilIdle()
        val recorder = FakeCarAudioRecorder(nextFile = createTempAudioFile(), pcmBytes = 3_200)
        val messages = mutableListOf<Int>()
        var keyboardFallbacks = 0
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = { keyboardFallbacks++ },
            onNotifyMessage = { messages += it },
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        assertFalse(controller.preflightBuiltInRecording())
        assertEquals(1, keyboardFallbacks)
        assertEquals(listOf(R.string.car_voice_demo_unsupported), messages)
        assertEquals(0, recorder.startCalls)

        // Offline saved session
        val creds = MemoryCredentials().apply { value = ServerCredentials("https://claw.example", "alice", "tok") }
        val offlineApp = AppStore(
            credentials = creds,
            appearanceRepository = MemoryAppearance(),
            serviceFactory = { _, _ -> api.apply { meError = IOException("offline") } },
            snapshots = MemorySnapshots().apply {
                values[creds.value!!] = StateSnapshot(
                    workspaces = listOf(WorkspaceGroup(ws, "Main", "main")),
                    sessionsByWorkspace = mapOf(ws to listOf(SessionInfo("s1", "one"))),
                    selectedWorkspaceJid = ws,
                    selectedSessionId = "s1",
                )
            },
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
            autoRestore = false,
        ).also { stores += it }
        offlineApp.restoreSavedSession()
        advanceUntilIdle()

        val offlineMessages = mutableListOf<Int>()
        var offlineFallbacks = 0
        val offlineController = CarDictationSessionController(
            store = offlineApp.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { offlineApp.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = { offlineFallbacks++ },
            onNotifyMessage = { offlineMessages += it },
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        assertFalse(offlineController.preflightBuiltInRecording())
        assertEquals(1, offlineFallbacks)
        assertEquals(listOf(R.string.car_voice_offline), offlineMessages)
        assertEquals(0, recorder.startCalls)
    }

    @Test
    fun permissionDeniedAndRecorderFailureFallBackToKeyboard() = runTest {
        val store = signedInStore()
        val failingRecorder = FakeCarAudioRecorder(startError = SecurityException("no mic"))
        val messages = mutableListOf<Int>()
        var keyboardFallbacks = 0
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = failingRecorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = { keyboardFallbacks++ },
            onNotifyMessage = { messages += it },
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        controller.onPermissionDenied()
        assertEquals(1, keyboardFallbacks)
        assertEquals(listOf(R.string.car_voice_permission_denied), messages)
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)

        controller.startRecording(key, store.workflows.generation)
        assertEquals(2, keyboardFallbacks)
        assertEquals(listOf(R.string.car_voice_permission_denied, R.string.car_voice_record_failed), messages)
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
    }

    @Test
    fun serverUnsupportedMarksCapabilityCleansTempFileAndFallsBackToKeyboard() = runTest {
        val store = signedInStore()
        val tempFile = createTempAudioFile(3_200)
        val recorder = FakeCarAudioRecorder(nextFile = tempFile, pcmBytes = 3_200)
        val messages = mutableListOf<Int>()
        var keyboardFallbacks = 0
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = { keyboardFallbacks++ },
            onNotifyMessage = { messages += it },
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        api.transcribeError = HappyClawApiError.UnsupportedEndpoint(ServerCapability.audioTranscribe)
        controller.startRecording(key, store.workflows.generation)
        controller.stopAndTranscribe()
        advanceUntilIdle()

        assertFalse(tempFile.exists())
        assertTrue(ServerCapability.audioTranscribe in store.state.value.workflow.unsupported)
        assertEquals(1, keyboardFallbacks)
        assertEquals(listOf(R.string.car_voice_server_unsupported), messages)
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)

        // Subsequent attempts skip recording immediately and fall back to soft keyboard.
        assertFalse(controller.preflightBuiltInRecording())
        assertEquals(2, keyboardFallbacks)
        assertEquals(1, recorder.startCalls)
    }

    @Test
    fun server500And401CleanTempFileWithoutCrashing() = runTest {
        val store = signedInStore()
        store.workflows.draft("已有草稿")
        val file500 = createTempAudioFile(3_200)
        val recorder = FakeCarAudioRecorder(nextFile = file500, pcmBytes = 3_200)
        val messages = mutableListOf<Int>()
        val details = mutableListOf<String>()
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = {},
            onNotifyMessage = { messages += it },
            onNotifyDetail = { details += it },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        api.transcribeError = HappyClawApiError.ServerError(500, "ASR 上游超时")
        controller.startRecording(key, store.workflows.generation)
        controller.stopAndTranscribe()
        advanceUntilIdle()

        assertFalse(file500.exists())
        assertEquals(listOf("ASR 上游超时"), details)
        assertEquals("已有草稿", store.state.value.activeChat().draft)
        assertFalse(ServerCapability.audioTranscribe in store.state.value.workflow.unsupported)

        val file401 = createTempAudioFile(3_200)
        recorder.nextFile = file401
        api.transcribeError = HappyClawApiError.Unauthorized()
        controller.startRecording(key, store.workflows.generation)
        controller.stopAndTranscribe()
        advanceUntilIdle()

        assertFalse(file401.exists())
        assertEquals(listOf(R.string.login_expired), messages)
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
    }

    @Test
    fun firstSendCompletingDuringPermissionOrTranscriptionKeepsTheRecordingOnItsComposer() = runTest {
        api.sessionList = emptyList()
        for (permissionPending in listOf(true, false)) {
            val store = signedInStore()
            val create = CompletableDeferred<Unit>()
            val transcript = CompletableDeferred<Unit>()
            api.beforeCreate = { create.await() }
            api.beforeTranscribe = { transcript.await() }
            val sendsBefore = api.sendCalls
            store.workflows.draft("第一句")
            val sending = store.workflows.send()!!
            val target = store.state.value.composerKey()!!
            val generation = store.workflows.generation
            assertEquals("$ws#draft", target)
            val audio = createTempAudioFile()
            val messages = mutableListOf<Int>()
            val controller = CarDictationSessionController(
                store = store.workflows,
                recorder = FakeCarAudioRecorder(nextFile = audio),
                scope = newControllerScope(),
                currentTarget = { store.state.value.composerKey() },
                localeLanguage = { "zh" },
                onFallbackToKeyboard = { fail("Unexpected keyboard fallback") },
                onNotifyMessage = { messages += it },
                onNotifyDetail = { fail(it) },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
            if (permissionPending) {
                create.complete(Unit); sending.join()
            }
            controller.startRecording(target, generation)
            assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
            controller.stopAndTranscribe(); runCurrent()
            assertEquals(CarDictationPhase.Transcribing, controller.uiState.value.phase)
            assertFalse(audio.exists())
            if (!permissionPending) {
                create.complete(Unit); sending.join()
            }
            assertEquals("$ws#agent:created", store.state.value.composerKey())
            store.workflows.draft("补充")
            transcript.complete(Unit); advanceUntilIdle()
            assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
            assertTrue(messages.isEmpty())
            assertEquals("补充 默认转写", store.state.value.activeChat().draft)
            assertFalse(target in store.state.value.workflow.chats)
            assertEquals(sendsBefore + 1, api.sendCalls)
        }
    }

    @Test
    fun sessionSwitchDuringTranscriptionDiscardsTranscriptAndCleansTempFile() = runTest {
        val store = signedInStore()
        val tempFile = createTempAudioFile(3_200)
        val recorder = FakeCarAudioRecorder(nextFile = tempFile, pcmBytes = 3_200)
        val gate = CompletableDeferred<Unit>()
        api.beforeTranscribe = { gate.await() }
        api.transcribeResponse = AudioTranscribeResponse(text = "旧会话语音")
        val messages = mutableListOf<Int>()
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = {},
            onNotifyMessage = { messages += it },
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        controller.startRecording(key, store.workflows.generation)
        controller.stopAndTranscribe()
        runCurrent()
        store.selectSession(ws, "s2")
        gate.complete(Unit)
        advanceUntilIdle()

        assertFalse(tempFile.exists())
        assertEquals("", store.state.value.workflow.chats[key]?.draft.orEmpty())
        assertEquals("", store.state.value.workflow.chats["$ws#agent:s2"]?.draft.orEmpty())
        assertEquals(listOf(R.string.car_voice_changed), messages)
    }

    @Test
    fun cleanupStaleCarDictationFilesOnlyDeletesDictationTempFiles() {
        val stale1 = File(tempDir, "${CAR_DICTATION_TEMP_PREFIX}1$CAR_DICTATION_TEMP_SUFFIX").apply { writeBytes(byteArrayOf(1)) }
        val stale2 = File(tempDir, "${CAR_DICTATION_TEMP_PREFIX}2$CAR_DICTATION_TEMP_SUFFIX").apply { writeBytes(byteArrayOf(2)) }
        val unrelated = File(tempDir, "other_file.wav").apply { writeBytes(byteArrayOf(3)) }

        cleanupStaleCarDictationFiles(tempDir)

        assertFalse(stale1.exists())
        assertFalse(stale2.exists())
        assertTrue(unrelated.exists())
    }

    @Test
    fun demoModeFallsBackToKeyboardEvenWhenSystemSpeechRecognizerIsAvailable() = runTest {
        val store = newStore()
        store.enterDemoMode()
        advanceUntilIdle()
        val recorder = FakeCarAudioRecorder(nextFile = createTempAudioFile(), pcmBytes = 3_200)
        val messages = mutableListOf<Int>()
        var keyboardFallbacks = 0
        var systemSpeechLaunches = 0
        var builtInRequests = 0
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = { keyboardFallbacks++ },
            onNotifyMessage = { messages += it },
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        controller.onVoiceInputTriggered(
            hasSystemSpeechRecognizer = true,
            preferBuiltInRecording = false,
            launchSystemSpeech = { _, _ -> systemSpeechLaunches++ },
            requestBuiltInRecording = { _, _ -> builtInRequests++ },
        )

        assertEquals(0, systemSpeechLaunches)
        assertEquals(0, builtInRequests)
        assertEquals(0, recorder.startCalls)
        assertEquals(1, keyboardFallbacks)
        assertEquals(listOf(R.string.car_voice_demo_unsupported), messages)
    }

    @Test
    fun staleAccountUnauthorizedDoesNotExpireNewAccount() = runTest {
        val creds = MemoryCredentials()
        val accountAService = DictationFakeService(username = "alice", token = "tok-a")
        val accountBService = DictationFakeService(username = "bob", token = "tok-b")
        val services = ArrayDeque(listOf(accountAService, accountBService))
        val store = newStore(
            credentials = creds,
            serviceFactory = { _, _ -> services.removeFirst() },
        )
        store.signIn("https://claw.example", "alice", "pw")
        advanceUntilIdle()
        assertEquals("alice", store.state.value.currentUser?.username)

        val gate = CompletableDeferred<Unit>()
        // Throw Unauthorized inside NonCancellable so the stale error still reaches WorkflowStore after Account B signs in.
        accountAService.beforeTranscribe = {
            withContext(NonCancellable) {
                gate.await()
                throw HappyClawApiError.Unauthorized()
            }
        }

        val tempFile = createTempAudioFile(3_200)
        val recorder = FakeCarAudioRecorder(nextFile = tempFile, pcmBytes = 3_200)
        val messages = mutableListOf<Int>()
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = {},
            onNotifyMessage = { messages += it },
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        controller.startRecording(key, store.workflows.generation)
        controller.stopAndTranscribe()
        runCurrent()

        // Switch to Account B while Account A's transcription is in flight.
        store.signIn("https://claw.example", "bob", "pw")
        advanceUntilIdle()
        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertEquals("bob", store.state.value.currentUser?.username)
        assertEquals("tok-b", creds.value?.sessionToken)

        // Release Account A's delayed Unauthorized response.
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertEquals("bob", store.state.value.currentUser?.username)
        assertEquals("tok-b", creds.value?.sessionToken)
        assertFalse(R.string.login_expired in messages)
        assertEquals(listOf(R.string.car_voice_changed), messages)
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertFalse(tempFile.exists())
    }

    @Test
    fun staleAccountUnsupportedDoesNotPoisonNewAccountCapabilities() = runTest {
        val creds = MemoryCredentials()
        val accountAService = DictationFakeService(username = "alice", token = "tok-a")
        val accountBService = DictationFakeService(username = "bob", token = "tok-b")
        val services = ArrayDeque(listOf(accountAService, accountBService))
        val store = newStore(
            credentials = creds,
            serviceFactory = { _, _ -> services.removeFirst() },
        )
        store.signIn("https://claw.example", "alice", "pw")
        advanceUntilIdle()

        val gate = CompletableDeferred<Unit>()
        accountAService.beforeTranscribe = {
            withContext(NonCancellable) {
                gate.await()
                throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.audioTranscribe)
            }
        }

        val tempFile = createTempAudioFile(3_200)
        val recorder = FakeCarAudioRecorder(nextFile = tempFile, pcmBytes = 3_200)
        val messages = mutableListOf<Int>()
        var keyboardFallbacks = 0
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = { keyboardFallbacks++ },
            onNotifyMessage = { messages += it },
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        controller.startRecording(key, store.workflows.generation)
        controller.stopAndTranscribe()
        runCurrent()

        store.signIn("https://claw.example", "bob", "pw")
        advanceUntilIdle()

        gate.complete(Unit)
        advanceUntilIdle()

        assertFalse(ServerCapability.audioTranscribe in store.state.value.workflow.unsupported)
        assertEquals(0, keyboardFallbacks)
        assertFalse(R.string.car_voice_server_unsupported in messages)
        assertEquals(listOf(R.string.car_voice_changed), messages)
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertFalse(tempFile.exists())
    }

    @Test
    fun recordingReadFailureMidStreamNotifiesControllerStopsTimerAndCleansTempFile() = runTest {
        val store = signedInStore()
        val tempFile = File.createTempFile(CAR_DICTATION_TEMP_PREFIX, CAR_DICTATION_TEMP_SUFFIX, tempDir)
        val firstChunkRead = CountDownLatch(1)
        val failNow = CountDownLatch(1)
        val failureDelivered = CountDownLatch(1)
        val released = AtomicBoolean(false)
        val readCalls = AtomicInteger(0)

        val failingSource = object : PcmAudioSource {
            override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
                return if (readCalls.getAndIncrement() == 0) {
                    buffer.fill(1, offset, offset + 1024)
                    firstChunkRead.countDown()
                    1024
                } else {
                    failNow.await(5, TimeUnit.SECONDS)
                    AudioRecord.ERROR_DEAD_OBJECT
                }
            }

            override fun stop() {}

            override fun release() {
                released.set(true)
            }
        }

        val recorder = object : CarAudioRecorder {
            override fun start(
                maxDurationSeconds: Int,
                onMaxDurationReached: () -> Unit,
                onRecordingFailed: (Throwable) -> Unit,
            ): AudioRecordingSession {
                return AndroidWavRecordingSession(
                    audioSource = failingSource,
                    sampleRate = 16_000,
                    bufferSize = 4_096,
                    tempFile = tempFile,
                    maxDurationSeconds = maxDurationSeconds,
                    onMaxDurationReached = onMaxDurationReached,
                    onRecordingFailed = { err ->
                        onRecordingFailed(err)
                        failureDelivered.countDown()
                    },
                )
            }
        }

        val messages = mutableListOf<Int>()
        var keyboardFallbacks = 0
        val controller = CarDictationSessionController(
            store = store.workflows,
            recorder = recorder,
            scope = newControllerScope(),
            currentTarget = { store.state.value.composerKey() },
            localeLanguage = { "zh" },
            onFallbackToKeyboard = { keyboardFallbacks++ },
            onNotifyMessage = { messages += it },
            onNotifyDetail = {},
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        controller.startRecording(key, store.workflows.generation)
        assertTrue(firstChunkRead.await(5, TimeUnit.SECONDS))
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
        assertEquals(2, controller.uiState.value.elapsedSeconds)

        // Simulate AudioRecord.read returning ERROR_DEAD_OBJECT at second 2.
        failNow.countDown()
        assertTrue(failureDelivered.await(5, TimeUnit.SECONDS))
        runCurrent()

        assertTrue("Microphone must be released on read failure", released.get())
        assertFalse("Temp audio file must be deleted on read failure", tempFile.exists())
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertEquals(1, keyboardFallbacks)
        assertEquals(listOf(R.string.car_voice_record_interrupted), messages)

        // Advancing past 60s must not trigger any timer tick or transcribe upload.
        advanceTimeBy(60_000L)
        advanceUntilIdle()
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertNull(api.lastAudioBytes)
        assertEquals(1, keyboardFallbacks)
    }

    private fun TestScope.interruptionController(
        store: AppStore,
        recorder: CarAudioRecorder,
        messages: MutableList<Int>,
        io: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
        scope: CoroutineScope = newControllerScope(),
    ) = CarDictationSessionController(
        store = store.workflows,
        recorder = recorder,
        scope = scope,
        currentTarget = { store.state.value.composerKey() },
        localeLanguage = { "zh" },
        onFallbackToKeyboard = { fail("An interruption must not take focus back") },
        onNotifyMessage = { messages += it },
        onNotifyDetail = { fail(it) },
        ioDispatcher = io,
    )

    @Test
    fun dialogHandoffStartsOnceAndExternalFocusLossNeverRestartsOnReturn() = runTest {
        val store = signedInStore()
        val file = createTempAudioFile()
        val recorder = FakeCarAudioRecorder(file)
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        controller.requestRecording(key, store.workflows.generation)
        controller.onDialogFocusChanged(false)
        controller.onHostLifecycleEvent(Lifecycle.Event.ON_RESUME)
        advanceTimeBy(500)
        assertEquals(CarDictationPhase.AwaitingFocus, controller.uiState.value.phase)
        assertEquals(0, recorder.startCalls)
        controller.onDialogFocusChanged(true)
        controller.onDialogFocusChanged(true)
        controller.requestRecording(key, store.workflows.generation)
        advanceTimeBy(2_001)
        assertEquals(2, controller.uiState.value.elapsedSeconds)
        assertTrue(messages.isEmpty())
        controller.onDialogFocusChanged(false) // Adjacent split window, no lifecycle event.
        assertEquals(CarDictationUiState(), controller.uiState.value)
        assertFalse(file.exists())
        controller.onDialogFocusChanged(true)
        controller.onHostLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        controller.onHostLifecycleEvent(Lifecycle.Event.ON_STOP)
        recorder.lastOnMaxDuration()
        advanceUntilIdle()
        assertEquals(1, recorder.startCalls)
        assertEquals(1, recorder.lastSession!!.cancelCalls)
        assertEquals(listOf(R.string.car_voice_interrupted), messages)
        assertNull(api.lastAudioBytes)
    }

    @Test
    fun dialogNeverGainingFocusExpiresWithoutStartingMicrophone() = runTest {
        val store = signedInStore()
        val recorder = FakeCarAudioRecorder()
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        controller.requestRecording(key, store.workflows.generation)
        controller.onDialogFocusChanged(false)
        advanceUntilIdle()
        controller.onDialogFocusChanged(true)
        assertEquals(0, recorder.startCalls)
        assertEquals(CarDictationUiState(), controller.uiState.value)
        assertEquals(listOf(R.string.car_voice_interrupted), messages)
        assertNull(api.lastAudioBytes)
    }

    @Test
    fun pauseOrStopWithoutFocusEventDiscardsAudioAndStaleCallbacksCannotEndNextRecording() = runTest {
        val store = signedInStore()
        val recorder = FakeCarAudioRecorder()
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        for (event in listOf(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP)) {
            val file = createTempAudioFile()
            recorder.nextFile = file
            controller.startRecording(key, store.workflows.generation)
            val previousFailure = recorder.lastOnRecordingFailed!!
            val previousLimit = recorder.lastOnMaxDuration
            controller.onHostLifecycleEvent(event)
            assertFalse(file.exists())
            assertEquals(1, recorder.lastSession!!.cancelCalls)
            assertEquals(CarDictationUiState(), controller.uiState.value)
            recorder.nextFile = createTempAudioFile()
            controller.startRecording(key, store.workflows.generation)
            previousFailure(RecordingSilencedException())
            previousLimit()
            runCurrent()
            assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
            controller.cancel()
            controller.cancel()
            assertEquals(1, recorder.lastSession!!.cancelCalls)
        }
        advanceUntilIdle()
        assertEquals(List(2) { R.string.car_voice_interrupted }, messages)
        assertNull(api.lastAudioBytes)
    }

    @Test
    fun silencingWinsAgainstQueuedRecorderLimitAndTimerFinalization() = runTest {
        val store = signedInStore()
        val recorder = FakeCarAudioRecorder(createTempAudioFile())
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        controller.startRecording(key, store.workflows.generation)
        recorder.lastOnMaxDuration()
        recorder.lastOnRecordingFailed!!(RecordingSilencedException())
        advanceUntilIdle()
        assertFalse(recorder.nextFile!!.exists())
        assertEquals(1, recorder.lastSession!!.cancelCalls)
        assertEquals(CarDictationUiState(), controller.uiState.value)

        recorder.nextFile = createTempAudioFile()
        controller.startRecording(key, store.workflows.generation)
        val gate = CompletableDeferred<Unit>()
        recorder.lastSession!!.beforeFinalize = { gate.await() }
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(CarDictationPhase.Transcribing, controller.uiState.value.phase)
        recorder.lastOnRecordingFailed!!(RecordingSilencedException())
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, recorder.lastSession!!.cancelCalls)
        assertFalse(recorder.nextFile!!.exists())
        assertEquals(CarDictationUiState(), controller.uiState.value)
        assertEquals(List(2) { R.string.car_voice_interrupted }, messages)
        assertNull(api.lastAudioBytes)
        assertEquals("", store.state.value.activeChat().draft)
        assertEquals(0, api.sendCalls)
    }

    @Test
    fun silencedConfigurationDiscoveredOnlyDuringStopDiscardsTheRecording() = runTest {
        val store = signedInStore()
        val recorder = FakeCarAudioRecorder(createTempAudioFile())
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        controller.startRecording(key, store.workflows.generation)
        recorder.lastSession!!.beforeFinalize = { throw RecordingSilencedException() }
        controller.stopAndTranscribe()
        advanceUntilIdle()
        assertEquals(CarDictationUiState(), controller.uiState.value)
        assertFalse(recorder.nextFile!!.exists())
        assertEquals(1, recorder.lastSession!!.cancelCalls)
        assertEquals(listOf(R.string.car_voice_interrupted), messages)
        assertNull(api.lastAudioBytes)
    }

    @Test
    fun windowLossDuringWavReadBlocksUploadButDoesNotDiscardAlreadyStartedTranscription() = runTest {
        val store = signedInStore()
        val recorder = FakeCarAudioRecorder(createTempAudioFile())
        val reads = ArrayDeque<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                reads.addLast(block)
            }
        }
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages, io)
        controller.startRecording(key, store.workflows.generation)
        recorder.lastOnMaxDuration()
        runCurrent()
        assertEquals(CarDictationPhase.Transcribing, controller.uiState.value.phase)
        controller.onDialogFocusChanged(false)
        reads.removeFirst().run()
        advanceUntilIdle()
        assertFalse(recorder.nextFile!!.exists())
        assertNull(api.lastAudioBytes)
        assertEquals(CarDictationUiState(), controller.uiState.value)

        recorder.nextFile = createTempAudioFile()
        val gate = CompletableDeferred<Unit>()
        api.beforeTranscribe = { gate.await() }
        controller.startRecording(key, store.workflows.generation)
        recorder.lastOnMaxDuration()
        runCurrent()
        reads.removeFirst().run()
        runCurrent()
        assertNotNull(api.lastAudioBytes)
        controller.onDialogFocusChanged(false)
        controller.onHostLifecycleEvent(Lifecycle.Event.ON_STOP)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("默认转写", store.state.value.activeChat().draft)
        assertFalse(recorder.nextFile!!.exists())
        assertEquals(listOf(R.string.car_voice_interrupted), messages)
        assertEquals(0, api.sendCalls)
    }

    internal class FakeCarAudioRecorder(
        var nextFile: File? = null,
        var pcmBytes: Long = 3_200,
        var startError: Exception? = null,
    ) : CarAudioRecorder {
        var startCalls = 0
        var lastSession: FakeSession? = null
        lateinit var lastOnMaxDuration: () -> Unit
        var lastOnRecordingFailed: ((Throwable) -> Unit)? = null

        override fun start(
            maxDurationSeconds: Int,
            onMaxDurationReached: () -> Unit,
            onRecordingFailed: (Throwable) -> Unit,
        ): AudioRecordingSession {
            startCalls++
            startError?.let { throw it }
            lastOnMaxDuration = onMaxDurationReached
            lastOnRecordingFailed = onRecordingFailed
            val session = FakeSession(requireNotNull(nextFile), pcmBytes)
            lastSession = session
            return session
        }

        class FakeSession(
            private val file: File,
            private val pcmBytes: Long,
        ) : AudioRecordingSession {
            var cancelled = false
            var cancelCalls = 0
            var beforeFinalize: suspend () -> Unit = {}

            override suspend fun stopAndFinalize(): RecordedAudioFile? {
                beforeFinalize()
                if (cancelled) {
                    deleteTempAudioFileQuietly(file)
                    return null
                }
                return RecordedAudioFile(file = file, durationMs = 1_000L, pcmBytes = pcmBytes)
            }

            override fun cancelAndDelete() {
                cancelCalls++
                cancelled = true
                deleteTempAudioFileQuietly(file)
            }
        }
    }

    internal class DictationFakeService(
        private val username: String = "alice",
        private val token: String = "token",
    ) : AppService {
        var loginOutcome: LoginOutcome.Authenticated = LoginOutcome.Authenticated(UserPublic("u", username), token)
        var meError: Exception? = null
        var sendCalls = 0
        var beforeTranscribe: suspend () -> Unit = {}
        var transcribeError: Exception? = null
        var transcribeResponse = AudioTranscribeResponse(text = "默认转写")
        var lastAudioBytes: ByteArray? = null
        var lastFileName: String? = null
        var lastMimeType: String? = null
        var lastLanguage: String? = null

        override suspend fun login(username: String, password: String) = loginOutcome

        override suspend fun verifyTwoFactor(challenge: String, code: String) = loginOutcome

        override suspend fun pair(code: String) = loginOutcome

        override suspend fun me(): UserPublic {
            meError?.let { throw it }
            return UserPublic("u", username)
        }

        override suspend fun logout() {}
        override fun close() {}

        var sessionList = listOf(SessionInfo("s1", "one"), SessionInfo("s2", "two"))
        var beforeCreate: suspend () -> Unit = {}

        override suspend fun workspaces() = HappyClawApiClient.WorkspacesWithSessions(
            workspaces = listOf(WorkspaceGroup(ws, "Main", "main")),
            sessionsByWorkspace = mapOf(ws to sessionList),
        )

        override suspend fun createSession(ws: String, name: String): SessionInfo {
            beforeCreate()
            return SessionInfo("created", name)
        }

        override suspend fun agents(): List<AgentProfile> = emptyList()
        override suspend fun automations(): List<AutomationItem> = emptyList()

        override suspend fun send(
            ws: String,
            sid: String,
            text: String,
            images: List<OutgoingImageAttachment>,
            mode: FollowUpMode,
            clientId: String,
        ): MessageCreateResponse {
            sendCalls++
            return MessageCreateResponse(messageId = "m1", disposition = "started", runId = "r1")
        }

        override suspend fun transcribeAudio(
            audioBytes: ByteArray,
            fileName: String,
            mimeType: String,
            language: String?,
        ): AudioTranscribeResponse {
            lastAudioBytes = audioBytes
            lastFileName = fileName
            lastMimeType = mimeType
            lastLanguage = language
            beforeTranscribe()
            transcribeError?.let { throw it }
            return transcribeResponse
        }
    }
}
