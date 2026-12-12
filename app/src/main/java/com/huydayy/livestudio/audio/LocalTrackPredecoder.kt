package com.huydayy.livestudio.audio

import android.content.Context
import android.net.Uri
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decodes one upcoming local track ahead of playback into a bounded 48 kHz stereo PCM queue.
 *
 * The decoder owns its MediaCodec on this worker. Queue backpressure prevents an upcoming
 * track from consuming unbounded memory while the current track is still playing.
 */
internal class LocalTrackPredecoder(
    context: Context,
    private val uri: Uri,
    queueCapacity: Int = PcmBlockQueue.DEFAULT_CAPACITY
) {
    private val appContext = context.applicationContext
    private val queue = PcmBlockQueue(queueCapacity)
    private val cancelled = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    @Volatile private var worker: Thread? = null

    val isCancelled: Boolean get() = cancelled.get()
    val bufferedBlocks: Int get() = queue.bufferedBlocks

    fun start(): Boolean {
        if (cancelled.get() || !started.compareAndSet(false, true)) return false
        worker = Thread({ decodeAhead() }, "LiveStudio-Predecode").apply { start() }
        return true
    }

    fun poll(timeoutMs: Long = 20L): PcmBlockQueue.Item? = queue.poll(timeoutMs)

    /** Cancels decoding and releases a producer blocked by a full PCM queue. */
    fun cancel() {
        if (cancelled.compareAndSet(false, true)) {
            queue.cancel()
            worker?.interrupt()
        }
    }

    fun join(timeoutMs: Long) {
        require(timeoutMs >= 0L)
        val thread = worker ?: return
        if (thread !== Thread.currentThread()) {
            try {
                thread.join(timeoutMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun decodeAhead() {
        val resampler = Pcm16StereoResampler(48_000)
        var hasFormat = false
        try {
            // Predecode is speculative work; never let it compete with the real-time
            // Oboe callback or the active track's decoder at audio-thread priority.
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            MediaCodecTrackDecoder(appContext, uri).decode(
                shouldContinue = { !cancelled.get() && !Thread.currentThread().isInterrupted },
                onFormat = {
                    if (hasFormat && !cancelled.get()) {
                        val tail = resampler.flush()
                        if (tail.isNotEmpty()) queue.offerPcm(tail) { !cancelled.get() }
                    }
                    resampler.reset()
                    hasFormat = true
                },
                onPcm = { pcm, format ->
                    if (!cancelled.get()) {
                        val converted = resampler.convert(
                            pcm, format.sampleRate, format.channelCount
                        )
                        if (converted.isNotEmpty()) {
                            queue.offerPcm(converted) { !cancelled.get() }
                        }
                    }
                },
                onProgress = { positionMs, durationMs ->
                    if (!cancelled.get()) {
                        queue.offerProgress(positionMs, durationMs) { !cancelled.get() }
                    }
                }
            )
            if (!cancelled.get()) {
                val tail = resampler.flush()
                if (tail.isNotEmpty()) queue.offerPcm(tail) { !cancelled.get() }
                queue.offerEnd { !cancelled.get() }
            }
        } catch (error: Exception) {
            if (!cancelled.get()) {
                queue.offerFailure(error.message ?: "Không giải mã được bài nhạc") {
                    !cancelled.get()
                }
            }
        }
    }
}
