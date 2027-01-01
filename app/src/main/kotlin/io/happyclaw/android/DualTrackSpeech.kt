package io.happyclaw.android

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.happyclaw.kit.HappyClawApiError
import io.happyclaw.kit.HappyClawJson
import io.happyclaw.kit.ServerCapability
import io.happyclaw.kit.SpeechSentenceSplitter
import io.happyclaw.kit.rethrowIfCancellation
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

internal enum class SpeechTrack { Cloud, LocalTts, SilentSummary }

internal class NoSpeechEngineException : IllegalStateException("No cloud or Chinese TTS engine available")

internal interface CloudSentenceSynthesizer {
    fun isAvailable(): Boolean
    fun markUnsupported() {}
    suspend fun synthesize(sentence: String): ByteArray
}

internal val LocalCloudSpeech = staticCompositionLocalOf<CloudSentenceSynthesizer?> { null }

internal interface AudioClipPlayer {
    fun setRate(rate: Float): Boolean
    suspend fun play(bytes: ByteArray): Boolean
    fun stop()
    fun release()
}

internal class AndroidMediaClipPlayer(private val cacheDir: File) : AudioClipPlayer {
    private var rate = 1f
    @Volatile private var activePlayer: MediaPlayer? = null

    override fun setRate(rate: Float): Boolean {
        if (rate !in 0.5f..2.0f) return false
        this.rate = rate
        return true
    }

    override suspend fun play(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        cacheDir.mkdirs()
        val temp = withContext(Dispatchers.IO) {
            File.createTempFile("speech-play-", ".audio", cacheDir).also { it.writeBytes(bytes) }
        }
        val player = MediaPlayer()
        activePlayer = player
        return try {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    runCatching { player.stop() }
                    runCatching { player.release() }
                }
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                player.setOnCompletionListener { if (cont.isActive) cont.resume(true) }
                player.setOnErrorListener { _, _, _ ->
                    if (cont.isActive) cont.resume(false)
                    true
                }
                player.setDataSource(temp.absolutePath)
                player.prepare()
                if (rate != 1f) {
                    runCatching { player.playbackParams = PlaybackParams().setSpeed(rate) }
                }
                player.start()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        } finally {
            if (activePlayer === player) activePlayer = null
            runCatching { player.release() }
            withContext(NonCancellable + Dispatchers.IO) { temp.delete() }
        }
    }

    override fun stop() {
        val current = activePlayer ?: return
        runCatching { current.stop() }
    }

    override fun release() {
        val current = activePlayer
        activePlayer = null
        runCatching { current?.release() }
    }
}

/**
 * Dual-track speech synthesis:
 * 1) Cloud neural `/api/audio/speech` with encrypted disk cache & parallel next-sentence prefetch;
 * 2) Local Android TextToSpeech probed for `Locale.SIMPLIFIED_CHINESE`;
 * 3) Silent summary fallback (`NoSpeechEngineException`) when neither track exists.
 */
