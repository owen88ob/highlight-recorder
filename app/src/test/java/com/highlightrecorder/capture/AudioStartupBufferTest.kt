package com.highlightrecorder.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ReadOnlyBufferException

class AudioStartupBufferTest {
    @Test
    fun `source is copied once without changing position limit or byte order`() {
        val buffer = AudioStartupBuffer(44100, 4, 32)
        val source = ByteBuffer.allocateDirect(20).order(ByteOrder.LITTLE_ENDIAN)
        repeat(20) { source.put(it, it.toByte()) }
        source.position(13)
        source.limit(16)
        assertEquals(AudioStartupBuffer.AddResult.ACCEPTED, buffer.add(source, 8, 100, 4))
        assertEquals(13, source.position())
        assertEquals(16, source.limit())
        assertEquals(ByteOrder.LITTLE_ENDIAN, source.order())
        repeat(16) { source.put(it, 0) }
        buffer.settle(1_000_000)
        val destination = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        assertEquals(AudioStartupBuffer.Span(100, 2, 8, 1_002_267), buffer.drain(destination))
        assertArrayEquals(ByteArray(8) { (it + 4).toByte() }, destination.array())
        assertEquals(ByteOrder.BIG_ENDIAN, destination.order())
    }

    @Test
    fun `partial drain aligns complete frames and retains original cursor`() {
        val buffer = AudioStartupBuffer(44100, 4, 32)
        val original = ByteArray(20) { it.toByte() }
        buffer.add(ByteBuffer.wrap(original), 20, 7)
        buffer.settle(2_000_000)
        val destination = ByteBuffer.allocate(13)
        destination.position(2)
        destination.limit(12)
        assertEquals(AudioStartupBuffer.Span(7, 2, 8, 2_000_158), buffer.drain(destination, 9))
        assertEquals(10, destination.position())
        assertEquals(12, destination.limit())
        assertArrayEquals(original.copyOfRange(0, 8), destination.array().copyOfRange(2, 10))
        assertEquals(12, buffer.pendingBytes)
        val tail = ByteBuffer.allocate(20)
        assertEquals(AudioStartupBuffer.Span(9, 3, 12, 2_000_204), buffer.drain(tail))
        assertArrayEquals(original.copyOfRange(8, 20), tail.array().copyOfRange(0, 12))
        assertEquals(0, buffer.pendingBytes)
        assertTrue(buffer.isEmpty)
        assertNull(buffer.drain(tail))
    }

