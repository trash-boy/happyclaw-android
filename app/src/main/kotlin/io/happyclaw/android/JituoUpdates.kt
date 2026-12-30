package io.happyclaw.android

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal sealed interface UpdateState {
    data object Idle : UpdateState
    data class Checking(val manual: Boolean) : UpdateState
    data class Available(val manifest: JituoManifest) : UpdateState
    data class Downloading(val bytes: Long = 0, val total: Long = -1) : UpdateState
    data class Ready(
        val file: File,
        val apkUrl: String,
        val permissionRequested: Boolean = false,
        val attempt: Int = 0,
    ) : UpdateState
    data class AwaitingPermission(val ready: Ready, val hostPaused: Boolean = false) : UpdateState
    data class Blocked(val ready: Ready, val reason: InstallBlock, val browserAttempt: Int = 0) : UpdateState
    data class Notice(val message: Int) : UpdateState
}

internal enum class InstallBlock { PermissionDenied, SettingsUnavailable, InstallerUnavailable, CacheEvicted }

internal fun openUpdateInBrowser(apkUrl: String, browse: (String) -> Boolean): Boolean {
    val target = updateHttpsUrl(apkUrl) ?: return false
    return browse(target.toString())
}

/** One instance per application. Commands run on main, progress comes from the IO worker. */
internal class JituoUpdates private constructor(
    private val url: String,
    private val localVersion: Int,
    private val cacheDir: File,
    private val client: JituoUpdateClient,
    private val scope: CoroutineScope,
) : DefaultLifecycleObserver {
    companion object {
        fun create(
            cacheDir: File,
            jituo: Boolean = BuildConfig.JITUO,
            url: String = BuildConfig.JITUO_UPDATE_URL,
            localVersion: Int = BuildConfig.VERSION_CODE,
            client: () -> JituoUpdateClient,
            scope: () -> CoroutineScope = { MainScope() },
        ): JituoUpdates? {
            if (!jituo || updateHttpsUrl(url) == null) return null
            return JituoUpdates(url, localVersion, cacheDir, client(), scope())
        }
    }

    private val current = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = current.asStateFlow()
    private var operation: Job? = null

    init { check(manual = false) }

    fun checkManually() = check(manual = true)

    private fun check(manual: Boolean) {
        when (current.value) {
            is UpdateState.Checking -> {
                // A manual request joining the startup check should still receive feedback.
                if (manual) current.value = UpdateState.Checking(true)
                return
            }
            UpdateState.Idle -> current.value = UpdateState.Checking(manual)
            else -> return
        }
        operation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try {
                client.check(url, localVersion)?.let(UpdateState::Available)
                    ?: UpdateState.Notice(R.string.car_update_latest)
            } catch (cancelled: CancellationException) {
                current.value = UpdateState.Idle
                throw cancelled
            } catch (_: Exception) {
                UpdateState.Notice(R.string.car_update_check_failed)
            }
            current.value = if (result is UpdateState.Notice && current.value == UpdateState.Checking(false)) {
                UpdateState.Idle
            } else result
        }
    }

    fun startDownload() {
        val manifest = (current.value as? UpdateState.Available)?.manifest ?: return
        current.value = UpdateState.Downloading()
        operation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            current.value = try {
                val file = client.download(manifest, cacheDir) { bytes, total ->
                    ensureActive()
                    current.update { if (it is UpdateState.Downloading) UpdateState.Downloading(bytes, total) else it }
                }
                UpdateState.Ready(file, manifest.apkUrl)
            } catch (cancelled: CancellationException) {
                current.value = UpdateState.Idle
                throw cancelled
            } catch (_: ApkChecksumMismatch) {
                UpdateState.Notice(R.string.car_update_checksum_failed)
            } catch (_: ApkIdentityMismatch) {
                UpdateState.Notice(R.string.car_update_identity_failed)
            } catch (_: ApkTooLarge) {
                UpdateState.Notice(R.string.car_update_too_large)
            } catch (_: InsufficientUpdateSpace) {
                UpdateState.Notice(R.string.car_update_no_space)
            } catch (_: Exception) {
                UpdateState.Notice(R.string.car_update_download_failed)
            }
        }
    }

    fun dismiss() {
        when (current.value) {
            is UpdateState.Checking, is UpdateState.Downloading -> operation?.cancel()
            is UpdateState.Available, is UpdateState.Notice -> current.value = UpdateState.Idle
            else -> Unit
        }
    }

    fun consume(ready: UpdateState.Ready): Boolean = current.compareAndSet(ready, UpdateState.Idle)

    fun installWhenResumed(
        ready: UpdateState.Ready,
        canInstall: () -> Boolean,
        requestPermission: () -> Unit,
        install: (File) -> Unit,
    ) {
        if (!consume(ready)) return
        // Android can reclaim cache files while the app is in the background or Settings.
        if (!ready.file.isFile) {
            current.value = UpdateState.Blocked(ready, InstallBlock.CacheEvicted)
            return
        }
        var failure = InstallBlock.SettingsUnavailable
        try {
            if (canInstall()) {
                failure = InstallBlock.InstallerUnavailable
                install(ready.file)
            } else if (ready.permissionRequested) {
                current.value = UpdateState.Blocked(ready, InstallBlock.PermissionDenied)
            } else {
                current.value = UpdateState.AwaitingPermission(ready)
                requestPermission()
            }
        } catch (cancelled: CancellationException) {
            current.value = UpdateState.Idle
            throw cancelled
        } catch (_: Exception) {
            current.value = UpdateState.Blocked(ready, failure)
        }
    }

    fun retryPermission(blocked: UpdateState.Blocked) {
        val ready = blocked.ready
        current.compareAndSet(blocked, ready.copy(permissionRequested = false, attempt = ready.attempt + 1))
    }

    fun postpone(blocked: UpdateState.Blocked) {
        current.compareAndSet(blocked, UpdateState.Idle)
    }

    fun downloadInBrowser(blocked: UpdateState.Blocked, browse: (String) -> Boolean): UpdateState.Notice? {
        // Consume this click, but keep the verified APK and recovery actions even on cancellation.
        val attempt = blocked.copy(browserAttempt = blocked.browserAttempt + 1)
        if (!current.compareAndSet(blocked, attempt)) return null
        val opened = try {
            openUpdateInBrowser(blocked.ready.apkUrl, browse)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (opened) current.compareAndSet(attempt, UpdateState.Idle)
        // A one-shot toast must not replace the blocked dialog with a dismissible Notice state.
        return if (!opened && current.value == attempt) UpdateState.Notice(R.string.car_update_no_browser) else null
    }

    override fun onPause(owner: LifecycleOwner) {
        val pending = current.value as? UpdateState.AwaitingPermission ?: return
        current.value = pending.copy(hostPaused = true)
    }

    override fun onResume(owner: LifecycleOwner) {
        // Returning via the car dock can leave Settings open without delivering a result.
        // Only a pause during this request counts, including across Activity recreation.
        val pending = current.value as? UpdateState.AwaitingPermission ?: return
        if (pending.hostPaused) onPermissionResult(pending.ready)
    }

    fun onPermissionResult(request: UpdateState.Ready) {
        // Settings result codes vary by ROM. Recheck the actual grant once the host resumes.
        val pending = current.value as? UpdateState.AwaitingPermission ?: return
        if (pending.ready == request) current.value = request.copy(permissionRequested = true)
    }
}
