package io.happyclaw.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import io.happyclaw.kit.rethrowIfCancellation
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
data class JituoUpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val notes: String = "",
)

internal object JituoUpdateConfig {
    private val sha256Regex = Regex("^[0-9a-fA-F]{64}$")

    val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    /** Returns a normalized HTTPS [HttpUrl], or null if blank, malformed, or not HTTPS. */
    fun parseHttpsUrl(raw: String?): HttpUrl? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (!parsed.scheme.equals("https", ignoreCase = true)) return null
        if (parsed.host.isBlank()) return null
        return parsed
    }

    fun isValidHttpsUrl(raw: String?): Boolean = parseHttpsUrl(raw) != null

    fun isEnabled(
        isJituo: Boolean = BuildConfig.JITUO,
        updateUrl: String = BuildConfig.JITUO_UPDATE_URL,
    ): Boolean = isJituo && isValidHttpsUrl(updateUrl)

    fun isValidSha256(value: String): Boolean = sha256Regex.matches(value.trim())

    fun parseManifest(rawJson: String): Result<JituoUpdateManifest> = runCatching {
        validateManifest(json.decodeFromString<JituoUpdateManifest>(rawJson))
    }

    fun validateManifest(manifest: JituoUpdateManifest): JituoUpdateManifest {
        require(manifest.versionCode > 0) { "Invalid versionCode: ${manifest.versionCode}" }
        require(manifest.versionName.isNotBlank()) { "Blank versionName" }
        val normalizedApkUrl = parseHttpsUrl(manifest.apkUrl)?.toString()
            ?: throw IllegalArgumentException("apkUrl must be a valid HTTPS URL")
        val normalizedSha256 = manifest.sha256.trim()
        require(isValidSha256(normalizedSha256)) { "Invalid sha256 digest" }
        return manifest.copy(
            versionName = manifest.versionName.trim(),
            apkUrl = normalizedApkUrl,
            sha256 = normalizedSha256,
            notes = manifest.notes.trim(),
        )
    }

    fun isRemoteNewer(remoteVersionCode: Int, currentVersionCode: Int): Boolean =
        remoteVersionCode > currentVersionCode
}

internal object JituoUpdateFiles {
    const val UPDATES_DIR_NAME = "updates"

    fun updatesDir(cacheDir: File): File = File(cacheDir, UPDATES_DIR_NAME)

    /** Removes stale APK and temporary files under `cacheDir/updates` before downloading a new package. */
    fun cleanupUpdatesDir(updatesDir: File) {
        if (!updatesDir.exists()) return
        updatesDir.listFiles()?.forEach { entry ->
            entry.deleteRecursively()
        }
    }

    fun apkFileFor(updatesDir: File, versionCode: Int): File =
        File(updatesDir, "happyclaw-jituo-$versionCode.apk")

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
    }

    fun verifySha256(file: File, expectedSha256: String): Boolean {
        if (!file.isFile) return false
        val trimmed = expectedSha256.trim()
        if (!JituoUpdateConfig.isValidSha256(trimmed)) return false
        return sha256Hex(file).equals(trimmed, ignoreCase = true)
    }
}

internal enum class UpdateFailureKind {
    InvalidManifestUrl,
    InvalidManifestPayload,
    NonHttpsApkUrl,
    NetworkError,
    HttpError,
    Sha256Mismatch,
    InstallFailed,
}

internal sealed interface UpdateCheckResult {
    data class Available(val manifest: JituoUpdateManifest) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data class Failed(val kind: UpdateFailureKind, val detail: String? = null) : UpdateCheckResult
}

