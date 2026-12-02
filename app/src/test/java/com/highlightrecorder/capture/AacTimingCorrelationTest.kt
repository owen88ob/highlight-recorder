package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/** Tests reference only the pure helper, so no Android stub methods execute on the JVM. */
class AacTimingCorrelationTest {
    private val rate = 16_000
    private val maxDelay = rate / 4
    private val probe = AacTimingCorrelation.createProbe(rate)

    private fun delayed(delay: Int, firstFrame: Int = 0, gain: Float = 1f, dc: Float = 0f): FloatArray =
        FloatArray(rate / 2) { i ->
            val source = i + firstFrame - delay
            val value = if (source in probe.pcm.indices) probe.pcm[source] / 32768f else 0f
            value * gain + dc
        }

    private fun find(
        pcm: FloatArray,
        firstFrame: Long = 0,
        continueCheck: () -> Boolean = { true },
    ): AacTimingCorrelation.Match? = AacTimingCorrelation.findDelay(
        decoded = pcm,
        firstDecodedFrame = firstFrame,
        marker = probe.marker,
        markerFrame = probe.markerFrame,
        maxDelayFrames = maxDelay,
        peakExclusionFrames = rate / 1_000,
        shouldContinue = continueCheck,
    )

    @Test
    fun `probe is deterministic quantized PCM with silent prefix and suffix`() {
        val again = AacTimingCorrelation.createProbe(rate)
        assertTrue(probe.pcm.contentEquals(again.pcm))
        assertTrue(probe.marker.contentEquals(again.marker))
        assertEquals(rate / 2, probe.pcm.size)
        assertEquals(rate / 10, probe.markerFrame)
        assertTrue(probe.pcm.take(probe.markerFrame).all { it == 0.toShort() })
        assertTrue(probe.pcm.drop(probe.markerFrame + probe.marker.size).all { it == 0.toShort() })
        assertTrue(probe.marker.any { it != 0f })
        probe.marker.forEachIndexed { i, value ->
            assertEquals(probe.pcm[probe.markerFrame + i] / 32768f, value, 0f)
        }
    }

    @Test
    fun `exact full marker recovers zero positive and maximum delays`() {
        for (delay in listOf(0, 1, 512, 720, 1024, maxDelay)) {
            val match = find(delayed(delay))
            assertNotNull("delay=$delay", match)
            assertEquals(delay, match!!.delayFrames)
            assertEquals(1.0, match.confidence, 0.00001)
        }
    }

    @Test
    fun `measured delay includes positive or negative first buffer PTS offset`() {
        for (first in listOf(-128, 0, 128, 1024)) {
            val match = find(delayed(720, first), first.toLong())
            assertNotNull("firstFrame=$first", match)
            assertEquals(720, match!!.delayFrames)
        }
    }

    @Test
    fun `normalization permits gain DC and quantization noise`() {
        val pcm = delayed(1024, gain = 0.31f, dc = 0.12f)
        for (i in pcm.indices) {
            pcm[i] = ((pcm[i] * 32768f).roundToInt() + (i % 5 - 2)) / 32768f
        }
        val match = find(pcm)
        assertNotNull(match)
        assertEquals(1024, match!!.delayFrames)
        assertTrue(match.confidence > 0.99)
    }

