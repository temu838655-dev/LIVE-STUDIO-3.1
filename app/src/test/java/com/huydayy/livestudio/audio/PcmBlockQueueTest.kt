package com.huydayy.livestudio.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmBlockQueueTest {
    @Test fun splitsPcmIntoBoundedStereoAlignedBlocks() {
        val queue = PcmBlockQueue(capacity = 4)
        val input = ShortArray(4_802) { it.toShort() }
        assertTrue(queue.offerPcm(input))
        assertEquals(3, queue.bufferedBlocks)
        val first = queue.poll(0) as PcmBlockQueue.Item.Pcm
        val second = queue.poll(0) as PcmBlockQueue.Item.Pcm
        val third = queue.poll(0) as PcmBlockQueue.Item.Pcm
        assertEquals(1_920, first.samples.size)
        assertEquals(1_920, second.samples.size)
        assertEquals(960, third.samples.size)
        assertEquals(input[4_800], third.samples[0])
        assertEquals(input[4_801], third.samples[1])
    }

    @Test fun stopsProducerWhenQueueIsFullAndCallerCancels() {
        val queue = PcmBlockQueue(capacity = 2)
        assertTrue(queue.offerPcm(ShortArray(1_920)))
        assertTrue(queue.offerPcm(ShortArray(1_920)))
        assertFalse(queue.offerPcm(ShortArray(2), keepProducing = { false }))
        assertEquals(2, queue.bufferedBlocks)
    }

    @Test fun transportsEndOfStreamAndFailureMarkers() {
        val queue = PcmBlockQueue()
        assertTrue(queue.offerEnd())
        assertTrue(queue.poll(0) is PcmBlockQueue.Item.EndOfStream)
        assertTrue(queue.offerFailure("decoder failed"))
        assertEquals("decoder failed", (queue.poll(0) as PcmBlockQueue.Item.Failure).message)
    }

    @Test fun cancellationClearsQueueAndRejectsFutureItems() {
        val queue = PcmBlockQueue()
        assertTrue(queue.offerPcm(shortArrayOf(1, 2)))
        queue.cancel()
        assertTrue(queue.isCancelled)
        assertEquals(0, queue.bufferedBlocks)
        assertNull(queue.poll(0))
        assertFalse(queue.offerPcm(shortArrayOf(3, 4)))
        assertFalse(queue.offerEnd())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonPositiveCapacity() {
        PcmBlockQueue(capacity = 0)
    }
}
