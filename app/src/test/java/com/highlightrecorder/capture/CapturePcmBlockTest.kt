package com.highlightrecorder.capture

import com.highlightrecorder.buffer.EncodedPacket
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class CapturePcmBlockTest {
    @Test fun stereoReadsAreBoundedAlignedAndByteExactAcrossShortReads() {
        val block = CapturePcmBlock()
        for (capacity in listOf(7, 4095, 4096, 16385)) {
            val encoder = ByteBuffer.allocateDirect(capacity)
            val want = block.readSize(capacity, 2)
            assertEquals(minOf(capacity / 4, 1024) * 4, want)
            val count = maxOf(4, want - 4)
            val expected = ByteArray(count) { (it * 37 + 129).toByte() }
            // Absolute writes mirror AudioRecord, including its unchanged position.
            expected.forEachIndexed { index, value -> block.buffer.put(index, value) }
            assertEquals(count, block.transfer(encoder, count, 2))
            encoder.flip()
            assertArrayEquals(expected, ByteArray(count).also { encoder.get(it) })
        }
    }

    @Test fun monoReadFitsStereoDestinationAndPreservesLittleEndianSamples() {
        val block = CapturePcmBlock()
        val encoder = ByteBuffer.allocateDirect(9)
        assertEquals(4, block.readSize(encoder.capacity(), 1))
        block.buffer.putShort(0, 0x1280)
        block.buffer.putShort(2, -2)
        assertEquals(8, block.transfer(encoder, 4, 1))
        val expected = byteArrayOf(-128, 18, -128, 18, -2, -1, -2, -1)
        assertArrayEquals(expected, ByteArray(8) { encoder.get(it) })
    }

    @Test fun phaseCorrectionPreservesPayloadOrderPrimingAndCaptureGaps() {
        val output = mutableListOf<EncodedPacket>()
        val startup = StartupAacPackets { output.add(it) }
        val packets = listOf(-21333L, 0L, 21333L, 91333L).map {
            EncodedPacket(byteArrayOf(it.toByte()), it, durationUs = 21333)
        }
        packets.take(2).forEach(startup::accept)
        assertTrue(output.isEmpty())
        startup.settle(-5721)
        packets.drop(2).forEach(startup::accept)
        assertEquals(packets.map { it.ptsUs - 5721 }, output.map { it.ptsUs })
        packets.zip(output).forEach { (before, after) ->
            assertSame(before.data, after.data)
            assertEquals(before.durationUs, after.durationUs)
        }
    }

    @Test fun repeatedHardwareHeadMapsQueuedMicBlocksToDistinctTimes() {
        val clock = HardwareFrameClock(48_000)
        assertEquals(1_000_000L, clock.readTimeUs(1920, 1_040_000, 0))
        assertEquals(1_020_000L, clock.readTimeUs(1920, 1_040_000, 960))
    }
}
