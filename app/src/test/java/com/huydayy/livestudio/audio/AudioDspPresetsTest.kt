package com.huydayy.livestudio.audio

import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioDspPresetsTest {

    @Test
    fun presetsHaveUniqueIdsAndValidDspRanges() {
        assertEquals(
            AudioDspPresets.all.size,
            AudioDspPresets.all.map { it.id }.toSet().size
        )

        AudioDspPresets.all.forEach { preset ->
            val settings = preset.settings
            assertTrue(preset.id.isNotBlank())
            assertTrue(preset.title.isNotBlank())
            assertTrue(settings.enabled)
            assertTrue(settings.lowGainDb in -18f..12f)
            assertTrue(settings.midGainDb in -18f..12f)
            assertTrue(settings.highGainDb in -18f..12f)
            assertTrue(settings.gateThresholdDb in -90f..-10f)
            assertTrue(settings.compressorThresholdDb in -36f..-3f)
            assertTrue(settings.compressorRatio in 1f..12f)
            assertTrue(settings.deEsserAmount in 0f..1f)
        }
    }

    @Test
    fun deEsserReducesSustainedHighFrequencySignal() {
        val sampleRate = 48_000
        val frequency = 8_000.0
        val sampleCount = 24_000
        val dry = ShortArray(sampleCount) { index ->
            (12_000.0 * sin(2.0 * PI * frequency * index / sampleRate))
                .toInt().toShort()
        }
        val processed = dry.copyOf()

        val commonSettings = AudioDspSettings(
            enabled = true,
            gateThresholdDb = -90f,
            compressorThresholdDb = -3f,
            compressorRatio = 1f
        )
        val dryProcessor = AudioDspProcessor(sampleRate).apply {
            settings = commonSettings.copy(deEsserAmount = 0f)
        }
        val deEsserProcessor = AudioDspProcessor(sampleRate).apply {
            settings = commonSettings.copy(deEsserAmount = 1f)
        }

        dryProcessor.process(dry)
        deEsserProcessor.process(processed)

        val measurementStart = sampleCount - 6_000
        val dryRms = rms(dry, measurementStart)
        val processedRms = rms(processed, measurementStart)

        assertTrue(
            "Expected de-esser RMS $processedRms to be below bypass RMS $dryRms",
            processedRms < dryRms * 0.9
        )
    }

    private fun rms(samples: ShortArray, start: Int): Double {
        var sumSquares = 0.0
        for (index in start until samples.size) {
            val value = samples[index].toDouble()
            sumSquares += value * value
        }
        return sqrt(sumSquares / (samples.size - start))
    }
}
