package io.happyclaw.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JituoUpdateTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val server = MockWebServer()
    private val updatesDir get() = File(temp.root, "updates")
    private val manifestUrl get() = server.url("/manifest").newBuilder().scheme("https").build().toString()
    private val apkUrl get() = server.url("/package.apk").newBuilder().scheme("https").build().toString()
    private val payload = "test-apk".repeat(12_000)
    private val sha = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray()).joinToString("") { "%02X".format(it) }

    // Keep production URL validation intact. Only the test transport routes to loopback HTTP.
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        check(request.url.isHttps && request.url.host == server.hostName)
        check(request.header("Authorization") == null)
        chain.proceed(request.newBuilder().url(request.url.newBuilder().scheme("http").build()).build())
    }.build()
    private val installed = ApkIdentity(BuildConfig.APPLICATION_ID, 2, setOf("a".repeat(64)))
    private val candidate = installed.copy(version = 3)
    private val verifier = ApkArchiveVerifier({ installed }, { candidate })
    private val client = JituoUpdateClient(verifier, http)
    private val manifest get() = JituoManifest(3, "v3", apkUrl, sha, "")

    private fun json(code: Int = 3, url: String = apkUrl, hash: String = sha) = """
        {"versionCode":$code,"versionName":"3.0","apkUrl":"$url","sha256":"$hash",
         "notes":"更新说明","extra":{"ignored":true}}
    """.trimIndent()

    private fun CoroutineScope.start(client: JituoUpdateClient = this@JituoUpdateTest.client) = requireNotNull(JituoUpdates.create(
        temp.root, true, manifestUrl, 2, client = { client }, scope = { this },
    ))

    @Test fun disabledForPhoneAndInvalidConfigurationBeforeCreatingNetworkClient() {
        for ((car, url) in listOf(false to manifestUrl, true to "", true to server.url("/").toString(), true to "https://")) {
            assertNull(JituoUpdates.create(temp.root, car, url, client = { error("disabled") }))
        }
        assertEquals(0, server.requestCount)
        assertFalse(updatesDir.exists())
        if (!BuildConfig.JITUO) {
            assertEquals(1, BuildConfig.VERSION_CODE)
            assertEquals("0.1.0", BuildConfig.VERSION_NAME)
            assertEquals("", BuildConfig.JITUO_UPDATE_URL)
            assertNull(JituoUpdates.create(temp.root, client = { error("phone must stay disabled") }))
        }
    }

    @Test fun onlyNewerVersionIsReturnedAndUnknownFieldsAreIgnored() = runTest {
        for (code in listOf(3, 2, 1)) {
            server.enqueue(MockResponse().setBody(json(code)))
            val result = client.check(manifestUrl, 2)
            if (code > 2) assertEquals(JituoManifest(3, "3.0", apkUrl, sha, "更新说明"), result)
            else assertNull(result)
        }
        assertEquals(3, server.requestCount)
    }

    @Test fun malformedAndNonHttpsUrlsAreRejectedAtBothBoundaries() = runTest {
        val invalid = listOf("", "https:/path", "https:///path", "https://bad host", "file:///path", server.url("/").toString())
        for (url in invalid) {
            assertTrue(runCatching { client.check(url, 2) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(0, server.requestCount)
        for (url in invalid) {
            server.enqueue(MockResponse().setBody(json(url = url)))
            assertTrue(runCatching { client.check(manifestUrl, 2) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(invalid.size, server.requestCount)
    }

    @Test fun invalidManifestCannotOfferAnUpdate() = runTest {
        for (bad in listOf("null", "{}", "{", json(0), json(hash = ""), json(hash = "g".repeat(64)),
            json().replace("\"3.0\"", "null"), json().replace("\"3.0\"", "\" \""))) {
            server.enqueue(MockResponse().setBody(bad))
            assertTrue(runCatching { client.check(manifestUrl, 2) }.isFailure)
        }
        server.enqueue(MockResponse().setResponseCode(503).setBody(json()))
        assertTrue(runCatching { client.check(manifestUrl, 2) }.exceptionOrNull() is IOException)
    }

    @Test fun cleansOnlyOldPackagesReportsProgressAndChecksUppercaseDigest() = runTest {
        val old = temp.newFile("outside.apk")
        temp.newFolder("updates")
        val stale = temp.newFile("updates/old.APK")
        val other = temp.newFile("updates/keep.txt")
        val progress = mutableListOf<Long>()
        server.enqueue(MockResponse().setBody(payload))
        val file = client.download(JituoManifest(3, "v3", apkUrl, sha, ""), temp.root) { bytes, total ->
            assertFalse(stale.exists())
            assertEquals(payload.length.toLong(), total)
            progress += bytes
        }
        assertTrue(old.exists() && other.exists())
        assertEquals(updatesDir, file.parentFile)
        assertEquals("apk", file.extension)
        assertEquals(payload, file.readText())
        assertTrue(progress.size > 1 && progress.zipWithNext().all { (a, b) -> a < b })
        assertEquals(payload.length.toLong(), progress.last())
    }

    @Test fun chunkedDownloadSupportsUnknownSizeAndRejectsEmptyOrTruncatedBodies() = runTest {
        val manifest = JituoManifest(3, "v3", apkUrl, sha.lowercase(), "")
        server.enqueue(MockResponse().setChunkedBody(payload, 8192))
        var last = 0L
        val file = client.download(manifest, temp.root) { bytes, total -> last = bytes; assertEquals(-1L, total) }
        assertEquals(last, file.length())
        for (response in listOf(MockResponse().setBody(""), MockResponse().setResponseCode(404),
            MockResponse().setBody(payload).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))) {
            server.enqueue(response)
            assertTrue(runCatching { client.download(manifest, temp.root) { _, _ -> } }.isFailure)
            assertTrue(updatesDir.listFiles()!!.isEmpty())
        }
    }

    @Test fun archiveMustMatchInstalledPackageActualVersionAndEntireCurrentSignerSet() = runTest {
        val second = "b".repeat(64)
        val signers = setOf(second) + installed.signerDigests
        val cases = listOf(
            installed to candidate.copy(packageName = "other.app"),
            installed to candidate.copy(version = 4),
            installed to candidate.copy(version = (1L shl 32) + 3),
            installed.copy(version = 3) to candidate,
            installed.copy(version = 4) to candidate,
            installed to candidate.copy(signerDigests = setOf(second)),
            installed to candidate.copy(signerDigests = signers),
            installed.copy(signerDigests = signers) to candidate,
            installed.copy(signerDigests = emptySet()) to candidate.copy(signerDigests = emptySet()),
            null to candidate, installed to null,
        )
        for ((local, archive) in cases) {
            val checking = ApkArchiveVerifier({ local }, { archive })
            server.enqueue(MockResponse().setBody(json()))
            val updates = start(JituoUpdateClient(checking, http))
            updates.state.first { it is UpdateState.Available }
            server.enqueue(MockResponse().setBody(payload))
            updates.startDownload()
            assertEquals(UpdateState.Notice(R.string.car_update_identity_failed),
                updates.state.first { it !is UpdateState.Downloading })
            assertTrue(updatesDir.listFiles()!!.isEmpty())
        }
        ApkArchiveVerifier({ installed.copy(signerDigests = signers) }, {
            candidate.copy(signerDigests = signers.reversed().toSet())
        }).verify(temp.root, 3)
    }

    @Test fun onlyVerifiedClosedPartIsPublishedAndCancellationOrParserErrorsCleanUp() = runTest {
        var inspections = 0
        val checking = ApkArchiveVerifier({ installed }) { part ->
            assertEquals("part", part.extension)
            assertEquals(listOf(part), updatesDir.listFiles()!!.toList())
            assertEquals(payload, part.readText())
            when (++inspections) {
                1 -> throw SecurityException()
                2 -> throw CancellationException()
                else -> candidate
            }
        }
        val checked = JituoUpdateClient(checking, http)
        val stale = File(temp.newFolder("updates"), "update-stale.part").apply { writeText("stale") }
        server.enqueue(MockResponse().setBody("tampered"))
        try {
            checked.download(manifest, temp.root) { _, _ -> }
            fail("checksum must precede inspection")
        } catch (_: ApkChecksumMismatch) {
            assertEquals(0, inspections)
            assertFalse(stale.exists())
        }
        for (expected in listOf(R.string.car_update_identity_failed, null, 0)) {
            server.enqueue(MockResponse().setBody(json()))
            val updates = start(checked)
            updates.state.first { it is UpdateState.Available }
            server.enqueue(MockResponse().setBody(payload))
            updates.startDownload()
            val result = updates.state.first { it !is UpdateState.Downloading }
            when (expected) {
                null -> assertEquals(UpdateState.Idle, result)
                0 -> {
                    val file = (result as UpdateState.Ready).file
                    assertEquals("apk", file.extension)
                    assertEquals(listOf(file), updatesDir.listFiles()!!.toList())
                }
                else -> assertEquals(UpdateState.Notice(expected), result)
            }
            if (expected != 0) assertTrue(updatesDir.listFiles()!!.isEmpty())
        }
        assertEquals(3, inspections)
    }

    @Test fun rejectsOversizedHeadersAndChunkedBodyBeforeWritingPastLimit() = runTest {
        val limit = 16_384L
        val limited = JituoUpdateClient(verifier, http, maxBytes = limit)
        for (chunked in listOf(false, true)) {
            val response = if (chunked) MockResponse().setChunkedBody(payload, 1024) else MockResponse().setBody(payload)
            server.enqueue(response)
            var last = 0L
            try {
                limited.download(manifest, temp.root) { bytes, _ ->
                    assertTrue(bytes <= limit)
                    assertEquals(bytes, updatesDir.listFiles()!!.single().length())
                    last = bytes
                }
                fail("oversized download")
            } catch (_: ApkTooLarge) {
                if (chunked) assertTrue(last > 0) else assertEquals(0L, last)
                assertTrue(updatesDir.listFiles()!!.isEmpty())
            }
        }
    }

    @Test fun gzipContentLengthIsCheckedBeforeWritingDecodedApk() = runTest {
        val bytes = "test-apk".toByteArray()
        val encoded = Buffer()
        GZIPOutputStream(encoded.outputStream()).use { it.write(bytes) }
        val limit = bytes.size.toLong()
        assertTrue(encoded.size > limit)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val smallApk = manifest.copy(sha256 = hash)
        val limited = JituoUpdateClient(verifier, http, maxBytes = limit)
        val response = MockResponse().setBody(encoded).setHeader("Content-Encoding", "gzip")
        server.enqueue(response)
        var received = 0L
        try {
            limited.download(smallApk, temp.root) { count, _ -> received = count }
            fail("oversized gzip response was published")
        } catch (_: ApkTooLarge) {
            assertEquals(0L, received)
            assertTrue(updatesDir.listFiles()!!.isEmpty())
        }
        server.enqueue(response)
        val exact = JituoUpdateClient(verifier, http, maxBytes = encoded.size)
        val apk = exact.download(smallApk, temp.root) { _, total -> assertEquals(-1L, total) }
        assertArrayEquals(bytes, apk.readBytes())
    }

    @Test fun chunkedGzipResponseEnforcesBothWireAndDecodedSizeLimits() = runTest {
        val bytes = "test-apk".toByteArray()
        val encoded = Buffer()
        GZIPOutputStream(encoded.outputStream()).use { it.write(bytes) }
        val limit = bytes.size.toLong()
        assertTrue(encoded.size > limit)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val smallApk = manifest.copy(sha256 = hash)
        for ((maxWire, chunkSize) in listOf(limit to 1024, (encoded.size - 1) to 8)) {
            val limited = JituoUpdateClient(verifier, http, maxBytes = maxWire)
            server.enqueue(MockResponse().setChunkedBody(encoded.clone(), chunkSize).setHeader("Content-Encoding", "gzip"))
            var received = 0L
            try {
                limited.download(smallApk, temp.root) { count, _ -> received = count }
                fail("oversized chunked gzip response was published (limit=$maxWire)")
            } catch (_: ApkTooLarge) {
                if (maxWire == limit) assertEquals(0L, received)
                assertTrue(updatesDir.listFiles()!!.isEmpty())
            }
        }
        server.enqueue(MockResponse().setChunkedBody(encoded.clone(), 8).setHeader("Content-Encoding", "gzip"))
        val exact = JituoUpdateClient(verifier, http, maxBytes = encoded.size)
        val apk = exact.download(smallApk, temp.root) { _, total -> assertEquals(-1L, total) }
        assertArrayEquals(bytes, apk.readBytes())

        // Also keep enforcing the decoded size limit when compressed wire bytes stay within maxBytes.
        val expanded = "a".repeat(2048).toByteArray()
        val compressed = Buffer()
        GZIPOutputStream(compressed.outputStream()).use { it.write(expanded) }
        val decodedLimit = compressed.size * 2
        assertTrue(compressed.size <= decodedLimit && expanded.size > decodedLimit)
        val expandedHash = MessageDigest.getInstance("SHA-256").digest(expanded).joinToString("") { "%02x".format(it) }
        server.enqueue(MockResponse().setChunkedBody(compressed.clone(), 1024).setHeader("Content-Encoding", "gzip"))
        try {
            JituoUpdateClient(verifier, http, maxBytes = decodedLimit)
                .download(manifest.copy(sha256 = expandedHash), temp.root) { _, _ -> }
            fail("oversized decoded chunked gzip response was published")
        } catch (_: ApkTooLarge) {
            assertTrue(updatesDir.listFiles()!!.isEmpty())
        }
    }

    @Test fun checksCacheSpaceBeforeWritingAndAcceptsExactLimitsWithThrottledProgress() = runTest {
        val limit = payload.length.toLong()
        var space = 0L
        var time = 0L
        val limited = JituoUpdateClient(verifier, http, maxBytes = limit,
            usableSpace = { assertEquals(temp.root, it); space }, nanoTime = { time })
        for (available in listOf(0L, limit - 1, limit - 1)) {
            space = available
            if (space > 0) server.enqueue(if (server.requestCount == 0) MockResponse().setBody(payload)
                else MockResponse().setChunkedBody(payload, 1024))
            try {
                limited.download(manifest, temp.root) { _, _ -> fail("no space") }
                fail("insufficient space")
            } catch (_: InsufficientUpdateSpace) {
                if (space == 0L) assertEquals(0, server.requestCount)
                assertTrue(updatesDir.listFiles()!!.isEmpty())
            }
        }
        space = limit
        for (jump in listOf(199_000_000L, 200_000_000L)) {
            server.enqueue(MockResponse().setChunkedBody(payload, 1024))
            val progress = mutableListOf<Long>()
            val apk = limited.download(manifest, temp.root) { bytes, _ ->
                if (progress.isEmpty()) time += jump
                progress += bytes
            }
            assertEquals(if (jump < 200_000_000L) 2 else 3, progress.size)
            assertEquals(limit, progress.last())
            assertEquals(payload, apk.readText())
        }
    }

    @Test fun idleAndTotalTimeoutsAbortStalledAndContinuouslyTricklingBodies() = runTest {
        for (stalled in listOf(true, false)) {
            val bounded = JituoUpdateClient(verifier, http,
                totalTimeoutMillis = if (stalled) 5000 else 450, idleTimeoutMillis = if (stalled) 300 else 2000)
            val response = MockResponse().setBody(payload)
            server.enqueue(if (stalled) response.setBodyDelay(1, TimeUnit.SECONDS)
                else response.throttleBody(1024, 50, TimeUnit.MILLISECONDS))
            var received = 0L
            try {
                bounded.download(manifest, temp.root) { bytes, _ -> received = bytes }
                fail("timed out body should not be published")
            } catch (_: IOException) {
                if (stalled) assertEquals(0L, received) else assertTrue(received in 1L until payload.length.toLong())
                assertTrue(updatesDir.listFiles()!!.isEmpty())
            }
        }
    }

    @Test fun startupIsSilentAndManualChecksReportLatestOrErrorWithoutDuplicatingRequests() = runTest {
        server.enqueue(MockResponse().setBody(json(2)))
        val updates = start()
        updates.state.first { it == UpdateState.Idle }
        server.enqueue(MockResponse().setBody(json(1)))
        repeat(3) { updates.checkManually() }
        assertEquals(UpdateState.Notice(R.string.car_update_latest), updates.state.first { it is UpdateState.Notice })
        updates.dismiss()
        server.enqueue(MockResponse().setResponseCode(500))
        updates.checkManually()
        assertEquals(UpdateState.Notice(R.string.car_update_check_failed), updates.state.first { it is UpdateState.Notice })
        assertEquals(3, server.requestCount)
    }

    @Test fun startupFailureIsSilentUnlessJoinedByManualCheck() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        start().state.first { it == UpdateState.Idle }
        server.enqueue(MockResponse().setBody(json(2)))
        val updates = start()
        updates.checkManually()
        assertEquals(UpdateState.Notice(R.string.car_update_latest), updates.state.first { it is UpdateState.Notice })
        assertEquals(2, server.requestCount)
    }

    @Test fun newerVersionRequiresConsentAndVerifiedPackageCanOnlyLaunchOnce() = runTest {
        server.enqueue(MockResponse().setBody(json()))
        val updates = start()
        updates.state.first { it is UpdateState.Available }
        assertEquals(1, server.requestCount)
        updates.dismiss()
        updates.startDownload()
        assertEquals(UpdateState.Idle, updates.state.value)
        server.enqueue(MockResponse().setBody(json()))
        updates.checkManually()
        updates.state.first { it is UpdateState.Available }
        server.enqueue(MockResponse().setBody(payload))
        repeat(2) { updates.startDownload(); updates.checkManually() }
        val ready = updates.state.first { it is UpdateState.Ready } as UpdateState.Ready
        assertEquals(payload, ready.file.readText())
        assertEquals(apkUrl, ready.apkUrl)
        assertTrue(updates.consume(ready))
        assertFalse(updates.consume(ready))
        assertEquals(3, server.requestCount)
    }

    @Test fun mismatchedHashDeletesApkAndNeverOffersInstallation() = runTest {
        server.enqueue(MockResponse().setBody(json()))
        val updates = start()
        updates.state.first { it is UpdateState.Available }
        server.enqueue(MockResponse().setBody("tampered"))
        updates.startDownload()
        val result = updates.state.first { it !is UpdateState.Downloading }
        assertEquals(UpdateState.Notice(R.string.car_update_checksum_failed), result)
        assertTrue(updatesDir.listFiles()!!.isEmpty())
        assertEquals(2, server.requestCount)
    }

    @Test fun httpFailureCompletesWithoutCancellingTheFinishedCallAndAllowsRetry() = runTest {
        val calls = mutableListOf<Call>()
        val tracked = JituoUpdateClient(verifier, http.newBuilder().addInterceptor { chain ->
            calls += chain.call()
            chain.proceed(chain.request())
        }.build())
        server.enqueue(MockResponse().setResponseCode(503))
        try {
            tracked.check(manifestUrl, 2)
            fail("expected HTTP error")
        } catch (failure: IOException) {
            assertEquals("HTTP 503", failure.message)
            assertFalse(calls.single().isCanceled())
        }
        server.enqueue(MockResponse().setBody(json()))
        assertEquals(3, tracked.check(manifestUrl, 2)?.versionCode)
        assertEquals(2, calls.size)
    }

    @Test fun cancellationFromProgressPropagatesAndRemovesPartBeforeRetry() = runTest {
        server.enqueue(MockResponse().setBody(payload))
        try {
            client.download(manifest, temp.root) { _, _ -> throw CancellationException("stop download") }
            fail("expected cancellation")
        } catch (cancelled: CancellationException) {
            assertEquals("stop download", cancelled.message)
            assertTrue(updatesDir.listFiles()!!.isEmpty())
        }
        server.enqueue(MockResponse().setBody(payload))
        val apk = client.download(manifest, temp.root) { _, _ -> }
        assertEquals(payload, apk.readText())
        assertEquals(listOf(apk), updatesDir.listFiles()!!.toList())
    }

    @Test fun cancellingManualCheckSuppressesItsResultAndAllowsRetry() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val updates = start()
        updates.checkManually()
        assertEquals("/manifest", server.takeRequest(5, TimeUnit.SECONDS)?.path)
        updates.dismiss()
        updates.state.first { it == UpdateState.Idle }
        server.enqueue(MockResponse().setBody(json(2)))
        updates.checkManually()
        assertEquals(UpdateState.Notice(R.string.car_update_latest), updates.state.first { it is UpdateState.Notice })
        assertEquals(2, server.requestCount)
    }

    @Test fun cancelBlockedDownloadRemovesPartialFileAndAllowsRetry() = runTest {
        server.enqueue(MockResponse().setBody(json()))
        val updates = start()
        updates.state.first { it is UpdateState.Available }
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        updates.startDownload()
        assertEquals("/manifest", server.takeRequest(5, TimeUnit.SECONDS)?.path)
        assertEquals("/package.apk", server.takeRequest(5, TimeUnit.SECONDS)?.path)
        updates.dismiss()
        updates.state.first { it == UpdateState.Idle }
        assertTrue(updatesDir.listFiles()!!.isEmpty())
        server.enqueue(MockResponse().setBody(json()))
        updates.checkManually()
        updates.state.first { it is UpdateState.Available }
        assertEquals(3, server.requestCount)
    }

    private suspend fun CoroutineScope.verifiedUpdate(): JituoUpdates {
        server.enqueue(MockResponse().setBody(json()))
        val updates = start()
        updates.state.first { it is UpdateState.Available }
        server.enqueue(MockResponse().setBody(payload))
        updates.startDownload()
        updates.state.first { it is UpdateState.Ready }
        return updates
    }

    private class Host : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    @Test fun dockReturnWithoutResultRechecksGrantOnceAndAllowsManualChecks() = runTest {
        for (granted in listOf(true, false)) {
            val updates = verifiedUpdate()
            val host = Host()
            host.lifecycle.addObserver(updates)
            val ready = updates.state.value as UpdateState.Ready
            val installs = mutableListOf<File>()
            val opened = mutableListOf<String>()
            updates.installWhenResumed(ready, { false }, {
                // The host can pause immediately, before the next composition.
                host.lifecycle.currentState = Lifecycle.State.STARTED
            }, installs::add)
            assertEquals(UpdateState.AwaitingPermission(ready, hostPaused = true), updates.state.value)
            host.lifecycle.currentState = Lifecycle.State.RESUMED
            val returned = ready.copy(permissionRequested = true)
            assertEquals(returned, updates.state.value)
            repeat(2) {
                updates.installWhenResumed(returned, { granted }, { fail("reopened Settings") }, installs::add)
                updates.onPermissionResult(ready) // Settings eventually closes after returning via the dock.
                host.lifecycle.currentState = Lifecycle.State.STARTED
                host.lifecycle.currentState = Lifecycle.State.RESUMED
            }
            assertEquals(if (granted) listOf(ready.file) else emptyList(), installs)
            if (!granted) {
                val blocked = UpdateState.Blocked(returned, InstallBlock.PermissionDenied)
                assertEquals(blocked, updates.state.value)
                assertTrue(opened.isEmpty())
                repeat(2) { updates.downloadInBrowser(blocked, opened::add) }
            }
            assertEquals(if (granted) emptyList() else listOf(apkUrl), opened)
            assertEquals(UpdateState.Idle, updates.state.value)
            server.enqueue(MockResponse().setBody(json(2)))
            updates.checkManually()
            assertEquals(UpdateState.Notice(R.string.car_update_latest), updates.state.first { it !is UpdateState.Checking })
        }
    }

    @Test fun initialResumeDoesNotCountAsReturnButRecreatedHostRecoversPausedRequest() = runTest {
        val updates = verifiedUpdate()
        val ready = updates.state.value as UpdateState.Ready
        val host = Host()
        host.lifecycle.addObserver(updates)
        host.lifecycle.currentState = Lifecycle.State.STARTED
        host.lifecycle.currentState = Lifecycle.State.RESUMED
        updates.installWhenResumed(ready, { false }, {}, { fail() })
        host.lifecycle.removeObserver(updates)
        host.lifecycle.addObserver(updates) // Replays ON_RESUME without having left for Settings yet.
        assertEquals(UpdateState.AwaitingPermission(ready), updates.state.value)
        host.lifecycle.currentState = Lifecycle.State.DESTROYED
        assertEquals(UpdateState.AwaitingPermission(ready, hostPaused = true), updates.state.value)
        val replacement = Host()
        replacement.lifecycle.addObserver(updates)
        assertEquals(ready.copy(permissionRequested = true), updates.state.value)
    }

    @Test fun grantAfterSettingsInstallsSameVerifiedFileOnceOnResume() = runTest {
        val updates = verifiedUpdate()
        val ready = updates.state.value as UpdateState.Ready
        var granted = false
        var requests = 0
        val installs = mutableListOf<File>()
        fun resume(value: UpdateState.Ready) = updates.installWhenResumed(
            value, { granted }, { requests++ }, installs::add,
        )
        updates.onPermissionResult(ready) // A stale callback cannot advance a fresh download.
        repeat(2) { resume(ready) }
        assertEquals(UpdateState.AwaitingPermission(ready), updates.state.value)
        updates.checkManually()
        updates.startDownload()
        updates.dismiss()
        granted = true
        repeat(2) { updates.onPermissionResult(ready) }
        val returned = updates.state.value as UpdateState.Ready
        assertEquals(ready.copy(permissionRequested = true), returned)
        assertTrue(installs.isEmpty())
        resume(ready)
        assertTrue(installs.isEmpty())
        repeat(2) { resume(returned) }
        updates.onPermissionResult(ready)
        assertEquals(listOf(ready.file), installs)
        assertEquals(payload, installs.single().readText())
        assertEquals(1, requests)
        assertEquals(2, server.requestCount)
        assertEquals(UpdateState.Idle, updates.state.value)
    }

    @Test fun deniedGrantOrMissingSettingsWaitsForExplicitBrowserChoiceWithoutRePrompting() = runTest {
        for (missingSettings in listOf(false, true)) {
            val updates = verifiedUpdate()
            val ready = updates.state.value as UpdateState.Ready
            val opened = mutableListOf<String>()
            var requests = 0
            fun resume(value: UpdateState.Ready) = updates.installWhenResumed(
                value, { false }, {
                    requests++
                    if (missingSettings) throw SecurityException()
                }, { fail("unauthorized install") },
            )
            resume(updates.state.value as UpdateState.Ready)
            if (!missingSettings) {
                assertTrue(opened.isEmpty())
                updates.onPermissionResult(ready)
                val returned = updates.state.value as UpdateState.Ready
                repeat(2) { resume(returned) }
            }
            updates.onPermissionResult(ready)
            assertEquals(1, requests)
            val blocked = updates.state.value as UpdateState.Blocked
            assertEquals(if (missingSettings) InstallBlock.SettingsUnavailable else InstallBlock.PermissionDenied, blocked.reason)
            assertTrue(opened.isEmpty())
            repeat(2) { updates.downloadInBrowser(blocked, opened::add) }
            assertEquals(listOf(apkUrl), opened)
            assertEquals(UpdateState.Idle, updates.state.value)
        }
    }

    @Test fun evictedApkBeforeLaunchOrWhileInSettingsSkipsInstaller() = runTest {
        for (inSettings in listOf(false, true)) {
            val updates = verifiedUpdate()
            val ready = updates.state.value as UpdateState.Ready
            if (inSettings) {
                updates.installWhenResumed(ready, { false }, {}, { fail() })
                assertEquals(UpdateState.AwaitingPermission(ready), updates.state.value)
            }
            assertTrue(ready.file.delete())
            if (inSettings) updates.onPermissionResult(ready)
            val opened = mutableListOf<String>()
            updates.installWhenResumed(updates.state.value as UpdateState.Ready, { true }, { fail() }, { fail() })
            val blocked = updates.state.value as UpdateState.Blocked
            assertEquals(InstallBlock.CacheEvicted, blocked.reason)
            assertTrue(opened.isEmpty())
            updates.downloadInBrowser(blocked, opened::add)
            assertEquals(listOf(apkUrl), opened)
            assertEquals(UpdateState.Idle, updates.state.value)
        }
    }

    @Test fun existingGrantSkipsSettingsAndInstallerFailureUsesBrowser() = runTest {
        for (reject in listOf(false, true)) {
            val updates = verifiedUpdate()
            val ready = updates.state.value as UpdateState.Ready
            val opened = mutableListOf<String>()
            var installs = 0
            repeat(2) {
                updates.installWhenResumed(ready, { true }, { fail() }, { file ->
                    installs++
                    assertEquals(ready.file, file)
                    if (reject) throw SecurityException()
                })
            }
            assertEquals(1, installs)
            if (reject) {
                val blocked = UpdateState.Blocked(ready, InstallBlock.InstallerUnavailable)
                assertEquals(blocked, updates.state.value)
                assertTrue(opened.isEmpty())
                updates.downloadInBrowser(blocked, opened::add)
            }
            assertEquals(if (reject) listOf(apkUrl) else emptyList(), opened)
            assertEquals(UpdateState.Idle, updates.state.value)
        }
    }

    @Test fun browserOnlyOpensValidHttpsApkUrlsWithoutCredentials() {
        val opened = mutableListOf<String>()
        val httpUrl = server.url("/package.apk").toString()
        for (invalid in listOf(httpUrl, "", "https:/package.apk", "file:///package.apk",
            apkUrl.replace("https://", "https://user@"))) {
            assertFalse(openUpdateInBrowser(invalid, opened::add))
            assertTrue("Unexpected browser launch for $invalid", opened.isEmpty())
        }
        assertTrue(openUpdateInBrowser(apkUrl, opened::add))
        assertEquals(listOf(apkUrl), opened)
    }

    @Test fun installerUnavailableOrDeniedOffersOnlyExplicitHttpsDownloads() = runTest {
        val opened = mutableListOf<String>()
        for (failure in listOf(null, SecurityException(), IllegalStateException())) {
            val updates = verifiedUpdate()
            val ready = updates.state.value as UpdateState.Ready
            updates.installWhenResumed(ready, { failure != null }, {}, { failure?.let { throw it } })
            if (failure == null) {
                updates.onPermissionResult(ready)
                updates.installWhenResumed(updates.state.value as UpdateState.Ready, { false }, { fail() }, { fail() })
                assertTrue(opened.isEmpty())
            }
            val blocked = updates.state.value as UpdateState.Blocked
            val invalid = blocked.copy(ready = ready.copy(apkUrl = server.url("/").toString()))
            assertNull(updateHttpsUrl(invalid.ready.apkUrl))
            updates.downloadInBrowser(invalid) { throw AssertionError("HTTP") }
            val stale = blocked.copy(ready = blocked.ready.copy(attempt = blocked.ready.attempt + 1))
            updates.downloadInBrowser(stale) { throw AssertionError("stale HTTPS action") }
            assertEquals(blocked, updates.state.value)
            updates.downloadInBrowser(blocked, opened::add)
        }
        assertEquals(listOf(apkUrl, apkUrl, apkUrl), opened)
    }

    @Test fun retryAfterDenialIgnoresOldResultsAndInstallsSameFileOnce() = runTest {
        val updates = verifiedUpdate()
        val initial = updates.state.value as UpdateState.Ready
        var requests = 0
        val installs = mutableListOf<File>()
        fun resume(ready: UpdateState.Ready, granted: Boolean = false) =
            updates.installWhenResumed(ready, { granted }, { requests++ }, installs::add)
        resume(initial)
        updates.onPermissionResult(initial)
        val returned = updates.state.value as UpdateState.Ready
        resume(returned)
        val blocked = UpdateState.Blocked(returned, InstallBlock.PermissionDenied)
        assertEquals(blocked, updates.state.value)
        assertEquals(1, requests)
        repeat(2) { updates.retryPermission(blocked) }
        val retry = updates.state.value as UpdateState.Ready
        resume(initial, true)
        updates.postpone(blocked)
        updates.downloadInBrowser(blocked) { throw AssertionError("stale action") }
        repeat(2) { resume(retry) }
        updates.onPermissionResult(initial)
        assertEquals(UpdateState.AwaitingPermission(retry), updates.state.value)
        assertEquals(2, requests)
        assertTrue(installs.isEmpty())
        updates.onPermissionResult(retry)
        val granted = updates.state.value as UpdateState.Ready
        repeat(2) { resume(granted, true) }
        assertEquals(listOf(initial.file), installs)
        assertEquals(UpdateState.Idle, updates.state.value)
        assertEquals(2, server.requestCount)
    }

    @Test fun browserFailureAfterDenialKeepsRetryAndInstallsTheSameApk() = runTest {
        val updates = verifiedUpdate()
        val initial = updates.state.value as UpdateState.Ready
        var requests = 0
        val installs = mutableListOf<File>()
        fun resume(granted: Boolean) = updates.installWhenResumed(
            updates.state.value as UpdateState.Ready, { granted }, { requests++ }, installs::add,
        )
        resume(false)
        updates.onPermissionResult(initial)
        resume(false)
        val blocked = UpdateState.Blocked(initial.copy(permissionRequested = true), InstallBlock.PermissionDenied)
        assertEquals(blocked, updates.state.value)
        val failure = updates.downloadInBrowser(blocked) { url ->
            assertEquals(apkUrl, url)
            assertTrue(updates.state.value is UpdateState.Blocked)
            updates.downloadInBrowser(blocked) { throw AssertionError("reentrant launch") }
            false
        }
        assertEquals(UpdateState.Notice(R.string.car_update_no_browser), failure)
        val recovery = blocked.copy(browserAttempt = 1)
        assertEquals(recovery, updates.state.value)
        updates.retryPermission(recovery)
        val retry = initial.copy(attempt = 1)
        assertEquals(retry, updates.state.value)
        resume(false)
        updates.onPermissionResult(initial)
        assertEquals(UpdateState.AwaitingPermission(retry), updates.state.value)
        updates.onPermissionResult(retry)
        resume(true)
        assertEquals(2, requests)
        assertEquals(listOf(initial.file), installs)
        assertEquals(payload, installs.single().readText())
        assertEquals(2, server.requestCount)
        assertEquals(UpdateState.Idle, updates.state.value)
    }

    @Test fun browserExceptionAllowsAnotherLaunchAndOnlySuccessClosesThePrompt() = runTest {
        val updates = verifiedUpdate()
        val ready = updates.state.value as UpdateState.Ready
        updates.installWhenResumed(ready, { false }, { throw SecurityException() }, { fail() })
        val blocked = updates.state.value as UpdateState.Blocked
        val failure = updates.downloadInBrowser(blocked) { throw SecurityException() }
        assertEquals(UpdateState.Notice(R.string.car_update_no_browser), failure)
        val retry = blocked.copy(browserAttempt = 1)
        assertEquals(retry, updates.state.value)
        val opened = mutableListOf<String>()
        assertNull(updates.downloadInBrowser(retry) { url ->
            assertEquals(retry.copy(browserAttempt = 2), updates.state.value)
            opened.add(url)
        })
        updates.downloadInBrowser(retry, opened::add)
        assertEquals(listOf(apkUrl), opened)
        assertEquals(UpdateState.Idle, updates.state.value)
    }

    @Test fun browserResultCannotOverwriteANewerPermissionAttempt() = runTest {
        for (opened in listOf(true, false)) {
            val updates = verifiedUpdate()
            val ready = updates.state.value as UpdateState.Ready
            updates.installWhenResumed(ready, { false }, { throw SecurityException() }, { fail() })
            val blocked = updates.state.value as UpdateState.Blocked
            assertNull(updates.downloadInBrowser(blocked) {
                updates.retryPermission(updates.state.value as UpdateState.Blocked)
                opened
            })
            assertEquals(ready.copy(attempt = 1), updates.state.value)
        }
    }

    @Test fun browserCancellationPropagatesAndConsumesTheChoiceOnce() = runTest {
        val updates = verifiedUpdate()
        val ready = updates.state.value as UpdateState.Ready
        updates.installWhenResumed(ready, { false }, { throw SecurityException() }, { fail() })
        val blocked = updates.state.value as UpdateState.Blocked
        val cancellation = CancellationException("browser cancelled")
        try {
            updates.downloadInBrowser(blocked) { throw cancellation }
            fail("expected browser cancellation")
        } catch (cancelled: CancellationException) {
            assertSame(cancellation, cancelled)
        }
        val recovery = blocked.copy(browserAttempt = 1)
        assertEquals(recovery, updates.state.value)
        updates.downloadInBrowser(blocked) { throw AssertionError("replayed browser choice") }
        updates.postpone(recovery)
        assertEquals(UpdateState.Idle, updates.state.value)
    }

    @Test fun postponeMissingBrowserAndCancellationLeaveNoPendingPermission() = runTest {
        for (action in listOf("later", "browser", "cancel")) {
            val updates = verifiedUpdate()
            val ready = updates.state.value as UpdateState.Ready
            try {
                updates.installWhenResumed(ready, { false }, {
                    if (action == "cancel") throw CancellationException()
                    throw SecurityException()
                }, { fail() })
                val blocked = updates.state.value as UpdateState.Blocked
                if (action == "later") updates.postpone(blocked) else {
                    val notice = updates.downloadInBrowser(blocked) { throw IllegalStateException() }
                    assertEquals(UpdateState.Notice(R.string.car_update_no_browser), notice)
                    updates.dismiss()
                    val recovery = blocked.copy(browserAttempt = 1)
                    assertEquals(recovery, updates.state.value)
                    updates.postpone(recovery)
                }
                updates.retryPermission(blocked)
                assertNotEquals("cancel", action)
            } catch (_: CancellationException) {
                assertEquals("cancel", action)
            }
            updates.onPermissionResult(ready)
            assertEquals(UpdateState.Idle, updates.state.value)
        }
    }

    @Test fun cancellationAfterPublishDeletesPublishedApkOnIo() = runTest {
        server.enqueue(MockResponse().setBody(payload))
        val base = StandardTestDispatcher(testScheduler)
        var dispatches = 0
        var published: File? = null
        val caller = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                base.dispatch(context) {
                    // Cancel just before the caller receives the result of the atomic move.
                    if (++dispatches == 2) {
                        published = updatesDir.listFiles()?.singleOrNull()
                        context.job.cancel()
                    }
                    block.run()
                }
            }
        }
        var caught: Throwable? = null
        val job = launch(caller) {
            try {
                client.download(manifest, temp.root) { _, _ -> }
            } catch (failure: Throwable) {
                caught = failure
                assertTrue(updatesDir.listFiles()!!.isEmpty())
                throw failure
            }
        }
        job.join()
        assertEquals("apk", published?.extension)
        assertTrue(caught is CancellationException)
        assertEquals(3, dispatches) // Launch, return from download, return from IO cleanup.
        assertTrue(updatesDir.listFiles()!!.isEmpty())
    }
}
