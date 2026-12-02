package com.highlightrecorder.capture

import com.highlightrecorder.buffer.EncodedPacket
import com.highlightrecorder.buffer.RingSegmentBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EncoderGenerationTest {
    @Test
    fun `旧编码器包与格式不能污染新代缓存`() {
        val state = EncoderGeneration<String>()
        val buffer = RingSegmentBuffer(10_000_000)
        fun callback(token: Long, ptsUs: Long, nowNs: Long): Boolean = synchronized(state.lock) {
            if (!state.acceptPacket(token, nowNs)) false else {
                buffer.onPacket(EncodedPacket(byteArrayOf(1), ptsUs, true))
                true
            }
        }
        val old = synchronized(state.lock) { state.begin(100L) }
        assertTrue(state.acceptFormat(old, "old-format"))
        assertTrue(callback(old, 1_000_000, 200L))
        val current = synchronized(state.lock) {
            buffer.clear()
            state.begin(300L)
        }
        assertTrue(current > old)
        assertFalse(callback(old, 2_000_000, 400L))
        assertFalse(state.acceptFormat(old, "late-old-format"))
        assertNull(state.format)
        assertEquals(0L, state.packetCount)
        assertTrue(buffer.snapshot(10_000_000).isEmpty())

        assertTrue(state.acceptFormat(current, "new-format"))
        assertTrue(callback(current, 3_000_000, 500L))
        assertEquals("new-format", state.format)
        assertEquals(1L, state.packetCount)
        assertEquals(3_000_000L, buffer.snapshot(10_000_000).single().startPtsUs)
    }

    @Test
    fun `只有从未产出首包的代次才判故障`() {
        val state = EncoderGeneration<String>()
        val first = state.begin(1_000L)
        state.markStarted(first, 2_000L)
        assertFalse(state.awaitingFirstPacket(5_000L, 3_000L))
        assertTrue(state.awaitingFirstPacket(5_001L, 3_000L))

        // After the first real packet, a static screen can stay silent forever. That is
        // normal for MediaProjection and must never schedule another destructive restart.
        state.acceptPacket(first, 6_000L)
        assertEquals(1L, state.packetCount)
        assertFalse(state.awaitingFirstPacket(9_001L, 3_000L))
        assertFalse(state.awaitingFirstPacket(3_600_000_000_000L, 3_000L))

        val next = state.begin(10_000L)
        state.markStarted(next, 11_000L)
        state.markStarted(first, 100_000L)
        assertEquals(0L, state.packetCount)
        assertFalse(state.awaitingFirstPacket(13_000L, 3_000L))
        assertTrue(state.awaitingFirstPacket(14_001L, 3_000L))
    }

    @Test
    fun `停止后当前代回调同样失效`() {
        val state = EncoderGeneration<String>()
        val current = state.begin(100L)
        state.acceptPacket(current, 200L)
        state.acceptFormat(current, "format")
        state.invalidate()
        assertFalse(state.acceptPacket(current, 300L))
        assertFalse(state.acceptFormat(current, "late-format"))
        assertFalse(state.awaitingFirstPacket(10_000L, 10L))
        assertNull(state.format)
    }
}
