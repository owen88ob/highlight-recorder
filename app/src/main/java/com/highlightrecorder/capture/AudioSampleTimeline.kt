package com.highlightrecorder.capture

import java.util.ArrayDeque

/**
 * Maps submitted PCM frame indices to the capture PTS originally assigned to them.
 * Single-thread confined; construct a fresh instance for each encoder generation.
 *
 * A frame index counts actual submitted PCM frames, excluding estimated AudioRecord
 * losses. A later input PTS may jump forward after a capture gap or backward after
 * reanchoring. Each span preserves that discontinuity; this class neither fills
 * missing samples nor clamps PTS. Apply any mux/output monotonic clamp separately.
 *
 * When a codec emits sample-linear timestamps despite reanchored input timestamps,
 * the caller can look up its established content-frame index here. Establish codec
 * priming and the first-output convention separately: the first codec output PTS
 * alone does not establish which submitted PCM sample it represents. This class
 * deliberately accepts no guessed codec-output origin or device-specific offset.
 *
 * Storage is bounded by [maxSpans]. If a consumer falls behind eviction, lookups
 * return null rather than extrapolating from another span. Call [removeBefore]
 * after consuming output to keep only relevant spans (plus the latest floor span).
 */
internal class AudioSampleTimeline(
    private val sampleRate: Int,
    private val maxSpans: Int = 4096,
) {
    private data class Span(val start: Long, val endExclusive: Long, val ptsUs: Long)

    private val spans = ArrayDeque<Span>()
    private var lastInputEnd: Long? = null
    private var removedBefore = 0L

    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(maxSpans > 0) { "maxSpans must be positive" }
    }

    /** Records one nonempty input; indices must not overlap or run backward. */
    fun recordInput(frameIndex: Long, ptsUs: Long, frameCount: Int) {
        require(frameIndex >= 0) { "frameIndex must be nonnegative" }
        require(frameCount > 0) { "frameCount must be positive" }
        require(frameIndex <= Long.MAX_VALUE - frameCount.toLong()) { "frame range overflows" }
        require(lastInputEnd?.let { frameIndex >= it } != false) { "input frame ranges must not overlap" }
        // Validate the whole span before mutating state; last sample must be representable.
        Math.addExact(ptsUs, (frameCount.toLong() - 1) * 1_000_000L / sampleRate)
        val end = frameIndex + frameCount
        spans.addLast(Span(frameIndex, end, ptsUs))
        lastInputEnd = end
        trimConsumed()
        while (spans.size > maxSpans) spans.removeFirst()
    }

    /** Returns capture PTS only for an unconsumed frame inside a retained span. */
    fun presentationTimeForFrame(frameIndex: Long): Long? {
        if (frameIndex < removedBefore || frameIndex < 0) return null
        val iterator = spans.descendingIterator()
        while (iterator.hasNext()) {
            val span = iterator.next()
            if (frameIndex >= span.start) {
                return if (frameIndex < span.endExclusive) {
                    // Difference is at most an Int-sized input span; no huge index multiply.
                    span.ptsUs + (frameIndex - span.start) * 1_000_000L / sampleRate
                } else null
            }
        }
        return null
    }

    /**
     * Marks frames strictly before [frameIndex] consumed. The watermark cannot
     * retreat. Keeps the latest span starting at/before it, including when the
     * watermark lies in an index gap; that floor never licenses extrapolation.
     */
    fun removeBefore(frameIndex: Long) {
        require(frameIndex >= removedBefore) { "consumed frame watermark must not retreat" }
        removedBefore = frameIndex
        trimConsumed()
    }

    private fun trimConsumed() {
        while (spans.size > 1) {
            val iterator = spans.iterator()
            iterator.next()
            if (iterator.next().start > removedBefore) break
            spans.removeFirst()
        }
    }
}
