package io.happyclaw.android

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRecordingMonitor
import android.media.MediaRecorder
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import io.happyclaw.kit.Pcm16WavCodec
import io.happyclaw.kit.rethrowIfCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

// Keep device control and cache scans serialized. A blocking read needs a separate worker
// so stop() can always unblock it, even when the virtual microphone stalls.
internal val dictationAudioDispatcher = Dispatchers.IO.limitedParallelism(1)
internal const val CAR_DICTATION_MAX_SECONDS = 60
internal const val CAR_DICTATION_TEMP_PREFIX = "car_dictation_"
internal const val CAR_DICTATION_TEMP_SUFFIX = ".wav"
internal const val CAR_DICTATION_MIN_PCM_BYTES = 1_600

internal data class RecordedAudioFile(
    val file: File,
    val mimeType: String = "audio/wav",
    val fileName: String = "dictation.wav",
    val durationMs: Long,
    val pcmBytes: Long,
)

internal interface AudioRecordingSession {
    suspend fun stopAndFinalize(): RecordedAudioFile?
    fun cancelAndDelete()
}

internal interface CarAudioRecorder {
    @Throws(Exception::class)
    fun start(
        maxDurationSeconds: Int = CAR_DICTATION_MAX_SECONDS,
        onMaxDurationReached: () -> Unit = {},
        onRecordingFailed: (Throwable) -> Unit = {},
        checkActive: () -> Unit = {},
        onQuietPcm: () -> Unit = {},
    ): AudioRecordingSession
}

internal class RecordingSilencedException : IOException("Recording client silenced by Android")

internal interface PcmAudioSource {
    // API 28 only has window/lifecycle events and read errors. Quiet PCM is valid speech input.
    fun observeSilencing(onSilenced: () -> Unit) {}
    fun start() {}
    fun isSilenced(): Boolean = false
    fun read(buffer: ByteArray, offset: Int, size: Int): Int
    fun stop()
    fun release()
}

// Keep the native microphone behind a small boundary. The monitor and PCM stream must
// belong to the same AudioRecord, even on devices with several active input clients.
internal interface AudioRecordDevice {
    val audioSessionId: Int
    val recordingState: Int
    @get:RequiresApi(Build.VERSION_CODES.Q)
    val monitor: AudioRecordingMonitor
    fun startRecording()
    fun read(buffer: ByteArray, offset: Int, size: Int): Int
    fun stop()
    fun release()
}

private class PlatformAudioRecord(private val record: AudioRecord) : AudioRecordDevice {
    override val audioSessionId get() = record.audioSessionId
    override val recordingState get() = record.recordingState
    @get:RequiresApi(Build.VERSION_CODES.Q)
    override val monitor: AudioRecordingMonitor get() = record
    @SuppressLint("MissingPermission")
    override fun startRecording() = record.startRecording()
    override fun read(buffer: ByteArray, offset: Int, size: Int) = record.read(buffer, offset, size)
    override fun stop() = record.stop()
    override fun release() = record.release()
}

internal class AndroidAudioRecordSource(
    private val audioRecord: AudioRecordDevice,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : PcmAudioSource {
    @get:ChecksSdkIntAtLeast(api = Build.VERSION_CODES.Q)
    private val supportsMonitoring get() = sdkInt >= Build.VERSION_CODES.Q
    private var callback: AudioManager.AudioRecordingCallback? = null

    override fun observeSilencing(onSilenced: () -> Unit) {
        if (!supportsMonitoring) return
        val sessionId = audioRecord.audioSessionId
        val listener = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                if (configs.any { it.clientAudioSessionId == sessionId && it.isClientSilenced }) {
                    onSilenced()
                }
            }
        }
        // AudioRecord scopes events to this client. Latch them on its callback thread, even
        // when the UI thread is busy processing a simultaneous duration limit.
        audioRecord.monitor.registerAudioRecordingCallback({ it.run() }, listener)
        callback = listener
    }

    override fun start() {
        audioRecord.startRecording()
        if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            throw IOException("AudioRecord did not enter RECORDSTATE_RECORDING")
        }
    }

    override fun isSilenced(): Boolean {
        if (!supportsMonitoring) return false
        val config = audioRecord.monitor.activeRecordingConfiguration ?: return false
        return config.clientAudioSessionId == audioRecord.audioSessionId && config.isClientSilenced
    }

    override fun read(buffer: ByteArray, offset: Int, size: Int): Int =
        audioRecord.read(buffer, offset, size)

    override fun stop() {
        if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            audioRecord.stop()
        }
    }

    override fun release() {
        try {
            if (supportsMonitoring) {
                callback?.let { audioRecord.monitor.unregisterAudioRecordingCallback(it) }
            }
        } finally {
            audioRecord.release()
        }
    }
}

