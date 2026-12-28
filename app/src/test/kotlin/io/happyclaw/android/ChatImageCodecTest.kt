package io.happyclaw.android

import org.junit.Assert.*
import org.junit.Test

class ChatImageCodecTest {
    @Test fun samplesOnBothPixelAndDimensionBoundariesWithCeilingDivision() {
        assertEquals(1, imageSampleSize(2048, 1024))
        assertEquals(2, imageSampleSize(2048, 1025))
        assertEquals(2, imageSampleSize(2049, 1))
        assertEquals(4, imageSampleSize(1, 4097))
        assertEquals(8, imageSampleSize(6144, 6144))
        assertEquals(1, imageSampleSize(512, 512, thumbnail = true))
        assertEquals(2, imageSampleSize(512, 513, thumbnail = true))
    }

    @Test fun extremeResolutionsRemainWithinTheArgbPixelBudgetInEitherOrientation() {
        for ((width, height) in listOf(16000 to 16000, 16385 to 8000, 65535 to 1, 1 to 65535, 12000 to 16000)) {
            for (thumbnail in listOf(true, false)) {
                val sample = requireNotNull(imageSampleSize(width, height, thumbnail))
                assertEquals(0, sample and (sample - 1))
                val w = (width + sample - 1) / sample
                val h = (height + sample - 1) / sample
                assertTrue(maxOf(w, h) <= if (thumbnail) 512 else 2048)
                assertTrue(4L * w * h <= if (thumbnail) 1024 * 1024 else 8 * 1024 * 1024)
            }
        }
    }

    @Test fun rejectsInvalidHeadersAndDecompressionBombDimensionsBeforeDecoding() {
        for (dimension in listOf(-1, 0, 65536, Int.MAX_VALUE)) {
            assertNull(imageSampleSize(dimension, 1))
            assertNull(imageSampleSize(1, dimension))
        }
        assertNull(imageSampleSize(16001, 16000))
        assertNull(imageSampleSize(65535, 65535))
    }

    @Test fun jpegWriterHonorsExactBoundaryAndNeverReturnsPartialPayloads() {
        val output = LimitedJpegOutput(3)
        output.write(1)
        output.write(byteArrayOf(0, 2, 3), 1, 2)
        assertFalse(output.overflow)
        assertArrayEquals(byteArrayOf(1, 2, 3), output.bytes())
        for (bulk in listOf(true, false)) {
            val limited = LimitedJpegOutput(1)
            limited.write(1)
            if (bulk) limited.write(ByteArray(8192)) else limited.write(2)
            assertTrue(limited.overflow)
            assertThrows(ImageBudgetExceeded::class.java) { limited.bytes() }
        }
    }

    @Test fun noRoomForBase64QuartetOrOversizedRawInputFailsBeforeBitmapAllocation() {
        assertThrows(ImageBudgetExceeded::class.java) { ChatImageCodec.encode(byteArrayOf(1), 3) }
        assertThrows(InputTooLarge::class.java) { ChatImageCodec.encode(ByteArray(AttachmentLimits.IMAGE_BYTES + 1)) }
    }
}
