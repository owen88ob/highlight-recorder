package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AacOutputClockTest {
    @Test fun `backward anchor does not overlap decoded samples`() {
        val clock = AacOutputClock(44100)
        assertEquals(1_000_000L, clock.next(1_000_000))
        assertEquals(1_023_219L, clock.next(1_000_001))
        assertEquals(1_046_439L, clock.next(1_030_000))
    }

    @Test fun `forward capture gap remains while fractional sample time does not accumulate rounding`() {
        val clock = AacOutputClock(44100)
        clock.next(1_000_000)
        assertEquals(1_100_000L, clock.next(1_100_000))
        var last = 0L
        repeat(10000) { last = clock.next(0) }
        assertEquals(1_100_000L - 1024L * 1_000_000 / 44100 + 10001L * 1024 * 1_000_000 / 44100, last)
        assertTrue(last > 1_100_000)
    }
}
