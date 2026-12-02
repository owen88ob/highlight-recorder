package com.highlightrecorder.capture

import kotlin.math.abs

/** Maps a recorder's hardware frame counter to monotonic sample time independently of read order. */
internal class HardwareFrameClock(private val sampleRate: Int) {
    private var phaseUs: Long? = null
    private var lastFrame = Long.MIN_VALUE

    fun timestampUs(framePosition: Long, timestampUs: Long): Long? {
        if (framePosition < 0 || timestampUs <= 0) return null
        val candidate = timestampUs - framePosition * 1_000_000L / sampleRate
        val phase = phaseUs
        if (phase == null || abs(candidate - phase) > 100_000L) {
            // The first valid pair establishes an epoch; large discontinuities re-anchor
            // explicitly instead of assuming that read count and hardware frames agree.
            phaseUs = candidate
        }
        if (framePosition <= lastFrame) return null
        lastFrame = framePosition
        return timestampUs
    }

    fun reset() {
        phaseUs = null
        lastFrame = Long.MIN_VALUE
    }
}
