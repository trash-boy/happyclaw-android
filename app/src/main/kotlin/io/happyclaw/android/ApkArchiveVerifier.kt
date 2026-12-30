package io.happyclaw.android

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

internal class ApkIdentityMismatch(cause: Throwable? = null) : IOException(cause)

internal data class ApkIdentity(val packageName: String, val version: Long, val signerDigests: Set<String>)

internal class ApkArchiveVerifier(
    private val installed: () -> ApkIdentity?,
    private val archive: (File) -> ApkIdentity?,
) {
    fun verify(file: File, expectedVersion: Int) {
        val local: ApkIdentity?
        val candidate: ApkIdentity?
        try {
            local = installed()
            candidate = archive(file)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw ApkIdentityMismatch(failure)
        }
        if (local == null || candidate == null || local.packageName.isBlank() ||
            candidate.packageName != local.packageName || candidate.version != expectedVersion.toLong() ||
            candidate.version <= local.version || local.signerDigests.isEmpty() ||
            candidate.signerDigests != local.signerDigests
        ) throw ApkIdentityMismatch()
    }

    companion object {
        @Suppress("DEPRECATION") // The int flags overloads support API 28 onward.
        fun android(context: Context): ApkArchiveVerifier {
            val manager = context.packageManager
            val flags = PackageManager.GET_SIGNING_CERTIFICATES
            return ApkArchiveVerifier(
                installed = { manager.getPackageInfo(context.packageName, flags).identity() },
                archive = { manager.getPackageArchiveInfo(it.absolutePath, flags)?.identity() },
            )
        }

        // Require the entire current signer set. An old certificate in the rotation history is insufficient.
        private fun PackageInfo.identity(): ApkIdentity? {
            val signers = signingInfo?.apkContentsSigners ?: return null
            val digest = MessageDigest.getInstance("SHA-256")
            val fingerprints = signers.map { signer ->
                val certificate = signer.toByteArray()
                if (certificate.isEmpty()) return null
                digest.digest(certificate).joinToString("") { "%02x".format(it) }
            }.toSet()
            return ApkIdentity(packageName, longVersionCode, fingerprints)
        }
    }
}