internal data class DownloadProgress(
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
) {
    val fraction: Float?
        get() = if (totalBytes > 0L) {
            (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
        } else null
}

internal sealed interface DownloadVerifyResult {
    data class Verified(val apkFile: File) : DownloadVerifyResult
    data class Failed(val kind: UpdateFailureKind, val detail: String? = null) : DownloadVerifyResult
}

internal class JituoUpdateClient(
    baseClient: OkHttpClient,
    private val cacheDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    // Refuse HTTPS -> HTTP redirect downgrades while preserving normal same-scheme redirects.
    internal val httpClient: OkHttpClient = baseClient.newBuilder()
        .followRedirects(true)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES)
        .build()

    suspend fun checkForUpdate(
        manifestUrl: String,
        currentVersionCode: Int,
    ): UpdateCheckResult {
        val parsedUrl = JituoUpdateConfig.parseHttpsUrl(manifestUrl)
            ?: return UpdateCheckResult.Failed(UpdateFailureKind.InvalidManifestUrl)

        return withContext(ioDispatcher) {
            try {
                val request = Request.Builder()
                    .url(parsedUrl)
                    .get()
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-cache")
                    .build()
                val call = httpClient.newCall(request)
                executeCancellable(call) { response ->
                    if (!response.isSuccessful) {
                        return@executeCancellable UpdateCheckResult.Failed(
                            UpdateFailureKind.HttpError,
                            "HTTP ${response.code}",
                        )
                    }
                    if (!response.request.url.scheme.equals("https", ignoreCase = true)) {
                        return@executeCancellable UpdateCheckResult.Failed(UpdateFailureKind.InvalidManifestUrl)
                    }
                    val source = response.body?.source()
                        ?: return@executeCancellable UpdateCheckResult.Failed(UpdateFailureKind.InvalidManifestPayload)
                    if (source.request(MAX_MANIFEST_BYTES + 1L)) {
                        return@executeCancellable UpdateCheckResult.Failed(UpdateFailureKind.InvalidManifestPayload)
                    }
                    val body = source.readUtf8()
                    if (body.isBlank()) {
                        return@executeCancellable UpdateCheckResult.Failed(UpdateFailureKind.InvalidManifestPayload)
                    }
                    val rawManifest = runCatching {
                        JituoUpdateConfig.json.decodeFromString<JituoUpdateManifest>(body)
                    }.getOrElse {
                        return@executeCancellable UpdateCheckResult.Failed(UpdateFailureKind.InvalidManifestPayload)
                    }
                    if (JituoUpdateConfig.parseHttpsUrl(rawManifest.apkUrl) == null) {
                        return@executeCancellable UpdateCheckResult.Failed(UpdateFailureKind.NonHttpsApkUrl)
                    }
                    val manifest = runCatching {
                        JituoUpdateConfig.validateManifest(rawManifest)
                    }.getOrElse {
                        return@executeCancellable UpdateCheckResult.Failed(UpdateFailureKind.InvalidManifestPayload)
                    }
                    if (JituoUpdateConfig.isRemoteNewer(manifest.versionCode, currentVersionCode)) {
                        UpdateCheckResult.Available(manifest)
                    } else {
                        UpdateCheckResult.UpToDate
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                UpdateCheckResult.Failed(UpdateFailureKind.NetworkError)
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                UpdateCheckResult.Failed(UpdateFailureKind.NetworkError)
            }
        }
    }

    suspend fun downloadAndVerify(
        manifest: JituoUpdateManifest,
        onProgress: (DownloadProgress) -> Unit = {},
        onVerifying: () -> Unit = {},
    ): DownloadVerifyResult {
        val apkHttpUrl = JituoUpdateConfig.parseHttpsUrl(manifest.apkUrl)
            ?: return DownloadVerifyResult.Failed(UpdateFailureKind.NonHttpsApkUrl)
        val expectedSha = manifest.sha256.trim()
        if (!JituoUpdateConfig.isValidSha256(expectedSha)) {
            return DownloadVerifyResult.Failed(UpdateFailureKind.InvalidManifestPayload)
        }

        return withContext(ioDispatcher) {
            val updatesDir = JituoUpdateFiles.updatesDir(cacheDir)
            JituoUpdateFiles.cleanupUpdatesDir(updatesDir)
            updatesDir.mkdirs()
            val targetFile = JituoUpdateFiles.apkFileFor(updatesDir, manifest.versionCode)
            // Use a unique staging file per attempt so a cancelled download can never delete a newer attempt's APK.
            val partFile = File(updatesDir, "download-${manifest.versionCode}-${UUID.randomUUID()}.part")

            try {
                val request = Request.Builder()
                    .url(apkHttpUrl)
                    .get()
                    .header("Cache-Control", "no-cache")
                    .build()
                val call = httpClient.newCall(request)
                executeCancellable(call) { response ->
                    if (!response.isSuccessful) {
                        partFile.delete()
                        return@executeCancellable DownloadVerifyResult.Failed(
                            UpdateFailureKind.HttpError,
                            "HTTP ${response.code}",
                        )
                    }
                    if (!response.request.url.scheme.equals("https", ignoreCase = true)) {
                        partFile.delete()
                        return@executeCancellable DownloadVerifyResult.Failed(UpdateFailureKind.NonHttpsApkUrl)
                    }
                    val body = response.body
                        ?: run {
                            partFile.delete()
                            return@executeCancellable DownloadVerifyResult.Failed(UpdateFailureKind.NetworkError)
                        }
                    val totalBytes = body.contentLength()
                    var downloaded = 0L
                    var lastReported = 0L
                    onProgress(DownloadProgress(0L, totalBytes))

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                if (downloaded - lastReported >= PROGRESS_STEP_BYTES || (totalBytes > 0L && downloaded == totalBytes)) {
                                    lastReported = downloaded
                                    onProgress(DownloadProgress(downloaded, totalBytes))
                                }
                            }
                            output.flush()
                        }
                    }

                    if (downloaded <= 0L) {
                        partFile.delete()
                        return@executeCancellable DownloadVerifyResult.Failed(UpdateFailureKind.NetworkError)
                    }
                    val finalTotal = if (totalBytes > 0L) totalBytes else downloaded
                    if (lastReported != downloaded) {
                        onProgress(DownloadProgress(downloaded, finalTotal))
                    }
                    onVerifying()

                    currentCoroutineContext().ensureActive()
                    if (!JituoUpdateFiles.verifySha256(partFile, expectedSha)) {
                        partFile.delete()
                        return@executeCancellable DownloadVerifyResult.Failed(UpdateFailureKind.Sha256Mismatch)
                    }
                    currentCoroutineContext().ensureActive()
                    if (targetFile.exists()) targetFile.delete()
                    val published = if (partFile.renameTo(targetFile)) {
                        targetFile
                    } else {
                        partFile.copyTo(targetFile, overwrite = true)
                        partFile.delete()
                        targetFile
                    }
                    DownloadVerifyResult.Verified(published)
                }
            } catch (e: CancellationException) {
                partFile.delete()
                throw e
            } catch (e: IOException) {
                partFile.delete()
                currentCoroutineContext().ensureActive()
                DownloadVerifyResult.Failed(UpdateFailureKind.NetworkError)
            } catch (e: Exception) {
                partFile.delete()
                e.rethrowIfCancellation()
                DownloadVerifyResult.Failed(UpdateFailureKind.NetworkError)
            }
        }
    }

    private suspend fun <T> executeCancellable(
        call: Call,
        block: suspend (okhttp3.Response) -> T,
    ): T {
        val job = currentCoroutineContext()[Job]
        val handle = job?.invokeOnCompletion { if (it is CancellationException) call.cancel() }
        return try {
            call.execute().use { response -> block(response) }
        } finally {
            handle?.dispose()
        }
    }

    companion object {
        private const val MAX_MANIFEST_BYTES = 256 * 1024L
        private const val PROGRESS_STEP_BYTES = 32 * 1024L
    }
}

