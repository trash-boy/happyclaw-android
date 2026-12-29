package io.happyclaw.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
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
    private val client by lazy {
        JituoUpdateClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.isHttps && request.url.host == server.hostName)
            check(request.header("Authorization") == null)
            chain.proceed(request.newBuilder().url(request.url.newBuilder().scheme("http").build()).build())
        }.build())
    }

    private fun json(code: Int = 3, url: String = apkUrl, hash: String = sha) = """
        {"versionCode":$code,"versionName":"3.0","apkUrl":"$url","sha256":"$hash",
         "notes":"更新说明","extra":{"ignored":true}}
    """.trimIndent()

    private fun CoroutineScope.start() = requireNotNull(JituoUpdates.create(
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
            assertNull(JituoUpdates.create(temp.root))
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

    @Test fun downloadFollowsCdnRedirectsOnlyWithinTheSameScheme() = runTest {
        val manifest = JituoManifest(3, "v3", apkUrl, sha, "")
        MockWebServer().use { cdn ->
            val location = cdn.url("/cdn.apk")
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", location))
            cdn.enqueue(MockResponse().setBody(payload))
            val file = client.download(manifest, temp.root) { _, _ -> }
            assertEquals(payload, file.readText())
            val request = requireNotNull(cdn.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("/cdn.apk", request.path)
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("Cookie"))

            // The loopback transport starts on HTTP, so exercise the scheme switch in reverse.
            val switched = location.newBuilder().scheme("https").build()
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", switched))
            val failure = runCatching { client.download(manifest, temp.root) { _, _ -> } }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals("HTTP 302", failure?.message)
            assertEquals(1, cdn.requestCount)
        }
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
            }, installs::add, opened::add)
            assertEquals(UpdateState.AwaitingPermission(ready, hostPaused = true), updates.state.value)
            host.lifecycle.currentState = Lifecycle.State.RESUMED
            val returned = ready.copy(permissionRequested = true)
            assertEquals(returned, updates.state.value)
            repeat(2) {
                updates.installWhenResumed(returned, { granted }, { fail("reopened Settings") }, installs::add, opened::add)
                updates.onPermissionResult() // Settings eventually closes after returning via the dock.
                host.lifecycle.currentState = Lifecycle.State.STARTED
                host.lifecycle.currentState = Lifecycle.State.RESUMED
            }
            assertEquals(if (granted) listOf(ready.file) else emptyList(), installs)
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
        updates.installWhenResumed(ready, { false }, {}, { fail() }, { fail() })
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
            value, { granted }, { requests++ }, installs::add, { fail("unexpected browser") },
        )
        updates.onPermissionResult() // A stale callback cannot advance a fresh download.
        repeat(2) { resume(ready) }
        assertEquals(UpdateState.AwaitingPermission(ready), updates.state.value)
        updates.checkManually()
        updates.startDownload()
        updates.dismiss()
        granted = true
        repeat(2) { updates.onPermissionResult() }
        val returned = updates.state.value as UpdateState.Ready
        assertEquals(ready.copy(permissionRequested = true), returned)
        assertTrue(installs.isEmpty())
        resume(ready)
        assertTrue(installs.isEmpty())
        repeat(2) { resume(returned) }
        updates.onPermissionResult()
        assertEquals(listOf(ready.file), installs)
        assertEquals(payload, installs.single().readText())
        assertEquals(1, requests)
        assertEquals(2, server.requestCount)
        assertEquals(UpdateState.Idle, updates.state.value)
    }

    @Test fun deniedGrantOrMissingSettingsOpensBrowserOnceWithoutRePrompting() = runTest {
        for (missingSettings in listOf(false, true)) {
            val updates = verifiedUpdate()
            val opened = mutableListOf<String>()
            var requests = 0
            fun resume(value: UpdateState.Ready) = updates.installWhenResumed(
                value, { false }, {
                    requests++
                    if (missingSettings) throw SecurityException()
                }, { fail("unauthorized install") }, opened::add,
            )
            resume(updates.state.value as UpdateState.Ready)
            if (!missingSettings) {
                assertTrue(opened.isEmpty())
                updates.onPermissionResult()
                val returned = updates.state.value as UpdateState.Ready
                repeat(2) { resume(returned) }
            }
            updates.onPermissionResult()
            assertEquals(1, requests)
            assertEquals(listOf(apkUrl), opened)
            assertEquals(UpdateState.Idle, updates.state.value)
        }
    }

    @Test fun evictedApkBeforeLaunchOrWhileInSettingsSkipsInstaller() = runTest {
        for (inSettings in listOf(false, true)) {
            val updates = verifiedUpdate()
            val ready = updates.state.value as UpdateState.Ready
            if (inSettings) {
                updates.installWhenResumed(ready, { false }, {}, { fail() }, { fail() })
                assertEquals(UpdateState.AwaitingPermission(ready), updates.state.value)
            }
            assertTrue(ready.file.delete())
            if (inSettings) updates.onPermissionResult()
            val opened = mutableListOf<String>()
            updates.installWhenResumed(updates.state.value as UpdateState.Ready, { true }, { fail() }, { fail() }, opened::add)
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
                }, opened::add)
            }
            assertEquals(1, installs)
            assertEquals(if (reject) listOf(apkUrl) else emptyList(), opened)
            assertEquals(UpdateState.Idle, updates.state.value)
        }
    }

    @Test fun installerUnavailableOrDeniedFallsBackOnlyToHttps() {
        val opened = mutableListOf<String>()
        launchVerifiedUpdate(apkUrl, { true }, opened::add)
        assertTrue(opened.isEmpty())
        launchVerifiedUpdate(apkUrl, { false }, opened::add)
        launchVerifiedUpdate(apkUrl, { throw SecurityException() }, opened::add)
        launchVerifiedUpdate(apkUrl, { throw IllegalStateException() }, opened::add)
        launchVerifiedUpdate(server.url("/").toString(), { fail(); false }, opened::add)
        assertEquals(listOf(apkUrl, apkUrl, apkUrl), opened)
    }
}
