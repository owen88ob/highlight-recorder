package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureNoticesTest {
    @Test fun `eye-care without working correction warns about a warm cast`() {
        assertEquals(
            "系统护眼已开启，成片会偏黄；建议关闭护眼后再录",
            CaptureNotices.eyeCareTintNotice(nightLightActive = true),
        )
    }

    @Test fun `no warning when eye-care is off`() {
        assertNull(CaptureNotices.eyeCareTintNotice(nightLightActive = false))
    }
}
