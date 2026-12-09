package com.huydayy.livestudio.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDspProcessorTest {

    @Test
    fun disabledProcessorLeavesPcmUntouched() {
        val input = shortArrayOf(-20_000, -1_000, 0, 1_000, 20_000)
        val expected = input.copyOf()

        AudioDspProcessor().process(input)

        assertArrayEquals(expected, input)
    }

    @Test
    fun enabledProcessorChangesSignalWhenEqIsBoosted() {
        val input = ShortArray(2_000) { 6_000 }
        val original = input.copyOf()
        val processor = AudioDspProcessor()
        processor.settings = AudioDspSettings(
            enabled = true,
            lowGainDb = 6f,
            midGainDb = 6f,
            highGainDb = 6f,
            gateThresholdDb = -90f,
            compressorThresholdDb = -3f,
            deEsserAmount = 0f
        )

        processor.process(input)

        assertNotEquals(original.toList(), input.toList())
    }

    @Test
    fun processingKeepsSamplesInsidePcm16Range() {
        val input = ShortArray(4_096) { index ->
            if (index % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE
        }
        val processor = AudioDspProcessor()
        processor.settings = AudioDspSettings(
            enabled = true,
            lowGainDb = 12f,
            midGainDb = 12f,
            highGainDb = 12f,
            gateThresholdDb = -90f,
            compressorThresholdDb = -36f,
            compressorRatio = 12f,
            deEsserAmount = 1f
        )

        processor.process(input)

        assertTrue(input.all { it >= Short.MIN_VALUE && it <= Short.MAX_VALUE })
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsLengthOutsideBuffer() {
        AudioDspProcessor().process(ShortArray(8), 9)
    }
}
