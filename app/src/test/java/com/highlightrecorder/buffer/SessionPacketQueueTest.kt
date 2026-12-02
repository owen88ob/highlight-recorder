package com.highlightrecorder.buffer

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionPacketQueueTest {
    @Test fun `queue never blocks producer when byte budget is full`() {
        val queue = SessionPacketQueue(maxBytes = 10)
        assertTrue(queue.offer(EncodedPacket(ByteArray(8), 0), true))
        assertFalse(queue.offer(EncodedPacket(ByteArray(3), 1), true))
        assertEquals(1, queue.droppedPackets)
        assertEquals(8, queue.pendingBytes())
        assertEquals(0, queue.take()!!.packet.ptsUs)
        assertEquals(0, queue.pendingBytes())
    }

    @Test fun `consumer waits and close wakes it without losing queued packets`() {
        val queue = SessionPacketQueue()
        val ready = CountDownLatch(1)
        val result = arrayOfNulls<EncodedPacket>(1)
        val consumer = Thread {
            ready.countDown()
            result[0] = queue.take()?.packet
        }
        consumer.start()
        ready.await(1, TimeUnit.SECONDS)
        queue.offer(EncodedPacket(ByteArray(2), 77), true)
        consumer.join(5000)
        assertEquals(77L, result[0]?.ptsUs)
        queue.offer(EncodedPacket(ByteArray(1), 99), false)
        queue.close()
        assertEquals(99, queue.take()!!.packet.ptsUs)
        assertEquals(null, queue.take())
    }

    @Test fun `closed queue rejects new packets and releases all waiters`() {
        val queue = SessionPacketQueue()
        queue.close()
        assertFalse(queue.offer(EncodedPacket(ByteArray(1), 1), true))
        assertTrue(queue.closed)
    }
}
