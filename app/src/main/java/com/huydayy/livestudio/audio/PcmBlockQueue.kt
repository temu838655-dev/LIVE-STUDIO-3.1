package com.huydayy.livestudio.audio

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bounded hand-off queue for decoded 48 kHz stereo PCM.
 * Each block is capped at 20 ms to keep pre-decode memory predictable.
 * Consume this queue on a worker thread, never from the Oboe callback.
 */
internal class PcmBlockQueue(capacity: Int = DEFAULT_CAPACITY) {
    init { require(capacity > 0) { "Queue capacity must be positive" } }

    sealed class Item {
        data class Pcm(val samples: ShortArray) : Item()
        data class Progress(val positionMs: Long, val durationMs: Long) : Item()
        object EndOfStream : Item()
        data class Failure(val message: String) : Item()
    }

    private val queue = ArrayBlockingQueue<Item>(capacity)
    private val cancelled = AtomicBoolean(false)

    val isCancelled: Boolean get() = cancelled.get()
    val bufferedBlocks: Int get() = queue.size

    /** Splits large PCM buffers and blocks the producer when the bounded queue is full. */
    fun offerPcm(samples: ShortArray, keepProducing: () -> Boolean = { true }): Boolean {
        require(samples.size % CHANNELS == 0) {
            "Interleaved stereo PCM must contain complete frames"
        }
        var offset = 0
        while (offset < samples.size) {
            if (cancelled.get() || !keepProducing()) return false
            val count = minOf(MAX_BLOCK_SAMPLES, samples.size - offset)
            val alignedCount = count - count % CHANNELS
            if (alignedCount == 0) return true
            val block = samples.copyOfRange(offset, offset + alignedCount)
            if (!offer(Item.Pcm(block), keepProducing)) return false
            offset += alignedCount
        }
        return true
    }

    /** Keeps decoder progress ordered behind the PCM already decoded. */
    fun offerProgress(
        positionMs: Long,
        durationMs: Long,
        keepProducing: () -> Boolean = { true }
    ): Boolean = offer(
        Item.Progress(positionMs.coerceAtLeast(0L), durationMs.coerceAtLeast(0L)),
        keepProducing
    )

    fun offerEnd(keepProducing: () -> Boolean = { true }): Boolean =
        offer(Item.EndOfStream, keepProducing)

    fun offerFailure(message: String, keepProducing: () -> Boolean = { true }): Boolean =
        offer(Item.Failure(message.take(MAX_ERROR_LENGTH)), keepProducing)

    /** Returns null when no item arrives before the timeout or the queue is cancelled. */
    fun poll(timeoutMs: Long = DEFAULT_POLL_MS): Item? {
        require(timeoutMs >= 0L)
        if (cancelled.get()) return null
        return try {
            queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
                ?.takeUnless { cancelled.get() }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    /** Releases blocked producers and discards queued PCM. */
    fun cancel() {
        cancelled.set(true)
        queue.clear()
    }

    private fun offer(item: Item, keepProducing: () -> Boolean): Boolean {
        while (!cancelled.get() && keepProducing()) {
            try {
                if (queue.offer(item, OFFER_POLL_MS, TimeUnit.MILLISECONDS)) {
                    if (cancelled.get()) {
                        queue.remove(item)
                        return false
                    }
                    return true
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    companion object {
        const val DEFAULT_CAPACITY = 12
        const val MAX_BLOCK_SAMPLES = 1_920 // 20 ms at 48 kHz stereo
        private const val CHANNELS = 2
        private const val DEFAULT_POLL_MS = 20L
        private const val OFFER_POLL_MS = 20L
        private const val MAX_ERROR_LENGTH = 240
    }
}
