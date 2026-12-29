package com.highlightrecorder.capture

import kotlin.math.abs

/** Maps a recorder's hardware frame counter to monotonic sample time independently of read order. */
internal class HardwareFrameClock(private val sampleRate: Int) {
    private var phaseUs: Long? = null
    private var lastFrame = Long.MIN_VALUE

    fun timestampUs(framePosition: Long, timestampUs: Long): Long? {
        if (framePosition < 0 || timestampUs <= 0) return null
        if (framePosition < lastFrame) return null
        val candidate = timestampUs - framePosition * 1_000_000L / sampleRate
        val phase = phaseUs
        if (phase == null || abs(candidate - phase) > 100_000L) {
            // The first valid pair establishes an epoch; large discontinuities re-anchor
            // explicitly instead of assuming that read count and hardware frames agree.
            phaseUs = candidate
        }
        lastFrame = framePosition
        return timestampUs
    }

    /** A timestamp describes the hardware head, which can lead the block just read. */
    fun readTimeUs(head: Long, headUs: Long, firstFrame: Long): Long? {
        timestampUs(head, headUs) ?: return null
        return checkNotNull(phaseUs) + firstFrame * 1_000_000L / sampleRate
    }

    fun reset() {
        phaseUs = null
        lastFrame = Long.MIN_VALUE
    }
}