internal interface JituoPlatformInstaller {
    fun canRequestPackageInstalls(): Boolean
    fun launchSystemInstaller(apkFile: File): Boolean
    fun openBrowserFallback(httpsApkUrl: String): Boolean
}

internal class AndroidJituoPlatformInstaller(
    private val context: Context,
) : JituoPlatformInstaller {
    override fun canRequestPackageInstalls(): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    override fun launchSystemInstaller(apkFile: File): Boolean {
        if (!apkFile.isFile) return false
        return runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    override fun openBrowserFallback(httpsApkUrl: String): Boolean {
        val validUrl = JituoUpdateConfig.parseHttpsUrl(httpsApkUrl)?.toString() ?: return false
        val uri = Uri.parse(validUrl)
        val browserPkg = resolveDefaultBrowserPackage()
        if (browserPkg != null) {
            val explicit = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                `package` = browserPkg
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(explicit); true }.getOrDefault(false)) {
                return true
            }
        }
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun resolveDefaultBrowserPackage(): String? = runCatching {
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val info = context.packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
        val pkg = info?.activityInfo?.packageName
        if (pkg.isNullOrBlank() || pkg == "android" || pkg == context.packageName) null else pkg
    }.getOrNull()
}

internal sealed interface JituoManualCheckStatus {
    data object Idle : JituoManualCheckStatus
    data object Checking : JituoManualCheckStatus
    data object UpToDate : JituoManualCheckStatus
    data class Failed(val kind: UpdateFailureKind, val detail: String? = null) : JituoManualCheckStatus
}

