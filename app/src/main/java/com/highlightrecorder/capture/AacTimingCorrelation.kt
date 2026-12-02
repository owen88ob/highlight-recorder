package com.highlightrecorder.capture

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** Pure PCM generation, timeline validation, and correlation; deliberately has no Android dependencies. */
internal object AacTimingCorrelation {
    data class Probe(val pcm: ShortArray, val marker: FloatArray, val markerFrame: Int)
    data class Match(val delayFrames: Int, val confidence: Double)

    /** Half a second, including a reproducible, band-limited noise/chirp marker after 100 ms silence. */
    fun createProbe(sampleRate: Int): Probe {
        require(sampleRate in 8_000..96_000)
        val pcm = ShortArray(sampleRate / 2)
        val markerFrame = sampleRate / 10
        val marker = FloatArray(sampleRate / 25)
        val alpha = (2.0 * PI * 2_500.0 / sampleRate).coerceIn(0.05, 0.85)
        val fadeFrames = max(1, sampleRate / 500)
        var random = 0x13579bdf
        var lowPass = 0.0
        var smooth = 0.0
        var phase = 0.0
        for (i in marker.indices) {
            random = random xor (random shl 13)
            random = random xor (random ushr 17)
            random = random xor (random shl 5)
            val noise = (random ushr 1).toDouble() / Int.MAX_VALUE * 2.0 - 1.0
            lowPass += alpha * (noise - lowPass)
            smooth += alpha * (lowPass - smooth)
            val frequency = 500.0 + 3_000.0 * i / marker.size
            phase += 2.0 * PI * frequency / sampleRate
            val edge = minOf(i, marker.lastIndex - i, fadeFrames).toDouble() / fadeFrames
            val envelope = 0.5 - 0.5 * cos(PI * edge)
            val value = ((smooth * 1.5 + sin(phase) * 0.3) * envelope * 20_000.0)
                .roundToInt().coerceIn(-30_000, 30_000).toShort()
            pcm[markerFrame + i] = value
            // Correlate the actual quantized source, not a pre-quantization approximation.
            marker[i] = value.toFloat() / 32768f
        }
        return Probe(pcm, marker, markerFrame)
    }