    @Test
    fun `silence DC and unrelated random noise have no accepted peak`() {
        assertNull(find(FloatArray(rate / 2)))
        assertNull(find(FloatArray(rate / 2) { 0.3f }))
        var state = 0x617a28
        val noise = FloatArray(rate / 2) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            state.toFloat() / Int.MAX_VALUE * 0.4f
        }
        assertNull(find(noise))
    }

    @Test
    fun `two complete marker copies fail uniqueness even when one is weaker`() {
        val pcm = delayed(256)
        for (i in probe.marker.indices) {
            pcm[probe.markerFrame + 2048 + i] = probe.marker[i] * 0.8f
        }
        assertNull(find(pcm))
    }

    @Test
    fun `negative or beyond range delay is rejected`() {
        assertNull(find(delayed(-500)))
        assertNull(find(delayed(maxDelay + 500)))
    }

    @Test
    fun `full marker and complete delay search coverage are required`() {
        val complete = delayed(720)
        val minimumLength = probe.markerFrame + maxDelay + probe.marker.size
        assertNotNull(find(complete.copyOf(minimumLength)))
        assertNull(find(complete.copyOf(minimumLength - 1)))
        assertNull(find(FloatArray(0)))
        assertNull(find(complete, probe.markerFrame.toLong() + 1))
        assertNull(find(complete, Long.MIN_VALUE))
        assertNull(find(complete, Long.MAX_VALUE))
    }

    @Test
    fun `nonfinite decoded values and zero energy reference fail closed`() {
        val pcm = delayed(720)
        pcm[100] = Float.NaN
        assertNull(find(pcm))
        pcm[100] = Float.POSITIVE_INFINITY
        assertNull(find(pcm))
        assertNull(AacTimingCorrelation.findDelay(
            delayed(720), 0, FloatArray(640), probe.markerFrame, maxDelay, 16,
        ))
        assertNull(AacTimingCorrelation.findDelay(
            delayed(720), 0, FloatArray(640) { 0.2f }, probe.markerFrame, maxDelay, 16,
        ))
    }

    @Test
    fun `deadline can reject before or during the search`() {
        assertNull(find(delayed(720), continueCheck = { false }))
        var checks = 0
        assertNull(find(delayed(720), continueCheck = { ++checks < 3 }))
        assertEquals(3, checks)
    }

    @Test
    fun `timeline retains first PTS origin and tolerates integer microsecond rounding`() {
        val sampleRate = 44_100
        val base = 10_000_000L
        val first = -128
        val timeline = AacTimingCorrelation.PcmTimeline(sampleRate, base, sampleRate)
        repeat(5) { ordinal ->
            val pts = base + (first + ordinal * 1024) * 1_000_000L / sampleRate
            assertTrue(timeline.append(pts, FloatArray(1024) { ordinal.toFloat() }))
        }
        assertEquals(first.toLong(), timeline.firstFrame)
        assertEquals(5120, timeline.pcm()!!.size)
        assertEquals(4f, timeline.pcm()!![4096], 0f)
    }

    @Test
    fun `continuous buffers with nonzero origin produce correct end to end delay`() {
        val base = 10_000_000L
        val first = 128
        val source = delayed(720, first)
        val timeline = AacTimingCorrelation.PcmTimeline(rate, base, rate)
        var index = 0
        while (index < source.size) {
            val end = minOf(index + 1024, source.size)
            assertTrue(timeline.append(
                base + (first + index) * 1_000_000L / rate,
                source.copyOfRange(index, end),
            ))
            index = end
        }
        val match = find(timeline.pcm()!!, timeline.firstFrame!!)
        assertEquals(720, match!!.delayFrames)
    }

    @Test
    fun `timeline rejects gaps overlaps repeated PTS and drift against initial origin`() {
        val base = 10_000_000L
        for (secondFrame in listOf(0, 1000, 1021, 1027, 2048)) {
            val timeline = AacTimingCorrelation.PcmTimeline(rate, base, rate)
            assertTrue(timeline.append(base, FloatArray(1024)))
            assertFalse(timeline.append(base + secondFrame * 1_000_000L / rate, FloatArray(1024)))
            assertNull(timeline.pcm())
            assertFalse(timeline.append(base + 2048 * 1_000_000L / rate, FloatArray(1024)))
        }
        val drift = AacTimingCorrelation.PcmTimeline(rate, base, rate)
        assertTrue(drift.append(base, FloatArray(1024)))
        assertTrue(drift.append(base + 1026 * 1_000_000L / rate, FloatArray(1024)))
        assertFalse(drift.append(base + 2052 * 1_000_000L / rate, FloatArray(1024)))
    }

    @Test
    fun `timeline rejects excessive output invalid samples empty buffers and PTS overflow`() {
        val bounded = AacTimingCorrelation.PcmTimeline(rate, 0, 1024)
        assertNull(bounded.pcm())
        assertTrue(bounded.append(0, FloatArray(1024)))
        assertFalse(bounded.append(64_000, FloatArray(1)))
        assertNull(bounded.pcm())
        assertFalse(AacTimingCorrelation.PcmTimeline(rate, 0, 1024).append(0, FloatArray(0)))
        assertFalse(AacTimingCorrelation.PcmTimeline(rate, 0, 1024).append(0, floatArrayOf(Float.NaN)))
        assertFalse(AacTimingCorrelation.PcmTimeline(rate, 0, 1024).append(3_000_000, floatArrayOf(0f)))
        assertFalse(AacTimingCorrelation.PcmTimeline(rate, Long.MIN_VALUE, 1024)
            .append(Long.MAX_VALUE, floatArrayOf(0f)))
    }
}
