package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TimestampedPcmMixerTest {
    private fun pcm(vararg values: Int): ByteBuffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
        values.forEach { putShort(it.toShort()); putShort(it.toShort()) }
        clear()
    }

    private fun mono(vararg values: Int): ShortArray = values.map { it.toShort() }.toShortArray()

    @Test fun `secondary offset is aligned by time not by read index`() {
        val mixer = TimestampedPcmMixer(sampleRate = 10, maxBytes = 100)
        mixer.appendSecondary(mono(10, 20, 30, 40), 1, 100_000L, 100_000.0)
        val primary = pcm(1, 1, 1, 1)
        assertEquals(3, mixer.mixInto(primary, 16, 200_000L))
        assertEquals(21, primary.getShort(0).toInt())
        assertEquals(31, primary.getShort(4).toInt())
        assertEquals(41, primary.getShort(8).toInt())
        assertEquals(1, primary.getShort(12).toInt())
    }

    @Test fun `fractional positions interpolate without crossing source gap`() {
        val mixer = TimestampedPcmMixer(sampleRate = 10, maxBytes = 100)
        mixer.appendSecondary(mono(0, 100), 1, 0L, 100_000.0)
        val primary = pcm(0, 0)
        assertEquals(1, mixer.mixInto(primary, 8, 50_000L))
        assertEquals(50, primary.getShort(0).toInt())
        mixer.appendSecondary(mono(500), 1, 400_000L, 100_000.0)
        val gap = pcm(0)
        assertEquals(0, mixer.mixInto(gap, 4, 250_000L))
        assertEquals(0, gap.getShort(0).toInt())
    }

    @Test fun `fractional sample at a contiguous block boundary is mixed`() {
        val mixer = TimestampedPcmMixer(sampleRate = 10)
        mixer.appendSecondary(mono(10, 20), 1, 0L)
        mixer.appendSecondary(mono(40, 50), 1, 200_000L)
        val primary = pcm(3)
        assertEquals(1, mixer.mixInto(primary, 4, 150_000L))
        assertEquals(33, primary.getShort(0).toInt())
    }

    @Test fun `mono duplicates into both channels and saturates`() {
        val mixer = TimestampedPcmMixer(sampleRate = 10)
        mixer.appendSecondary(mono(30000), 1, 0L, 100_000.0)
        val primary = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(10000.toShort()); putShort((-10000).toShort()); clear()
        }
        assertEquals(1, mixer.mixInto(primary, 4, 0L))
        assertEquals(32767, primary.getShort(0).toInt())
        assertEquals(20000, primary.getShort(2).toInt())
    }

    @Test fun `late secondary after bounded wait leaves primary intact`() {
        val mixer = TimestampedPcmMixer(sampleRate = 10, maxWaitUs = 100_000L)
        mixer.appendSecondary(mono(99), 1, 0L, 100_000.0)
        val primary = pcm(7)
        assertEquals(0, mixer.mixInto(primary, 4, 200_001L))
        assertEquals(7, primary.getShort(0).toInt())
    }

    @Test fun `bounded buffer drops old spans and reports discarded frames`() {
        val mixer = TimestampedPcmMixer(sampleRate = 10, maxBytes = 16)
        repeat(4) { mixer.appendSecondary(mono(1, 2, 3, 4), 1, it * 400_000L, 100_000.0) }
        assertTrue(mixer.bufferedBytes <= 16)
        assertTrue(mixer.discardedFrames() > 0)
    }

    @Test fun `source PCM is copied before caller reuses its buffer`() {
        val mixer = TimestampedPcmMixer(sampleRate = 10)
        val source = mono(11)
        mixer.appendSecondary(source, 1, 0L, 100_000.0)
        source[0] = 99
        val primary = pcm(0)
        mixer.mixInto(primary, 4, 0L)
        assertEquals(11, primary.getShort(0).toInt())
    }

    @Test fun `long rate difference does not reuse stale mic samples`() {
        val mixer = TimestampedPcmMixer(sampleRate = 44_100, maxBytes = 44_100 * 4)
        mixer.appendSecondary(ShortArray(441) { 1000 }, 1, 0L, 1_000_000.0 / 44_100 * 1.0005)
        assertTrue(mixer.hasAlignmentAt(5_000L))
        assertFalse(mixer.hasAlignmentAt(50_000L))
    }

    @Test fun `small timestamp jitter preserves the primary grid without creating a gap`() {
        val mixer = TimestampedPcmMixer(sampleRate = 10)
        mixer.appendSecondary(mono(10, 20), 1, 0L, 100_000.0)
        mixer.appendSecondary(mono(30, 40), 1, 199_000L, 100_000.0)
        val primary = pcm(0, 0, 0, 0)
        assertEquals(4, mixer.mixInto(primary, 16, 0L))
        assertEquals(listOf(10, 20, 30, 40), List(4) { primary.getShort(it * 4).toInt() })
    }

    @Test fun `clock reset never mixes stale samples into new source timeline`() {
        val mixer = TimestampedPcmMixer(sampleRate = 10)
        mixer.appendSecondary(mono(99), 1, 1_000_000L, 100_000.0)
        mixer.appendSecondary(mono(5), 1, 0L, 100_000.0)
        val primary = pcm(1, 1)
        assertEquals(1, mixer.mixInto(primary, 8, 0L))
        assertEquals(6, primary.getShort(0).toInt())
        assertEquals(1, primary.getShort(4).toInt())
    }

    @Test fun `short secondary blocks jointly cover one primary block`() {
        val mixer = TimestampedPcmMixer(sampleRate = 10)
        mixer.appendSecondary(mono(10), 1, 0L, 100_000.0)
        mixer.appendSecondary(mono(20), 1, 100_000L, 100_000.0)
        mixer.appendSecondary(mono(30), 1, 200_000L, 100_000.0)
        mixer.appendSecondary(mono(40), 1, 300_000L, 100_000.0)
        val primary = pcm(0, 0, 0, 0)
        assertEquals(4, mixer.mixInto(primary, 16, 0L))
        assertEquals(listOf(10, 20, 30, 40), List(4) { primary.getShort(it * 4).toInt() })
    }

    @Test fun `partial buffer coverage never uses an uninitialized PCM frame`() {
        val mixer = TimestampedPcmMixer(sampleRate = 44_100)
        mixer.appendSecondary(ShortArray(1024) { 100 }, 1, 0L)
        val buffer = ByteBuffer.allocate(4096).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(1024, mixer.mixInto(buffer, 4096, 0L))
        assertEquals(100, buffer.getShort(4092).toInt())
        assertEquals(100, buffer.getShort(4094).toInt())
    }
}