    /**
     * Search every integral delay in [0, maxDelayFrames], using the entire known marker.
     * firstDecodedFrame is round((first raw decoder PTS - synthetic AU origin) * rate / 1e6).
     * Thus a match at local index i means delay = firstDecodedFrame + i - markerFrame.
     * Pearson correlation rejects DC, permits gain changes, and requires a unique positive peak.
     */
    fun findDelay(
        decoded: FloatArray,
        firstDecodedFrame: Long,
        marker: FloatArray,
        markerFrame: Int,
        maxDelayFrames: Int,
        peakExclusionFrames: Int,
        shouldContinue: () -> Boolean = { true },
        diagnostic: (String) -> Unit = {},
    ): Match? {
        fun reject(reason: String): Match? {
            diagnostic(reason)
            return null
        }
        if (marker.size < 32 || markerFrame < 0 || maxDelayFrames < 0 ||
            maxDelayFrames > 24_000 || peakExclusionFrames < 0 ||
            peakExclusionFrames >= maxDelayFrames || !shouldContinue()
        ) return reject("invalid search parameters or deadline")
        if (decoded.any { !it.isFinite() } || marker.any { !it.isFinite() }) return reject("nonfinite PCM")
        // Require full coverage of the search interval, including the full marker at its end.
        // Checking bounds before subtraction also rejects extreme/corrupt PTS without overflow.
        if (firstDecodedFrame > markerFrame.toLong() ||
            firstDecodedFrame < markerFrame.toLong() + maxDelayFrames + marker.size - decoded.size
        ) return reject("incomplete search coverage first=$firstDecodedFrame decoded=${decoded.size} markerFrame=$markerFrame marker=${marker.size} maxDelay=$maxDelayFrames")
        val firstIndex = (markerFrame.toLong() - firstDecodedFrame).toInt()
        var markerSum = 0.0
        var markerSquared = 0.0
        for (sample in marker) {
            markerSum += sample
            markerSquared += sample.toDouble() * sample
        }
        val markerMean = markerSum / marker.size
        val markerEnergy = markerSquared - markerSum * markerMean
        if (markerEnergy < marker.size * 1e-8) return reject("reference has no energy")
        val centeredMarker = DoubleArray(marker.size) { marker[it] - markerMean }
        val scores = DoubleArray(maxDelayFrames + 1)
        var sum = 0.0
        var squared = 0.0
        for (i in 0 until marker.size) {
            val value = decoded[firstIndex + i].toDouble()
            sum += value
            squared += value * value
        }
        var bestDelay = 0
        var bestScore = 0.0
        for (delay in scores.indices) {
            if (delay % 32 == 0 && !shouldContinue()) return reject("deadline at delay=$delay best=$bestScore")
            val start = firstIndex + delay
            val energy = max(0.0, squared - sum * sum / marker.size)
            if (energy >= marker.size * 1e-8) {
                var dot = 0.0
                for (i in marker.indices) dot += centeredMarker[i] * decoded[start + i]
                val score = (dot / sqrt(markerEnergy * energy)).coerceIn(-1.0, 1.0)
                scores[delay] = score
                if (score > bestScore) {
                    bestScore = score
                    bestDelay = delay
                }
            }
            if (delay < maxDelayFrames) {
                val old = decoded[start].toDouble()
                val next = decoded[start + marker.size].toDouble()
                sum += next - old
                squared += next * next - old * old
            }
        }
        if (!shouldContinue()) return reject("deadline after search bestDelay=$bestDelay best=$bestScore")
        if (bestScore < 0.65) return reject("low confidence bestDelay=$bestDelay best=$bestScore threshold=0.65")
        var secondScore = 0.0
        for (delay in scores.indices) {
            if (abs(delay - bestDelay) > peakExclusionFrames) {
                secondScore = max(secondScore, scores[delay])
            }
        }
        if (bestScore - secondScore < 0.12 || secondScore > bestScore * 0.85) {
            return reject("ambiguous peak bestDelay=$bestDelay best=$bestScore second=$secondScore")
        }
        diagnostic("accepted bestDelay=$bestDelay best=$bestScore second=$secondScore")
        return Match(bestDelay, bestScore)
    }

    /**
     * Stores only bounded mono PCM. Every nonempty buffer must have a PTS consistent with its
     * cumulative raw frame count (two frames allow integer-us rounding and small codec jitter).
     * The first PTS is retained, rather than silently treating the first buffer as frame zero.
     */
    class PcmTimeline(
        private val sampleRate: Int,
        private val originUs: Long,
        private val maxFrames: Int,
    ) {
        init {
            require(sampleRate in 8_000..96_000 && maxFrames in 1..sampleRate * 2)
        }

        private val samples = FloatArray(maxFrames)
        private var size = 0
        private var rejected = false
        var firstFrame: Long? = null
            private set

        fun append(presentationTimeUs: Long, mono: FloatArray): Boolean {
            if (rejected) return false
            val deltaUs = try {
                Math.subtractExact(presentationTimeUs, originUs)
            } catch (_: ArithmeticException) {
                rejected = true
                return false
            }
            if (deltaUs !in -2_000_000L..2_000_000L || mono.isEmpty() ||
                mono.size > maxFrames - size || mono.any { !it.isFinite() }
            ) {
                rejected = true
                return false
            }
            val frame = (deltaUs * sampleRate / 1_000_000.0).roundToLong()
            val first = firstFrame
            if (first != null && abs(frame - (first + size)) > 2L) {
                rejected = true
                return false
            }
            if (first == null) firstFrame = frame
            mono.copyInto(samples, size)
            size += mono.size
            return true
        }

        fun pcm(): FloatArray? = if (rejected || size == 0) null else samples.copyOf(size)
    }
}
