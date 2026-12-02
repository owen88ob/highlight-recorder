package com.highlightrecorder.capture

/**
 * Estimates the startup phase `timestampUs - floor(framePosition * 1_000_000 / sampleRate)`.
 * Single-thread confined, with a fixed sample rate; create a new instance per capture start.
 * Timestamps and observation times must use the same monotonic clock (signed values are OK).
 *
 * Takes at most 256 samples, spaced by at least 20 ms of BOTH hardware and observation time.
 * Three non-overlapping nine-sample windows can converge after 27 samples (earliest 520 ms).
 * Each window uses its median and central seven-sample range, discarding one extreme at
 * either end. The range must be <= 2.5 ms, window medians must span <= 2 ms, first-to-last
 * median drift <= 1 ms, and window ranges must span <= 1 ms. These are jitter tolerances
 * for roughly +/-1 ms startup reports, not a calibrated device/route compensation.
 *
 * Freshness is 0..100 ms; future reports, non-advancing frames/timestamps/observations,
 * and unrepresentable phases invalidate pending evidence. A report gap over 100 ms also
 * starts fresh. A noisy window or incompatible window median/range resets agreement.
 * Isolated extreme samples cannot select an extreme phase; a sustained step must earn
 * new windows. Like any causal estimator, a step after agreement cannot be predicted.
 *
 * A result is latched: this is NOT an ongoing route-sync or drift correction clock.
 * No PCM, clocks, deadlines, or fallback origins are owned here. The caller should retain
 * warmup PCM, stop polling at its own deadline, and use its deterministic fallback if
 * still null. Invalid/too-frequent reports cannot exhaust the sample budget, so a caller
 * deadline is essential. Storage is fixed (two nine-element and two three-element arrays),
 * and work per call is bounded by sorting nine samples, independent of stream duration.
 */
internal class AudioPhaseEstimator(private val sampleRate: Int) {
    private companion object {
        const val MAX_SAMPLES = 256
        const val WINDOW_SAMPLES = 9
        const val AGREEMENT_WINDOWS = 3
        const val MIN_SPACING_US = 20_000L
        const val MAX_FRESHNESS_US = 100_000L
        const val MAX_REPORT_GAP_US = 100_000L
        const val MAX_WINDOW_SPREAD_US = 2_500L
        const val MAX_MEDIAN_SPAN_US = 2_000L
        const val MAX_MEDIAN_DRIFT_US = 1_000L
        const val MAX_SPREAD_TREND_US = 1_000L
    }

    private val samples = LongArray(WINDOW_SAMPLES)
    private val sorted = LongArray(WINDOW_SAMPLES)
    private val medians = LongArray(AGREEMENT_WINDOWS)
    private val spreads = LongArray(AGREEMENT_WINDOWS)
    private var sampleCount = 0
    private var windowSize = 0
    private var windowCount = 0
    private var lastFrame: Long? = null
    private var lastTimestampUs: Long? = null
    private var lastObservedUs: Long? = null
    private var sampledTimestampUs: Long? = null
    private var sampledObservedUs: Long? = null
    private var convergedPhaseUs: Long? = null

    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
    }

    /** Returns null until agreement, then the same phase on every call; never falls back. */
    fun observe(framePosition: Long, timestampUs: Long, observedUs: Long): Long? {
        convergedPhaseUs?.let { return it }
        if (sampleCount == MAX_SAMPLES) return null

        val phase = if (framePosition >= 0) phaseUs(framePosition, timestampUs) else null
        if (phase == null || !within(timestampUs, observedUs, MAX_FRESHNESS_US) ||
            lastFrame?.let { framePosition <= it } == true ||
            lastTimestampUs?.let { timestampUs <= it } == true ||
            lastObservedUs?.let { observedUs <= it } == true
        ) {
            resetEvidence()
            // Keep the last valid watermarks: a backward report must not move them back.
            return null
        }
        if (lastObservedUs?.let { !within(it, observedUs, MAX_REPORT_GAP_US) } == true ||
            lastTimestampUs?.let { !within(it, timestampUs, MAX_REPORT_GAP_US) } == true
        ) {
            resetEvidence()
        }
        lastFrame = framePosition
        lastTimestampUs = timestampUs
        lastObservedUs = observedUs

        if (sampledTimestampUs?.let { timestampUs - it < MIN_SPACING_US } == true ||
            sampledObservedUs?.let { observedUs - it < MIN_SPACING_US } == true
        ) return null
        sampledTimestampUs = timestampUs
        sampledObservedUs = observedUs
        sampleCount++
        samples[windowSize++] = phase
        if (windowSize < WINDOW_SAMPLES) return null
        windowSize = 0

        samples.copyInto(sorted)
        sorted.sort()
        val median = sorted[WINDOW_SAMPLES / 2]
        // Compare before subtracting: extreme absolute phases may straddle Long's limits.
        if (!within(sorted[1], sorted[WINDOW_SAMPLES - 2], MAX_WINDOW_SPREAD_US)) {
            windowCount = 0
            return null
        }
        val spread = sorted[WINDOW_SAMPLES - 2] - sorted[1]
        for (i in 0 until windowCount) {
            if (!near(median, medians[i], MAX_MEDIAN_SPAN_US) ||
                !near(spread, spreads[i], MAX_SPREAD_TREND_US)
            ) {
                windowCount = 0
                break
            }
        }
        if (windowCount == AGREEMENT_WINDOWS) {
            // Agreement may have failed only the drift test; slide by one whole window.
            for (i in 1 until AGREEMENT_WINDOWS) {
                medians[i - 1] = medians[i]
                spreads[i - 1] = spreads[i]
            }
            windowCount--
        }
        medians[windowCount] = median
        spreads[windowCount++] = spread
        if (windowCount < AGREEMENT_WINDOWS ||
            !near(medians[0], medians[AGREEMENT_WINDOWS - 1], MAX_MEDIAN_DRIFT_US)
        ) return null

        // Odd-sized integer median preserves large absolute timestamps exactly.
        convergedPhaseUs = maxOf(
            minOf(medians[0], medians[1]),
            minOf(maxOf(medians[0], medians[1]), medians[2]),
        )
        return convergedPhaseUs
    }

    private fun resetEvidence() {
        windowSize = 0
        windowCount = 0
        sampledTimestampUs = null
        sampledObservedUs = null
    }

    private fun phaseUs(frame: Long, timestampUs: Long): Long? = try {
        // Divide first so a large frame counter does not overflow frame * 1_000_000.
        val wholeUs = Math.multiplyExact(frame / sampleRate, 1_000_000L)
        val fractionUs = (frame % sampleRate) * 1_000_000L / sampleRate
        Math.subtractExact(timestampUs, Math.addExact(wholeUs, fractionUs))
    } catch (_: ArithmeticException) {
        null
    }

    private fun near(a: Long, b: Long, tolerance: Long): Boolean =
        within(minOf(a, b), maxOf(a, b), tolerance)

    private fun within(earlier: Long, later: Long, limit: Long): Boolean =
        // With ordered operands an overflowing difference is negative, hence rejected.
        later >= earlier && later - earlier in 0L..limit
}
