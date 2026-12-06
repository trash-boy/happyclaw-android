package io.happyclaw.android

import io.happyclaw.kit.HappyClawJson
import io.happyclaw.kit.ServerCredentials

/** Test seam for corrupt ciphertext, key loss/invalidation and malformed plaintext JSON. */
internal fun readCredentialRecord(
    readRecord: () -> String?,
    decrypt: (String) -> String,
    clearRecord: () -> Unit,
): ServerCredentials? = try {
    readRecord()?.let { HappyClawJson.decodeFromString<ServerCredentials>(decrypt(it)) }
} catch (_: Exception) {
    clearRecord()
    null
}