internal class DualTrackSpeechEngine(
    private val cloud: CloudSentenceSynthesizer?,
    private val createClipPlayer: () -> AudioClipPlayer,
    private val createLocalEngine: () -> ReplySpeechEngine,
    private val voiceRate: Boolean = true,
    private val onTrackChanged: (SpeechTrack) -> Unit = {},
) : ReplySpeechEngine {
    override val maxLength: Int = Int.MAX_VALUE
    override val silentWhenUnavailable: Boolean = true

    private var clipPlayer: AudioClipPlayer? = null
    private var localEngine: ReplySpeechEngine? = null
    private var localReady: Boolean? = null
    private var currentRate: Float = 1f

    override suspend fun awaitReady(): Boolean {
        if (cloud?.isAvailable() == true) {
            onTrackChanged(SpeechTrack.Cloud)
            return true
        }
        return ensureLocalReady()
    }

    private suspend fun ensureLocalReady(): Boolean {
        localReady?.let { ready ->
            onTrackChanged(if (ready) SpeechTrack.LocalTts else SpeechTrack.SilentSummary)
            return ready
        }
        val engine = localEngine ?: createLocalEngine().also { localEngine = it }
        val ready = withTimeoutOrNull(5_000) { engine.awaitReady() } == true
        localReady = ready
        if (ready && currentRate != 1f) engine.setRate(currentRate)
        onTrackChanged(if (ready) SpeechTrack.LocalTts else SpeechTrack.SilentSummary)
        return ready
    }

    override fun setRate(rate: Float): Boolean {
        if (!voiceRate && rate != 1f) return false
        currentRate = rate
        val clipOk = clipPlayer?.setRate(rate) ?: true
        val localOk = if (localReady == true) localEngine?.setRate(rate) ?: true else true
        return clipOk && localOk
    }

    override suspend fun speak(text: String): Boolean {
        val sentences = SpeechSentenceSplitter.split(text).ifEmpty {
            text.trim().takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty()
        }
        if (sentences.isEmpty()) return true

        var startIndex = 0
        if (cloud?.isAvailable() == true) {
            val player = clipPlayer ?: createClipPlayer().also {
                it.setRate(currentRate)
                clipPlayer = it
            }
            val fallbackIndex = supervisorScope {
                var prefetched: Deferred<ByteArray>? = async { cloud.synthesize(sentences[0]) }
                for (index in sentences.indices) {
                    val bytes = try {
                        prefetched!!.await()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: HappyClawApiError.UnsupportedEndpoint) {
                        if (error.capability == ServerCapability.audioSpeech) cloud.markUnsupported()
                        prefetched = null
                        return@supervisorScope index
                    } catch (_: Exception) {
                        prefetched = null
                        return@supervisorScope index
                    }
                    prefetched = if (index + 1 < sentences.size && cloud.isAvailable()) {
                        async { cloud.synthesize(sentences[index + 1]) }
                    } else null
                    onTrackChanged(SpeechTrack.Cloud)
                    val played = player.play(bytes)
                    if (!played) {
                        prefetched?.cancel()
                        return@supervisorScope -1
                    }
                }
                sentences.size
            }
            if (fallbackIndex == sentences.size) return true
            if (fallbackIndex < 0) return false
            startIndex = fallbackIndex
        }

        if (!ensureLocalReady()) throw NoSpeechEngineException()
        val local = checkNotNull(localEngine)
        if (!local.setRate(currentRate)) return false
        for (index in startIndex until sentences.size) {
            currentCoroutineContext().ensureActive()
            if (!local.speak(sentences[index])) return false
        }
        return true
    }

    override fun stop() {
        clipPlayer?.stop()
        if (localReady == true) runCatching { localEngine?.stop() }
    }

    override fun shutdown() {
        clipPlayer?.release()
        clipPlayer = null
        localReady = null
        val local = localEngine
        localEngine = null
        runCatching { local?.shutdown() }
    }
}

@Serializable
internal data class SavedBriefingProgress(
    val lastItemId: String? = null,
    val playbackRate: Float = 1f,
) {
    fun normalizedRate(): Float = when (playbackRate) {
        1.25f -> 1.25f
        1.5f -> 1.5f
        else -> 1f
    }
}

internal interface BriefingProgressRepository {
    suspend fun read(serverOrigin: String, accountId: String): SavedBriefingProgress
    suspend fun save(serverOrigin: String, accountId: String, value: SavedBriefingProgress)
}

internal class InMemoryBriefingProgressRepository : BriefingProgressRepository {
    private val entries = mutableMapOf<String, SavedBriefingProgress>()
    override suspend fun read(serverOrigin: String, accountId: String): SavedBriefingProgress =
        entries[briefingAccountKey(serverOrigin, accountId)] ?: SavedBriefingProgress()

    override suspend fun save(serverOrigin: String, accountId: String, value: SavedBriefingProgress) {
        entries[briefingAccountKey(serverOrigin, accountId)] = value.copy(playbackRate = value.normalizedRate())
    }
}

private val Context.briefingProgressDataStore by preferencesDataStore("car_briefing_progress")

internal class DataStoreBriefingProgressRepository(private val context: Context) : BriefingProgressRepository {
    override suspend fun read(serverOrigin: String, accountId: String): SavedBriefingProgress {
        if (accountId.isBlank()) return SavedBriefingProgress()
        val prefKey = stringPreferencesKey(briefingAccountKey(serverOrigin, accountId))
        val raw = context.briefingProgressDataStore.data
            .catch { if (it is IOException) emit(androidx.datastore.preferences.core.emptyPreferences()) else throw it }
            .first()[prefKey] ?: return SavedBriefingProgress()
        return runCatching { HappyClawJson.decodeFromString<SavedBriefingProgress>(raw) }
            .getOrDefault(SavedBriefingProgress())
    }

    override suspend fun save(serverOrigin: String, accountId: String, value: SavedBriefingProgress) {
        if (accountId.isBlank()) return
        val prefKey = stringPreferencesKey(briefingAccountKey(serverOrigin, accountId))
        val normalized = value.copy(playbackRate = value.normalizedRate())
        runCatching {
            context.briefingProgressDataStore.edit { prefs ->
                prefs[prefKey] = HappyClawJson.encodeToString(normalized)
            }
        }
    }
}

internal fun briefingAccountKey(serverOrigin: String, accountId: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("$serverOrigin\u0000$accountId".toByteArray())
    return "progress_" + digest.take(16).joinToString("") { "%02x".format(it) }
}
