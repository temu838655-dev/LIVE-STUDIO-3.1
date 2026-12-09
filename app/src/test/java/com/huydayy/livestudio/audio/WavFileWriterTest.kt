package com.huydayy.livestudio.audio

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WavFileWriterTest {
    @Test
    fun writesStereoPcm16HeaderAndFinalDataLength() {
        val directory = createTempDir(prefix = "live-studio-wav-test")
        try {
            val file = File(directory, "nested/test.wav")
            val writer = WavFileWriter(file)
            writer.writeFloatPcm(floatArrayOf(-1.0f, 1.0f, 0.0f, 0.5f), 4)
            writer.close()

            RandomAccessFile(file, "r").use { input ->
                val header = ByteArray(44)
                input.readFully(header)
                assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
                assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
                assertEquals("fmt ", String(header, 12, 4, Charsets.US_ASCII))
                assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
                assertEquals(2, readShortLe(header, 22)) // stereo
                assertEquals(192000, readIntLe(header, 28)) // 48 kHz * 2 * 16-bit
                assertEquals(4, readShortLe(header, 32)) // block align
                assertEquals(8, readIntLe(header, 40))
                assertEquals(52L, input.length())
                val pcm = ByteArray(8)
                input.readFully(pcm)
                assertEquals(0x00, pcm[0].toInt() and 0xFF)
                assertEquals(0x80, pcm[1].toInt() and 0xFF)
                assertEquals(0xFF, pcm[2].toInt() and 0xFF)
                assertEquals(0x7F, pcm[3].toInt() and 0xFF)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun createsMissingParentDirectory() {
        val directory = createTempDir(prefix = "live-studio-wav-parent")
        try {
            val file = File(directory, "a/b/capture.wav")
            WavFileWriter(file).close()
            assertTrue(file.exists())
            assertEquals(44L, file.length())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun readShortLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readIntLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