internal sealed interface JituoUpdatePhase {
    data object Hidden : JituoUpdatePhase
    data class Prompt(val manifest: JituoUpdateManifest) : JituoUpdatePhase
    data class Downloading(val manifest: JituoUpdateManifest, val progress: DownloadProgress = DownloadProgress()) : JituoUpdatePhase
    data class Verifying(val manifest: JituoUpdateManifest) : JituoUpdatePhase
    data class ReadyToInstall(val manifest: JituoUpdateManifest, val apkFile: File) : JituoUpdatePhase
    data class AwaitingInstallPermission(val manifest: JituoUpdateManifest, val apkFile: File, val requestId: Long) : JituoUpdatePhase
    data class InstallerLaunched(val manifest: JituoUpdateManifest, val apkFile: File) : JituoUpdatePhase
    data class FallbackBrowserOpened(val manifest: JituoUpdateManifest) : JituoUpdatePhase
    data class Error(val manifest: JituoUpdateManifest, val kind: UpdateFailureKind, val detail: String? = null) : JituoUpdatePhase
}

internal data class JituoUpdateUiState(
    val enabled: Boolean = false,
    val manualCheck: JituoManualCheckStatus = JituoManualCheckStatus.Idle,
    val phase: JituoUpdatePhase = JituoUpdatePhase.Hidden,
)

