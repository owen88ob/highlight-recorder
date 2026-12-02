package com.highlightrecorder.capture

import android.media.MediaCodec
import android.media.MediaFormat
import com.highlightrecorder.BuildConfig
import com.highlightrecorder.data.FileLogger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Opt-in debug telemetry: records tone onsets before AAC, never PCM or microphone content. */
internal object AudioSyncDiagnostics {
    @Volatile var enabled = false

    fun onPcmProbe(
        buffer: ByteBuffer,
        bytes: Int,
        ptsUs: Long,
        anchorFrame: Long,
        anchorUs: Long,
        firstInputPtsUs: Long,
        inputFrameIndex: Long,
    ) {
        if (!BuildConfig.DEBUG || !enabled) return
        PcmSyncProbe(44_100, 1).observe(
            buffer, bytes, ptsUs, anchorFrame, anchorUs,
            inputFrameIndex, firstInputPtsUs, inputFrameIndex,
        )
    }
}

internal class PcmSyncProbe(private val sampleRate: Int, private val channels: Int) {
    private val windowFrames = (sampleRate / 200).coerceAtLeast(1)
    private var frames = 0
    private var squares = 0.0
    private var windowPtsUs = 0L
    private var high = false
    private var lastEventUs = Long.MIN_VALUE
    private var windowInputFrameIndex: Long? = null
    private var windowLinearPtsUs: Long? = null
    private var windowFramesRead: Long? = null
    private var windowAnchorFrame = -1L
    private var windowAnchorUs = 0L
    private var observing = false
    private var firstAacOutput: String? = null
    private var outputFormatDetails: String? = null
    private var loggedFirstAac = false
    private var loggedFormat = false

    /**
     * Call for every output-format change, even before opt-in is enabled. Retains
     * only scalar timing metadata; does not retain codec configuration or content.
     */
    fun observeOutputFormat(format: MediaFormat) {
        if (!BuildConfig.DEBUG) return
        fun field(key: String): String = runCatching {
            if (format.containsKey(key)) format.getInteger(key).toString() else "absent"
        }.getOrElse { "unreadable" }
        outputFormatDetails = "sampleRate=${field(MediaFormat.KEY_SAMPLE_RATE)} " +
            "channels=${field(MediaFormat.KEY_CHANNEL_COUNT)} " +
            "encoderDelayFrames=${field(MediaFormat.KEY_ENCODER_DELAY)} " +
            "encoderPaddingFrames=${field(MediaFormat.KEY_ENCODER_PADDING)} " +
            "aacProfile=${field(MediaFormat.KEY_AAC_PROFILE)}"
        loggedFormat = false
        logOutputDetails()
    }

    /** Call for every dequeued output, including before opt-in; config/EOS are excluded. */
    fun observeAacOutput(info: MediaCodec.BufferInfo) {
        if (!BuildConfig.DEBUG) return
        if (firstAacOutput == null && info.size > 0 &&
            info.flags and (MediaCodec.BUFFER_FLAG_CODEC_CONFIG or MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0
        ) {
            firstAacOutput = "ptsUs=${info.presentationTimeUs} bytes=${info.size} flags=${info.flags}"
        }
        logOutputDetails()
    }

    private fun logOutputDetails() {
        if (!BuildConfig.DEBUG || !AudioSyncDiagnostics.enabled) return
        if (!loggedFormat) outputFormatDetails?.let {
            FileLogger.log("AudioSyncProbe", "aac_format $it")
            loggedFormat = true
        }
        if (!loggedFirstAac) firstAacOutput?.let {
            FileLogger.log("AudioSyncProbe", "aac_first_output $it")
            loggedFirstAac = true
        }
    }

    /**
     * inputFrameIndex counts actual PCM frames submitted before this buffer (never
     * overrun estimates). firstInputPtsUs is the actual first nonempty queued PTS,
     * including user offset. Both must be tracked by the caller from session start:
     * enabling this probe midstream cannot establish the codec's original origin.
     * framesRead is the AudioRecord cursor BEFORE reading/incrementing this buffer.
     * Optional parameters preserve existing callers but emit "unavailable" timing.
     */
    fun observe(
        buffer: ByteBuffer,
        bytes: Int,
        ptsUs: Long,
        anchorFrame: Long,
        anchorUs: Long,
        inputFrameIndex: Long? = null,
        firstInputPtsUs: Long? = null,
        framesRead: Long? = null,
    ) {
        if (!BuildConfig.DEBUG) return
        if (!AudioSyncDiagnostics.enabled) {
            observing = false
            return
        }
        // Do not join half a window from before an opt-in pause to newer PCM.
        if (!observing) {
            frames = 0
            squares = 0.0
            high = false
            observing = true
        }
        logOutputDetails()
        val pcm = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).apply {
            position(0)
            limit(bytes)
        }
        var index = 0
        while (pcm.remaining() >= channels * 2) {
            if (frames == 0) {
                windowPtsUs = ptsUs + index * 1_000_000L / sampleRate
                windowInputFrameIndex = inputFrameIndex?.plus(index)
                windowLinearPtsUs = windowInputFrameIndex?.let { frameIndex ->
                    firstInputPtsUs?.plus(frameIndex * 1_000_000L / sampleRate)
                }
                windowFramesRead = framesRead?.plus(index)
                windowAnchorFrame = anchorFrame
                windowAnchorUs = anchorUs
            }
            var mono = 0.0
            repeat(channels) { mono += pcm.short.toDouble() / 32768.0 }
            mono /= channels
            squares += mono * mono
            frames++
            index++
            if (frames == windowFrames) {
                val rms = sqrt(squares / frames)
                val current = rms >= 0.12
                if (current && !high && (lastEventUs == Long.MIN_VALUE || windowPtsUs - lastEventUs > 250_000)) {
                    lastEventUs = windowPtsUs
                    FileLogger.log(
                        "AudioSyncProbe",
                        "pcm_onset ptsUs=$windowPtsUs observedNs=${System.nanoTime()} " +
                            "anchorFrame=$windowAnchorFrame anchorUs=$windowAnchorUs rms=$rms " +
                            "inputFrameIndex=${windowInputFrameIndex ?: "unavailable"} " +
                            "framesRead=${windowFramesRead ?: "unavailable"} " +
                            "firstInputPtsUs=${firstInputPtsUs ?: "unavailable"} " +
                            "linearPtsUs=${windowLinearPtsUs ?: "unavailable"} " +
                            "deltaUs=${windowLinearPtsUs?.let { windowPtsUs - it } ?: "unavailable"}",
                    )
                }
                high = current
                frames = 0
                squares = 0.0
            }
        }
    }
}