private val ACTIVE_CAR_DICTATION_FILES: MutableSet<String> =
    java.util.concurrent.ConcurrentHashMap.newKeySet()

internal fun markCarDictationFileActive(file: File) {
    ACTIVE_CAR_DICTATION_FILES.add(file.absolutePath)
}

internal fun unmarkCarDictationFileActive(file: File?) {
    if (file != null) {
        ACTIVE_CAR_DICTATION_FILES.remove(file.absolutePath)
    }
}

internal fun cleanupStaleCarDictationFiles(
    cacheDir: File,
    activePaths: Set<String> = ACTIVE_CAR_DICTATION_FILES,
) {
    // Also remove files left at the cache root by earlier versions.
    for (dir in listOf(File(cacheDir, "dictation"), cacheDir)) {
        try {
            dir.listFiles()?.forEach { file ->
                if (file.name.startsWith(CAR_DICTATION_TEMP_PREFIX) &&
                    file.name.endsWith(CAR_DICTATION_TEMP_SUFFIX) && file.isFile &&
                    file.absolutePath !in activePaths
                ) file.delete()
            }
        } catch (_: SecurityException) { /* Best effort when cache access is restricted. */ }
    }
}

internal fun deleteTempAudioFileQuietly(file: File?) {
    if (file != null) {
        unmarkCarDictationFileActive(file)
        try { file.delete() } catch (_: SecurityException) { /* Retry at next cleanup. */ }
    }
}

internal fun createDictationWav(cacheDir: File): File {
    val directory = File(cacheDir, "dictation")
    if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Unable to create dictation cache")
    return File.createTempFile(CAR_DICTATION_TEMP_PREFIX, CAR_DICTATION_TEMP_SUFFIX, directory)
        .also(::markCarDictationFileActive)
}

// The recording session takes ownership only after its output file is ready.
internal fun PcmAudioSource.prepareDictationWav(cacheDir: File, checkActive: () -> Unit): File {
    try {
        checkActive()
        return createDictationWav(cacheDir)
    } catch (e: Exception) {
        try {
            release()
        } catch (releaseError: RuntimeException) {
            releaseError.rethrowIfCancellation()
            e.addSuppressed(releaseError)
        }
        throw e
    }
}

/**
 * Records 16-bit mono PCM audio into a temporary WAV file inside [cacheDir].
 * Uses [AudioRecord] directly to avoid MediaRecorder stop-too-soon crashes and API 31 deprecations,
 * and produces standard RIFF/WAVE matching HappyClaw's `/api/audio/transcribe` contract.
 */
internal class AndroidWavAudioRecorder(
    private val cacheDir: File,
) : CarAudioRecorder {
    @SuppressLint("MissingPermission")
    override fun start(
        maxDurationSeconds: Int,
        onMaxDurationReached: () -> Unit,
        onRecordingFailed: (Throwable) -> Unit,
        checkActive: () -> Unit,
        onQuietPcm: () -> Unit,
    ): AudioRecordingSession {
        require(maxDurationSeconds > 0) { "maxDurationSeconds must be positive" }
        checkActive()
        cleanupStaleCarDictationFiles(cacheDir)
        val (audioRecord, sampleRate, bufferSize) = openAudioRecord(checkActive)
        val audioSource = AndroidAudioRecordSource(PlatformAudioRecord(audioRecord))
        val tempFile = audioSource.prepareDictationWav(cacheDir, checkActive)

        return AndroidWavRecordingSession(
            audioSource = audioSource,
            sampleRate = sampleRate,
            bufferSize = bufferSize,
            tempFile = tempFile,
            maxDurationSeconds = maxDurationSeconds,
            onMaxDurationReached = onMaxDurationReached,
            onRecordingFailed = onRecordingFailed,
            checkActive = checkActive,
            onQuietPcm = onQuietPcm,
        )
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(checkActive: () -> Unit): Triple<AudioRecord, Int, Int> {
        val sampleRates = listOf(16_000, 44_100, 48_000)
        val sources = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (rate in sampleRates) {
            val minBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) continue
            val bufferSize = maxOf(minBuf * 2, (rate / 5) * 2)
            for (source in sources) {
                checkActive()
                val candidate = try {
                    AudioRecord(
                        source,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize,
                    )
                } catch (e: SecurityException) {
                    throw e
                } catch (_: IllegalArgumentException) {
                    continue
                }
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return Triple(candidate, rate, bufferSize)
                }
                try { candidate.release() } catch (e: RuntimeException) { e.rethrowIfCancellation() }
            }
        }
        throw IOException("Unable to initialize AudioRecord")
    }
}

