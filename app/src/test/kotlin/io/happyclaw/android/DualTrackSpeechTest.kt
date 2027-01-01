package io.happyclaw.android

import io.happyclaw.kit.HappyClawApiError
import io.happyclaw.kit.ServerCapability
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DualTrackSpeechTest {
    @Test fun cloudTrackPrefetchesNextSentenceWhileCurrentClipIsPlaying() = runTest {
        val requested = mutableListOf<String>()
        val synthesisGates = mutableMapOf<String, CompletableDeferred<ByteArray>>()
        val playbackGates = mutableListOf<CompletableDeferred<Boolean>>()
        val tracks = mutableListOf<SpeechTrack>()

        val cloud = object : CloudSentenceSynthesizer {
            override fun isAvailable() = true
            override suspend fun synthesize(sentence: String): ByteArray {
                requested += sentence
                return synthesisGates.getOrPut(sentence) { CompletableDeferred() }.await()
            }
        }
        val clip = object : AudioClipPlayer {
            override fun setRate(rate: Float) = true
            override suspend fun play(bytes: ByteArray): Boolean =
                CompletableDeferred<Boolean>().also { playbackGates += it }.await()
            override fun stop() {}
            override fun release() {}
        }
        val engine = DualTrackSpeechEngine(
            cloud = cloud,
            createClipPlayer = { clip },
            createLocalEngine = { error("Local TTS should not be initialized when cloud succeeds") },
            onTrackChanged = { tracks += it },
        )

        var completed = false
        val job = launch {
            assertTrue(engine.awaitReady())
            completed = engine.speak("第一句播报。第二句预取。")
        }
        runCurrent()
        assertEquals(listOf("第一句播报。"), requested)
        synthesisGates.getValue("第一句播报。").complete(byteArrayOf(1, 2, 3))
        runCurrent()
        // While clip 0 is still playing, sentence 1 must already be prefetched in parallel!
        assertEquals(listOf("第一句播报。", "第二句预取。"), requested)
        assertEquals(1, playbackGates.size)

        synthesisGates.getValue("第二句预取。").complete(byteArrayOf(4, 5, 6))
        playbackGates[0].complete(true)
        runCurrent()
        assertEquals(2, playbackGates.size)
        playbackGates[1].complete(true)
        runCurrent()
        job.join()
        assertTrue(completed)
        assertTrue(tracks.all { it == SpeechTrack.Cloud })
        engine.shutdown()
    }

    @Test fun http404MarksCloudUnsupportedAndFallsBackToLocalOrSilentSummary() = runTest {
        var cloudSupported = true
        val localSpoken = mutableListOf<String>()
        val tracks = mutableListOf<SpeechTrack>()

        val cloud = object : CloudSentenceSynthesizer {
            override fun isAvailable() = cloudSupported
            override fun markUnsupported() { cloudSupported = false }
            override suspend fun synthesize(sentence: String): ByteArray {
                throw HappyClawApiError.UnsupportedEndpoint(ServerCapability.audioSpeech)
            }
        }
        val local = object : ReplySpeechEngine {
            override val maxLength = 4000
            override suspend fun awaitReady() = true
            override fun setRate(rate: Float) = true
            override suspend fun speak(text: String): Boolean {
                localSpoken += text
                return true
            }
            override fun stop() {}
            override fun shutdown() {}
        }
        val engine = DualTrackSpeechEngine(
            cloud = cloud,
            createClipPlayer = {
                object : AudioClipPlayer {
                    override fun setRate(rate: Float) = true
                    override suspend fun play(bytes: ByteArray) = true
                    override fun stop() {}
                    override fun release() {}
                }
            },
            createLocalEngine = { local },
            onTrackChanged = { tracks += it },
        )
        assertTrue(engine.awaitReady())
        assertTrue(engine.speak("云端不可用。本地接力播报。"))
        assertFalse(cloudSupported)
        assertEquals(listOf("云端不可用。", "本地接力播报。"), localSpoken)
        assertEquals(SpeechTrack.LocalTts, tracks.last())

        val noTtsEngine = DualTrackSpeechEngine(
            cloud = cloud,
            createClipPlayer = { error("Cloud already marked unsupported") },
            createLocalEngine = {
                object : ReplySpeechEngine {
                    override val maxLength = 4000
                    override suspend fun awaitReady() = false
                    override suspend fun speak(text: String) = false
                    override fun stop() {}
                    override fun shutdown() {}
                }
            },
            onTrackChanged = { tracks += it },
        )
        assertFalse(noTtsEngine.awaitReady())
        assertEquals(SpeechTrack.SilentSummary, tracks.last())
    }

    @Test fun progressStoreIsolatesServerOriginAndAccountId() = runTest {
        val repo = InMemoryBriefingProgressRepository()
        repo.save("https://a.example", "u1", SavedBriefingProgress("work:1", 1.5f))
        repo.save("https://a.example", "u2", SavedBriefingProgress("work:2", 1.25f))
        repo.save("https://b.example", "u1", SavedBriefingProgress("report:m:9", 9f))

        assertEquals(SavedBriefingProgress("work:1", 1.5f), repo.read("https://a.example", "u1"))
        assertEquals(SavedBriefingProgress("work:2", 1.25f), repo.read("https://a.example", "u2"))
        assertEquals(SavedBriefingProgress("report:m:9", 1f), repo.read("https://b.example", "u1"))
    }
}
