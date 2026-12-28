package io.happyclaw.android

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import io.happyclaw.kit.rethrowIfCancellation
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okio.Buffer

internal object AttachmentLimits {
    const val IMAGE_BYTES = 8 * 1024 * 1024
    const val FILE_BYTES = 12 * 1024 * 1024
    const val IMAGE_COUNT = 10
    // Base64 is ASCII. Count the actual wire payload, including padding, across picker invocations.
    const val DRAFT_BYTES = 6 * 1024 * 1024
}

internal class InputTooLarge : IOException()
internal class ImageBudgetExceeded : IOException()
internal class ImageDimensionsExceeded : IOException()

/** Only materialize the contiguous upload/codec array after EOF within the limit. */
internal suspend fun readPickedBytes(
    limit: Int,
    declaredSize: () -> Long?,
    cancelProvider: () -> Unit = {},
    open: () -> InputStream?,
): ByteArray = supervisorScope {
    val activeStream = AtomicReference<InputStream?>()
    val reader = async(Dispatchers.IO) {
        if ((declaredSize() ?: -1L) > limit) throw InputTooLarge()
        ensureActive()
        val input = open() ?: throw IOException("No input stream")
        activeStream.set(input)
        try {
            val data = Buffer()
            val chunk = ByteArray(DEFAULT_BUFFER_SIZE)
            while (data.size < limit) {
                ensureActive()
                val requested = minOf(chunk.size, limit - data.size.toInt())
                val n = input.read(chunk, 0, requested)
                if (n == -1) break
                if (n !in 1..requested) throw IOException("Invalid stream read")
                data.write(chunk, 0, n)
            }
            ensureActive()
            // Probe just one byte past the boundary, even if SIZE is absent or understates the file.
            if (data.size == limit.toLong() && input.read() != -1) throw InputTooLarge()
            ensureActive()
            data.readByteArray()
        } finally {
            activeStream.getAndSet(null)?.close()
        }
    }
    try {
        reader.await()
    } catch (cancelled: CancellationException) {
        // A provider can block inside read(). Close from another thread before waiting for the child.
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { activeStream.getAndSet(null)?.close() }
            runCatching { cancelProvider() }
        }
        throw cancelled
    }
}

internal data class PickedFile(val name: String, val bytes: ByteArray, val mime: String)

internal suspend fun ContentResolver.readPickedFile(uri: Uri, limit: Int): PickedFile = withContext(Dispatchers.IO) {
    val signal = CancellationSignal()
    var name: String? = null
    val bytes = readPickedBytes(limit, declaredSize = {
        try {
            query(uri, arrayOf(OpenableColumns.SIZE, OpenableColumns.DISPLAY_NAME), null, null, null, signal)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val displayName = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (displayName >= 0) name = cursor.getString(displayName)
                val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (size >= 0 && !cursor.isNull(size)) cursor.getLong(size) else null
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            null // Some providers don't implement metadata queries. The stream limit still applies.
        }
    }, cancelProvider = signal::cancel) {
        val descriptor = openAssetFileDescriptor(uri, "r", signal)
        try {
            descriptor?.createInputStream() // Closing this stream also closes the descriptor.
        } catch (failure: Throwable) {
            descriptor?.close()
            throw failure
        }
    }
    ensureActive()
    val mime = try {
        getType(uri)?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        e.rethrowIfCancellation()
        null
    }
    PickedFile(name ?: uri.lastPathSegment ?: "file", bytes, mime ?: "application/octet-stream")
}
