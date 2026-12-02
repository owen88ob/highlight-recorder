package com.highlightrecorder.capture

import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * Bounded, single-thread-confined startup PCM staging for one encoder generation.
 * Store bytes AFTER mixing/upmixing, with the original AudioRecord frame cursor.
 * No sample decoding, clock sampling, logging, or storage outside memory occurs here.
 *
 * [add] makes one preservation copy without changing the source buffer. [settle]
 * freezes the frame-zero phase (hardware-derived or an explicit caller fallback).
 * Then [drain] copies directly into codec input, one original span at a time, without
 * flattening or crossing capture gaps. Replay must not advance the reader cursor.
 * A returned span is consumed: queue it exactly once, or terminate that generation
 * if codec submission fails. This helper does not own codec submission or retries.
 */
internal class AudioStartupBuffer(
    private val sampleRate: Int,
    private val bytesPerFrame: Int,
    val maxBytes: Int = Math.multiplyExact(Math.multiplyExact(sampleRate, bytesPerFrame), 2),
) {
    enum class AddResult { ACCEPTED, LIMIT_REACHED }

    data class Span(
        val frameStart: Long,
        val frameCount: Int,
        val byteCount: Int,
        val presentationTimeUs: Long,
    )

    private class Chunk(val bytes: ByteArray, val frameStart: Long, var offset: Int = 0)

    private val chunks = ArrayDeque<Chunk>()
    private var lastFrameEnd: Long? = null
    private var phaseUs: Long? = null

    var pendingBytes: Int = 0
        private set
    val remainingCapacityBytes: Int get() = maxBytes - pendingBytes
    val isEmpty: Boolean get() = pendingBytes == 0
    val isSettled: Boolean get() = phaseUs != null
    var isAbandoned: Boolean = false
        private set

    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(bytesPerFrame > 0) { "bytesPerFrame must be positive" }
        require(maxBytes > 0 && maxBytes % bytesPerFrame == 0) { "maxBytes must hold whole frames" }
    }

    /**
     * Copies [byteCount] bytes starting at [sourceOffset], independently of source.position().
     * Frame ranges must not overlap; gaps retain their original timestamps on replay.
     * LIMIT_REACHED is atomic: nothing is copied, evicted, or accepted, and the source
     * remains the caller's responsibility. Prefer settling BEFORE the next read when
     * capacity is exhausted; do not reread or silently drop an already read chunk.
     */
    fun add(source: ByteBuffer, byteCount: Int, frameStart: Long, sourceOffset: Int = 0): AddResult {
        check(!isSettled && !isAbandoned) { "startup staging is closed" }
        require(byteCount > 0 && byteCount % bytesPerFrame == 0) { "PCM must contain whole frames" }
        require(sourceOffset >= 0 && sourceOffset <= source.limit() - byteCount) { "invalid source range" }
        val frames = byteCount / bytesPerFrame
        require(frameStart >= 0 && frameStart <= Long.MAX_VALUE - frames) { "invalid frame range" }
        require(lastFrameEnd?.let { frameStart >= it } != false) { "frame ranges must not overlap" }
        if (byteCount > remainingCapacityBytes) return AddResult.LIMIT_REACHED

        val copy = ByteArray(byteCount)
        source.duplicate().apply { position(sourceOffset) }.get(copy)
        chunks.addLast(Chunk(copy, frameStart))
        pendingBytes += byteCount
        lastFrameEnd = frameStart + frames
        return AddResult.ACCEPTED
    }

    /** Freezes phaseUs + floor(originalFrame * 1_000_000 / sampleRate), without rebasing. */
    fun settle(phaseUs: Long) {
        check(!isSettled && !isAbandoned) { "startup phase is already closed" }
        // Validate all retained timestamps before locking the phase or consuming bytes.
        for (chunk in chunks) {
            timestamp(phaseUs, chunk.frameStart)
            timestamp(phaseUs, chunk.frameStart + chunk.bytes.size / bytesPerFrame - 1)
        }
        this.phaseUs = phaseUs
    }

    /**
     * Writes at destination.position(), limited by its remaining space and [maxBytes].
     * Returns null for empty staging or room smaller than one frame, without mutation.
     * A partial drain retains the original cursor and recomputes PTS from that cursor,
     * avoiding accumulated microsecond rounding. Byte order and source chunk boundaries
     * are preserved. No add/phase changes are allowed once replay begins.
     */
    fun drain(destination: ByteBuffer, maxBytes: Int = destination.remaining()): Span? {
        check(!isAbandoned) { "startup was abandoned" }
        val phase = checkNotNull(phaseUs) { "startup phase is not settled" }
        require(maxBytes >= 0) { "maxBytes must be nonnegative" }
        val chunk = chunks.peekFirst() ?: return null
        val available = minOf(destination.remaining(), maxBytes, chunk.bytes.size - chunk.offset)
        val bytes = available - available % bytesPerFrame
        if (bytes == 0) return null
        val frameStart = chunk.frameStart + chunk.offset / bytesPerFrame
        val span = Span(frameStart, bytes / bytesPerFrame, bytes, timestamp(phase, frameStart))
        // put fails before cursor mutation for a read-only destination.
        destination.put(chunk.bytes, chunk.offset, bytes)
        chunk.offset += bytes
        pendingBytes -= bytes
        if (chunk.offset == chunk.bytes.size) chunks.removeFirst()
        return span
    }

    /**
     * Emergency terminal fallback. Releases retained chunks and reports the exact number
     * of UNQUEUED frames discarded, so the caller can explicitly diagnose degradation.
     * A rejected add is not included. There is no implicit eviction or buffer reuse.
     */
    fun abandon(): Int {
        val discardedFrames = pendingBytes / bytesPerFrame
        chunks.clear()
        pendingBytes = 0
        isAbandoned = true
        return discardedFrames
    }

    private fun timestamp(phase: Long, frame: Long): Long {
        // Divide before multiplying so a valid multi-hour cursor cannot overflow frame*1e6.
        val secondsUs = Math.multiplyExact(frame / sampleRate, 1_000_000L)
        val fractionUs = frame % sampleRate * 1_000_000L / sampleRate
        return Math.addExact(phase, Math.addExact(secondsUs, fractionUs))
    }
}
