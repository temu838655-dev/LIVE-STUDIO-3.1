package com.huydayy.livestudio.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Synchronous MediaExtractor/MediaCodec audio decoder.
 *
 * Run decode() on a dedicated worker thread. The output callback receives PCM16
 * interleaved mono/stereo blocks; it must not perform UI work or block for long.
 * This class intentionally does not own playback state, seeking, or the Oboe engine.
 */
internal class MediaCodecTrackDecoder(
    private val context: Context,
    private val uri: Uri
) {
    data class PcmFormat(
        val sampleRate: Int,
        val channelCount: Int
    )

    fun decode(
        shouldContinue: () -> Boolean,
        onFormat: (PcmFormat) -> Unit,
        onPcm: (ShortArray, PcmFormat) -> Unit,
        onProgress: (positionMs: Long, durationMs: Long) -> Unit = { _, _ -> },
        takeSeekRequest: () -> Long? = { null },
        onSeekApplied: (positionMs: Long) -> Unit = {}
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var codecStarted = false
        try {
            extractor.setDataSource(context, uri, null)
            var audioTrack = -1
            var inputFormat: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(index)
                val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrack = index
                    inputFormat = candidate
                    break
                }
            }
            check(audioTrack >= 0 && inputFormat != null) {
                "File không chứa track âm thanh được hỗ trợ"
            }

            extractor.selectTrack(audioTrack)
            val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
            } else {
                0L
            }
            val durationMs = durationUs / 1_000L
            var lastProgressReportNs = 0L
            val mime = requireNotNull(inputFormat.getString(MediaFormat.KEY_MIME))
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()
            codecStarted = true

            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var outputEnded = false
            var pendingSeekTargetUs: Long? = null
            var outputFormat = codec.outputFormat
            var pcmFormat = readPcmFormat(outputFormat)
            onFormat(pcmFormat)

            while (!outputEnded && shouldContinue()) {
                val seekPositionMs = takeSeekRequest()
                if (seekPositionMs != null) {
                    val targetUs = seekPositionMs.coerceAtLeast(0L) * 1_000L
                    extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush()
                    inputEnded = false
                    outputEnded = false
                    pendingSeekTargetUs = targetUs
                    onSeekApplied(seekPositionMs)
                }

                if (!inputEnded) {
                    val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                        checkNotNull(inputBuffer) { "Decoder không cấp input buffer" }
                        inputBuffer.clear()
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(
                                inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEnded = true
                        } else {
                            codec.queueInputBuffer(
                                inputIndex, 0, sampleSize,
                                extractor.sampleTime.coerceAtLeast(0L), 0
                            )
                            extractor.advance()
                        }
                    }
                }

                when (val outputIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outputFormat = codec.outputFormat
                        pcmFormat = readPcmFormat(outputFormat)
                        onFormat(pcmFormat)
                    }
                    MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    else -> if (outputIndex >= 0) {
                        try {
                            if (info.size > 0 &&
                                (pendingSeekTargetUs == null ||
                                    info.presentationTimeUs >= pendingSeekTargetUs!!)
                            ) {
                                if (pendingSeekTargetUs != null) pendingSeekTargetUs = null
                                val outputBuffer = checkNotNull(codec.getOutputBuffer(outputIndex)) {
                                    "Decoder không cấp output buffer"
                                }
                                outputBuffer.position(info.offset)
                                outputBuffer.limit(info.offset + info.size)
                                val pcm = decodePcm16(outputBuffer.slice().order(ByteOrder.nativeOrder()), outputFormat)
                                if (pcm.isNotEmpty()) onPcm(pcm, pcmFormat)
                                val nowNs = System.nanoTime()
                                if (nowNs - lastProgressReportNs >= PROGRESS_INTERVAL_NS ||
                                    (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                ) {
                                    val positionMs = (info.presentationTimeUs / 1_000L)
                                        .coerceAtLeast(0L)
                                        .let { if (durationMs > 0L) it.coerceAtMost(durationMs) else it }
                                    onProgress(positionMs, durationMs)
                                    lastProgressReportNs = nowNs
                                }
                            }
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputEnded = true
                            }
                        } finally {
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }
        } finally {
            if (codecStarted) {
                try { codec?.stop() } catch (_: Exception) { }
            }
            try { codec?.release() } catch (_: Exception) { }
            extractor.release()
        }
    }

    private fun readPcmFormat(format: MediaFormat): PcmFormat {
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        require(sampleRate in 8_000..192_000) {
            "Sample rate decoder không được hỗ trợ: $sampleRate Hz"
        }
        require(channels == 1 || channels == 2) {
            "Decoder trả về $channels kênh; hiện chỉ hỗ trợ mono/stereo"
        }
        return PcmFormat(sampleRate, channels)
    }

    private fun decodePcm16(buffer: ByteBuffer, format: MediaFormat): ShortArray {
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            android.media.AudioFormat.ENCODING_PCM_16BIT
        }
        return when (encoding) {
            android.media.AudioFormat.ENCODING_PCM_16BIT -> {
                val sampleCount = buffer.remaining() / 2
                val samples = ShortArray(sampleCount)
                buffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(samples)
                samples
            }
            android.media.AudioFormat.ENCODING_PCM_FLOAT -> {
                val sampleCount = buffer.remaining() / 4
                val floats = FloatArray(sampleCount)
                buffer.order(ByteOrder.nativeOrder()).asFloatBuffer().get(floats)
                ShortArray(sampleCount) { index ->
                    ((if (floats[index].isFinite()) floats[index] else 0.0f)
                        .coerceIn(-1.0f, 1.0f) * 32768.0f)
                        .roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort()
                }
            }
            else -> error("Định dạng PCM decoder chưa hỗ trợ: $encoding")
        }
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
        const val PROGRESS_INTERVAL_NS = 250_000_000L
    }
}
