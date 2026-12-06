package io.happyclaw.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.asImageBitmap
import io.happyclaw.kit.OutgoingImageAttachment
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.math.roundToInt

/** Mirror Apple: preserve <=4MB/3072px originals; otherwise resize and encode JPEG at 92%. */
internal object ChatImageCodec {
    fun preview(raw: ByteArray): androidx.compose.ui.graphics.ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 3072) sample *= 2
        return BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }

    fun encode(raw: ByteArray): OutgoingImageAttachment? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (raw.size <= 4 * 1024 * 1024 && maxOf(bounds.outWidth, bounds.outHeight) <= 3072 && bounds.outMimeType in setOf("image/jpeg", "image/png", "image/gif", "image/webp")) return OutgoingImageAttachment(data = Base64.getEncoder().encodeToString(raw), mimeType = bounds.outMimeType)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 6144) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val scale = minOf(1.0, 3072.0 / maxOf(bitmap.width, bitmap.height))
        val resized = if (scale < 1) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1), (bitmap.height * scale).roundToInt().coerceAtLeast(1), true) else bitmap
        val output = ByteArrayOutputStream()
        resized.compress(Bitmap.CompressFormat.JPEG, 92, output)
        if (resized !== bitmap) resized.recycle()
        bitmap.recycle()
        return OutgoingImageAttachment(data = Base64.getEncoder().encodeToString(output.toByteArray()), mimeType = "image/jpeg")
    }
}
