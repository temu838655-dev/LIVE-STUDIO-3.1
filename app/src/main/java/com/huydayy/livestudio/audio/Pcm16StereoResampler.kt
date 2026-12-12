package com.huydayy.livestudio.audio

/**
 * Converts decoder PCM16 mono/stereo buffers to the mixer's 48 kHz interleaved stereo format.
 *
 * Stateful linear interpolation preserves the fractional source position and one-frame
 * boundary across decoder buffers. It is intended for a decoder worker thread, never
 * the Oboe real-time callback. Only PCM16 mono or stereo is accepted deliberately;
 * callers must explicitly handle other PCM encodings/channel layouts.
 */
internal class Pcm16StereoResampler(
    private val outputSampleRate: Int = OUTPUT_SAMPLE_RATE
) {
    private var inputSampleRate: Int = 0
    private var inputChannels: Int = 0
    private var pending = FloatArray(0)
    private var pendingFrames = 0
    private var sourcePosition = 0.0

    init {
        require(outputSampleRate in 8_000..192_000) { "Tần số đầu ra không hợp lệ" }
    }

    /**
     * Appends one decoder buffer and returns zero or more interleaved stereo PCM16 samples.
     * A single source frame is retained between calls for interpolation continuity.
     */
    fun convert(
        input: ShortArray,
        sampleRate: Int,
        channelCount: Int
    ): ShortArray {
        require(sampleRate in 8_000..192_000) { "Tần số PCM đầu vào không được hỗ trợ: $sampleRate" }
        require(channelCount == 1 || channelCount == 2) {
            "Chỉ hỗ trợ PCM16 mono/stereo; số kênh: $channelCount"
        }
        require(inputSampleRate == 0 ||
            (inputSampleRate == sampleRate && inputChannels == channelCount)) {
            "Định dạng PCM thay đổi; hãy reset resampler trước khi đổi format"
        }
        inputSampleRate = sampleRate
        inputChannels = channelCount

        require(input.size % channelCount == 0) {
            "PCM buffer phải chứa đầy đủ frame cho $channelCount kênh"
        }
        val completeSamples = input.size
        val newFrames = completeSamples / channelCount
        if (newFrames == 0) return ShortArray(0)

        ensurePendingCapacity(pendingFrames + newFrames)
        var destinationFrame = pendingFrames
        var sourceIndex = 0
        while (sourceIndex < completeSamples) {
            val left: Float
            val right: Float
            if (channelCount == 1) {
                val mono = input[sourceIndex].toFloat() / PCM_SCALE
                left = mono
                right = mono
            } else {
                left = input[sourceIndex].toFloat() / PCM_SCALE
                right = input[sourceIndex + 1].toFloat() / PCM_SCALE
            }
            pending[destinationFrame * 2] = left
            pending[destinationFrame * 2 + 1] = right
            destinationFrame++
            sourceIndex += channelCount
        }
        pendingFrames += newFrames

        val step = sampleRate.toDouble() / outputSampleRate.toDouble()
        val estimatedFrames = kotlin.math.ceil(pendingFrames / step).toInt() + 2
        var output = ShortArray(estimatedFrames.coerceAtLeast(2) * 2)
        var outputFrames = 0

        while (sourcePosition + 1.0 < pendingFrames.toDouble()) {
            val firstFrame = sourcePosition.toInt()
            val fraction = (sourcePosition - firstFrame).toFloat()
            val secondFrame = firstFrame + 1
            val firstOffset = firstFrame * 2
            val secondOffset = secondFrame * 2

            val left = pending[firstOffset] +
                (pending[secondOffset] - pending[firstOffset]) * fraction
            val right = pending[firstOffset + 1] +
                (pending[secondOffset + 1] - pending[firstOffset + 1]) * fraction

            if ((outputFrames + 1) * 2 > output.size) {
                output = output.copyOf(output.size * 2)
            }
            output[outputFrames * 2] = toPcm16(left)
            output[outputFrames * 2 + 1] = toPcm16(right)
            outputFrames++
            sourcePosition += step
        }

        // Retain the last unconsumed source frame so the next decoder buffer joins smoothly.
        val consumedFrames = sourcePosition.toInt().coerceAtMost(pendingFrames - 1)
        if (consumedFrames > 0) {
            val remainingFrames = pendingFrames - consumedFrames
            System.arraycopy(
                pending, consumedFrames * 2,
                pending, 0,
                remainingFrames * 2
            )
            pendingFrames = remainingFrames
            sourcePosition -= consumedFrames.toDouble()
        }

        return if (outputFrames == 0) ShortArray(0) else output.copyOf(outputFrames * 2)
    }

    /**
     * Flushes the final retained source frame at end-of-stream.
     * The streaming converter intentionally keeps one frame for interpolation;
     * without this call, every track would lose its final output frame.
     */
    fun flush(): ShortArray {
        if (pendingFrames == 0) return ShortArray(0)
        val step = inputSampleRate.toDouble() / outputSampleRate.toDouble()
        val remaining = (pendingFrames.toDouble() - sourcePosition).coerceAtLeast(0.0)
        val frameCapacity = kotlin.math.ceil(remaining / step - 1e-9).toInt().coerceAtLeast(1)
        val output = ShortArray(frameCapacity * 2)
        var outputFrames = 0

        // At end-of-stream, extend the final source sample as a constant edge.
        // This preserves the expected output duration for both up- and down-sampling.
        while (sourcePosition < pendingFrames.toDouble() && outputFrames < frameCapacity) {
            val firstFrame = sourcePosition.toInt().coerceIn(0, pendingFrames - 1)
            val secondFrame = (firstFrame + 1).coerceAtMost(pendingFrames - 1)
            val fraction = (sourcePosition - firstFrame).toFloat()
            val firstOffset = firstFrame * 2
            val secondOffset = secondFrame * 2
            val left = pending[firstOffset] +
                (pending[secondOffset] - pending[firstOffset]) * fraction
            val right = pending[firstOffset + 1] +
                (pending[secondOffset + 1] - pending[firstOffset + 1]) * fraction
            output[outputFrames * 2] = toPcm16(left)
            output[outputFrames * 2 + 1] = toPcm16(right)
            outputFrames++
            sourcePosition += step
        }

        pendingFrames = 0
        sourcePosition = 0.0
        return if (outputFrames == output.size / 2) output else output.copyOf(outputFrames * 2)
    }

    /** Clears interpolation history; call at track start, seek, or decoder format change. */
    fun reset() {
        inputSampleRate = 0
        inputChannels = 0
        pendingFrames = 0
        sourcePosition = 0.0
    }

    private fun ensurePendingCapacity(requiredFrames: Int) {
        val requiredSamples = requiredFrames * 2
        if (pending.size >= requiredSamples) return
        var capacity = pending.size.coerceAtLeast(512)
        while (capacity < requiredSamples) capacity *= 2
        pending = pending.copyOf(capacity)
    }

    private fun toPcm16(value: Float): Short {
        val bounded = value.coerceIn(-1.0f, 1.0f)
        return (bounded * PCM_SCALE).toInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }

    private companion object {
        const val OUTPUT_SAMPLE_RATE = 48_000
        const val PCM_SCALE = 32768.0f
    }
}
