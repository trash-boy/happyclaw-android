package io.happyclaw.kit

import java.io.File
import java.io.RandomAccessFile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val AUDIO_TRANSCRIBE_TIMEOUT_SECONDS = 45L

@Serializable
data class AudioTranscribeStatus(val configured: Boolean, val model: String? = null)

@Serializable
data class AudioTranscribeResponse(
    val text: String = "",
    val model: String? = null,
    @SerialName("duration_ms") val durationMs: Int? = null,
)

/** Builds standard 16-bit little-endian PCM RIFF/WAVE headers for server ASR uploads. */
object Pcm16WavCodec {
    const val WAV_HEADER_SIZE = 44

    fun buildHeader(
        pcmDataBytes: Long,
        sampleRate: Int = 16_000,
        channels: Int = 1,
        bitsPerSample: Int = 16,
    ): ByteArray {
        require(pcmDataBytes >= 0) { "pcmDataBytes must be non-negative" }
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(channels > 0) { "channels must be positive" }
        require(bitsPerSample > 0 && bitsPerSample % 8 == 0) { "bitsPerSample must be a positive multiple of 8" }

        val dataSize = pcmDataBytes.coerceAtMost(0xFFFF_FFFFL - 36L)
        val riffSize = 36L + dataSize
        val bytesPerSample = bitsPerSample / 8
        val byteRate = sampleRate.toLong() * channels * bytesPerSample
        val blockAlign = channels * bytesPerSample

        val header = ByteArray(WAV_HEADER_SIZE)
        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        putLe32(header, 4, riffSize)
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        putLe32(header, 16, 16L) // PCM fmt chunk size
        putLe16(header, 20, 1) // AudioFormat = 1 (PCM)
        putLe16(header, 22, channels)
        putLe32(header, 24, sampleRate.toLong())
        putLe32(header, 28, byteRate)
        putLe16(header, 32, blockAlign)
        putLe16(header, 34, bitsPerSample)
        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        putLe32(header, 40, dataSize)
        return header
    }

    fun encodeWav(
        pcm16Data: ByteArray,
        sampleRate: Int = 16_000,
        channels: Int = 1,
    ): ByteArray {
        val header = buildHeader(pcm16Data.size.toLong(), sampleRate, channels, 16)
        val out = ByteArray(header.size + pcm16Data.size)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(pcm16Data, 0, out, header.size, pcm16Data.size)
        return out
    }

    fun writeHeaderToFile(
        file: File,
        pcmDataBytes: Long,
        sampleRate: Int = 16_000,
        channels: Int = 1,
        bitsPerSample: Int = 16,
    ) {
        val header = buildHeader(pcmDataBytes, sampleRate, channels, bitsPerSample)
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.write(header)
        }
    }

    private fun putLe16(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putLe32(target: ByteArray, offset: Int, value: Long) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
