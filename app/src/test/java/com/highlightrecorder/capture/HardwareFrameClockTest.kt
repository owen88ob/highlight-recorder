package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HardwareFrameClockTest {
    @Test fun `hardware epoch and frame counter map without a read cursor`() {
        val clock = HardwareFrameClock(44_100)
        assertEquals(7_267_597L, clock.timestampUs(100_000L, 7_267_597L))
        assertEquals(7_267_597L, clock.timestampUs(101_024L, 7_267_597L))
    }

    @Test fun `hardware frame discontinuity is explicit and old positions are rejected`() {
        val clock = HardwareFrameClock(10)
        clock.timestampUs(100L, 20_000_000L)
        assertNull(clock.timestampUs(99L, 20_100_000L))
    }

    @Test fun `missing or invalid timestamp cannot create an epoch`() {
        val clock = HardwareFrameClock(10)
        assertNull(clock.timestampUs(-1, 0L))
        assertNull(clock.timestampUs(10L, 0L))
    }
}
