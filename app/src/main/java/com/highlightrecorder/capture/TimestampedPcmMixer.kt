package com.highlightrecorder.capture

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.roundToInt

/** Debug-only probe of the secondary queue's first frame time in microseconds. */
internal object SecondaryMixProbe {
    @Volatile var onSpanAppended: ((Long, Int) -> Unit)? = null
}

/**
 * Mixes timestamped PCM into a primary stream at the primary's capture timestamps.
 * Both streams use integer nanoseconds on the same grid. Fractional frame positions
 * use linear interpolation. There is no read-order fallback or stale-sample replay.
 */
internal class TimestampedPcmMixer(
    private val sampleRate: Int = 44_100,
    private val maxBytes: Int = sampleRate * 4 / 2,
    maxWaitUs: Long = 100_000L,
) {
    private val maxWaitNs = maxWaitUs * 1_000L

    private data class Span(val startNs: Long, val periodNs: Double, val channels: Int, val pcm: ShortArray) {
        val frames: Int get() = pcm.size / channels
        val endNs: Long get() = startNs + Math.ceil(frames * periodNs).toLong()
    }

    private val spans = ArrayDeque<Span>()
    private var pendingBytes = 0
    private var nextStartNs: Long? = null
    private var lostFrames = 0L

    val warming: Boolean get() = spans.isEmpty() && nextStartNs == null
    val bufferedBytes: Int get() = pendingBytes

    /** Add one source span whose first frame time is known. Gaps are never interpolated across. */
    fun appendSecondary(pcm: ShortArray, channels: Int, startUs: Long, periodUs: Double = 1_000_000.0 / sampleRate) {
        require(channels == 1 || channels == 2) { "secondary must be mono or stereo" }
        require(pcm.size % channels == 0 && pcm.isNotEmpty()) { "whole PCM frames required" }
        require(periodUs > 0.0 && periodUs.isFinite()) { "valid source period required" }
        val frames = pcm.size / channels
        val periodNs = periodUs * 1_000.0
        val startNs = startUs * 1_000L
        val expected = nextStartNs
        val adjustedStart = if (expected != null && abs(startNs - expected) <= 2_000_000L) expected else startNs
        if (expected != null && startNs - expected > 2_000_000L) {
            lostFrames += ((startNs - expected) / periodNs).toLong()
            spans.clear()
            pendingBytes = 0
        } else if (expected != null && startNs < expected - 2_000_000L) {
            lostFrames += ((expected - startNs) / periodNs).toLong()
            spans.clear()
            pendingBytes = 0
        }
        val span = Span(adjustedStart, periodNs, channels, pcm.copyOf())
        SecondaryMixProbe.onSpanAppended?.invoke(adjustedStart / 1_000L, frames)
        val bytes = frames * channels * 2
        if (bytes > maxBytes) return
        while (pendingBytes + bytes > maxBytes) {
            val removed = spans.removeFirst()
            pendingBytes -= removed.frames * removed.channels * 2
            lostFrames += removed.frames
        }
        spans.addLast(span)
        pendingBytes += bytes
        nextStartNs = span.endNs
    }

    /** Returns mixed frame count. Missing secondary samples leave primary PCM unchanged. */
    fun mixInto(primary: ByteBuffer, primaryBytes: Int, primaryStartUs: Long): Int {
        require(primaryBytes >= 0 && primaryBytes % 4 == 0) { "primary stereo PCM16 required" }
        val output = primary.duplicate().order(ByteOrder.LITTLE_ENDIAN).apply {
            position(0)
            limit(primaryBytes)
        }
        val frames = primaryBytes / 4
        val startNs = primaryStartUs * 1_000L
        if (spans.isEmpty() || startNs > spans.last.endNs + maxWaitNs) return 0
        discardBefore(startNs)
        var mixed = 0
        for (index in 0 until frames) {
            val timeNs = startNs + (index * 1_000_000_000.0 / sampleRate).toLong()
            val packed = sampleAt(timeNs)
            if (packed == NO_SAMPLE) continue
            val sampleLeft = (packed shr 32).toInt()
            val sampleRight = packed.toInt()
            val position = index * 4
            val left = output.getShort(position).toInt() + sampleLeft
            val right = output.getShort(position + 2).toInt() + sampleRight
            output.putShort(position, left.coerceIn(-32768, 32767).toShort())
            output.putShort(position + 2, right.coerceIn(-32768, 32767).toShort())
            mixed++
        }
        return mixed
    }

    /** Reports whether the primary time has a usable secondary sample. */
    fun hasAlignmentAt(timeUs: Long): Boolean = sampleAt(timeUs * 1_000L) != NO_SAMPLE

    /** Frames discarded by overflow or a source gap, for aggregate diagnostics only. */
    fun discardedFrames(): Long = lostFrames

    /** Actual coverage in monotonic microseconds; never includes read-order extrapolation. */
    fun coverageUs(): LongRange? {
        val first = spans.firstOrNull() ?: return null
        return (first.startNs / 1_000L)..(spans.last.endNs / 1_000L)
    }

    private fun discardBefore(timeNs: Long) {
        // Retain every span that may still cover a later sample in this primary block.
        while (spans.size > 1 && spans.first.endNs <= timeNs) {
            val removed = spans.removeFirst()
            pendingBytes -= removed.frames * removed.channels * 2
        }
    }

    private fun sampleAt(timeNs: Long): Long {
        var foundSpan: Span? = null
        val iter = spans.iterator()
        while (iter.hasNext()) {
            val s = iter.next()
            if (timeNs >= s.startNs && timeNs < s.endNs) {
                foundSpan = s
                break
            }
        }
        val span = foundSpan ?: return NO_SAMPLE
        val raw = (timeNs - span.startNs) / span.periodNs
        val index = raw.toInt().coerceIn(0, span.frames - 1)
        val fraction = (raw - index).coerceIn(0.0, 1.0)
        val a = sample(span, index)
        val b = when {
            fraction == 0.0 -> a
            index + 1 < span.frames -> sample(span, index + 1)
            iter.hasNext() -> {
                val next = iter.next()
                if (next.startNs != span.endNs) return NO_SAMPLE
                sample(next, 0)
            }
            else -> return NO_SAMPLE
        }
        val aLeft = (a shr 32).toInt()
        val aRight = a.toInt()
        val bLeft = (b shr 32).toInt()
        val bRight = b.toInt()
        val outLeft = (aLeft + (bLeft - aLeft) * fraction).roundToInt().toLong()
        val outRight = (aRight + (bRight - aRight) * fraction).roundToInt().toLong()
        return (outLeft shl 32) or (outRight and 0xFFFFFFFFL)
    }

    private fun sample(span: Span, frame: Int): Long {
        val offset = frame * span.channels
        val left = span.pcm[offset].toLong()
        val right = if (span.channels == 2) span.pcm[offset + 1].toLong() else left
        return (left shl 32) or (right and 0xFFFFFFFFL)
    }

    companion object {
        private const val NO_SAMPLE = Long.MIN_VALUE
    }
}
