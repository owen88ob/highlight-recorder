package com.highlightrecorder.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayTapGestureTest {
    @Test fun `single tap is emitted once by the only timeout`() {
        val taps = OverlayTapGesture()
        assertEquals(OverlayTapGesture.Expired.NONE, taps.down(1000))
        assertEquals(OverlayTapGesture.Result.WAIT_FOR_SECOND, taps.up(1050))
        assertTrue(taps.timeout())
        assertFalse(taps.timeout())
    }

    @Test fun `double tap cancels the pending single and emits 0ms when triple is disabled`() {
        val taps = OverlayTapGesture()
        taps.down(1000)
        taps.up(1050)
        assertEquals(OverlayTapGesture.Expired.NONE, taps.down(1200))
        assertEquals(OverlayTapGesture.Result.DOUBLE, taps.up(1240, tripleEnabled = false))
        assertFalse(taps.timeout())
    }

    @Test fun `second down reserves a double until release instead of racing the timeout`() {
        val taps = OverlayTapGesture()
        taps.down(1000)
        taps.up(1050)
        assertEquals(OverlayTapGesture.Expired.NONE, taps.down(1349))
        assertEquals(OverlayTapGesture.Result.DOUBLE, taps.up(1500, tripleEnabled = false))
        assertFalse(taps.timeout())
    }

    @Test fun `triple tap enabled emits wait for third then triple`() {
        val taps = OverlayTapGesture()
        taps.down(1000)
        assertEquals(OverlayTapGesture.Result.WAIT_FOR_SECOND, taps.up(1050, tripleEnabled = true))
        assertEquals(OverlayTapGesture.Expired.NONE, taps.down(1150))
        assertEquals(OverlayTapGesture.Result.WAIT_FOR_THIRD, taps.up(1200, tripleEnabled = true))
        assertEquals(OverlayTapGesture.Expired.NONE, taps.down(1280))
        assertEquals(OverlayTapGesture.Result.TRIPLE, taps.up(1320, tripleEnabled = true))
        assertFalse(taps.timeoutSingle())
        assertFalse(taps.timeoutDouble())
    }

    @Test fun `triple tap enabled but user stops at double triggers double timeout`() {
        val taps = OverlayTapGesture()
        taps.down(1000)
        taps.up(1050, tripleEnabled = true)
        taps.down(1150)
        assertEquals(OverlayTapGesture.Result.WAIT_FOR_THIRD, taps.up(1200, tripleEnabled = true))
        assertFalse(taps.timeoutSingle())
        assertTrue(taps.timeoutDouble())
        assertFalse(taps.timeoutDouble())
    }

    @Test fun `new press after 300ms flushes an expired single then starts fresh`() {
        val taps = OverlayTapGesture()
        taps.down(1000)
        taps.up(1050)
        assertEquals(OverlayTapGesture.Expired.SINGLE, taps.down(1351))
        assertEquals(OverlayTapGesture.Result.WAIT_FOR_SECOND, taps.up(1400))
        assertTrue(taps.timeout())
    }

    @Test fun `busy rejection consumes a pending tap once and never queues it`() {
        val taps = OverlayTapGesture()
        taps.down(1000)
        taps.up(1050)
        assertTrue(taps.cancel())
        assertFalse(taps.cancel())
        assertFalse(taps.timeout())
        assertEquals(OverlayTapGesture.Expired.NONE, taps.down(1200))
        assertEquals(OverlayTapGesture.Result.WAIT_FOR_SECOND, taps.up(1250))
        assertTrue(taps.timeout())
    }

    @Test fun `busy rejection also clears a reserved double without replay`() {
        val taps = OverlayTapGesture()
        taps.down(1000)
        taps.up(1050)
        taps.down(1150)
        assertTrue(taps.cancel())
        assertFalse(taps.timeout())
        assertEquals(OverlayTapGesture.Expired.NONE, taps.down(1200))
        assertEquals(OverlayTapGesture.Result.WAIT_FOR_SECOND, taps.up(1250))
    }

    @Test fun `drag cancel longpress and hide all discard any pending tap`() {
        for (reason in listOf("drag", "cancel", "longpress", "hide", "busy")) {
            val taps = OverlayTapGesture()
            taps.down(1000)
            taps.up(1050)
            taps.down(1150)
            taps.cancel()
            assertFalse(reason, taps.timeout())
            assertEquals(reason, OverlayTapGesture.Expired.NONE, taps.down(1200))
            assertEquals(OverlayTapGesture.Result.WAIT_FOR_SECOND, taps.up(1250))
            assertTrue(reason, taps.timeout())
        }
    }
}
