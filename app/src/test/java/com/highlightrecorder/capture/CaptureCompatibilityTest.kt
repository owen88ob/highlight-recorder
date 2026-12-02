package com.highlightrecorder.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureCompatibilityTest {
    @Test fun `HyperOS with HWC virtual display uses texture bridge`() {
        assertTrue(
            CaptureCompatibility.shouldUseHyperOsTextureBridge(
                manufacturer = "Xiaomi",
                brand = "Xiaomi",
                enableHwcVds = "1",
                forceHwcVirtualDisplay = "true",
            ),
        )
    }

    @Test fun `Lenovo and non Xiaomi keep direct encoder surface even with HWC properties`() {
        assertFalse(
            CaptureCompatibility.shouldUseHyperOsTextureBridge(
                manufacturer = "Lenovo",
                brand = "Lenovo",
                enableHwcVds = "1",
                forceHwcVirtualDisplay = "true",
            ),
        )
    }

    @Test fun `Xiaomi without HWC virtual display keeps direct encoder surface`() {
        assertFalse(
            CaptureCompatibility.shouldUseHyperOsTextureBridge(
                manufacturer = "Xiaomi",
                brand = "Redmi",
                enableHwcVds = "0",
                forceHwcVirtualDisplay = "true",
            ),
        )
    }
}
