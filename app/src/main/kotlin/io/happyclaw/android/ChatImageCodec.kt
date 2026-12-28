package io.happyclaw.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import io.happyclaw.kit.OutgoingImageAttachment
import java.io.OutputStream
import java.util.Base64
import okio.Buffer

/** Power-of-two samples, rounding both dimensions up. At most 8 MiB of ARGB_8888 pixels. */
internal fun imageSampleSize(width: Int, height: Int, thumbnail: Boolean = false): Int? {
    if (width !in 1..65535 || height !in 1..65535 || width.toLong() * height > 256_000_000L) return null
    val maxEdge = if (thumbnail) 512 else 2048
    val maxPixels = if (thumbnail) 512 * 512 else 2 * 1024 * 1024
    var sample = 1
    while (true) {
        val w = (width + sample - 1) / sample
        val h = (height + sample - 1) / sample
        if (maxOf(w, h) <= maxEdge && w.toLong() * h <= maxPixels) return sample
        sample *= 2
    }
}

/** Bitmap.compress can swallow exceptions from its native writer. Record overflow explicitly. */
internal class LimitedJpegOutput(private val limit: Int) : OutputStream() {
    private val data = Buffer()
    var overflow = false
        private set

    override fun write(b: Int) {
        if (data.size >= limit) overflow = true
        if (!overflow) data.writeByte(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (data.size + len > limit) overflow = true
        if (!overflow) data.write(b, off, len)
    }

    fun bytes(): ByteArray {
        if (overflow) throw ImageBudgetExceeded()
        return data.readByteArray()
    }
}

internal object ChatImageCodec {
    private const val ORIGINAL_LIMIT = 4 * 1024 * 1024
    private val originals = setOf("image/jpeg", "image/png", "image/gif", "image/webp")

    private fun decode(raw: ByteArray, bounds: BitmapFactory.Options, thumbnail: Boolean = false): Bitmap? {
        if (raw.isEmpty()) return null
        bounds.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = imageSampleSize(bounds.outWidth, bounds.outHeight, thumbnail) ?: throw ImageDimensionsExceeded()
        val bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
        }) ?: return null
        if (imageSampleSize(bitmap.width, bitmap.height, thumbnail) != 1) {
            bitmap.recycle()
            throw ImageDimensionsExceeded()
        }
        return bitmap
    }

    fun preview(raw: ByteArray, thumbnail: Boolean = false): ImageBitmap? = try {
        decode(raw, BitmapFactory.Options(), thumbnail)?.asImageBitmap()
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    fun encode(raw: ByteArray, remaining: Int = AttachmentLimits.DRAFT_BYTES): OutgoingImageAttachment? {
        if (raw.size > AttachmentLimits.IMAGE_BYTES) throw InputTooLarge()
        val byteLimit = remaining / 4 * 3 // Reserve complete Base64 quartets before encoding.
        if (byteLimit <= 0) throw ImageBudgetExceeded()
        val bounds = BitmapFactory.Options()
        // Validate even pass-through files. A readable header alone does not guarantee a decodable image.
        val bitmap = decode(raw, bounds) ?: return null
        val jpeg = try {
            val preserve = raw.size <= ORIGINAL_LIMIT && maxOf(bounds.outWidth, bounds.outHeight) <= 3072 &&
                bounds.outMimeType in originals
            if (preserve) {
                if (raw.size > byteLimit) throw ImageBudgetExceeded()
                null
            } else {
                val output = LimitedJpegOutput(byteLimit)
                val success = bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)
                if (output.overflow) throw ImageBudgetExceeded()
                if (!success) return null
                output
            }
        } finally {
            // Sample directly to the output budget. Never retain a second scaled bitmap during compression.
            bitmap.recycle()
        }
        val bytes = jpeg?.bytes() ?: raw
        if (bytes.isEmpty()) return null
        return OutgoingImageAttachment(
            data = Base64.getEncoder().encodeToString(bytes),
            mimeType = if (jpeg == null) requireNotNull(bounds.outMimeType) else "image/jpeg",
        )
    }
}
