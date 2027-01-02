package io.happyclaw.android

import android.app.Activity
import android.media.AudioRecord
import android.speech.RecognizerIntent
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

    private lateinit var scheduler: TestCoroutineScheduler
    private fun TestScope.newControllerScope(): CoroutineScope {
        scheduler = testScheduler
        return CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)).also { controllerScopes += it }
    }

    private fun TestScope.newStore(
        credentials: MemoryCredentials = MemoryCredentials(),
        serviceFactory: (String, String?) -> AppService = { _, _ -> api },
        cache: File? = null,
        clock: () -> Long = { testScheduler.currentTime },
    ): AppStore =
        AppStore(
            dictationCacheDir = cache,
            dictationDispatcher = StandardTestDispatcher(testScheduler),
            credentials = credentials,
            appearanceRepository = MemoryAppearance(),
            serviceFactory = serviceFactory,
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
            streamClock = clock,
        ).also { stores += it }

    private suspend fun TestScope.signedInStore(): AppStore {
        val store = newStore()
        store.signIn("https://claw.example", "alice", "pw")
        advanceUntilIdle()
        return store
    }

    // Existing recording scenarios assume the dialog has already acquired input focus.
    private fun CarDictationSessionController.startRecording(target: String, generation: Long) {
        requestRecording(target, generation)
        scheduler.runCurrent()
        confirmUpload()
        onDialogFocusChanged(true)
        scheduler.runCurrent()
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

    @Test fun systemSpeechErrorsOfferBuiltInWithoutRecordingOrAppendingUntilConfirmed() = runTest {
        val app = signedInStore()
        val store = app.workflows
        val recorder = FakeCarAudioRecorder(createTempAudioFile())
        val offered = mutableListOf<Int>()
        val notices = mutableListOf<Int>()
        val controller = CarDictationSessionController(store, recorder, newControllerScope(),
            { app.state.value.composerKey() }, { "zh" }, { fail() }, { notices += it }, { fail(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler))
        val epoch = store.generation
        fun result(code: Int, words: String?) = controller.onSystemSpeechResult(key, epoch, code, words) { offered += it }
        result(Activity.RESULT_CANCELED, "杂音")
        result(RecognizerIntent.RESULT_NETWORK_ERROR, "杂音")
        result(RecognizerIntent.RESULT_AUDIO_ERROR, null)
        result(Activity.RESULT_OK, null)
        result(Activity.RESULT_OK, "  \n ")
        assertEquals(listOf(R.string.car_voice_system_cancelled, R.string.car_voice_system_failed,
            R.string.car_voice_system_failed, R.string.car_voice_system_empty, R.string.car_voice_system_empty), offered)
        assertEquals(0, recorder.startCalls)
        assertEquals("", app.state.value.activeChat().draft)
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        controller.requestRecording(key, epoch)
        runCurrent()
        assertEquals(CarDictationPhase.Disclosure, controller.uiState.value.phase)
        controller.cancel()
        result(Activity.RESULT_OK, "  正常结果  ")
        assertEquals("正常结果", app.state.value.activeChat().draft)
        app.selectSession(ws, "s2")
        result(Activity.RESULT_OK, "过期")
        result(Activity.RESULT_CANCELED, null)
        controller.onSystemSpeechResult("$ws#agent:s2", epoch - 1, Activity.RESULT_OK, null) { fail() }
        assertEquals(List(3) { R.string.car_voice_changed }, notices)
        assertEquals(5, offered.size)
        assertEquals("", app.state.value.activeChat().draft)
        assertEquals(0, api.sendCalls)
    }

    @Test
    fun formatDictationDurationPadsMinutesAndSeconds() {
        assertEquals("00:00 / 01:00", formatDictationDuration(0, 60))
        assertEquals("00:12 / 01:00", formatDictationDuration(12, 60))
        assertEquals("01:00 / 01:00", formatDictationDuration(60, 60))
        assertEquals("00:00 / 01:00", formatDictationDuration(-3, 60))
    }

    @Test fun linkedRecordingPreviewsOnlyNewWordsAndLeavesDraftAndAttachmentsUntouched() = runTest {
        val app = signedInStore()
        val store = app.workflows
        store.draft("尚未发送")
        store.addImage(OutgoingImageAttachment(data = "image"))
        val scope = newControllerScope()
        val intercom = CarIntercom(store, scope, null)
        val file = createTempAudioFile()
        val controller = CarDictationSessionController(store, FakeCarAudioRecorder(file), scope,
            { app.state.value.composerKey() }, { "zh" }, { fail() }, { fail("notice $it") }, { fail(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler), intercom = intercom)
        controller.onVoiceInputTriggered(false, true, { _, _ -> fail() },
            { target, epoch -> controller.startRecording(target, epoch) }, autoSendAndSpeakVoice = true)
        assertTrue(controller.uiState.value.intercom)
        controller.stopAndTranscribe()
        runCurrent()
        assertFalse(file.exists())
        assertEquals(IntercomState.Preview("默认转写", 2500), intercom.state.value)
        advanceTimeBy(2499); runCurrent()
        assertEquals(0, api.sendCalls)
        advanceTimeBy(1); runCurrent()
        assertEquals(1, api.sendCalls)
        val chat = app.state.value.activeChat()
        assertEquals("尚未发送", chat.draft)
        assertEquals(1, chat.images.size)
        assertEquals("默认转写", chat.messages.single { it.id == "m1" }.content)
        assertTrue(chat.messages.single { it.id == "m1" }.attachments.isNullOrEmpty())
        assertEquals(IntercomState.Waiting, intercom.state.value)
        controller.onHostLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        assertEquals(IntercomState.Idle, intercom.state.value)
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

        val upload = CompletableDeferred<Unit>()
        api.beforeTranscribe = { upload.await() }
        controller.stopAndTranscribe()
        assertEquals(CarDictationPhase.Stopping, controller.uiState.value.phase)
        runCurrent()
        assertEquals(CarDictationPhase.Transcribing, controller.uiState.value.phase)
        upload.complete(Unit)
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

    @Test fun startupAndLogoutSweepLegacyAndDedicatedWavsButKeepActiveAndUnrelatedFiles() = runTest {
        val active = createDictationWav(tempDir)
        assertEquals(File(tempDir, "dictation"), active.parentFile)
        val other = File(active.parentFile, "music.wav").apply { createNewFile() }
        fun residue() = createDictationWav(tempDir).also(::unmarkCarDictationFileActive)
        try {
            val legacy = createTempAudioFile()
            val abandoned = residue()
            val store = newStore(cache = tempDir)
            assertTrue(abandoned.exists())
            runCurrent()
            assertFalse(legacy.exists())
            assertFalse(abandoned.exists())
            assertTrue(active.exists())
            store.signIn("https://claw.example", "alice", "pw")
            advanceUntilIdle()
            val beforeLogout = residue()
            store.signOut()
            assertTrue(beforeLogout.exists())
            advanceUntilIdle()
            assertFalse(beforeLogout.exists())
            assertTrue(other.exists())
            assertTrue(active.exists())
        } finally {
            deleteTempAudioFileQuietly(active)
        }
    }

    @Test fun warmupAndTapShareOneStatusCheckBeforeDisclosureAndPermission() = runTest {
        val store = signedInStore()
        val workflow = store.workflows
        val gate = CompletableDeferred<Unit>()
        api.status = { gate.await(); AudioTranscribeStatus(true) }
        val recorder = FakeCarAudioRecorder(createTempAudioFile())
        val controller = interruptionController(store, recorder, mutableListOf())
        val warm = async { workflow.checkTranscriptionCapability() }
        var permissions = 0
        controller.requestRecording(key, workflow.generation) { permissions++ }
        runCurrent()
        assertEquals(CarDictationPhase.Checking, controller.uiState.value.phase)
        controller.onDialogFocusChanged(true)
        assertEquals(0, permissions)
        assertEquals(0, recorder.startCalls)
        gate.complete(Unit)
        runCurrent()
        assertEquals(TranscriptionCapability.Available, warm.await())
        assertEquals(CarDictationPhase.Disclosure, controller.uiState.value.phase)
        assertEquals("https://claw.example", controller.uiState.value.server)
        controller.cancel()
        assertFalse(workflow.dictationUploadConfirmed)
        controller.requestRecording(key, workflow.generation) { permissions++ }
        runCurrent()
        controller.confirmUpload()
        controller.confirmUpload()
        assertEquals(1, permissions)
        assertEquals(0, recorder.startCalls)
        controller.requestRecording(key, workflow.generation)
        runCurrent()
        assertEquals(CarDictationPhase.AwaitingFocus, controller.uiState.value.phase)
        assertEquals(1, api.statusCalls)
        controller.cancel()
        store.signOut()
        assertFalse(workflow.dictationUploadConfirmed)
        assertEquals(TranscriptionCapability.Unknown, workflow.transcriptionCapability)
    }

    @Test fun temporaryFailureAndDisabledStatusBlockRecordingAndLegacyPostCanRecover() = runTest {
        val store = signedInStore()
        val workflow = store.workflows
        val recorder = FakeCarAudioRecorder(createTempAudioFile())
        val messages = mutableListOf<Int>()
        var fallbacks = 0
        val controller = CarDictationSessionController(workflow, recorder, newControllerScope(),
            { key }, { "zh" }, { fallbacks++ }, { messages += it }, { fail(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler))
        api.status = { delay(6_000); AudioTranscribeStatus(true) }
        controller.requestRecording(key, workflow.generation) { fail() }
        advanceUntilIdle()
        assertEquals(TranscriptionCapability.TemporarilyUnavailable, workflow.transcriptionCapability)
        assertFalse(workflow.isAudioTranscribeUnsupported)
        assertEquals(CarDictationUiState(), controller.uiState.value)
        api.status = { throw IOException("offline") }
        controller.startRecording(key, workflow.generation)
        assertEquals(TranscriptionCapability.TemporarilyUnavailable, workflow.transcriptionCapability)
        api.status = { AudioTranscribeStatus(false) }
        controller.startRecording(key, workflow.generation)
        assertEquals(TranscriptionCapability.Unsupported, workflow.transcriptionCapability)
        assertTrue(workflow.isAudioTranscribeUnsupported)
        assertEquals(0, recorder.startCalls)
        assertEquals(3, fallbacks)
        assertEquals(listOf(R.string.car_voice_temporary, R.string.car_voice_temporary, R.string.car_voice_server_unsupported), messages)
        advanceTimeBy(60_001)
        api.status = { null }
        controller.startRecording(key, workflow.generation)
        assertEquals(TranscriptionCapability.Unknown, workflow.transcriptionCapability)
        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
        controller.stopAndTranscribe()
        advanceUntilIdle()
        assertEquals(TranscriptionCapability.Available, workflow.transcriptionCapability)
        assertEquals("默认转写", store.state.value.activeChat().draft)
        assertEquals(0, api.sendCalls)
    }

    @Test fun concurrentWarmupTimeoutIsSharedWithQueuedTapAndNextTapRetriesImmediately() = runTest {
        val store = signedInStore()
        val workflow = store.workflows
        val recorder = FakeCarAudioRecorder(createTempAudioFile())
        val messages = mutableListOf<Int>()
        var fallbacks = 0
        val controller = CarDictationSessionController(workflow, recorder, newControllerScope(),
            { key }, { "zh" }, { fallbacks++ }, { messages += it }, { fail(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler))
        api.status = { delay(6_000); AudioTranscribeStatus(true) }
        val warm = async { workflow.checkTranscriptionCapability() }
        runCurrent()
        controller.requestRecording(key, workflow.generation) { fail() }
        runCurrent()
        assertEquals(CarDictationPhase.Checking, controller.uiState.value.phase)
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(TranscriptionCapability.TemporarilyUnavailable, warm.await())
        assertEquals(1, api.statusCalls)
        assertEquals(CarDictationUiState(), controller.uiState.value)
        assertEquals(1, fallbacks)
        assertEquals(listOf(R.string.car_voice_temporary), messages)

        // A new tap after that round immediately retries and proceeds once the server responds.
        api.status = { AudioTranscribeStatus(true) }
        controller.requestRecording(key, workflow.generation)
        runCurrent()
        assertEquals(2, api.statusCalls)
        assertEquals(CarDictationPhase.Disclosure, controller.uiState.value.phase)
        controller.cancel()

        // If a warm-up is cancelled before finishing, a queued tap runs its own probe.
        advanceTimeBy(60_001)
        var calls = 0
        api.status = { if (++calls == 1) awaitCancellation() else AudioTranscribeStatus(true) }
        val cancelledWarm = async { workflow.checkTranscriptionCapability() }
        runCurrent()
        controller.requestRecording(key, workflow.generation)
        runCurrent()
        cancelledWarm.cancelAndJoin()
        runCurrent()
        assertEquals(4, api.statusCalls)
        assertEquals(CarDictationPhase.Disclosure, controller.uiState.value.phase)
        controller.cancel()
    }

    @Test fun queuedTapHonorsDisabledWarmupEvenIfClockMovesBackBeforeItResumes() = runTest {
        var now = 1_000L
        val store = newStore(clock = { now })
        store.signIn("https://claw.example", "alice", "pw")
        advanceUntilIdle()
        val workflow = store.workflows
        val recorder = FakeCarAudioRecorder()
        val messages = mutableListOf<Int>()
        var fallbacks = 0
        val controller = CarDictationSessionController(workflow, recorder, newControllerScope(),
            { key }, { "zh" }, { fallbacks++ }, { messages += it }, { fail(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        api.status = { gate.await(); AudioTranscribeStatus(false) }
        val warm = async {
            val result = workflow.checkTranscriptionCapability()
            now -= 100L
            result
        }
        runCurrent()
        controller.requestRecording(key, workflow.generation) { fail() }
        runCurrent()
        assertEquals(CarDictationPhase.Checking, controller.uiState.value.phase)
        gate.complete(Unit)
        runCurrent()
        assertEquals(TranscriptionCapability.Unsupported, warm.await())
        assertEquals(1, api.statusCalls)
        assertEquals(CarDictationUiState(), controller.uiState.value)
        assertEquals(1, fallbacks)
        assertEquals(listOf(R.string.car_voice_server_unsupported), messages)
        assertEquals(0, recorder.startCalls)
    }

    @Test fun cancelledAndStaleProbesCannotPoisonOrExpireAnotherAccount() = runTest {
        val store = signedInStore()
        val workflow = store.workflows
        api.status = { awaitCancellation() }
        val probe = async { workflow.checkTranscriptionCapability() }
        runCurrent()
        probe.cancelAndJoin()
        assertEquals(TranscriptionCapability.Unknown, workflow.transcriptionCapability)
        val gate = CompletableDeferred<Unit>()
        api.status = { withContext(NonCancellable) { gate.await(); throw HappyClawApiError.Unauthorized() } }
        val stale = async { workflow.checkTranscriptionCapability() }
        runCurrent()
        store.signIn("https://other.example", "bob", "pw")
        runCurrent()
        api.status = { AudioTranscribeStatus(true) }
        assertEquals(TranscriptionCapability.Available, workflow.checkTranscriptionCapability())
        gate.complete(Unit)
        stale.join()
        assertTrue(stale.isCancelled)
        assertEquals(ConnectionState.connected, store.state.value.connection)
        assertEquals(TranscriptionCapability.Available, workflow.transcriptionCapability)
        advanceTimeBy(60_001)
        api.status = { throw HappyClawApiError.Unauthorized() }
        val expired = async { workflow.checkTranscriptionCapability() }
        expired.join()
        assertTrue(expired.isCancelled)
        assertEquals(ConnectionState.signedOut, store.state.value.connection)
    }

    @Test fun retiredAccountCannotStartAQueuedMicrophoneOpen() = runTest {
        val store = signedInStore()
        val recorder = FakeCarAudioRecorder(createTempAudioFile())
        val queued = ArrayDeque<Runnable>()
        val audio = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queued.addLast(block) }
        }
        val controller = CarDictationSessionController(store.workflows, recorder, newControllerScope(),
            { key }, { "zh" }, { fail() }, { fail() }, { fail(it) }, audioDispatcher = audio)
        controller.startRecording(key, store.workflows.generation)
        assertEquals(CarDictationPhase.Starting, controller.uiState.value.phase)
        store.signOut()
        queued.removeFirst().run()
        runCurrent()
        assertEquals(0, recorder.startCalls)
        assertEquals(CarDictationUiState(), controller.uiState.value)
    }

    @Test fun focusLossAndCancelDuringDeviceStartupDiscardLateSessionAndAllowRetry() = runTest {
        val store = signedInStore()
        val recorder = FakeCarAudioRecorder()
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        for (loseFocus in listOf(true, false)) {
            val file = createTempAudioFile()
            recorder.nextFile = file
            recorder.onStart = {
                assertEquals(CarDictationPhase.Starting, controller.uiState.value.phase)
                controller.stopAndTranscribe()
                if (loseFocus) controller.onDialogFocusChanged(false) else controller.cancel()
                controller.onDialogFocusChanged(true)
            }
            controller.startRecording(key, store.workflows.generation)
            advanceUntilIdle()
            assertEquals(CarDictationUiState(), controller.uiState.value)
            assertEquals(1, recorder.lastSession!!.cancelCalls)
            assertFalse(file.exists())
            assertNull(api.lastAudioBytes)
        }
        recorder.onStart = {}
        controller.requestRecording(key, store.workflows.generation)
        runCurrent()
        controller.onDialogFocusChanged(true)
        assertEquals(CarDictationPhase.Starting, controller.uiState.value.phase)
        controller.cancel()
        runCurrent()
        assertEquals(2, recorder.startCalls)
        recorder.nextFile = createTempAudioFile()
        controller.startRecording(key, store.workflows.generation)
        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
        assertEquals(listOf(R.string.car_voice_interrupted), messages)
        controller.cancel()
        runCurrent()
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
                checkActive: () -> Unit,
                onQuietPcm: () -> Unit,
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
    ) = CarDictationSessionController(
        store = store.workflows,
        recorder = recorder,
        scope = newControllerScope(),
        currentTarget = { store.state.value.composerKey() },
        localeLanguage = { "zh" },
        onFallbackToKeyboard = { fail("An interruption must not take focus back") },
        onNotifyMessage = { messages += it },
        onNotifyDetail = { fail(it) },
        ioDispatcher = io,
        audioDispatcher = StandardTestDispatcher(testScheduler),
    )

    @Test fun sharedAudioPreemptionDrainsRecorderBeforePlaybackAndDenialKeepsMicClosed() = runTest {
        val store = signedInStore()
        val recorder = FakeCarAudioRecorder(createTempAudioFile())
        val window = CarRestSessionTest.Window()
        var grant = false
        val audio = CarAudioCoordinator(WindowPolicyCoordinator(window)) {
            object : BriefingAudioFocus {
                override fun request(onLoss: () -> Unit) = grant
                override fun abandon() {}
            }
        }
        val controller = CarDictationSessionController(store.workflows, recorder, newControllerScope(),
            { store.state.value.composerKey() }, { "zh" }, { fail() }, {}, { fail(it) },
            ioDispatcher = StandardTestDispatcher(testScheduler), audio = audio)
        controller.startRecording(key, store.workflows.generation)
        assertEquals(0, recorder.startCalls)
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        grant = true
        controller.startRecording(key, store.workflows.generation)
        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
        assertTrue(window.keepAwake)
        val reading = audio.channel(CarAudioCoordinator.Session.ReplyReading)
        assertTrue(reading.request { fail() })
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertFalse(window.keepAwake)
        reading.awaitSilence()
        assertTrue(recorder.lastSession!!.cancelled)
        assertNull(api.lastAudioBytes)
        reading.abandon()

        val draining = CompletableDeferred<Unit>()
        audio.retiringRecorder(draining)
        var launches = 0
        fun handoff() = controller.onVoiceInputTriggered(true, false, { _, _ -> launches++ }, { _, _ -> fail() })
        handoff()
        assertTrue(window.keepAwake)
        controller.onHostLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        draining.complete(Unit)
        runCurrent()
        assertEquals(0, launches)
        assertFalse(window.keepAwake)
        handoff()
        assertEquals(1, launches)
        controller.onHostLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        assertNull(audio.active)
    }

    @Test fun focusLossDuringPreflightSilentlyDiscardsLateStatusAndAllowsRetry() = runTest {
        val store = signedInStore()
        val workflow = store.workflows
        val recorder = FakeCarAudioRecorder()
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        val gate = CompletableDeferred<Unit>()
        api.status = { withContext(NonCancellable) { gate.await(); AudioTranscribeStatus(false) } }
        controller.requestRecording(key, workflow.generation) { fail("Unexpected permission request") }
        runCurrent()
        assertEquals(1, api.statusCalls)
        controller.onDialogFocusChanged(false) // Initial attachment, before the dialog gains focus.
        assertEquals(CarDictationPhase.Checking, controller.uiState.value.phase)
        controller.onDialogFocusChanged(true)
        controller.onDialogFocusChanged(false)
        assertEquals(CarDictationUiState(), controller.uiState.value)
        gate.complete(Unit)
        advanceUntilIdle()
        controller.onDialogFocusChanged(true)
        assertEquals(CarDictationUiState(), controller.uiState.value)
        assertEquals(TranscriptionCapability.Unknown, workflow.transcriptionCapability)
        assertFalse(workflow.dictationUploadConfirmed)
        assertTrue(messages.isEmpty())
        assertEquals(0, recorder.startCalls)

        api.status = { AudioTranscribeStatus(true) }
        controller.requestRecording(key, workflow.generation)
        runCurrent()
        assertEquals(2, api.statusCalls)
        assertEquals(CarDictationPhase.Disclosure, controller.uiState.value.phase)
        controller.cancel()
    }

    @Test fun disclosureDismissedByFocusLossOrBackgroundingNeverGrantsConsent() = runTest {
        val store = signedInStore()
        val workflow = store.workflows
        val recorder = FakeCarAudioRecorder()
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        for (event in listOf(null, Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP)) {
            controller.requestRecording(key, workflow.generation) { fail("Unexpected permission request") }
            runCurrent()
            assertEquals(CarDictationPhase.Disclosure, controller.uiState.value.phase)
            controller.onDialogFocusChanged(true)
            if (event == null) controller.onDialogFocusChanged(false) else controller.onHostLifecycleEvent(event)
            assertEquals(CarDictationUiState(), controller.uiState.value)
            controller.confirmUpload()
            controller.onHostLifecycleEvent(Lifecycle.Event.ON_RESUME)
            controller.onDialogFocusChanged(true)
            advanceUntilIdle()
            assertFalse(workflow.dictationUploadConfirmed)
            assertEquals(CarDictationUiState(), controller.uiState.value)
            assertEquals(0, recorder.startCalls)
            assertNull(api.lastAudioBytes)
            assertTrue(messages.isEmpty())
        }
    }

    @Test
    fun dialogHandoffStartsOnceAndExternalFocusLossNeverRestartsOnReturn() = runTest {
        val store = signedInStore()
        val file = createTempAudioFile()
        val recorder = FakeCarAudioRecorder(file)
        val messages = mutableListOf<Int>()
        val controller = interruptionController(store, recorder, messages)
        controller.requestRecording(key, store.workflows.generation)
        runCurrent()
        controller.confirmUpload()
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
        runCurrent()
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
        runCurrent()
        controller.confirmUpload()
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
            runCurrent()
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
            runCurrent()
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
        assertEquals(CarDictationPhase.Stopping, controller.uiState.value.phase)
        assertNull(api.lastAudioBytes)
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
        var onStart: () -> Unit = {}
        var lastSession: FakeSession? = null
        lateinit var lastOnMaxDuration: () -> Unit
        var lastOnRecordingFailed: ((Throwable) -> Unit)? = null

        override fun start(
            maxDurationSeconds: Int,
            onMaxDurationReached: () -> Unit,
            onRecordingFailed: (Throwable) -> Unit,
            checkActive: () -> Unit,
            onQuietPcm: () -> Unit,
        ): AudioRecordingSession {
            checkActive()
            startCalls++
            onStart()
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
        var statusCalls = 0
        var status: suspend () -> AudioTranscribeStatus? = { AudioTranscribeStatus(true) }
        override suspend fun audioTranscribeStatus(): AudioTranscribeStatus? {
            statusCalls++
            return status()
        }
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