    @Test
    fun `short codec room and zero budget do not consume pending frames`() {
        val buffer = AudioStartupBuffer(1000, 4, 8)
        buffer.add(ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4)), 4, 0)
        buffer.settle(-10_000)
        assertNull(buffer.drain(ByteBuffer.allocate(3)))
        assertNull(buffer.drain(ByteBuffer.allocate(8), 3))
        assertNull(buffer.drain(ByteBuffer.allocate(8), 0))
        assertEquals(4, buffer.pendingBytes)
        assertEquals(AudioStartupBuffer.Span(0, 1, 4, -10_000), buffer.drain(ByteBuffer.allocate(4)))
    }

    @Test
    fun `drains stop at original chunk boundaries and preserve capture gaps`() {
        val buffer = AudioStartupBuffer(1000, 4, 16)
        buffer.add(ByteBuffer.wrap(ByteArray(8) { 1 }), 8, 100)
        buffer.add(ByteBuffer.wrap(ByteArray(8) { 2 }), 8, 300)
        buffer.settle(5_000_000)
        val destination = ByteBuffer.allocate(100)
        assertEquals(AudioStartupBuffer.Span(100, 2, 8, 5_100_000), buffer.drain(destination))
        assertEquals(8, destination.position())
        assertEquals(AudioStartupBuffer.Span(300, 2, 8, 5_300_000), buffer.drain(destination))
        assertEquals(16, destination.position())
        assertNull(buffer.drain(destination))
    }

    @Test
    fun `exact byte limit accepts and overflow rejects atomically without evicting intro`() {
        val buffer = AudioStartupBuffer(1000, 4, 8)
        assertEquals(AudioStartupBuffer.AddResult.ACCEPTED, buffer.add(ByteBuffer.wrap(ByteArray(4) { 1 }), 4, 0))
        val source = ByteBuffer.wrap(ByteArray(8) { 2 }).apply { position(3) }
        assertEquals(AudioStartupBuffer.AddResult.LIMIT_REACHED, buffer.add(source, 8, 1))
        assertEquals(3, source.position())
        assertEquals(4, buffer.pendingBytes)
        assertEquals(4, buffer.remainingCapacityBytes)
        // Rejected frame range must not advance the accepted-frame watermark.
        assertEquals(AudioStartupBuffer.AddResult.ACCEPTED, buffer.add(source, 4, 1))
        assertEquals(0, buffer.remainingCapacityBytes)
        assertEquals(AudioStartupBuffer.AddResult.LIMIT_REACHED, buffer.add(source, 4, 2))
        buffer.settle(0)
        val destination = ByteBuffer.allocate(8)
        buffer.drain(destination)
        buffer.drain(destination)
        assertArrayEquals(byteArrayOf(1, 1, 1, 1, 2, 2, 2, 2), destination.array())
    }

    @Test
    fun `default bound holds two seconds of stereo pcm16 at 44100`() {
        val buffer = AudioStartupBuffer(44100, 4)
        assertEquals(352_800, buffer.maxBytes)
        assertEquals(buffer.maxBytes, buffer.remainingCapacityBytes)
        val firstSecond = ByteBuffer.wrap(ByteArray(176_400) { it.toByte() })
        buffer.add(firstSecond, firstSecond.remaining(), 0)
        assertEquals(176_400, buffer.pendingBytes)
        buffer.settle(123_000)
        val destination = ByteBuffer.allocate(4096)
        var replayedFrames = 0L
        while (!buffer.isEmpty) {
            destination.clear()
            val span = checkNotNull(buffer.drain(destination))
            assertEquals(replayedFrames, span.frameStart)
            assertEquals(123_000 + replayedFrames * 1_000_000L / 44100, span.presentationTimeUs)
            repeat(span.byteCount) { index ->
                assertEquals(((replayedFrames * 4 + index) % 256).toByte(), destination.get(index))
            }
            replayedFrames += span.frameCount
        }
        assertEquals(44_100L, replayedFrames)
    }

    @Test
    fun `split frame timestamps use absolute frame cursor without rounding drift`() {
        val buffer = AudioStartupBuffer(44100, 4, 400)
        buffer.add(ByteBuffer.wrap(ByteArray(400)), 400, 1)
        buffer.settle(9_000_000)
        repeat(100) { offset ->
            val span = checkNotNull(buffer.drain(ByteBuffer.allocate(4)))
            assertEquals(1L + offset, span.frameStart)
            assertEquals(9_000_000 + (1L + offset) * 1_000_000 / 44100, span.presentationTimeUs)
        }
        assertTrue(buffer.isEmpty)
    }

    @Test
    fun `queued sample timeline remains contiguous across staged capture gap and resumed read`() {
        val buffer = AudioStartupBuffer(1000, 4, 32)
        buffer.add(ByteBuffer.wrap(ByteArray(12) { 1 }), 12, 0)
        buffer.add(ByteBuffer.wrap(ByteArray(8) { 2 }), 8, 5)
        buffer.settle(1_000_000)
        val timeline = AudioSampleTimeline(1000)
        // Reader cursor includes the known capture gap and is already at the next live frame.
        val framesRead = 7L
        var inputFrames = 0L
        val destination = ByteBuffer.allocate(8)
        while (!buffer.isEmpty) {
            destination.clear()
            val span = checkNotNull(buffer.drain(destination))
            timeline.recordInput(inputFrames, span.presentationTimeUs, span.frameCount)
            inputFrames += span.frameCount
        }
        assertEquals(5L, inputFrames)
        assertEquals(7L, framesRead)
        timeline.recordInput(inputFrames, 1_000_000 + framesRead * 1000, 2)
        assertEquals(1_000_000L, timeline.presentationTimeForFrame(0))
        assertEquals(1_002_000L, timeline.presentationTimeForFrame(2))
        assertEquals(1_005_000L, timeline.presentationTimeForFrame(3))
        assertEquals(1_006_000L, timeline.presentationTimeForFrame(4))
        assertEquals(1_007_000L, timeline.presentationTimeForFrame(5))
    }

    @Test
    fun `emergency abandon reports only unqueued retained frames and is terminal`() {
        val buffer = AudioStartupBuffer(1000, 4, 12)
        buffer.add(ByteBuffer.wrap(ByteArray(12)), 12, 10)
        assertEquals(AudioStartupBuffer.AddResult.LIMIT_REACHED, buffer.add(ByteBuffer.allocate(4), 4, 13))
        buffer.settle(0)
        buffer.drain(ByteBuffer.allocate(4))
        assertEquals(2, buffer.abandon())
        assertTrue(buffer.isAbandoned)
        assertTrue(buffer.isEmpty)
        assertEquals(0, buffer.abandon())
        assertThrows(IllegalStateException::class.java) { buffer.add(ByteBuffer.allocate(4), 4, 13) }
        assertThrows(IllegalStateException::class.java) { buffer.drain(ByteBuffer.allocate(4)) }
        assertThrows(IllegalStateException::class.java) { buffer.settle(10) }
        val collecting = AudioStartupBuffer(1000, 4, 4)
        collecting.add(ByteBuffer.allocate(4), 4, 0)
        assertEquals(1, collecting.abandon())
    }

    @Test
    fun `phase is required for replay immutable once chosen and closes staging`() {
        val buffer = AudioStartupBuffer(1000, 4, 8)
        assertFalse(buffer.isSettled)
        buffer.add(ByteBuffer.allocate(4), 4, 0)
        assertThrows(IllegalStateException::class.java) { buffer.drain(ByteBuffer.allocate(4)) }
        buffer.settle(30_000) // Caller may choose its startup fallback origin explicitly.
        assertTrue(buffer.isSettled)
        assertThrows(IllegalStateException::class.java) { buffer.settle(40_000) }
        assertThrows(IllegalStateException::class.java) { buffer.add(ByteBuffer.allocate(4), 4, 1) }
        assertEquals(30_000L, checkNotNull(buffer.drain(ByteBuffer.allocate(4))).presentationTimeUs)
        assertThrows(IllegalStateException::class.java) { buffer.add(ByteBuffer.allocate(4), 4, 1) }
    }

    @Test
    fun `invalid ranges and configuration leave retained bytes intact`() {
        assertThrows(IllegalArgumentException::class.java) { AudioStartupBuffer(0, 4, 8) }
        assertThrows(IllegalArgumentException::class.java) { AudioStartupBuffer(44100, 0, 8) }
        assertThrows(IllegalArgumentException::class.java) { AudioStartupBuffer(44100, 4, 7) }
        assertThrows(IllegalArgumentException::class.java) { AudioStartupBuffer(44100, 4, 0) }
        val buffer = AudioStartupBuffer(1000, 4, 16)
        buffer.add(ByteBuffer.wrap(ByteArray(8) { 7 }), 8, 10)
        val source = ByteBuffer.allocate(8)
        assertThrows(IllegalArgumentException::class.java) { buffer.add(source, 0, 12) }
        assertThrows(IllegalArgumentException::class.java) { buffer.add(source, 3, 12) }
        assertThrows(IllegalArgumentException::class.java) { buffer.add(source, -4, 12) }
        assertThrows(IllegalArgumentException::class.java) { buffer.add(source, 12, 12) }
        assertThrows(IllegalArgumentException::class.java) { buffer.add(source, 4, 12, -1) }
        assertThrows(IllegalArgumentException::class.java) { buffer.add(source, 4, 12, Int.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { buffer.add(source, 4, 11) }
        assertThrows(IllegalArgumentException::class.java) { buffer.add(source, 4, -1) }
        assertThrows(IllegalArgumentException::class.java) { buffer.add(source, 4, Long.MAX_VALUE) }
        assertEquals(8, buffer.pendingBytes)
        buffer.settle(0)
        assertThrows(IllegalArgumentException::class.java) { buffer.drain(ByteBuffer.allocate(8), -1) }
        assertThrows(ReadOnlyBufferException::class.java) { buffer.drain(ByteBuffer.allocate(8).asReadOnlyBuffer()) }
        assertEquals(8, buffer.pendingBytes)
        val destination = ByteBuffer.allocate(8)
        assertEquals(10L, checkNotNull(buffer.drain(destination)).frameStart)
        assertArrayEquals(ByteArray(8) { 7 }, destination.array())
    }

    @Test
    fun `timestamp arithmetic supports large frame cursors and validates before consuming`() {
        val buffer = AudioStartupBuffer(44100, 4, 8)
        val frame = 10_000_000_000_001L // frame * 1_000_000 would overflow Long.
        buffer.add(ByteBuffer.allocate(8), 8, frame)
        assertThrows(ArithmeticException::class.java) { buffer.settle(Long.MAX_VALUE) }
        assertFalse(buffer.isSettled)
        assertEquals(8, buffer.pendingBytes)
        buffer.settle(10)
        assertEquals(226_757_369_614_545L, checkNotNull(buffer.drain(ByteBuffer.allocate(4))).presentationTimeUs)
        assertEquals(226_757_369_614_567L, checkNotNull(buffer.drain(ByteBuffer.allocate(4))).presentationTimeUs)
    }

    @Test
    fun `settle validates last sample timestamp and empty buffer has no phantom span`() {
        val buffer = AudioStartupBuffer(1000, 4, 8)
        buffer.add(ByteBuffer.allocate(8), 8, 0)
        assertThrows(ArithmeticException::class.java) { buffer.settle(Long.MAX_VALUE) }
        assertFalse(buffer.isSettled)
        buffer.settle(Long.MIN_VALUE)
        assertEquals(Long.MIN_VALUE, checkNotNull(buffer.drain(ByteBuffer.allocate(4))).presentationTimeUs)
        assertEquals(Long.MIN_VALUE + 1000, checkNotNull(buffer.drain(ByteBuffer.allocate(4))).presentationTimeUs)
        val empty = AudioStartupBuffer(1000, 4, 4)
        empty.settle(0)
        assertNull(empty.drain(ByteBuffer.allocate(4)))
    }
}
