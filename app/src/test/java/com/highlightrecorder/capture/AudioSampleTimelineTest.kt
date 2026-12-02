package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AudioSampleTimelineTest {
    @Test
    fun `known span is half open and never extrapolates`() {
        val timeline = AudioSampleTimeline(44100)
        assertNull(timeline.presentationTimeForFrame(0))
        timeline.recordInput(100, 1_000_000, 441)
        assertNull(timeline.presentationTimeForFrame(-1))
        assertNull(timeline.presentationTimeForFrame(99))
        assertEquals(1_000_000L, timeline.presentationTimeForFrame(100))
        assertEquals(1_009_977L, timeline.presentationTimeForFrame(540))
        assertNull(timeline.presentationTimeForFrame(541))
    }

    @Test
    fun `capture gap and backward anchor retain original timestamps at boundaries`() {
        val timeline = AudioSampleTimeline(1000)
        timeline.recordInput(0, 1_000_000, 100)
        // No PCM was submitted for the capture gap; submitted sample indices stay contiguous.
        timeline.recordInput(100, 1_300_000, 100)
        // A later hardware reanchor can move capture PTS behind the sample-linear line.
        timeline.recordInput(200, 1_050_000, 100)
        assertEquals(1_099_000L, timeline.presentationTimeForFrame(99))
        assertEquals(1_300_000L, timeline.presentationTimeForFrame(100))
        assertEquals(1_399_000L, timeline.presentationTimeForFrame(199))
        assertEquals(1_050_000L, timeline.presentationTimeForFrame(200))
        // Lookup order must not add a hidden output clamp.
        assertEquals(1_300_000L, timeline.presentationTimeForFrame(100))
        assertEquals(1_050_000L, timeline.presentationTimeForFrame(200))
    }

    @Test
    fun `index holes are unknown even with surrounding anchors`() {
        val timeline = AudioSampleTimeline(1000)
        timeline.recordInput(0, 10_000, 10)
        timeline.recordInput(20, 90_000, 10)
        assertNull(timeline.presentationTimeForFrame(10))
        assertNull(timeline.presentationTimeForFrame(19))
        assertEquals(90_000L, timeline.presentationTimeForFrame(20))
        timeline.removeBefore(15)
        assertNull(timeline.presentationTimeForFrame(9))
        assertNull(timeline.presentationTimeForFrame(15))
        assertEquals(90_000L, timeline.presentationTimeForFrame(20))
    }

    @Test
    fun `trim inside span retains its remaining samples and future spans`() {
        val timeline = AudioSampleTimeline(1000)
        repeat(3) { timeline.recordInput(it * 100L, it * 200_000L, 100) }
        timeline.removeBefore(150)
        assertNull(timeline.presentationTimeForFrame(149))
        assertEquals(250_000L, timeline.presentationTimeForFrame(150))
        assertEquals(299_000L, timeline.presentationTimeForFrame(199))
        assertEquals(400_000L, timeline.presentationTimeForFrame(200))
        timeline.removeBefore(200)
        assertNull(timeline.presentationTimeForFrame(199))
        assertEquals(400_000L, timeline.presentationTimeForFrame(200))
        timeline.removeBefore(300)
        assertNull(timeline.presentationTimeForFrame(299))
        assertNull(timeline.presentationTimeForFrame(300))
        timeline.recordInput(300, 600_000, 100)
        assertEquals(600_000L, timeline.presentationTimeForFrame(300))
        assertThrows(IllegalArgumentException::class.java) { timeline.removeBefore(299) }
    }

    @Test
    fun `bounded eviction fails closed while preserving recent mapping`() {
        val timeline = AudioSampleTimeline(1000, maxSpans = 2)
        timeline.recordInput(0, 0, 10)
        timeline.recordInput(10, 10_000, 10)
        timeline.recordInput(20, 50_000, 10)
        assertNull(timeline.presentationTimeForFrame(9))
        assertEquals(10_000L, timeline.presentationTimeForFrame(10))
        assertEquals(59_000L, timeline.presentationTimeForFrame(29))
        // Trimming does not permit recording an already submitted index again.
        timeline.removeBefore(30)
        assertThrows(IllegalArgumentException::class.java) { timeline.recordInput(20, 0, 10) }
    }

    @Test
    fun `large monotonic sample indices do not overflow time arithmetic`() {
        val timeline = AudioSampleTimeline(44100)
        val start = Long.MAX_VALUE - 100_000
        timeline.recordInput(start, 62_017_782_536, 44100)
        timeline.recordInput(start + 44100, 62_018_900_000, 100)
        assertEquals(62_018_782_513L, timeline.presentationTimeForFrame(start + 44099))
        assertEquals(62_018_900_000L, timeline.presentationTimeForFrame(start + 44100))
        assertNull(timeline.presentationTimeForFrame(start + 44200))
    }

    @Test
    fun `invalid input cannot corrupt the prior span`() {
        assertThrows(IllegalArgumentException::class.java) { AudioSampleTimeline(0) }
        assertThrows(IllegalArgumentException::class.java) { AudioSampleTimeline(44100, 0) }
        val timeline = AudioSampleTimeline(1000)
        timeline.recordInput(0, -10_000, 10)
        assertThrows(IllegalArgumentException::class.java) { timeline.recordInput(-1, 0, 10) }
        assertThrows(IllegalArgumentException::class.java) { timeline.recordInput(10, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { timeline.recordInput(9, 0, 10) }
        assertThrows(IllegalArgumentException::class.java) { timeline.recordInput(Long.MAX_VALUE, 0, 1) }
        assertThrows(ArithmeticException::class.java) { timeline.recordInput(10, Long.MAX_VALUE, 2) }
        timeline.recordInput(10, 0, 10)
        assertEquals(-1_000L, timeline.presentationTimeForFrame(9))
        assertEquals(0L, timeline.presentationTimeForFrame(10))
    }
}
