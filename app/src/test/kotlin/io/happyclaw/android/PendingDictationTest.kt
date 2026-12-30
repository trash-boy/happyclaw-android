package io.happyclaw.android

import io.happyclaw.kit.*
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class PendingDictationTest {
    @get:Rule val root = TemporaryFolder()
    private val directory get() = root.root.resolve("pending_dictations")
    private val saved = ServerCredentials("https://claw.example", "alice", "tok")
    private val api = CarDictationTest.DictationFakeService()
    private val credentials = MemoryCredentials().apply { value = saved }
    private val network = MutableStateFlow(false)
    private val notices = mutableListOf<Int>()
    private lateinit var queue: PendingDictationQueue
    private lateinit var app: AppStore
    private val store get() = app.workflows
    private val target get() = requireNotNull(app.state.value.composerKey())

    private fun TestScope.open() {
        queue = PendingDictationQueue(root.root, { testScheduler.currentTime }, StandardTestDispatcher(testScheduler))
        val cache = MemorySnapshots().apply {
            values[saved] = StateSnapshot(selectedWorkspaceJid = "web:main", selectedSessionId = "s1")
        }
        app = AppStore(credentials, MemoryAppearance(), { _, _ -> api }, cache, scope = backgroundScope,
            networkMonitor = object : NetworkMonitor { override val available = network }, pendingDictations = queue)
        runCurrent()
    }

    private fun wav(value: Int) = root.newFile().apply {
        writeBytes(Pcm16WavCodec.encodeWav(ByteArray(3200) { value.toByte() }))
    }

    private val firstKey = SessionAddress.runtimeJid("web:main", "s1")
    private suspend fun PendingDictationQueue.enqueue(file: File) = enqueue(file, firstKey)

    private fun TestScope.record(file: File, waitForTimeout: Boolean = false): CarDictationSessionController {
        val controller = CarDictationSessionController(store, CarDictationTest.FakeCarAudioRecorder(file),
            backgroundScope, { app.state.value.composerKey() }, { "zh" }, {}, { notices += it }, {},
            ioDispatcher = StandardTestDispatcher(testScheduler))
        val needsDisclosure = !store.dictationUploadConfirmed
        controller.requestRecording(target, store.generation)
        if (waitForTimeout) {
            advanceTimeBy(5_000)
            assertEquals(CarDictationPhase.Checking, controller.uiState.value.phase)
        }
        runCurrent()
        if (needsDisclosure) {
            assertEquals(CarDictationPhase.Disclosure, controller.uiState.value.phase)
            assertEquals(saved.serverURL, controller.uiState.value.server)
            controller.confirmUpload()
        }
        assertEquals(CarDictationPhase.AwaitingFocus, controller.uiState.value.phase)
        controller.onDialogFocusChanged(true)
        runCurrent()
        assertEquals(CarDictationPhase.Recording, controller.uiState.value.phase)
        controller.stopAndTranscribe()
        runCurrent()
        return controller
    }

    private suspend fun retry() = queue.retry(store, target, store.generation, "zh")

    @Test fun movesOnlyCompleteFilesAndKeepsNewestFiveAcrossRestartThenExpiresAt24Hours() = runTest {
        open()
        assertFalse(queue.enqueue(root.newFile()))
        assertFalse(queue.enqueue(root.root.resolve("missing")))
        for (i in 1..6) {
            val file = wav(i)
            assertTrue(queue.enqueue(file))
            assertFalse(file.exists())
            assertEquals(minOf(i, 5), queue.count.value)
        }
        val files = directory.listFiles()!!
        assertEquals(5, files.size)
        assertTrue(files.all { it.extension == "wav" })
        assertEquals((2..6).toList(), files.map { it.readBytes().last().toInt() }.sorted())
        app.restoreSavedSession().join()
        assertEquals(5, queue.count.value)
        advanceTimeBy(86_399_999L)
        runCurrent()
        assertEquals(5, queue.count.value)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(0, queue.count.value)
        assertTrue(directory.listFiles()!!.isEmpty())
        assertNull(api.lastAudioBytes)
    }

    @Test fun networkClockRollbackKeepsFreshRecordingAndReschedulesEarlyExpiry() = runTest {
        var offset = 10_000L
        val disk = PendingDictationQueue(root.root, { testScheduler.currentTime + offset }, StandardTestDispatcher(testScheduler))
        disk.reset(saved)
        backgroundScope.launch { disk.watchExpiry() }
        assertTrue(disk.enqueue(wav(1)))
        runCurrent()
        offset -= 2_000L
        disk.prune()
        assertEquals(1, disk.count.value)
        advanceTimeBy(86_400_000L)
        runCurrent()
        assertEquals(1, disk.count.value)
        advanceTimeBy(1_999L)
        runCurrent()
        assertTrue(directory.listFiles()!!.single().isFile)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(0, disk.count.value)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun restoreAndPruneTolerateTenMinutesOfSkewButRejectFurtherFutureFiles() = runTest {
        var now = 1_000_000L
        fun disk() = PendingDictationQueue(root.root, { now }, StandardTestDispatcher(testScheduler))
        val first = disk()
        first.reset(saved)
        assertTrue(first.enqueue(wav(1)))
        now++
        assertTrue(first.enqueue(wav(2)))
        now = 400_000L
        val restored = disk()
        restored.restore(saved)
        assertEquals(1, restored.count.value)
        assertEquals(1, directory.listFiles()!!.single().readBytes().last().toInt())
        restored.prune()
        assertEquals(1, restored.count.value)
        now--
        restored.prune()
        assertEquals(0, restored.count.value)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    private fun separateVolumeWav() = object : File(wav(7).path) {
        override fun renameTo(dest: File) = false
    }

    @Test fun separateCacheVolumePublishesOnlyCompleteCopiesAndRemovesSource() = runTest {
        open()
        val source = separateVolumeWav()
        val expected = source.readBytes()
        val copy = async(start = CoroutineStart.UNDISPATCHED) { queue.enqueue(source) }
        assertEquals(0, queue.count.value)
        assertEquals("tmp", directory.listFiles()!!.single().extension)
        assertTrue(copy.await())
        assertFalse(source.exists())
        val savedFile = directory.listFiles()!!.single()
        assertEquals("wav", savedFile.extension)
        assertArrayEquals(expected, savedFile.readBytes())
        assertEquals(1, queue.count.value)
        assertNull(api.lastAudioBytes)
    }

    @Test fun failedCancelledAndClearedCopiesLeaveNoPartialAudioOrStaleQueueEntries() = runTest {
        open()
        val truncated = separateVolumeWav()
        val failed = async(start = CoroutineStart.UNDISPATCHED) { queue.enqueue(truncated) }
        truncated.writeBytes(byteArrayOf(1))
        assertFalse(failed.await())
        assertTrue(truncated.exists())
        assertTrue(directory.listFiles()!!.isEmpty())
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { queue.enqueue(separateVolumeWav()) }
        cancelled.cancelAndJoin()
        assertTrue(directory.listFiles()!!.isEmpty())
        val pending = async(start = CoroutineStart.UNDISPATCHED) { queue.enqueue(separateVolumeWav()) }
        queue.reset(saved.copy(username = "other"))
        assertFalse(pending.await())
        assertTrue(directory.listFiles()!!.isEmpty())
        assertEquals(0, queue.count.value)
    }

    @Test fun cleanupOnColdStartAndManualClearLeaveOtherFilesAlone() = runTest {
        var now = 1L
        val disk = PendingDictationQueue(root.root, { now }, StandardTestDispatcher(testScheduler))
        disk.reset(saved)
        val other = wav(8)
        assertTrue(disk.enqueue(wav(1)))
        now += 1000
        assertTrue(disk.enqueue(wav(2)))
        now += 86_399_000
        val restored = PendingDictationQueue(root.root, { now }, StandardTestDispatcher(testScheduler))
        restored.restore(saved)
        assertEquals(1, restored.count.value)
        assertEquals(2, directory.listFiles()!!.single().readBytes().last().toInt())
        restored.clear()
        restored.clear()
        assertEquals(0, restored.count.value)
        assertTrue(directory.listFiles()!!.isEmpty())
        assertTrue(other.isFile)
    }

    @Test fun preflightTimeoutAndIoFailureSaveWithoutUploadingEvenWhileNetworkStillLooksOnline() = runTest {
        open()
        assertFalse(store.isOffline)
        api.status = { awaitCancellation() }
        val controller = record(wav(1), waitForTimeout = true)
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertEquals(TranscriptionCapability.TemporarilyUnavailable, store.transcriptionCapability)
        api.status = { throw IOException("tunnel") }
        record(separateVolumeWav())
        assertEquals(2, api.statusCalls)
        assertEquals(List(2) { R.string.car_voice_saved }, notices)
        assertEquals(2, queue.count.value)
        assertNull(api.lastAudioBytes)
        assertEquals("", app.state.value.activeChat().draft)
        assertNull(retry())
        assertEquals("默认转写 默认转写", app.state.value.activeChat().draft)
        assertEquals(0, queue.count.value)
    }

    @Test fun permissionRoundTripPreservesLocalDisclosureEvenWhenNetworkRecovers() = runTest {
        open()
        api.status = { throw SocketTimeoutException() }
        val recorder = CarDictationTest.FakeCarAudioRecorder(wav(1))
        val controller = CarDictationSessionController(store, recorder, backgroundScope, { target }, { "zh" },
            { fail() }, { notices += it }, { fail(it) }, ioDispatcher = StandardTestDispatcher(testScheduler))
        var localOnly = false
        controller.requestRecording(target, store.generation) { localOnly = it }
        runCurrent()
        assertTrue(controller.uiState.value.saveLocally)
        assertEquals(CarDictationPhase.Disclosure, controller.uiState.value.phase)
        controller.confirmUpload()
        assertTrue(localOnly)
        assertEquals(0, recorder.startCalls)
        api.status = { AudioTranscribeStatus(true) }
        controller.requestRecording(target, store.generation, localOnly = localOnly)
        runCurrent()
        controller.onDialogFocusChanged(true)
        advanceTimeBy(2_001)
        assertTrue(controller.uiState.value.saveLocally)
        controller.stopAndTranscribe()
        runCurrent()
        assertEquals(CarDictationUiState(), controller.uiState.value)
        assertNull(api.lastAudioBytes)
        assertEquals(1, queue.count.value)
        assertEquals(listOf(R.string.car_voice_saved), notices)
    }

    @Test fun explicitUnsupportedPreflightBlocksLocalRecordingAndDelayedSaves() = runTest {
        open()
        api.status = { throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.audioTranscribe) }
        val file = wav(1)
        val recorder = CarDictationTest.FakeCarAudioRecorder(file)
        val controller = CarDictationSessionController(store, recorder, backgroundScope, { target }, { "zh" },
            {}, { notices += it }, { fail(it) }, ioDispatcher = StandardTestDispatcher(testScheduler))
        controller.requestRecording(target, store.generation) { fail() }
        runCurrent()
        assertTrue(store.isAudioTranscribeUnsupported)
        assertEquals(CarDictationPhase.Idle, controller.uiState.value.phase)
        assertEquals(0, recorder.startCalls)
        assertEquals(listOf(R.string.car_voice_server_unsupported), notices)
        assertFalse(store.savePendingDictation(file, target, store.generation))
        assertEquals(0, queue.count.value)
    }

    @Test fun clearRequiresConfirmationForExactlyTheDisplayedBatchAndRejectsReentry() = runTest {
        open()
        assertNull(queue.requestClear())
        repeat(5) { queue.enqueue(wav(it)) }
        val cancelled = requireNotNull(queue.requestClear())
        assertEquals(5, cancelled.count)
        assertEquals(5, directory.listFiles()!!.size)
        queue.enqueue(wav(5))
        assertFalse(cancelled.confirm())
        val pending = requireNotNull(queue.requestClear())
        api.beforeTranscribe = { awaitCancellation() }
        val job = launch { retry() }
        runCurrent()
        assertNull(queue.requestClear())
        assertFalse(pending.confirm())
        job.cancelAndJoin()
        assertEquals(5, queue.count.value)
        val confirmed = requireNotNull(queue.requestClear())
        assertTrue(confirmed.confirm())
        assertFalse(confirmed.confirm())
        assertEquals(0, queue.count.value)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test fun onlineUploadWithQueueRetainsWavOnlyUntilSuccessOrCancellation() = runTest {
        open()
        val first = wav(1)
        api.beforeTranscribe = { assertTrue(first.isFile) }
        val completed = record(first)
        assertEquals(1, api.statusCalls)
        assertEquals(CarDictationPhase.Idle, completed.uiState.value.phase)
        assertFalse(first.exists())
        assertEquals("默认转写", app.state.value.activeChat().draft)
        assertEquals(0, queue.count.value)

        val second = wav(2)
        api.beforeTranscribe = { awaitCancellation() }
        val pending = record(second)
        assertEquals(CarDictationPhase.Transcribing, pending.uiState.value.phase)
        assertTrue(second.isFile)
        pending.cancel()
        runCurrent()
        assertFalse(second.exists())
        assertEquals(CarDictationPhase.Idle, pending.uiState.value.phase)
        assertEquals(0, queue.count.value)
        assertEquals("默认转写", app.state.value.activeChat().draft)
        assertEquals(0, api.sendCalls)
    }

    @Test fun networkFailureAndTimeoutPreserveOriginalWavAndRecoveryWaitsForTap() = runTest {
        open()
        store.draft("原文")
        for ((i, error) in listOf(UnknownHostException(), SocketTimeoutException()).withIndex()) {
            api.transcribeError = error
            val source = wav(i + 1)
            val expected = source.readBytes()
            record(source)
            assertFalse(source.exists())
            assertTrue(directory.listFiles()!!.any { it.readBytes().contentEquals(expected) })
        }
        assertEquals(listOf(R.string.car_voice_saved, R.string.car_voice_saved), notices)
        var calls = 0
        api.transcribeError = null
        api.beforeTranscribe = {
            assertEquals(2 - calls, directory.listFiles()!!.size)
            assertEquals(++calls, api.lastAudioBytes!!.last().toInt())
            api.transcribeResponse = AudioTranscribeResponse(text = " 第$calls 条 ")
        }
        network.value = true
        runCurrent()
        assertEquals(0, calls)
        assertEquals("原文", app.state.value.activeChat().draft)
        assertNull(retry())
        assertEquals(2, calls)
        assertEquals("原文 第1 条 第2 条", app.state.value.activeChat().draft)
        assertEquals(0, api.sendCalls)
        assertTrue(directory.listFiles()!!.isEmpty())
        assertEquals(0, queue.count.value)
        assertNull(retry())
        assertEquals(2, calls)
    }

    @Test fun restoredOfflineAccountCanRecordButCannotUploadUntilValidated() = runTest {
        api.meError = IOException("offline")
        open()
        assertTrue(store.isOffline)
        record(wav(1))
        assertEquals(0, api.statusCalls)
        assertEquals(listOf(R.string.car_voice_saved), notices)
        assertNull(retry())
        assertNull(api.lastAudioBytes)
        api.meError = null
        network.value = true
        runCurrent()
        assertFalse(store.isOffline)
        assertNull(api.lastAudioBytes)
        assertNull(retry())
        assertEquals("默认转写", app.state.value.activeChat().draft)
    }

    @Test fun explicitRejectionsBadResponsesReadFailureAndCancellationNeverQueue() = runTest {
        open()
        record(root.newFile().apply { delete() })
        assertEquals(R.string.car_voice_transcribe_failed, notices.last())
        for (error in listOf(
            HappyClawApiError.ServerError(404, "missing"), HappyClawApiError.ServerError(501, "unsupported"),
            HappyClawApiError.ServerError(500, "timeout"), HappyClawApiError.DecodingError("bad JSON"),
            SSLHandshakeException("certificate"), IOException("Canceled"),
            HappyClawApiError.UnsupportedEndpoint(ServerCapability.audioTranscribe),
        )) {
            api.transcribeError = error
            val file = wav(1)
            record(file)
            assertFalse(file.exists())
            assertEquals(0, queue.count.value)
        }
        assertFalse(notices.contains(R.string.car_voice_saved))
        assertTrue(store.isAudioTranscribeUnsupported)
    }

    @Test fun unauthorizedAndLogoutClearEvenDuringAnUpload() = runTest {
        open()
        queue.enqueue(wav(1))
        api.transcribeError = HappyClawApiError.Unauthorized()
        record(wav(2))
        assertEquals(ConnectionState.signedOut, app.state.value.connection)
        assertTrue(directory.listFiles()!!.isEmpty())
        assertNull(credentials.value)
        app.signIn(saved.serverURL, saved.username, "pw").join()
        queue.enqueue(wav(3))
        api.beforeTranscribe = { awaitCancellation() }
        val active = wav(4)
        record(active)
        app.signOut()
        assertTrue(directory.listFiles()!!.isEmpty())
        runCurrent()
        assertFalse(active.exists())
        assertEquals(0, queue.count.value)
        assertFalse(queue.enqueue(wav(5)))
    }

    @Test fun changedUsernameInvalidatesRecordingBeforeSuspendingForCacheCleanup() = runTest {
        val previous = saved.copy(username = "previous")
        credentials.value = previous
        queue = PendingDictationQueue(root.root, { testScheduler.currentTime }, StandardTestDispatcher(testScheduler))
        queue.reset(previous)
        queue.enqueue(wav(1))
        val gate = CompletableDeferred<Unit>()
        val cache = object : StateSnapshotStore by MemorySnapshots() {
            override suspend fun clear(credentials: ServerCredentials) { gate.await() }
        }
        app = AppStore(credentials, MemoryAppearance(), { _, _ -> api }, cache, scope = backgroundScope,
            pendingDictations = queue, autoRestore = false)
        val restore = app.restoreSavedSession()
        val previousGeneration = store.generation
        runCurrent()
        assertTrue(restore.isActive)
        assertTrue(store.generation > previousGeneration)
        assertEquals(0, queue.count.value)
        assertTrue(directory.listFiles()!!.isEmpty())
        gate.complete(Unit)
        restore.join()
        assertEquals(saved.username, app.state.value.currentUser?.username)
    }

    @Test fun removedCredentialsAndChangedAccountPurgeExistingAudio() = runTest {
        open()
        queue.enqueue(wav(1))
        credentials.value = saved.copy(username = "other")
        app.restoreSavedSession().join()
        assertTrue(directory.listFiles()!!.isEmpty())
        queue.enqueue(wav(2))
        credentials.value = null
        app.restoreSavedSession().join()
        assertTrue(directory.listFiles()!!.isEmpty())
        assertEquals(0, queue.count.value)
    }

    @Test fun failedAndEmptyRetriesPreserveUnfinishedFilesWithoutDuplicatingSuccessfulText() = runTest {
        open()
        // Successful, blank, interrupted, and not yet attempted. Only the last two survive.
        repeat(4) { queue.enqueue(wav(it)) }
        var calls = 0
        api.beforeTranscribe = {
            when (++calls) {
                1 -> api.transcribeResponse = AudioTranscribeResponse("第一条")
                2 -> api.transcribeResponse = AudioTranscribeResponse("   ")
                3 -> throw SocketTimeoutException()
            }
        }
        var blanks = 0
        assertEquals(R.string.car_voice_retry_failed, queue.retry(store, target, store.generation, "zh",
            onBlankDiscarded = { blanks++ }))
        assertEquals(1, blanks)
        assertEquals(listOf(2, 3), directory.listFiles()!!.map { it.readBytes().last().toInt() }.sorted())
        assertEquals(2, queue.count.value)
        assertEquals("第一条", app.state.value.activeChat().draft)
        api.transcribeResponse = AudioTranscribeResponse("补录")
        assertNull(retry())
        assertEquals("第一条 补录 补录", app.state.value.activeChat().draft)
        assertEquals(0, queue.count.value)
    }

    @Test fun restoredMixedBatchDropsBlankAndAppendsEachResultToItsOwnDraftWithoutSwitching() = runTest {
        open()
        api.status = { throw IOException("offline") }
        record(wav(1))
        record(wav(2))
        app.selectSession("web:main", "s2")
        api.status = { AudioTranscribeStatus(true) }
        api.transcribeError = SocketTimeoutException()
        record(wav(3))
        assertEquals(3, queue.count.value)
        app.restoreSavedSession().join()
        app.selectSession("web:main", "s1")
        store.draft("原文")
        app.selectSession("web:main", "s2")
        store.draft("当前")
        api.transcribeError = null
        api.beforeTranscribe = {
            val number = api.lastAudioBytes!!.last().toInt()
            api.transcribeResponse = AudioTranscribeResponse(if (number == 1) " \t\n" else " 第$number 条 ")
        }
        var discarded = 0
        assertNull(queue.retry(store, target, store.generation, "zh", onBlankDiscarded = { discarded++ },
            confirmCurrent = { error("Both sessions still exist") }))
        assertEquals(1, discarded)
        assertEquals("原文 第2 条", store.currentDraft(firstKey))
        assertEquals("s2", app.state.value.data.selectedSessionId)
        assertEquals("当前 第3 条", app.state.value.activeChat().draft)
        assertTrue(directory.listFiles()!!.isEmpty())
        assertEquals(0, queue.count.value)
        assertEquals(0, api.sendCalls)
    }

    @Test fun removedDuringUploadRequiresExplicitRedirectAndCancellationKeepsAudio() = runTest {
        open()
        queue.enqueue(wav(1))
        app.selectSession("web:main", "s2")
        api.beforeTranscribe = {
            store.handle(HappyClawSocketEvent.SessionUpdated("web:main", "s1", "one", "idle", "conversation", true))
        }
        val prompt = CompletableDeferred<String>()
        val job = launch {
            queue.retry(store, target, store.generation, "zh") { words -> prompt.complete(words); awaitCancellation() }
        }
        runCurrent()
        assertTrue(prompt.isCompleted)
        assertEquals("默认转写", prompt.await())
        assertTrue(queue.retrying.value)
        job.cancelAndJoin()
        assertFalse(queue.retrying.value)
        api.beforeTranscribe = {}
        assertNull(queue.retry(store, target, store.generation, "zh") { false })
        assertEquals(1, queue.count.value)
        assertNull(store.currentDraft(firstKey))
        assertEquals("", app.state.value.activeChat().draft)
        assertNull(queue.retry(store, target, store.generation, "zh") { true })
        assertEquals("默认转写", app.state.value.activeChat().draft)
        assertEquals(0, queue.count.value)
        assertNull(store.currentDraft(firstKey))
    }

    @Test fun otherWorkspaceAndLegacyAudioNeverBorrowCurrentSessionIdOrStaleConsent() = runTest {
        open()
        queue.enqueue(wav(1), SessionAddress.runtimeJid("web:other", "s1"))
        queue.enqueue(wav(2))
        val latest = directory.listFiles()!!.single { it.readBytes().last().toInt() == 2 }
        val legacy = latest.nameWithoutExtension.split('_', limit = 4).take(3).joinToString("_") + ".wav"
        assertTrue(latest.renameTo(directory.resolve(legacy)))
        queue.restore(saved)
        var prompts = 0
        assertNull(queue.retry(store, target, store.generation, "zh") { prompts++; false })
        assertEquals(2, prompts)
        assertEquals(2, queue.count.value)
        assertEquals("", app.state.value.activeChat().draft)
        assertEquals(R.string.car_voice_changed, queue.retry(store, target, store.generation, "zh") {
            app.selectSession("web:main", "s2")
            true
        })
        assertEquals("", app.state.value.activeChat().draft)
        assertEquals(2, queue.count.value)
        assertNull(queue.retry(store, target, store.generation, "zh") { queue.clear(); true })
        assertEquals("", app.state.value.activeChat().draft)
        assertEquals(0, queue.count.value)
        assertFalse(queue.retrying.value)
    }

    @Test fun simultaneousRetryCancellationClearAndSessionChangeCannotWriteStaleText() = runTest {
        open()
        queue.enqueue(wav(1))
        var calls = 0
        val gate = CompletableDeferred<Unit>()
        api.beforeTranscribe = { calls++; gate.await() }
        val job = launch { retry() }
        runCurrent()
        assertTrue(queue.retrying.value)
        assertNull(retry())
        assertEquals(1, calls)
        job.cancelAndJoin()
        assertFalse(queue.retrying.value)
        assertEquals(1, queue.count.value)
        val changed = async { retry() }
        runCurrent()
        app.selectSession("web:main", "s2")
        gate.complete(Unit)
        assertEquals(R.string.car_voice_changed, changed.await())
        assertEquals(1, queue.count.value)
        assertEquals("", app.state.value.activeChat().draft)
        api.beforeTranscribe = { queue.clear() }
        assertNull(retry())
        assertEquals("", app.state.value.activeChat().draft)
        assertTrue(directory.listFiles()!!.isEmpty())
    }
}
