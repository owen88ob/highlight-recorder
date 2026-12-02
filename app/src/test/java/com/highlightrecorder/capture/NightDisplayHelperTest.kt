package com.highlightrecorder.capture

import android.content.Context
import android.provider.Settings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NightDisplayHelperTest {
    @Test
    fun `single app capture is compensated too because task capture carries the warm matrix`() {
        val context = RuntimeEnvironment.getApplication()
        Settings.Secure.putInt(context.contentResolver, "night_display_activated", 1)
        Settings.Secure.putInt(context.contentResolver, "night_display_color_temperature", 3200)

        assertTrue(NightDisplayHelper.isNightLightActive(context))
        val gain = NightDisplayHelper.getCorrectionGain(context, isFullScreen = false)
        assertEquals(1.0f, gain[0], 0.001f)
        assertTrue("单应用同样要提亮绿通道", gain[1] > 1.0f)
        assertTrue("单应用同样要提亮蓝通道", gain[2] > 1.0f)
        assertTrue("蓝通道补偿应大于绿通道", gain[2] > gain[1])
    }

    @Test
    fun `night light inactive returns neutral gain`() {
        val context = RuntimeEnvironment.getApplication()
        Settings.Secure.putInt(context.contentResolver, "night_display_activated", 0)

        assertFalse(NightDisplayHelper.isNightLightActive(context))
        val gain = NightDisplayHelper.getCorrectionGain(context, isFullScreen = true)
        assertArrayEquals(floatArrayOf(1.0f, 1.0f, 1.0f), gain, 0.001f)
    }

    @Test
    fun `full screen with night light active calculates proper inverse gain`() {
        val context = RuntimeEnvironment.getApplication()
        Settings.Secure.putInt(context.contentResolver, "night_display_activated", 1)
        Settings.Secure.putInt(context.contentResolver, "night_display_color_temperature", 3300)

        val kelvin = NightDisplayHelper.getColorTemperature(context)
        assertEquals(3300, kelvin)

        val gain = NightDisplayHelper.getCorrectionGain(context, isFullScreen = true)
        assertEquals(1.0f, gain[0], 0.001f)
        assertTrue("Green gain should compensate > 1.0", gain[1] > 1.0f)
        assertTrue("Blue gain should compensate > 1.0", gain[2] > 1.0f)
        assertTrue("Blue compensation should be greater than green compensation", gain[2] > gain[1])
    }

    @Test
    fun `instance listening and refresh tracks setting changes`() {
        val context = RuntimeEnvironment.getApplication()
        Settings.Secure.putInt(context.contentResolver, "night_display_activated", 0)
        Settings.Secure.putInt(context.contentResolver, "night_display_color_temperature", 3500)

        val helper = NightDisplayHelper(context)
        helper.startListening()
        assertFalse(helper.isActivated)
        assertEquals(3500, helper.colorTemp)

        Settings.Secure.putInt(context.contentResolver, "night_display_activated", 1)
        helper.refresh()
        assertTrue(helper.isActivated)

        helper.stopListening()
    }
}
