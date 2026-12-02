package com.highlightrecorder.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscodeLadderTest {
    @Test fun `orig always present and tiers only descend`() {
        val tiers = TranscodeLadder.decideRenditions(1920, 1080)
        assertEquals(listOf("480p", "720p", "1080p", "orig"), tiers.map { it.label })
    }

    @Test fun `maxShortSide caps tiers and orig size`() {
        val tiers = TranscodeLadder.decideRenditions(3840, 2160, maxShortSide = 720)
        assertEquals(listOf("480p", "720p", "orig"), tiers.map { it.label })
        assertEquals(720, tiers.last().targetShortSide)
    }

    @Test fun `portrait source keeps aspect and even dims`() {
        val (w, h) = TranscodeLadder.scaledSize(1080, 1920, TranscodeLadder.decideRenditions(1080, 1920).first { it.label == "480p" })
        assertEquals(480, w)
        assertTrue(h % 2 == 0)
        assertTrue(h > w)
    }

    @Test fun `fps cap only reduces`() {
        val tier = TranscodeLadder.decideRenditions(1920, 1080).first { it.label == "480p" }
        assertEquals(30, TranscodeLadder.cappedFps(60.0, tier))
        assertEquals(24, TranscodeLadder.cappedFps(24.0, tier))
    }

    @Test fun `small source yields only orig`() {
        val tiers = TranscodeLadder.decideRenditions(640, 360)
        assertEquals(listOf("orig"), tiers.map { it.label })
    }
}
