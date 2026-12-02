package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EncodingCapsTest {
    @Test
    fun `设备高刷不会覆盖用户选择的低帧率`() {
        for (requested in EncodingCaps.FRAME_RATE_OPTIONS) {
            assertEquals(requested, EncodingCaps.clampFrameRate(requested, 240))
        }
    }

    @Test
    fun `按用户与设备较小上限向下选档`() {
        assertEquals(60, EncodingCaps.clampFrameRate(120, 89))
        assertEquals(90, EncodingCaps.clampFrameRate(100, 165))
        assertEquals(120, EncodingCaps.clampFrameRate(144, 143))
        assertEquals(30, EncodingCaps.clampFrameRate(30, 120))
    }

    @Test
    fun `低于最低档的兜底不能向上升`() {
        assertEquals(24, EncodingCaps.clampFrameRate(24, 120))
        assertEquals(20, EncodingCaps.clampFrameRate(60, 20))
        for (requested in 1..200) {
            for (cap in listOf(1, 20, 30, 59, 60, 89, 120, 185, 240)) {
                val result = EncodingCaps.clampFrameRate(requested, cap)
                assertTrue("requested=$requested cap=$cap result=$result", result in 1..minOf(requested, cap))
            }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `无效帧率显式拒绝`() {
        EncodingCaps.clampFrameRate(0, 60)
    }
}