internal class JituoUpdateStore(
    private val client: JituoUpdateClient,
    private val installer: JituoPlatformInstaller,
    private val isJituo: Boolean = BuildConfig.JITUO,
    private val updateUrl: String = BuildConfig.JITUO_UPDATE_URL,
    private val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    val enabled: Boolean = JituoUpdateConfig.isEnabled(isJituo, updateUrl)

    private val mutableState = MutableStateFlow(JituoUpdateUiState(enabled = enabled))
    val state: StateFlow<JituoUpdateUiState> = mutableState.asStateFlow()

    private var startupChecked = false
    private var checkJob: Job? = null
    private var downloadJob: Job? = null
    private var downloadToken = 0L
    private var permissionRequestSeq = 0L
    private var foregroundActive = true

    fun setForegroundActive(active: Boolean) {
        foregroundActive = active
        if (active) {
            val ready = mutableState.value.phase as? JituoUpdatePhase.ReadyToInstall ?: return
            proceedToInstall(ready.manifest, ready.apkFile)
        }
    }

    fun checkOnStartup(): Job? {
        if (!enabled || startupChecked) return null
        startupChecked = true
        return startCheck(manual = false)
    }

    fun checkManually(): Job? {
        if (!enabled || isTransferActive()) return null
        return startCheck(manual = true)
    }

    private fun isTransferActive(): Boolean = when (mutableState.value.phase) {
        is JituoUpdatePhase.Downloading,
        is JituoUpdatePhase.Verifying -> true
        else -> false
    }

    private fun startCheck(manual: Boolean): Job {
        checkJob?.cancel()
        if (manual) {
            mutableState.update { it.copy(manualCheck = JituoManualCheckStatus.Checking) }
        }
        val job = scope.launch {
            val result = client.checkForUpdate(updateUrl, currentVersionCode)
            ensureActive()
            when (result) {
                is UpdateCheckResult.Available -> {
                    mutableState.update { current ->
                        current.copy(
                            manualCheck = if (manual) JituoManualCheckStatus.Idle else current.manualCheck,
                            phase = if (isTransferActive()) current.phase else JituoUpdatePhase.Prompt(result.manifest),
                        )
                    }
                }
                UpdateCheckResult.UpToDate -> {
                    mutableState.update { current ->
                        current.copy(
                            manualCheck = if (manual) JituoManualCheckStatus.UpToDate else current.manualCheck,
                        )
                    }
                }
                is UpdateCheckResult.Failed -> {
                    if (manual) {
                        mutableState.update {
                            it.copy(manualCheck = JituoManualCheckStatus.Failed(result.kind, result.detail))
                        }
                    }
                }
            }
        }
        checkJob = job
        return job
    }

    fun startUpdate(): Job? {
        if (!enabled) return null
        val manifest = when (val phase = mutableState.value.phase) {
            is JituoUpdatePhase.Prompt -> phase.manifest
            is JituoUpdatePhase.Error -> phase.manifest
            is JituoUpdatePhase.FallbackBrowserOpened -> phase.manifest
            else -> return null
        }
        val previousJob = downloadJob
        val token = ++downloadToken
        mutableState.update { it.copy(phase = JituoUpdatePhase.Downloading(manifest)) }
        val job = scope.launch {
            // Wait for any previous cancelled transfer to exit cleanly before staging the next download.
            previousJob?.cancelAndJoin()
            if (downloadToken != token) return@launch
            val result = client.downloadAndVerify(
                manifest = manifest,
                onProgress = { progress ->
                    if (downloadToken != token) return@downloadAndVerify
                    mutableState.update { current ->
                        if (downloadToken == token && current.phase is JituoUpdatePhase.Downloading) {
                            current.copy(phase = JituoUpdatePhase.Downloading(manifest, progress))
                        } else current
                    }
                },
                onVerifying = {
                    if (downloadToken != token) return@downloadAndVerify
                    mutableState.update { current ->
                        if (downloadToken == token && current.phase is JituoUpdatePhase.Downloading) {
                            current.copy(phase = JituoUpdatePhase.Verifying(manifest))
                        } else current
                    }
                },
            )
            ensureActive()
            if (downloadToken != token) return@launch
            when (result) {
                is DownloadVerifyResult.Verified -> {
                    if (foregroundActive) {
                        proceedToInstall(manifest, result.apkFile)
                    } else {
                        // Avoid silent Android 10+ background Activity launch denial; resume install on foreground.
                        mutableState.update { it.copy(phase = JituoUpdatePhase.ReadyToInstall(manifest, result.apkFile)) }
                    }
                }
                is DownloadVerifyResult.Failed -> {
                    mutableState.update {
                        it.copy(phase = JituoUpdatePhase.Error(manifest, result.kind, result.detail))
                    }
                }
            }
        }
        downloadJob = job
        return job
    }

    fun cancelDownload() {
        val current = mutableState.value.phase
        if (current is JituoUpdatePhase.Downloading || current is JituoUpdatePhase.Verifying) {
            downloadToken++
            downloadJob?.cancel()
            val manifest = when (current) {
                is JituoUpdatePhase.Downloading -> current.manifest
                is JituoUpdatePhase.Verifying -> current.manifest
                else -> return
            }
            mutableState.update { it.copy(phase = JituoUpdatePhase.Prompt(manifest)) }
        }
    }

    fun dismissDialog() {
        if (isTransferActive()) return
        mutableState.update { it.copy(phase = JituoUpdatePhase.Hidden) }
    }

    fun retryInstall() {
        val (manifest, apkFile) = when (val current = mutableState.value.phase) {
            is JituoUpdatePhase.InstallerLaunched -> current.manifest to current.apkFile
            is JituoUpdatePhase.ReadyToInstall -> current.manifest to current.apkFile
            else -> return
        }
        if (apkFile.isFile) {
            proceedToInstall(manifest, apkFile)
        } else {
            mutableState.update { it.copy(phase = JituoUpdatePhase.Prompt(manifest)) }
            startUpdate()
        }
    }

    fun onInstallPermissionResult(granted: Boolean) {
        val awaiting = mutableState.value.phase as? JituoUpdatePhase.AwaitingInstallPermission ?: return
        if (granted && awaiting.apkFile.isFile) {
            launchInstallerOrFallback(awaiting.manifest, awaiting.apkFile)
        } else {
            fallbackToBrowser(awaiting.manifest)
        }
    }

    private fun proceedToInstall(manifest: JituoUpdateManifest, apkFile: File) {
        if (installer.canRequestPackageInstalls()) {
            launchInstallerOrFallback(manifest, apkFile)
        } else {
            mutableState.update {
                it.copy(
                    phase = JituoUpdatePhase.AwaitingInstallPermission(
                        manifest = manifest,
                        apkFile = apkFile,
                        requestId = ++permissionRequestSeq,
                    ),
                )
            }
        }
    }

    private fun launchInstallerOrFallback(manifest: JituoUpdateManifest, apkFile: File) {
        if (apkFile.isFile && installer.launchSystemInstaller(apkFile)) {
            mutableState.update { it.copy(phase = JituoUpdatePhase.InstallerLaunched(manifest, apkFile)) }
        } else {
            fallbackToBrowser(manifest)
        }
    }

    private fun fallbackToBrowser(manifest: JituoUpdateManifest) {
        val validUrl = JituoUpdateConfig.parseHttpsUrl(manifest.apkUrl)?.toString()
        if (validUrl != null && installer.openBrowserFallback(validUrl)) {
            mutableState.update { it.copy(phase = JituoUpdatePhase.FallbackBrowserOpened(manifest)) }
        } else {
            mutableState.update {
                it.copy(phase = JituoUpdatePhase.Error(manifest, UpdateFailureKind.InstallFailed))
            }
        }
    }
}

internal fun formatUpdateByteSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "%.1f KB".format(Locale.US, bytes / 1024.0)
    else -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
}
