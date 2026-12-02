package com.highlightrecorder.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayPositionHelperTest {
    private val portrait = OverlayPositionHelper.safeArea(0, 0, 1080, 2400, 0, 96, 0, 120)

    @Test fun `insets are applied once in screen coordinates`() {
        val safe = OverlayPositionHelper.safeArea(20, 30, 1200, 800, 50, 24, 70, 48)
        assertEquals(OverlaySafeArea(70, 54, 1150, 782), safe)
        assertEquals(OverlayPosition(70, 54), OverlayPositionHelper.clamp(OverlayPosition(0, 0), safe, 144, 144))
    }

    @Test fun `stable 82px bar inset leaves free position unchanged across visibility refreshes`() {
        val stable = OverlayPositionHelper.safeArea(0, 0, 1080, 2400, 0, 82, 0, 120)
        var position = OverlayPosition(417, 1234)
        repeat(10) {
            position = OverlayPositionHelper.remap(position, stable, stable, 168, 168)
        }
        assertEquals(OverlayPosition(417, 1234), position)
        assertEquals(OverlayPosition(0, 82), OverlayPositionHelper.restore(OverlayPositionFraction(0f, 0f), stable, 168, 168))
    }

    @Test fun `geometry refresh maps old safe travel before replacing the bounds`() {
        val landscape = OverlayPositionHelper.safeArea(0, 0, 2400, 1080, 96, 0, 120, 72)
        val original = OverlayPosition(456, 1608)
        val rotated = OverlayPositionHelper.remap(original, portrait, landscape, 168, 168)
        assertEquals(OverlayPosition(1104, 630), rotated)
        assertEquals(original, OverlayPositionHelper.remap(rotated, landscape, portrait, 168, 168))
        assertEquals(
            OverlayPosition(2112, 840),
            OverlayPositionHelper.remap(OverlayPosition(912, 2112), portrait, landscape, 168, 168),
        )
    }

    @Test fun `small visual scale retains at least 48dp touch target`() {
        assertEquals(OverlayButtonSize(42, 48), OverlayPositionHelper.buttonSize(1f, 0.75f))
        assertEquals(OverlayButtonSize(126, 144), OverlayPositionHelper.buttonSize(3f, 0.75f))
        assertEquals(OverlayButtonSize(252, 252), OverlayPositionHelper.buttonSize(3f, 1.5f))
        assertEquals(OverlayButtonSize(56, 56), OverlayPositionHelper.buttonSize(Float.NaN, Float.NaN))
    }

    @Test fun `free movement reaches the top of both orientations while snap stays below system bars`() {
        val landscape = OverlayPositionHelper.safeArea(0, 0, 2400, 1080, 96, 0, 120, 72)
        for (safe in listOf(portrait, landscape)) {
            val free = OverlayPositionHelper.movementArea(safe, autoSnap = false)
            assertEquals(OverlayPosition(400, 0), OverlayPositionHelper.clamp(OverlayPosition(400, -500), free, 168, 168))
            assertEquals(OverlayPosition(400, 0), OverlayPositionHelper.released(OverlayPosition(400, -500), safe, 168, 168, autoSnap = false))
            val snapped = OverlayPositionHelper.movementArea(safe, autoSnap = true)
            assertEquals(safe.top, OverlayPositionHelper.clamp(OverlayPosition(400, -500), snapped, 168, 168).y)
            assertEquals(OverlayPosition(safe.left, 0), OverlayPositionHelper.remap(OverlayPosition(safe.left, 0), safe, free, 168, 168))
        }
    }

    @Test fun `top pinned position survives orientation and inset changes`() {
        val landscape = OverlayPositionHelper.safeArea(0, 0, 2400, 1080, 96, 0, 120, 72)
        val pinned = OverlayPositionHelper.remap(
            OverlayPosition(360, 0), portrait, landscape, 168, 168, pinnedToTop = true,
        )
        assertEquals(0, pinned.y)
        assertEquals(0, OverlayPositionHelper.remap(pinned, landscape, portrait, 168, 168, pinnedToTop = true).y)
    }

    @Test fun `free release keeps the user's interior position`() {
        val position = OverlayPosition(417, 1234)
        assertEquals(position, OverlayPositionHelper.released(position, portrait, 168, 168, autoSnap = false))
    }

    @Test fun `free release clamps both axes while allowing top edge`() {
        assertEquals(
            OverlayPosition(0, 2112),
            OverlayPositionHelper.released(OverlayPosition(-200, 4000), portrait, 168, 168, autoSnap = false),
        )
        assertEquals(
            OverlayPosition(912, 0),
            OverlayPositionHelper.released(OverlayPosition(4000, -200), portrait, 168, 168, autoSnap = false),
        )
    }

    @Test fun `default snap chooses the nearest safe side and preserves y`() {
        val safe = OverlaySafeArea(96, 24, 2280, 1000)
        assertEquals(OverlayPosition(96, 400), OverlayPositionHelper.released(OverlayPosition(600, 400), safe, 144, 144, true))
        assertEquals(OverlayPosition(2136, 400), OverlayPositionHelper.released(OverlayPosition(1800, 400), safe, 144, 144, true))
    }

    @Test fun `free fractions survive rotation without forcing an edge`() {
        val original = OverlayPosition(321, 1700)
        val fraction = OverlayPositionHelper.fractions(original, portrait, 168, 168)
        val landscape = OverlayPositionHelper.safeArea(0, 0, 2400, 1080, 96, 0, 120, 72)
        val rotated = OverlayPositionHelper.restore(fraction, landscape, 168, 168)
        assertTrue(rotated.x > landscape.left)
        assertTrue(rotated.x < landscape.right - 168)
        assertEquals(original, OverlayPositionHelper.restore(fraction, portrait, 168, 168))
        val after = OverlayPositionHelper.fractions(rotated, landscape, 168, 168)
        assertEquals(fraction.x, after.x, 0.001f)
        assertEquals(fraction.y, after.y, 0.001f)
    }

    @Test fun `all scaled touch windows remain within both orientations and changed insets`() {
        val areas = listOf(portrait, OverlaySafeArea(96, 32, 2280, 1008), OverlaySafeArea(120, 80, 2220, 944))
        for (scale in listOf(0.75f, 1f, 1.5f)) {
            val size = OverlayPositionHelper.buttonSize(3f, scale).touch
            for (safe in areas) {
                for (x in listOf(-1f, 0f, 0.25f, 0.9f, 1f, 2f)) {
                    for (y in listOf(-1f, 0f, 0.4f, 1f, 2f)) {
                        val restored = OverlayPositionHelper.restore(OverlayPositionFraction(x, y), safe, size, size)
                        assertTrue(restored.x >= safe.left && restored.x + size <= safe.right)
                        assertTrue(restored.y >= safe.top && restored.y + size <= safe.bottom)
                    }
                }
            }
        }
    }

    @Test fun `corrupt fractions and zero travel do not escape or divide by zero`() {
        val tiny = OverlaySafeArea(20, 30, 60, 70)
        assertEquals(OverlayPosition(20, 30), OverlayPositionHelper.restore(OverlayPositionFraction(Float.NaN, Float.POSITIVE_INFINITY), tiny, 100, 100))
        assertEquals(OverlayPositionFraction(0f, 0f), OverlayPositionHelper.fractions(OverlayPosition(200, -20), tiny, 100, 100))
    }
}