internal class AndroidWavRecordingSession(
    private val audioSource: PcmAudioSource,
    private val sampleRate: Int,
    bufferSize: Int,
    private val tempFile: File,
    maxDurationSeconds: Int,
    onMaxDurationReached: () -> Unit,
    onRecordingFailed: (Throwable) -> Unit = {},
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    checkActive: () -> Unit = {},
    onQuietPcm: () -> Unit = {},
    private val controlDispatcher: CoroutineDispatcher = dictationAudioDispatcher,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : AudioRecordingSession {
    private val recordLock = Any()
    private var stopped = false
    private var released = false
    private val recording = AtomicBoolean(true)
    private val cancelled = AtomicBoolean(false)
    private val completedResult = AtomicReference<RecordedAudioFile?>(null)
    private val failure = AtomicReference<Throwable?>(null)
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    init {
        try {
            // Subscribe before capture begins, then check the initial configuration as well.
            audioSource.observeSilencing(::onSilenced)
            synchronized(recordLock) {
                if (!stopped && failure.get() == null) {
                    checkActive()
                    audioSource.start()
                    checkActive()
                    if (audioSource.isSilenced()) onSilenced()
                }
            }
        } catch (e: Exception) {
            cancelled.set(true)
            try {
                releaseRecorderSafely()
            } finally {
                deleteTempAudioFileQuietly(tempFile)
                scope.cancel()
            }
            throw e
        }
    }

    private fun onSilenced() {
        synchronized(recordLock) {
            if (released || cancelled.get()) return
            if (failure.compareAndSet(null, RecordingSilencedException())) {
                scope.launch(controlDispatcher) { stopRecorderSafely() }
            }
        }
    }

    private val recordingJob = scope.launch {
        val maxPcmBytes = sampleRate.toLong() * 2L * maxDurationSeconds.toLong()
        var totalPcmBytes = 0L
        var reachedMaxDuration = false
        var output: FileOutputStream? = null
        try {
            if (cancelled.get()) return@launch
            output = FileOutputStream(tempFile)
            output.write(Pcm16WavCodec.buildHeader(0L, sampleRate = sampleRate, channels = 1))
            val chunk = ByteArray(maxOf(bufferSize / 2, 2_048))
            var lastProgress = nowMs()
            var quietBytes = 0L
            var quietHintSent = false
            while (recording.get() && !cancelled.get() && failure.get() == null) {
                val read = audioSource.read(chunk, 0, chunk.size)
                if (failure.get() != null || cancelled.get()) break
                if (read > 0) {
                    val remaining = maxPcmBytes - totalPcmBytes
                    if (remaining <= 0L) {
                        reachedMaxDuration = true
                        break
                    }
                    val toWrite = minOf(read.toLong(), remaining).toInt()
                    lastProgress = nowMs()
                    // Five continuous seconds of digital silence warrants a hint, never a failure.
                    if (!quietHintSent) {
                        for (i in 0 until toWrite) {
                            quietBytes = if (chunk[i] == 0.toByte()) quietBytes + 1 else 0
                            if (quietBytes >= sampleRate * 2L * 5) {
                                quietHintSent = true
                                onQuietPcm()
                                break
                            }
                        }
                    }
                    output.write(chunk, 0, toWrite)
                    totalPcmBytes += toWrite
                    if (totalPcmBytes >= maxPcmBytes) {
                        reachedMaxDuration = true
                        break
                    }
                } else if (read == 0) {
                    if (!recording.get()) break
                    if (nowMs() - lastProgress >= 3_000L) throw IOException("AudioRecord made no progress")
                    delay(20L)
                } else {
                    if (recording.get() && !cancelled.get()) {
                        failure.compareAndSet(null, IOException("AudioRecord read failed: $read"))
                    }
                    break
                }
            }
        } catch (t: Throwable) {
            if (!cancelled.get()) failure.compareAndSet(null, t)
            t.rethrowIfCancellation()
        } finally {
            try {
                output?.close()
            } catch (e: IOException) {
                failure.compareAndSet(null, e)
            }
            try {
                withContext(NonCancellable + controlDispatcher) { releaseRecorderSafely() }
            } catch (e: CancellationException) {
                deleteTempAudioFileQuietly(tempFile)
                if (!cancelled.get() && recording.compareAndSet(true, false)) onRecordingFailed(e)
                throw e
            }
            if (cancelled.get() || failure.get() != null) {
                deleteTempAudioFileQuietly(tempFile)
            } else {
                try {
                    Pcm16WavCodec.writeHeaderToFile(tempFile, totalPcmBytes, sampleRate = sampleRate, channels = 1)
                    val durationMs = (totalPcmBytes * 1_000L) / (sampleRate.toLong() * 2L)
                    completedResult.set(
                        RecordedAudioFile(
                            file = tempFile,
                            mimeType = "audio/wav",
                            fileName = "dictation.wav",
                            durationMs = durationMs,
                            pcmBytes = totalPcmBytes,
                        )
                    )
                    if (cancelled.get()) {
                        deleteTempAudioFileQuietly(tempFile)
                        completedResult.set(null)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                    deleteTempAudioFileQuietly(tempFile)
                    t.rethrowIfCancellation()
                }
            }
            val recordedFailure = failure.get()
            if (recordedFailure != null && !cancelled.get() && recording.compareAndSet(true, false)) {
                onRecordingFailed(recordedFailure)
            } else if (reachedMaxDuration && !cancelled.get() && recording.compareAndSet(true, false)) {
                onMaxDurationReached()
            }
        }
    }

    override suspend fun stopAndFinalize(): RecordedAudioFile? {
        recording.set(false)
        try {
            stopRecorderSafely()
            recordingJob.join()
        } catch (e: CancellationException) {
            // The reader may still be queued. Let its finally release the device before
            // cancelAndDelete's completion handler cancels the recording scope.
            cancelAndDelete()
            throw e
        }
        scope.cancel()
        if (cancelled.get()) {
            deleteTempAudioFileQuietly(tempFile)
            return null
        }
        failure.get()?.let { err ->
            deleteTempAudioFileQuietly(tempFile)
            throw err
        }
        return completedResult.get()
    }

    override fun cancelAndDelete() {
        if (!cancelled.compareAndSet(false, true)) return
        recording.set(false)
        try {
            stopRecorderSafely()
        } finally {
            recordingJob.invokeOnCompletion {
                deleteTempAudioFileQuietly(tempFile)
                scope.cancel()
            }
        }
    }

    private fun stopRecorderSafely() {
        synchronized(recordLock) {
            if (stopped) return
            stopped = true
            // A configuration event may still be queued when either duration limit fires.
            // After stop() the active configuration is no longer available.
            try {
                if (!cancelled.get() && failure.get() == null && audioSource.isSilenced()) {
                    failure.compareAndSet(null, RecordingSilencedException())
                }
            } catch (e: Exception) {
                failure.compareAndSet(null, e)
                e.rethrowIfCancellation()
            } finally {
                try {
                    audioSource.stop()
                } catch (e: Exception) {
                    failure.compareAndSet(null, e)
                    e.rethrowIfCancellation()
                }
            }
        }
    }

    private fun releaseRecorderSafely() {
        try {
            stopRecorderSafely()
        } finally {
            val needsRelease = synchronized(recordLock) {
                val first = !released
                released = true
                first
            }
            if (needsRelease) {
                try { audioSource.release() } catch (e: Exception) { e.rethrowIfCancellation() }
            }
        }
    }
}
