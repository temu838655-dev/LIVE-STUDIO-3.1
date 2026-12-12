package com.huydayy.livestudio.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Pcm16StereoResamplerTest {
    @Test
    fun duplicatesMonoSamplesIntoStereoAtNativeRate() {
        val resampler = Pcm16StereoResampler()
        val output = resampler.convert(
            shortArrayOf(0, 8_000, -8_000, 16_000),
            sampleRate = 48_000,
            channelCount = 1
        )

        assertEquals(6, output.size)
        for (frame in 0 until output.size / 2) {
            assertEquals(output[frame * 2], output[frame * 2 + 1])
        }
        assertEquals(8_000, output[2].toInt())
        assertEquals(-8_000, output[4].toInt())
    }

    @Test
    fun preservesStereoChannelsAndBufferBoundaryAtNativeRate() {
        val resampler = Pcm16StereoResampler()
        val first = resampler.convert(
            shortArrayOf(1_000, -1_000, 2_000, -2_000),
            sampleRate = 48_000,
            channelCount = 2
        )
        val second = resampler.convert(
            shortArrayOf(3_000, -3_000, 4_000, -4_000),
            sampleRate = 48_000,
            channelCount = 2
        )

        val finalFrame = resampler.flush()

        assertEquals(2, first.size)
        assertEquals(4, second.size)
        assertEquals(2, finalFrame.size)
        assertEquals(1_000, first[0].toInt())
        assertEquals(-1_000, first[1].toInt())
        assertEquals(2_000, second[0].toInt())
        assertEquals(-2_000, second[1].toInt())
        assertEquals(3_000, second[2].toInt())
        assertEquals(-3_000, second[3].toInt())
        assertEquals(4_000, finalFrame[0].toInt())
        assertEquals(-4_000, finalFrame[1].toInt())
    }

    @Test
    fun resamples44100HzInputToApproximately48000HzAcrossBuffers() {
        val resampler = Pcm16StereoResampler()
        val first = ShortArray(220 * 2) { index ->
            val frame = index / 2
            if (index % 2 == 0) frame.toShort() else (-frame).toShort()
        }
        val second = ShortArray(221 * 2) { index ->
            val frame = 220 + index / 2
            if (index % 2 == 0) frame.toShort() else (-frame).toShort()
        }

        val firstOutput = resampler.convert(first, 44_100, 2)
        val secondOutput = resampler.convert(second, 44_100, 2)

        val finalFrame = resampler.flush()
        val outputFrames = (firstOutput.size + secondOutput.size + finalFrame.size) / 2
        assertEquals(480, outputFrames)
        assertTrue(secondOutput[0].toInt() in 219..221)
        assertTrue(secondOutput[1].toInt() in -221..-219)
        assertEquals(440, finalFrame[0].toInt())
        assertEquals(-440, finalFrame[1].toInt())
    }

    @Test
    fun outputIsInvariantToDecoderBufferPartitioning() {
        val input = ShortArray(997 * 2) { index ->
            val frame = index / 2
            if (index % 2 == 0) ((frame * 31) % 20_000 - 10_000).toShort()
            else ((frame * 17) % 16_000 - 8_000).toShort()
        }

        val singleBuffer = Pcm16StereoResampler().let { resampler ->
            resampler.convert(input, 44_100, 2) + resampler.flush()
        }

        val chunked = Pcm16StereoResampler().let { resampler ->
            val first = resampler.convert(input.copyOfRange(0, 274), 44_100, 2)
            val second = resampler.convert(input.copyOfRange(274, 1_000), 44_100, 2)
            val third = resampler.convert(input.copyOfRange(1_000, input.size), 44_100, 2)
            first + second + third + resampler.flush()
        }

        assertEquals(singleBuffer.size, chunked.size)
        assertTrue(singleBuffer.contentEquals(chunked))
    }

    @Test
    fun flushExtendsSingleLowRateFrameToPreserveOutputDuration() {
        val resampler = Pcm16StereoResampler()
        val streamed = resampler.convert(shortArrayOf(1_200), 8_000, 1)
        val tail = resampler.flush()

        assertEquals(0, streamed.size)
        assertEquals(12, tail.size)
        for (sample in tail) assertEquals(1_200, sample.toInt())
    }

    @Test
    fun resetAllowsNewDecoderFormatAfterSeekOrTrackChange() {
        val resampler = Pcm16StereoResampler()
        resampler.convert(shortArrayOf(1, 2, 3, 4), 48_000, 2)
        resampler.reset()

        val monoOutput = resampler.convert(shortArrayOf(7, 8, 9), 44_100, 1)
        val finalFrame = resampler.flush()
        assertEquals(6, monoOutput.size)
        assertEquals(2, finalFrame.size)
        assertEquals(monoOutput[0], monoOutput[1])
        assertEquals(9, finalFrame[0].toInt())
        assertEquals(9, finalFrame[1].toInt())
    }

    @Test
    fun rejectsIncompleteInterleavedStereoFrameInsteadOfSilentlyDroppingChannel() {
        val resampler = Pcm16StereoResampler()
        assertThrows(IllegalArgumentException::class.java) {
            resampler.convert(shortArrayOf(100, -100, 200), 48_000, 2)
        }
    }

    @Test
    fun rejectsUnsupportedChannelLayoutsAndFormatChanges() {
        val resampler = Pcm16StereoResampler()
        assertThrows(IllegalArgumentException::class.java) {
            resampler.convert(shortArrayOf(1, 2, 3), 48_000, 3)
        }
        resampler.convert(shortArrayOf(1, 2), 48_000, 2)
        assertThrows(IllegalArgumentException::class.java) {
            resampler.convert(shortArrayOf(1, 2), 44_100, 2)
        }
    }
}
