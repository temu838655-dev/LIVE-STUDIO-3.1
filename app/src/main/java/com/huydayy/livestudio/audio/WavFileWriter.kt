package com.huydayy.livestudio.audio

import java.io.File
import java.io.RandomAccessFile

/**
 * 48 kHz, stereo, signed PCM16 WAV writer.
 * All file I/O is called from the dedicated recording worker, never Oboe's callback.
 */
internal class WavFileWriter(private val file: File) : AutoCloseable {
    private lateinit var output: RandomAccessFile
    private var dataBytes = 0L
    private var closed = false

    init {
        file.parentFile?.mkdirs()
        output = RandomAccessFile(file, "rw")
        output.setLength(0L)
        writeHeader(0L)
    }

    fun writeFloatPcm(samples: FloatArray, count: Int) {
        check(!closed) { "WAV writer đã đóng" }
        require(count in 0..samples.size)
        val bytes = ByteArray(count * 2)
        for (index in 0 until count) {
            val bounded = samples[index].coerceIn(-1.0f, 1.0f)
            val pcm = if (bounded <= -1.0f) -32768 else (bounded * 32767.0f).toInt()
            val offset = index * 2
            bytes[offset] = (pcm and 0xFF).toByte()
            bytes[offset + 1] = ((pcm ushr 8) and 0xFF).toByte()
        }
        output.write(bytes)
        dataBytes += bytes.size
    }

    override fun close() {
        if (closed) return
        closed = true
        output.seek(0L)
        writeHeader(dataBytes)
        output.fd.sync()
        output.close()
    }

    private fun writeHeader(payloadBytes: Long) {
        output.writeBytes("RIFF")
        writeIntLe((36L + payloadBytes).coerceAtMost(0xFFFF_FFFFL).toInt())
        output.writeBytes("WAVE")
        output.writeBytes("fmt ")
        writeIntLe(16)
        writeShortLe(1) // PCM
        writeShortLe(CHANNELS)
        writeIntLe(SAMPLE_RATE)
        writeIntLe(SAMPLE_RATE * CHANNELS * BITS_PER_SAMPLE / 8)
        writeShortLe(CHANNELS * BITS_PER_SAMPLE / 8)
        writeShortLe(BITS_PER_SAMPLE)
        output.writeBytes("data")
        writeIntLe(payloadBytes.coerceAtMost(0xFFFF_FFFFL).toInt())
    }

    private fun writeIntLe(value: Int) {
        output.write(value and 0xFF)
        output.write((value ushr 8) and 0xFF)
        output.write((value ushr 16) and 0xFF)
        output.write((value ushr 24) and 0xFF)
    }

    private fun writeShortLe(value: Int) {
        output.write(value and 0xFF)
        output.write((value ushr 8) and 0xFF)
    }

    companion object {
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val BITS_PER_SAMPLE = 16
    }
}
