package io.happyclaw.android

import java.io.File
import java.security.InvalidKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class EncryptedSpeechDiskCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val dir by lazy { temp.newFolder("speech") }
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val entry = SpeechCacheKey("https://server.example", "account", "workspace", "私密消息。", "v")
    private val audio = "private speech bytes".toByteArray()
    private var now = 1_000L
    private var invalid = false
    private var discards = 0
    private fun TestScope.cache(limit: Long = 64L * 1024 * 1024) = EncryptedSpeechDiskCache(dir,
        key = { if (invalid) throw InvalidKeyException() else key }, discardKey = { discards++ },
        clock = { now }, maxBytes = limit, dispatcher = StandardTestDispatcher(testScheduler))

    @Test fun diskContainsOnlyAuthenticatedCiphertextAndAllFieldsPartitionHits() = runTest {
        val cache = cache()
        cache.getOrLoad(entry) { audio }
        val file = dir.listFiles()!!.single()
        assertTrue(file.name.matches(Regex("[0-9a-f]{64}\\.gcm")))
        assertFalse(file.readText().contains(audio.decodeToString()))
        assertFalse(file.readText().contains(entry.normalizedSentence))
        assertArrayEquals(audio, cache().getOrLoad(entry) { error("expected persisted hit") })
        for (other in listOf(entry.copy(serverOrigin = "other"), entry.copy(accountId = "second"),
            entry.copy(workspaceScope = "new"), entry.copy(normalizedSentence = "new"), entry.copy(voice = "new"),
            entry.copy(model = "new"), entry.copy(formatVersion = 2))) {
            assertArrayEquals(byteArrayOf(1), cache.getOrLoad(other) { byteArrayOf(1) })
        }
        assertEquals(8, dir.listFiles()!!.size)
        assertArrayEquals(audio, cache.getOrLoad(entry) { error("expected original hit") })
        // A valid record copied across account keys must fail authentication.
        file.writeBytes(dir.listFiles()!!.first { it != file }.readBytes())
        assertArrayEquals(audio, cache.getOrLoad(entry) { audio })
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun corruptFilesAndInvalidKeysNeverFallBackToPlaintext() = runTest {
        val cache = cache()
        cache.getOrLoad(entry) { audio }
        val file = dir.listFiles()!!.single()
        val record = file.readBytes()
        record[record.lastIndex] = (record.last() + 1).toByte()
        file.writeBytes(record)
        assertArrayEquals(byteArrayOf(9), cache.getOrLoad(entry) { byteArrayOf(9) })
        file.writeBytes(byteArrayOf(1))
        assertArrayEquals(audio, cache.getOrLoad(entry) { audio })
        cache.getOrLoad(entry.copy(voice = "2")) { audio }
        invalid = true
        assertArrayEquals(audio, cache.getOrLoad(entry) { audio })
        assertTrue(dir.listFiles().isNullOrEmpty())
        assertTrue(discards > 0)
        invalid = false
        cache.getOrLoad(entry) { audio }
        assertArrayEquals(audio, cache.getOrLoad(entry) { error("expected recovery") })
    }

    @Test fun missingAliasPurgesOldRecordsEvenWhenNextSentenceIsAMiss() = runTest {
        var alias: SecretKey? = null
        var creations = 0
        val cache = EncryptedSpeechDiskCache(dir, key = { alias }, createKey = {
            assertTrue("old ciphertext must be gone before rotation", dir.listFiles().isNullOrEmpty())
            creations++
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { alias = it }
        }, discardKey = { alias = null }, clock = { now }, dispatcher = StandardTestDispatcher(testScheduler))
        cache.getOrLoad(entry) { assertEquals(0, creations); audio }
        val original = dir.listFiles()!!.single()
        val next = entry.copy(normalizedSentence = "新句子。")
        alias = null
        cache.getOrLoad(next) {
            assertFalse(original.exists())
            assertEquals(1, creations)
            byteArrayOf(2)
        }
        assertEquals(2, creations)
        assertEquals(1, dir.listFiles()!!.size)
        cache.getOrLoad(entry) { audio }
        assertArrayEquals(byteArrayOf(2), cache.getOrLoad(next) { error("lost the new record") })
        cache.getOrLoad(entry.copy(voice = "other")) { alias = null; audio }
        assertEquals(3, creations)
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun failureToCreateKeyLeavesNoFiles() = runTest {
        cache().getOrLoad(entry) { audio }
        val cache = EncryptedSpeechDiskCache(dir, key = { null }, createKey = { throw InvalidKeyException() },
            discardKey = { discards++ }, dispatcher = StandardTestDispatcher(testScheduler))
        assertArrayEquals(audio, cache.getOrLoad(entry) { audio })
        assertEquals(1, discards)
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test fun expiredOrFutureRecordsMissEvenWhenPruningCannotDeleteThem() = runTest {
        var attempts = 0
        val undeletable = object : File(dir.path) {
            override fun listFiles(): Array<File>? = super.listFiles()?.map { file ->
                object : File(file.path) {
                    override fun delete(): Boolean { attempts++; return false }
                }
            }?.toTypedArray()
        }
        val cache = EncryptedSpeechDiskCache(undeletable, key = { key }, discardKey = { discards++ },
            clock = { now }, dispatcher = StandardTestDispatcher(testScheduler))
        cache.getOrLoad(entry) { audio }
        val created = now
        now += 86_399_999L
        cache.getOrLoad(entry) { error("valid record missed") }
        for (time in listOf(created + 86_400_000L, created - 1)) {
            now = time
            val before = attempts
            try {
                cache.getOrLoad(entry) { throw java.io.IOException("offline") }
                fail("returned stale audio")
            } catch (_: java.io.IOException) { }
            assertTrue(attempts > before)
            assertTrue(dir.listFiles()!!.single().isFile)
        }
        assertEquals(0, discards)
    }

    @Test fun lruIncludesOverheadAndReadsDoNotExtendAbsoluteTtl() = runTest {
        val cache = cache(2L * (audio.size + 36))
        val second = entry.copy(voice = "2")
        val third = entry.copy(voice = "3")
        cache.getOrLoad(entry) { audio }
        now += 1000
        cache.getOrLoad(second) { audio }
        now += 1000
        cache.getOrLoad(entry) { error("missing first") }
        now += 1000
        cache.getOrLoad(third) { audio }
        assertEquals(2, dir.listFiles()!!.size)
        cache.getOrLoad(entry) { error("first was recently used") }
        now += 1000
        cache.getOrLoad(third) { error("missing latest") }
        assertArrayEquals(byteArrayOf(5), cache.getOrLoad(second) { byteArrayOf(5) })
        now += 86_398_999L
        cache.getOrLoad(third) { error("expired early") }
        now++
        assertArrayEquals(byteArrayOf(7), cache.getOrLoad(third) { byteArrayOf(7) })
    }

    @Test fun logoutAndCancellationDoNotResurrectOldResponses() = runTest {
        val cache = cache()
        cache.getOrLoad(entry) { audio }
        val gate = CompletableDeferred<Unit>()
        val old = async { cache.getOrLoad(entry.copy(voice = "pending")) { gate.await(); audio } }
        runCurrent()
        cache.invalidate(this).join()
        gate.complete(Unit)
        old.join()
        assertTrue(old.isCancelled)
        val cancelled = launch { cache.getOrLoad(entry) { withContext(NonCancellable) { delay(5) }; audio } }
        runCurrent()
        cancelled.cancelAndJoin()
        assertTrue(dir.listFiles().isNullOrEmpty())
    }

    @Test fun listCodeNeverReachesSpeechServiceOrCache() = runTest {
        val received = mutableListOf<String>()
        val api = object : AppService by CarDictationTest.DictationFakeService() {
            override suspend fun synthesizeSpeech(text: String, voice: String, isDemo: Boolean, model: String?): ByteArray {
                received += text
                return audio
            }
        }
        val store = AppStore(MemoryCredentials(), MemoryAppearance(), { _, _ -> api }, MemorySnapshots(),
            scope = backgroundScope, autoRestore = false, speechCache = cache())
        store.signIn("https://a.example", "alice", "password").join()
        val block = "- \n    ```sh\n  example()\n    ```"
        try {
            store.synthesizeSpeech("w", block, "v", true)
            fail("expected no speakable sentence")
        } catch (_: NoSuchElementException) { }
        assertTrue(received.isEmpty())
        assertTrue(dir.listFiles().isNullOrEmpty())

        assertArrayEquals(audio, store.synthesizeSpeech("w", "$block\n\n结尾。", "v", true))
        assertArrayEquals(audio, store.synthesizeSpeech("w", "结尾。", "v", true))
        assertEquals(listOf("结尾。"), received)
        assertEquals(1, dir.listFiles()!!.size)
    }

    @Test fun appStoreGuardsConsentDemoAndRetiresCachedAudioOnServerSwitchAndLogout() = runTest {
        var calls = 0
        val api = object : AppService by CarDictationTest.DictationFakeService() {
            override suspend fun synthesizeSpeech(text: String, voice: String, isDemo: Boolean, model: String?): ByteArray {
                assertFalse(isDemo)
                calls++
                return audio
            }
        }
        val store = AppStore(MemoryCredentials(), MemoryAppearance(), { _, _ -> api }, MemorySnapshots(),
            scope = backgroundScope, autoRestore = false, speechCache = cache())
        suspend fun speak(enabled: Boolean = true) = store.synthesizeSpeech("w", " hello ", "v", enabled)
        store.enterDemoMode()
        try { speak(); fail() } catch (_: IllegalStateException) { }
        store.signIn("https://a.example", "alice", "password").join()
        try { speak(false); fail() } catch (_: IllegalStateException) { }
        for (code in listOf("    private()", "```text\n> ```\nprivate()\n```")) {
            try { store.synthesizeSpeech("w", code, "v", true); fail("sent code") }
            catch (_: NoSuchElementException) { }
        }
        assertEquals(0, calls)
        speak(); speak()
        assertEquals(1, calls)
        store.signIn("https://b.example", "alice", "password").join()
        runCurrent()
        assertTrue(dir.listFiles().isNullOrEmpty())
        speak()
        assertEquals(2, calls)
        store.signOut().join()
        runCurrent()
        assertTrue(dir.listFiles().isNullOrEmpty())
    }
}
