package com.highlightrecorder.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AudioPhaseEstimatorTest {
    @Test
    fun `constant clock needs three independent windows then latches`() {
        val trace = Trace()
        repeat(26) { assertNull(trace.next()) }
        assertEquals(trace.phaseUs, trace.next())
        // Later playing-phase changes must not silently retime already retained PCM.
        repeat(100) { assertEquals(trace.phaseUs, trace.next(jitterUs = 60_000)) }
        assertEquals(trace.phaseUs, trace.estimator.observe(-1, Long.MIN_VALUE, Long.MAX_VALUE))
    }

    @Test
    fun `plus or minus one millisecond jitter converges to center not minimum`() {
        val trace = Trace()
        val jitter = longArrayOf(-1_000, 600, -400, 1_000, 0, -800, 400, -200, 800)
        repeat(26) { assertNull(trace.next(jitter[it % 9])) }
        assertEquals(trace.phaseUs, trace.next(jitter[8]))
    }

    @Test
    fun `one low and one high transient per window cannot select either extreme`() {
        // Leave >=20ms even when jitter swings by 24ms between adjacent reports.
        val trace = Trace(stepFrames = 2_400)
        val jitter = longArrayOf(0, -12_000, 0, 0, 0, 0, 0, 12_000, 0)
        repeat(26) { assertNull(trace.next(jitter[it % 9])) }
        assertEquals(trace.phaseUs, trace.next(jitter[8]))
    }

    @Test
    fun `repeated low transients invalidate a window rather than become a minimum`() {
        val trace = Trace()
        repeat(9) { assertNull(trace.next(if (it < 2) -12_000 else 0)) }
        repeat(26) { assertNull(trace.next()) }
        assertEquals(trace.phaseUs, trace.next())
    }

    @Test
    fun `phase step at window boundary requires three windows at new phase`() {
        val trace = Trace()
        repeat(18) { assertNull(trace.next()) }
        repeat(26) { assertNull(trace.next(jitterUs = 60_000)) }
        assertEquals(trace.phaseUs + 60_000, trace.next(jitterUs = 60_000))
    }

    @Test
    fun `downward phase step that keeps timestamps advancing requires new windows`() {
        val trace = Trace(stepFrames = 4_800)
        repeat(18) { assertNull(trace.next()) }
        repeat(26) { assertNull(trace.next(jitterUs = -60_000)) }
        assertEquals(trace.phaseUs - 60_000, trace.next(jitterUs = -60_000))
    }

    @Test
    fun `step inside window discards mixed window and requires fresh agreement`() {
        val trace = Trace()
        repeat(22) { assertNull(trace.next()) }
        // Four old and five new samples produce a wide central range.
        repeat(5) { assertNull(trace.next(jitterUs = 8_000)) }
        repeat(26) { assertNull(trace.next(jitterUs = 8_000)) }
        assertEquals(trace.phaseUs + 8_000, trace.next(jitterUs = 8_000))
    }

    @Test
    fun `settling median trend fails despite individually quiet nearby windows`() {
        val trace = Trace()
        repeat(9) { assertNull(trace.next()) }
        repeat(9) { assertNull(trace.next(jitterUs = 800)) }
        repeat(9) { assertNull(trace.next(jitterUs = 1_600)) }
        // Sliding out the oldest window leaves 800us end-to-end drift.
        repeat(8) { assertNull(trace.next(jitterUs = 1_600)) }
        assertEquals(trace.phaseUs + 1_600, trace.next(jitterUs = 1_600))
    }

    @Test
    fun `growing spread must stabilize before identical medians can converge`() {
        val trace = Trace()
        val narrow = longArrayOf(0, -200, 200, -200, 200, -200, 200, -200, 200)
        val wide = longArrayOf(0, -1_000, 1_000, -1_000, 1_000, -1_000, 1_000, -1_000, 1_000)
        repeat(18) { assertNull(trace.next(narrow[it % 9])) }
        repeat(26) { assertNull(trace.next(wide[it % 9])) }
        assertEquals(trace.phaseUs, trace.next(wide[8]))
    }

    @Test
    fun `playing sawtooth with ten millisecond amplitude cannot converge`() {
        val trace = Trace()
        repeat(256) { assertNull(trace.next(jitterUs = (it % 9 - 4) * 2_500L)) }
    }

    @Test
    fun `counter or timestamp that does not advance clears prior windows`() {
        val invalidReports: List<(Trace) -> Long?> = listOf(
            { it.estimator.observe(it.lastFrame, it.lastTimestampUs + 1, it.lastTimestampUs + 2) },
            { it.estimator.observe(it.lastFrame - 1, it.lastTimestampUs + 1, it.lastTimestampUs + 2) },
            { it.estimator.observe(it.lastFrame + 1, it.lastTimestampUs, it.lastTimestampUs + 1) },
            { it.estimator.observe(it.lastFrame + 1, it.lastTimestampUs - 1, it.lastTimestampUs + 1) },
            { it.estimator.observe(-1, it.lastTimestampUs + 1, it.lastTimestampUs + 2) },
        )
        for (report in invalidReports) {
            val trace = Trace()
            repeat(18) { assertNull(trace.next()) }
            assertNull(report(trace))
            repeat(26) { assertNull(trace.next()) }
            assertEquals(trace.phaseUs, trace.next())
        }
    }

    @Test
    fun `stale future and backward observation reports clear pending evidence`() {
        val invalidReports: List<(Trace) -> Long?> = listOf(
            { it.estimator.observe(it.lastFrame + 1, it.lastTimestampUs + 1, it.lastTimestampUs + 100_002) },
            { it.estimator.observe(it.lastFrame + 1, it.lastTimestampUs + 30_000, it.lastTimestampUs + 29_999) },
            { it.estimator.observe(it.lastFrame + 1, it.lastTimestampUs + 1, it.lastTimestampUs) },
        )
        for (report in invalidReports) {
            val trace = Trace()
            repeat(18) { assertNull(trace.next()) }
            assertNull(report(trace))
            repeat(26) { assertNull(trace.next()) }
            assertEquals(trace.phaseUs, trace.next())
        }
    }

    @Test
    fun `repeated invalid reports never converge or exhaust accepted sample budget`() {
        val trace = Trace()
        repeat(18) { assertNull(trace.next()) }
        repeat(10_000) {
            assertNull(trace.estimator.observe(trace.lastFrame, trace.lastTimestampUs, trace.lastTimestampUs))
        }
        repeat(26) { assertNull(trace.next()) }
        assertEquals(trace.phaseUs, trace.next())
    }

    @Test
    fun `freshness boundaries accept zero and one hundred milliseconds`() {
        for (age in longArrayOf(0, 100_000)) {
            val trace = Trace()
            repeat(26) { assertNull(trace.next(ageUs = age)) }
            assertEquals(trace.phaseUs, trace.next(ageUs = age))
        }
    }

    @Test
    fun `missing reports invalidate agreement even when next report is fresh`() {
        val trace = Trace()
        repeat(18) { assertNull(trace.next()) }
        trace.frame += trace.rate // Skip a second, without feeding stale reports.
        repeat(26) { assertNull(trace.next()) }
        assertEquals(trace.phaseUs, trace.next())
    }

    @Test
    fun `minimum spacing applies independently to hardware and observation clocks`() {
        for (slowHardware in listOf(false, true)) {
            val estimator = AudioPhaseEstimator(1_000_000)
            repeat(27) { i ->
                val frame = i * if (slowHardware) 19_999L else 20_000L
                val timestamp = 1_000_000L + frame
                val observed = 1_001_000L + i * if (slowHardware) 20_000L else 19_999L
                assertNull(estimator.observe(frame, timestamp, observed))
            }
        }
        val exactSpacing = Trace(rate = 1_000_000, stepFrames = 20_000)
        repeat(26) { assertNull(exactSpacing.next()) }
        assertEquals(exactSpacing.phaseUs, exactSpacing.next())
    }

    @Test
    fun `dense polling cannot manufacture windows or consume the sample budget`() {
        val trace = Trace(rate = 1_000_000, stepFrames = 1)
        repeat(10_000) { assertNull(trace.next()) }
        // Only the first report was sampled; each following poll was <20ms from it.
        trace.stepFrames = 20_000
        repeat(26) { assertNull(trace.next()) }
        assertEquals(trace.phaseUs, trace.next())
    }

    @Test(timeout = 5_000)
    fun `noisy startup stops accepting samples after bounded budget`() {
        val trace = Trace()
        repeat(256) { assertNull(trace.next(jitterUs = if (it / 9 % 2 == 0) 0 else 6_000)) }
        // Even a later perfectly quiet clock cannot restart an exhausted estimator.
        repeat(100_000) { assertNull(trace.next()) }
        // A caller can explicitly begin another startup attempt with a fresh instance.
        val retry = Trace()
        repeat(26) { assertNull(retry.next()) }
        assertEquals(retry.phaseUs, retry.next())
    }

    @Test
    fun `forty four point one kilohertz clocks preserve fractional frame timing`() {
        val trace = Trace(rate = 44_100, stepFrames = 1_024)
        repeat(26) { assertNull(trace.next()) }
        assertEquals(trace.phaseUs, trace.next())
    }

    @Test
    fun `large counters avoid multiplication overflow and large phases retain microseconds`() {
        val trace = Trace(
            rate = 44_100,
            phaseUs = Long.MAX_VALUE - 1_000_000_000_000_000L,
            frame = 10_000_000_000_001L,
            stepFrames = 1_024,
        )
        repeat(26) { assertNull(trace.next()) }
        assertEquals(trace.phaseUs, trace.next())
    }

    @Test
    fun `negative absolute phase and timestamps do not use a sentinel or floating point`() {
        for (phase in longArrayOf(-1, Long.MIN_VALUE)) {
            val trace = Trace(phaseUs = phase)
            repeat(26) { assertNull(trace.next()) }
            assertEquals(phase, trace.next())
        }
    }

    @Test
    fun `unrepresentable duration phase and freshness reject without wrapping`() {
        val trace = Trace()
        repeat(18) { assertNull(trace.next()) }
        assertNull(trace.estimator.observe(Long.MAX_VALUE, 0, 0))
        // Frame duration fits, but subtracting it from this timestamp does not.
        assertNull(trace.estimator.observe(48_000, Long.MIN_VALUE, Long.MIN_VALUE))
        assertNull(trace.estimator.observe(0, Long.MIN_VALUE, Long.MAX_VALUE))
        repeat(26) { assertNull(trace.next()) }
        assertEquals(trace.phaseUs, trace.next())
    }

    @Test
    fun `large forward jump clears windows without overflowing spread comparisons`() {
        val estimator = AudioPhaseEstimator(48_000)
        repeat(18) { i ->
            val timestamp = Long.MIN_VALUE + i * 30_000L
            assertNull(estimator.observe(i * 1_440L, timestamp, timestamp))
        }
        repeat(26) { i ->
            val timestamp = Long.MAX_VALUE - 1_000_000 + i * 30_000L
            assertNull(estimator.observe((18 + i) * 1_440L, timestamp, timestamp))
        }
        val lastTimestamp = Long.MAX_VALUE - 1_000_000 + 26 * 30_000L
        assertEquals(Long.MAX_VALUE - 1_540_000, estimator.observe(44 * 1_440L, lastTimestamp, lastTimestamp))
    }

    @Test
    fun `invalid sample rates fail at construction`() {
        assertThrows(IllegalArgumentException::class.java) { AudioPhaseEstimator(0) }
        assertThrows(IllegalArgumentException::class.java) { AudioPhaseEstimator(-44_100) }
    }

    /** Exact synthetic hardware clock, with independent report jitter and observation age. */
    private class Trace(
        val rate: Int = 48_000,
        val phaseUs: Long = 62_017_782_537L,
        var frame: Long = 0,
        var stepFrames: Long = rate * 30L / 1_000,
    ) {
        val estimator = AudioPhaseEstimator(rate)
        var lastFrame = 0L
        var lastTimestampUs = 0L

        fun next(jitterUs: Long = 0, ageUs: Long = 0): Long? {
            val elapsedUs = Math.addExact(
                Math.multiplyExact(frame / rate, 1_000_000L),
                frame % rate * 1_000_000L / rate,
            )
            val timestampUs = Math.addExact(Math.addExact(phaseUs, elapsedUs), jitterUs)
            lastFrame = frame
            lastTimestampUs = timestampUs
            frame += stepFrames
            return estimator.observe(lastFrame, timestampUs, Math.addExact(timestampUs, ageUs))
        }
    }
}
