package com.huydayy.livestudio.audio

import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Allocation-free mono PCM16 vocal processor.
 *
 * The processor is deliberately conservative: it is bypassed by default and
 * uses a soft output ceiling when enabled. It is a starter DSP stage, not a
 * replacement for a tuned low-latency native audio engine.
 */
data class AudioDspSettings(
    val enabled: Boolean = false,
    val lowGainDb: Float = 0f,
    val midGainDb: Float = 0f,
    val highGainDb: Float = 0f,
    val gateThresholdDb: Float = -60f,
    val compressorThresholdDb: Float = -18f,
    val compressorRatio: Float = 2f,
    val deEsserAmount: Float = 0f,
    val echoMix: Float = 0f,
    val reverbMix: Float = 0f,
    val echoDelayMs: Float = 240f
)

class AudioDspProcessor(
    private val sampleRate: Int = 48_000
) {
    init {
        require(sampleRate > 0) { "Sample rate must be positive." }
    }

    @Volatile
    var settings: AudioDspSettings = AudioDspSettings()
    
    private var lowState = 0f
    private var lowMidState = 0f
    private var highState = 0f
    private var detector = 0f
    private var sibilanceDetector = 0f
    private var gateGain = 1f
    private var compressorGain = 1f

    private val lowAlpha = coefficient(180f)
    private val midAlpha = coefficient(3_500f)
    private val detectorAttack = timeCoefficient(0.010f)
    private val detectorRelease = timeCoefficient(0.100f)
    private val gateAttack = timeCoefficient(0.005f)
    private val gateRelease = timeCoefficient(0.080f)
    private val sibilanceAttack = timeCoefficient(0.003f)
    private val sibilanceRelease = timeCoefficient(0.060f)

    /** Processes [length] samples in-place; no per-buffer objects are created. */
    fun process(buffer: ShortArray, length: Int = buffer.size) {
        require(length in 0..buffer.size) { "Invalid buffer length." }
        val config = settings
        if (!config.enabled || length == 0) return

        val lowGain = dbToLinear(config.lowGainDb.coerceIn(-18f, 12f))
        val midGain = dbToLinear(config.midGainDb.coerceIn(-18f, 12f))
        val highGain = dbToLinear(config.highGainDb.coerceIn(-18f, 12f))
        val gateThreshold = dbToLinear(config.gateThresholdDb.coerceIn(-90f, -10f))
        val compressorThreshold = dbToLinear(
            config.compressorThresholdDb.coerceIn(-36f, -3f)
        )
        val ratio = config.compressorRatio.coerceIn(1f, 12f)
        val deEsser = config.deEsserAmount.coerceIn(0f, 1f)

        for (index in 0 until length) {
            val input = buffer[index] / 32768f
            lowState += lowAlpha * (input - lowState)
            lowMidState += midAlpha * (input - lowMidState)
            val low = lowState
            val high = input - lowMidState
            val mid = input - low - high

            var sample = low * lowGain + mid * midGain + high * highGain

            val magnitude = kotlin.math.abs(sample)
            val detectorCoefficient =
                if (magnitude > detector) detectorAttack else detectorRelease
            detector += detectorCoefficient * (magnitude - detector)

            val gateTarget = if (detector >= gateThreshold) 1f else 0.12f
            val gateCoefficient = if (gateTarget > gateGain) gateAttack else gateRelease
            gateGain += gateCoefficient * (gateTarget - gateGain)
            sample *= gateGain

            val level = kotlin.math.abs(sample)
            val targetGain = if (level > compressorThreshold && ratio > 1f) {
                val compressed = compressorThreshold +
                    (level - compressorThreshold) / ratio
                (compressed / level).coerceIn(0.08f, 1f)
            } else {
                1f
            }
            val compressorCoefficient =
                if (targetGain < compressorGain) detectorAttack else detectorRelease
            compressorGain += compressorCoefficient * (targetGain - compressorGain)
            sample *= compressorGain

            val highMagnitude = kotlin.math.abs(high)
            val sibilanceCoefficient =
                if (highMagnitude > sibilanceDetector) sibilanceAttack else sibilanceRelease
            sibilanceDetector += sibilanceCoefficient * (highMagnitude - sibilanceDetector)
            val deEssThreshold = 0.08f
            if (deEsser > 0f && sibilanceDetector > deEssThreshold) {
                val reduction = ((sibilanceDetector - deEssThreshold) * 1.8f)
                    .coerceIn(0f, 0.65f) * deEsser
                sample -= high * reduction
            }

            // Soft saturation prevents hard digital clipping at the output.
            val limited = sample / (1f + kotlin.math.abs(sample) * 0.18f)
            buffer[index] = (limited.coerceIn(-1f, 1f) * 32767f)
                .roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
    }

    fun reset() {
        lowState = 0f
        lowMidState = 0f
        highState = 0f
        detector = 0f
        sibilanceDetector = 0f
        gateGain = 1f
        compressorGain = 1f
    }

    private fun coefficient(cutoffHz: Float): Float =
        (1f - exp((-2.0 * Math.PI * cutoffHz / sampleRate).toFloat()))
            .coerceIn(0f, 1f)

    private fun timeCoefficient(seconds: Float): Float =
        (1f - exp((-1.0 / (seconds * sampleRate)).toFloat()))
            .coerceIn(0f, 1f)

    private fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)
}
