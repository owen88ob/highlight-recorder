package com.highlightrecorder.capture

/** Keeps complete AAC frames disjoint while preserving forward capture gaps. */
internal class AacOutputClock(private val sampleRate: Int, private val frameSize: Int = 1024) {
    private var ordinal = 0L
    private var originUs: Long? = null

    fun next(capturePtsUs: Long): Long {
        val elapsedUs = ordinal * frameSize * 1_000_000L / sampleRate
        val candidateOriginUs = capturePtsUs - elapsedUs
        // AudioRecord timestamp reports may be quantized or briefly retreat. Retaining
        // the highest origin prevents overlapping decoded samples; +1us monotonicity
        // alone is insufficient for an AAC packet containing 1024 samples.
        val origin = maxOf(originUs ?: candidateOriginUs, candidateOriginUs)
        originUs = origin
        ordinal++
        return origin + elapsedUs
    }
}
