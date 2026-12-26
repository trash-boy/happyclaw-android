package io.happyclaw.android

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class JituoUpdaterTest {
    private lateinit var tempCacheDir: File

    @Before
    fun setUp() {
        tempCacheDir = Files.createTempDirectory("jituo-update-test").toFile()
    }

    @After
    fun tearDown() {
        tempCacheDir.deleteRecursively()
    }

    /**
     * Bridges `https://` requests in unit tests onto local HTTP [MockWebServer] while preserving
     * the original HTTPS request URL on the response and leaving production HTTPS checks intact.
     */
    private fun httpsBridgeClient(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val original = chain.request()
            assertEquals("Test bridge only accepts HTTPS requests", "https", original.url.scheme)
            val localHttpUrl = original.url.newBuilder().scheme("http").build()
            val response = chain.proceed(original.newBuilder().url(localHttpUrl).build())
            response.newBuilder().request(original).build()
        }
        .build()

    private fun MockWebServer.httpsUrl(path: String): String =
        url(path).newBuilder().scheme("https").build().toString()

    private fun sha256Of(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(Locale.US, it) }

    private fun manifestJson(
        versionCode: Int,
        versionName: String = "0.2.0-jituo",
        apkUrl: String,
        sha256: String,
        notes: String? = "优化车机交互体验",
        extraField: String = """, "unknownField": "ignored", "extraObj": {"a": 1}""",
    ): String {
        val notesField = if (notes != null) """, "notes": "$notes"""" else ""
        return """{"versionCode": $versionCode, "versionName": "$versionName", "apkUrl": "$apkUrl", "sha256": "$sha256"$notesField$extraField}"""
    }

    private class FakePlatformInstaller(
        var canInstall: Boolean = true,
        var installerSucceeds: Boolean = true,
        var browserSucceeds: Boolean = true,
    ) : JituoPlatformInstaller {
        val launchedFiles = mutableListOf<File>()
        val fallbackUrls = mutableListOf<String>()

        override fun canRequestPackageInstalls(): Boolean = canInstall

        override fun launchSystemInstaller(apkFile: File): Boolean {
            launchedFiles += apkFile
            return installerSucceeds
        }

        override fun openBrowserFallback(httpsApkUrl: String): Boolean {
            fallbackUrls += httpsApkUrl
            return browserSucceeds
        }
    }

    @Test
    fun activationGateRequiresBothJituoBuildAndValidHttpsUrl() {
        assertFalse(JituoUpdateConfig.isEnabled(isJituo = false, updateUrl = "https://example.com/update.json"))
        assertFalse(JituoUpdateConfig.isEnabled(isJituo = false, updateUrl = ""))
        assertFalse(JituoUpdateConfig.isEnabled(isJituo = true, updateUrl = ""))
        assertFalse(JituoUpdateConfig.isEnabled(isJituo = true, updateUrl = "   "))
        assertFalse(JituoUpdateConfig.isEnabled(isJituo = true, updateUrl = "http://example.com/update.json"))
        assertFalse(JituoUpdateConfig.isEnabled(isJituo = true, updateUrl = "file:///sdcard/update.json"))
        assertFalse(JituoUpdateConfig.isEnabled(isJituo = true, updateUrl = "ftp://example.com/update.json"))
        assertFalse(JituoUpdateConfig.isEnabled(isJituo = true, updateUrl = "not-a-url"))
        assertTrue(JituoUpdateConfig.isEnabled(isJituo = true, updateUrl = "https://example.com/jituo/update.json"))
        assertTrue(JituoUpdateConfig.isEnabled(isJituo = true, updateUrl = "  https://example.com:8443/update.json?channel=car  "))
    }

    @Test
    fun versionComparisonCoversGreaterEqualAndLess() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val payload = "fake-apk-bytes".toByteArray()
        val digest = sha256Of(payload)

        MockWebServer().use { server ->
            val apkUrl = server.httpsUrl("/app.apk")
            val manifestUrl = server.httpsUrl("/manifest.json")
            val client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher)

            // Greater: remote 5 > current 2 -> Available
            server.enqueue(MockResponse().setBody(manifestJson(5, "0.2.0-jituo", apkUrl, digest, "新增自更新")))
            val greater = client.checkForUpdate(manifestUrl, currentVersionCode = 2)
            assertTrue(greater is UpdateCheckResult.Available)
            val available = greater as UpdateCheckResult.Available
            assertEquals(5, available.manifest.versionCode)
            assertEquals("0.2.0-jituo", available.manifest.versionName)
            assertEquals(apkUrl, available.manifest.apkUrl)
            assertEquals(digest, available.manifest.sha256)
            assertEquals("新增自更新", available.manifest.notes)

            // Equal: remote 2 == current 2 -> UpToDate
            server.enqueue(MockResponse().setBody(manifestJson(2, "0.1.1-jituo", apkUrl, digest)))
            assertEquals(UpdateCheckResult.UpToDate, client.checkForUpdate(manifestUrl, currentVersionCode = 2))

            // Less: remote 1 < current 2 -> UpToDate
            server.enqueue(MockResponse().setBody(manifestJson(1, "0.1.0-jituo", apkUrl, digest)))
            assertEquals(UpdateCheckResult.UpToDate, client.checkForUpdate(manifestUrl, currentVersionCode = 2))
        }
    }

    @Test
    fun manifestParsingIgnoresUnknownKeysAndRejectsMalformedPayloads() {
        val validSha = "a".repeat(64)
        val parsed = JituoUpdateConfig.parseManifest(
            """{"versionCode": 10, "versionName": "1.0.0-jituo", "apkUrl": "https://example.com/a.apk", "sha256": "$validSha", "notes": "修复问题", "buildTime": "2026-12-26", "nested": {"x": true}}"""
        ).getOrThrow()
        assertEquals(10, parsed.versionCode)
        assertEquals("1.0.0-jituo", parsed.versionName)
        assertEquals("https://example.com/a.apk", parsed.apkUrl)
        assertEquals(validSha, parsed.sha256)
        assertEquals("修复问题", parsed.notes)

        // Omitted optional notes defaults to empty string
        val withoutNotes = JituoUpdateConfig.parseManifest(
            """{"versionCode": 11, "versionName": "1.0.1-jituo", "apkUrl": "https://example.com/b.apk", "sha256": "$validSha"}"""
        ).getOrThrow()
        assertEquals("", withoutNotes.notes)

        // Null optional notes coerces to empty string
        val nullNotes = JituoUpdateConfig.parseManifest(
            """{"versionCode": 12, "versionName": "1.0.2-jituo", "apkUrl": "https://example.com/c.apk", "sha256": "$validSha", "notes": null}"""
        ).getOrThrow()
        assertEquals("", nullNotes.notes)

        // Malformed / invalid fields rejected
        assertTrue(JituoUpdateConfig.parseManifest("not json").isFailure)
        assertTrue(JituoUpdateConfig.parseManifest("""{"versionCode": 0, "versionName": "1.0", "apkUrl": "https://example.com/a.apk", "sha256": "$validSha"}""").isFailure)
        assertTrue(JituoUpdateConfig.parseManifest("""{"versionCode": 3, "versionName": "", "apkUrl": "https://example.com/a.apk", "sha256": "$validSha"}""").isFailure)
        assertTrue(JituoUpdateConfig.parseManifest("""{"versionCode": 3, "versionName": "1.0", "apkUrl": "https://example.com/a.apk", "sha256": "short"}""").isFailure)
        assertTrue(JituoUpdateConfig.parseManifest("""{"versionCode": 3, "versionName": "1.0", "apkUrl": "https://example.com/a.apk", "sha256": "${"z".repeat(64)}"}""").isFailure)
    }

    @Test
    fun rejectsNonHttpsManifestUrlAndApkUrlWithoutNetworkLeak() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val validSha = "0123456789abcdef".repeat(4)

        MockWebServer().use { server ->
            val client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher)
            assertFalse("HTTPS->HTTP redirect downgrade must be disabled", client.httpClient.followSslRedirects)

            // Non-HTTPS manifest URLs rejected before any request is sent
            val httpManifestUrl = server.url("/manifest.json").toString()
            assertEquals(
                UpdateCheckResult.Failed(UpdateFailureKind.InvalidManifestUrl),
                client.checkForUpdate(httpManifestUrl, currentVersionCode = 1),
            )
            assertEquals(
                UpdateCheckResult.Failed(UpdateFailureKind.InvalidManifestUrl),
                client.checkForUpdate("file:///tmp/manifest.json", currentVersionCode = 1),
            )
            assertEquals(
                UpdateCheckResult.Failed(UpdateFailureKind.InvalidManifestUrl),
                client.checkForUpdate("", currentVersionCode = 1),
            )
            assertEquals(0, server.requestCount)

            // Manifest containing non-HTTPS apkUrl rejected during checkForUpdate
            val httpsManifestUrl = server.httpsUrl("/manifest.json")
            val httpApkUrl = server.url("/app.apk").toString()
            server.enqueue(MockResponse().setBody(manifestJson(5, "0.2.0", httpApkUrl, validSha)))
            assertEquals(
                UpdateCheckResult.Failed(UpdateFailureKind.NonHttpsApkUrl),
                client.checkForUpdate(httpsManifestUrl, currentVersionCode = 1),
            )
            assertEquals(1, server.requestCount)

            // Direct downloadAndVerify with non-HTTPS apkUrl rejected before touching disk or network
            val badManifest = JituoUpdateManifest(5, "0.2.0", httpApkUrl, validSha, "notes")
            assertEquals(
                DownloadVerifyResult.Failed(UpdateFailureKind.NonHttpsApkUrl),
                client.downloadAndVerify(badManifest),
            )
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun cleansOldPackagesBeforeDownloadingAndVerifiesSha256CaseInsensitively() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val apkBytes = ByteArray(96 * 1024) { (it % 251).toByte() }
        val uppercaseSha = sha256Of(apkBytes).uppercase(Locale.US)

        // Pre-populate cacheDir/updates with stale APK files and a nested temp directory
        val updatesDir = JituoUpdateFiles.updatesDir(tempCacheDir).apply { mkdirs() }
        val staleApk1 = File(updatesDir, "old-v1.apk").apply { writeText("old-1") }
        val staleApk2 = File(updatesDir, "partial.apk.tmp").apply { writeText("old-2") }
        val staleNestedDir = File(updatesDir, "stale-dir").apply { mkdirs() }
        val staleNestedFile = File(staleNestedDir, "leftover.apk").apply { writeText("old-3") }
        assertTrue(staleApk1.exists() && staleApk2.exists() && staleNestedFile.exists())

        MockWebServer().use { server ->
            val apkUrl = server.httpsUrl("/releases/happyclaw-v5.apk")
            server.enqueue(MockResponse().setBody(Buffer().write(apkBytes)))

            val client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher)
            val manifest = JituoUpdateManifest(5, "0.2.0-jituo", apkUrl, uppercaseSha, "说明")

            val progressEvents = mutableListOf<DownloadProgress>()
            var verifyingCalled = false
            val result = client.downloadAndVerify(
                manifest = manifest,
                onProgress = { progressEvents += it },
                onVerifying = { verifyingCalled = true },
            )

            assertTrue("Expected verified APK, got $result", result is DownloadVerifyResult.Verified)
            val verifiedFile = (result as DownloadVerifyResult.Verified).apkFile
            assertTrue(verifiedFile.isFile)
            assertEquals(updatesDir.canonicalPath, verifiedFile.parentFile?.canonicalPath)
            assertArrayEquals(apkBytes, verifiedFile.readBytes())

            // Old files must be cleaned up, leaving only the new verified APK
            assertFalse(staleApk1.exists())
            assertFalse(staleApk2.exists())
            assertFalse(staleNestedDir.exists())
            assertEquals(listOf(verifiedFile.name), updatesDir.list()?.toList())

            // Real-time progress and verification callbacks fired
            assertTrue(progressEvents.size >= 2)
            assertEquals(0L, progressEvents.first().downloadedBytes)
            assertEquals(apkBytes.size.toLong(), progressEvents.last().downloadedBytes)
            assertEquals(1f, progressEvents.last().fraction!!, 0.001f)
            assertTrue(verifyingCalled)
        }
    }

    @Test
    fun sha256MismatchDeletesDownloadedFileAndNeverInvokesInstaller() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val apkBytes = "corrupted-apk-content".toByteArray()
        val wrongSha = "f".repeat(64)
        assertNotEquals(wrongSha, sha256Of(apkBytes))

        val updatesDir = JituoUpdateFiles.updatesDir(tempCacheDir).apply { mkdirs() }
        val oldApk = File(updatesDir, "previous.apk").apply { writeText("previous") }

        MockWebServer().use { server ->
            val apkUrl = server.httpsUrl("/releases/corrupt.apk")
            val manifestUrl = server.httpsUrl("/manifest.json")
            server.enqueue(MockResponse().setBody(manifestJson(8, "0.3.0-jituo", apkUrl, wrongSha)))
            server.enqueue(MockResponse().setBody(Buffer().write(apkBytes)))

            val installer = FakePlatformInstaller(canInstall = true, installerSucceeds = true)
            val store = JituoUpdateStore(
                client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher),
                installer = installer,
                isJituo = true,
                updateUrl = manifestUrl,
                currentVersionCode = 2,
                scope = backgroundScope,
            )

            store.checkOnStartup()?.join()
            assertTrue(store.state.value.phase is JituoUpdatePhase.Prompt)

            store.startUpdate()?.join()

            val phase = store.state.value.phase
            assertTrue("Expected Error phase, got $phase", phase is JituoUpdatePhase.Error)
            assertEquals(UpdateFailureKind.Sha256Mismatch, (phase as JituoUpdatePhase.Error).kind)

            // Both the stale APK and the corrupted downloaded APK must be gone
            assertFalse(oldApk.exists())
            assertTrue("updates directory should be empty after SHA-256 failure", updatesDir.list().orEmpty().isEmpty())

            // Installer and browser fallback must NEVER be triggered on SHA-256 mismatch
            assertTrue(installer.launchedFiles.isEmpty())
            assertTrue(installer.fallbackUrls.isEmpty())
        }
    }

    @Test
    fun disabledPhoneBuildMakesZeroNetworkRequests() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        MockWebServer().use { server ->
            val manifestUrl = server.httpsUrl("/manifest.json")
            val installer = FakePlatformInstaller()
            val store = JituoUpdateStore(
                client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher),
                installer = installer,
                isJituo = false,
                updateUrl = manifestUrl,
                currentVersionCode = 1,
                scope = backgroundScope,
            )

            assertFalse(store.enabled)
            assertFalse(store.state.value.enabled)
            assertNull(store.checkOnStartup())
            assertNull(store.checkManually())
            assertEquals(0, server.requestCount)
            assertEquals(JituoUpdatePhase.Hidden, store.state.value.phase)
        }
    }

    @Test
    fun silentStartupVsManualCheckBehaviorWhenUpToDateOrFailed() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val validSha = "1".repeat(64)

        MockWebServer().use { server ->
            val apkUrl = server.httpsUrl("/app.apk")
            val manifestUrl = server.httpsUrl("/manifest.json")
            val store = JituoUpdateStore(
                client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher),
                installer = FakePlatformInstaller(),
                isJituo = true,
                updateUrl = manifestUrl,
                currentVersionCode = 5,
                scope = backgroundScope,
            )

            // Silent check with HTTP 500 stays silent and runs only once
            server.enqueue(MockResponse().setResponseCode(500))
            store.checkOnStartup()?.join()
            assertNull("Second startup check should be ignored", store.checkOnStartup())
            assertEquals(1, server.requestCount)
            assertEquals(JituoUpdatePhase.Hidden, store.state.value.phase)
            assertEquals(JituoManualCheckStatus.Idle, store.state.value.manualCheck)

            // Manual check when up-to-date shows UpToDate status without opening dialog
            server.enqueue(MockResponse().setBody(manifestJson(5, "0.2.0-jituo", apkUrl, validSha)))
            store.checkManually()?.join()
            assertEquals(JituoUpdatePhase.Hidden, store.state.value.phase)
            assertEquals(JituoManualCheckStatus.UpToDate, store.state.value.manualCheck)

            // Manual check with HTTP error surfaces error inline without opening dialog
            server.enqueue(MockResponse().setResponseCode(503))
            store.checkManually()?.join()
            assertEquals(JituoUpdatePhase.Hidden, store.state.value.phase)
            val failed = store.state.value.manualCheck as? JituoManualCheckStatus.Failed
            assertNotNull(failed)
            assertEquals(UpdateFailureKind.HttpError, failed!!.kind)
        }
    }

    @Test
    fun launchesInstallerAndFallsBackToBrowserWhenUnavailableOrPermissionDenied() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val apkBytes = "valid-apk-payload".toByteArray()
        val digest = sha256Of(apkBytes)

        MockWebServer().use { server ->
            val apkUrl = server.httpsUrl("/releases/app-v6.apk")
            val manifestUrl = server.httpsUrl("/manifest.json")

            // 1. Permission granted + installer succeeds -> launches installer, no browser fallback
            server.enqueue(MockResponse().setBody(manifestJson(6, "0.2.1-jituo", apkUrl, digest)))
            server.enqueue(MockResponse().setBody(Buffer().write(apkBytes)))
            val okInstaller = FakePlatformInstaller(canInstall = true, installerSucceeds = true)
            val okStore = JituoUpdateStore(
                client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher),
                installer = okInstaller,
                isJituo = true,
                updateUrl = manifestUrl,
                currentVersionCode = 2,
                scope = backgroundScope,
            )
            okStore.checkManually()?.join()
            okStore.startUpdate()?.join()
            assertTrue(okStore.state.value.phase is JituoUpdatePhase.InstallerLaunched)
            assertEquals(1, okInstaller.launchedFiles.size)
            assertTrue(okInstaller.fallbackUrls.isEmpty())

            // 2. Permission granted + installer unavailable/rejected -> automatic browser fallback
            server.enqueue(MockResponse().setBody(manifestJson(6, "0.2.1-jituo", apkUrl, digest)))
            server.enqueue(MockResponse().setBody(Buffer().write(apkBytes)))
            val unavailableInstaller = FakePlatformInstaller(canInstall = true, installerSucceeds = false, browserSucceeds = true)
            val fallbackStore = JituoUpdateStore(
                client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher),
                installer = unavailableInstaller,
                isJituo = true,
                updateUrl = manifestUrl,
                currentVersionCode = 2,
                scope = backgroundScope,
            )
            fallbackStore.checkManually()?.join()
            fallbackStore.startUpdate()?.join()
            assertTrue(fallbackStore.state.value.phase is JituoUpdatePhase.FallbackBrowserOpened)
            assertEquals(1, unavailableInstaller.launchedFiles.size)
            assertEquals(listOf(apkUrl), unavailableInstaller.fallbackUrls)

            // 3. Install permission denied -> automatic browser fallback
            server.enqueue(MockResponse().setBody(manifestJson(6, "0.2.1-jituo", apkUrl, digest)))
            server.enqueue(MockResponse().setBody(Buffer().write(apkBytes)))
            val deniedInstaller = FakePlatformInstaller(canInstall = false, installerSucceeds = true, browserSucceeds = true)
            val deniedStore = JituoUpdateStore(
                client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher),
                installer = deniedInstaller,
                isJituo = true,
                updateUrl = manifestUrl,
                currentVersionCode = 2,
                scope = backgroundScope,
            )
            deniedStore.checkManually()?.join()
            deniedStore.startUpdate()?.join()
            assertTrue(deniedStore.state.value.phase is JituoUpdatePhase.AwaitingInstallPermission)
            deniedStore.onInstallPermissionResult(granted = false)
            assertTrue(deniedStore.state.value.phase is JituoUpdatePhase.FallbackBrowserOpened)
            assertTrue(deniedInstaller.launchedFiles.isEmpty())
            assertEquals(listOf(apkUrl), deniedInstaller.fallbackUrls)

            // 4. Install permission granted after Settings -> launches system installer
            server.enqueue(MockResponse().setBody(manifestJson(6, "0.2.1-jituo", apkUrl, digest)))
            server.enqueue(MockResponse().setBody(Buffer().write(apkBytes)))
            val grantedLaterInstaller = FakePlatformInstaller(canInstall = false, installerSucceeds = true, browserSucceeds = true)
            val grantedLaterStore = JituoUpdateStore(
                client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher),
                installer = grantedLaterInstaller,
                isJituo = true,
                updateUrl = manifestUrl,
                currentVersionCode = 2,
                scope = backgroundScope,
            )
            grantedLaterStore.checkManually()?.join()
            grantedLaterStore.startUpdate()?.join()
            assertTrue(grantedLaterStore.state.value.phase is JituoUpdatePhase.AwaitingInstallPermission)
            grantedLaterStore.onInstallPermissionResult(granted = true)
            assertTrue(grantedLaterStore.state.value.phase is JituoUpdatePhase.InstallerLaunched)
            assertEquals(1, grantedLaterInstaller.launchedFiles.size)
            assertTrue(grantedLaterInstaller.fallbackUrls.isEmpty())
        }
    }

    @Test
    fun defersInstallerLaunchWhileBackgroundedUntilForegroundResumes() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val apkBytes = "background-verified-apk".toByteArray()
        val digest = sha256Of(apkBytes)

        MockWebServer().use { server ->
            val apkUrl = server.httpsUrl("/releases/app-v7.apk")
            val manifestUrl = server.httpsUrl("/manifest.json")
            server.enqueue(MockResponse().setBody(manifestJson(7, "0.2.2-jituo", apkUrl, digest)))
            server.enqueue(MockResponse().setBody(Buffer().write(apkBytes)))

            val installer = FakePlatformInstaller(canInstall = true, installerSucceeds = true)
            val store = JituoUpdateStore(
                client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher),
                installer = installer,
                isJituo = true,
                updateUrl = manifestUrl,
                currentVersionCode = 2,
                scope = backgroundScope,
            )
            store.checkManually()?.join()
            // Simulate switching to navigation app while downloading
            store.setForegroundActive(false)
            store.startUpdate()?.join()

            assertTrue("Should hold ReadyToInstall while backgrounded", store.state.value.phase is JituoUpdatePhase.ReadyToInstall)
            assertTrue("Must not call startActivity in background", installer.launchedFiles.isEmpty())

            // Returning to foreground immediately launches installer with verified APK
            store.setForegroundActive(true)
            assertTrue(store.state.value.phase is JituoUpdatePhase.InstallerLaunched)
            assertEquals(1, installer.launchedFiles.size)
            assertTrue(installer.launchedFiles.single().isFile)
        }
    }

    @Test
    fun cancelDownloadAndImmediateRetryPublishesCleanApkWithoutDeletionRace() = runTest {
        val dispatcher = kotlinx.coroutines.Dispatchers.IO
        val apkBytes = "retry-clean-apk-payload".toByteArray()
        val digest = sha256Of(apkBytes)

        MockWebServer().use { server ->
            val apkUrl = server.httpsUrl("/releases/app-v8.apk")
            val manifestUrl = server.httpsUrl("/manifest.json")
            server.enqueue(MockResponse().setBody(manifestJson(8, "0.2.3-jituo", apkUrl, digest)))
            // First download stalls slightly, second download completes cleanly
            server.enqueue(
                MockResponse()
                    .setBody(Buffer().write(apkBytes))
                    .throttleBody(4, 200, java.util.concurrent.TimeUnit.MILLISECONDS),
            )
            server.enqueue(MockResponse().setBody(Buffer().write(apkBytes)))

            val installer = FakePlatformInstaller(canInstall = true, installerSucceeds = true)
            val store = JituoUpdateStore(
                client = JituoUpdateClient(httpsBridgeClient(), tempCacheDir, ioDispatcher = dispatcher),
                installer = installer,
                isJituo = true,
                updateUrl = manifestUrl,
                currentVersionCode = 2,
                scope = backgroundScope,
            )
            store.checkManually()?.join()
            store.startUpdate()
            store.cancelDownload()
            assertTrue(store.state.value.phase is JituoUpdatePhase.Prompt)

            store.startUpdate()?.join()
            assertTrue(store.state.value.phase is JituoUpdatePhase.InstallerLaunched)
            val installed = installer.launchedFiles.single()
            assertTrue("Published APK must survive prior cancellation cleanup", installed.isFile)
            assertTrue(JituoUpdateFiles.verifySha256(installed, digest))
        }
    }
}
