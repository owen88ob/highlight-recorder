package com.highlightrecorder.capture

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Runtime AAC-LC priming measurement for the exact encoder/configuration used by the caller.
 * Call on the codec lifecycle thread, off the main thread, before starting capture. This creates
 * disposable codecs on that same thread; it never opens an AudioRecord, speaker, muxer, or file.
 *
 * A result is an estimate in PCM frames, not milliseconds. A null result MUST leave the caller's
 * original PTS unchanged. Positive delay means the encoded waveform plays later than submitted PCM.
 * Only successful measurements are cached for this process. Device validation is still required.
 */
object AacEncoderTiming {
    data class Result(val delayFrames: Int, val confidence: Double)

    private data class Key(val encoderName: String, val rate: Int, val channels: Int, val bitrate: Int)
    private data class Encoded(val format: MediaFormat, val accessUnits: List<ByteArray>)

    private const val TAG = "AacEncoderTiming"
    private const val MIME = "audio/mp4a-latm"
    private const val AAC_FRAMES = 1024
    private const val ORIGIN_US = 10_000_000L
    private const val TIMEOUT_NS = 5_000_000_000L
    private const val POLL_US = 1_000L
    private const val MAX_ENCODED_BYTES = 2 * 1024 * 1024
    private const val MAX_CONFIG_BYTES = 64 * 1024
    // MediaCodec buffer flag, API 26+. A partial AU cannot be assigned its own 1024-frame PTS.
    private const val PARTIAL_FRAME_FLAG = 8
    private val successes = ConcurrentHashMap<Key, Result>()

    /** Only synthetic codec metadata and aggregate measurements are logged, never PCM or AAC data. */
    private class Trace {
        private val startedNs = System.nanoTime()
        var stage = "probe"
        fun inTime() = !Thread.currentThread().isInterrupted && System.nanoTime() - startedNs < TIMEOUT_NS
        fun note(message: String) {
            Log.i(TAG, "stage=$stage elapsedMs=${(System.nanoTime() - startedNs) / 1_000_000} $message")
        }
        fun reject(reason: String): Nothing? {
            note("null: $reason inTime=${inTime()} interrupted=${Thread.currentThread().isInterrupted}")
            return null
        }
        fun exception(error: Throwable) {
            Log.w(TAG, "stage=$stage elapsedMs=${(System.nanoTime() - startedNs) / 1_000_000} null: exception", error)
        }
    }

    fun calibrate(encoderName: String, sampleRate: Int, channels: Int, bitrate: Int): Result? {
        val trace = Trace()
        if (encoderName.isBlank() || sampleRate !in 8_000..96_000 ||
            channels !in 1..2 || bitrate !in 8_000..512_000
        ) return trace.reject("invalid config encoder=$encoderName rate=$sampleRate channels=$channels bitrate=$bitrate")
        val key = Key(encoderName, sampleRate, channels, bitrate)
        successes[key]?.let {
            trace.note("cached encoder=$encoderName rate=$sampleRate channels=$channels bitrate=$bitrate result=$it")
            return it
        }
        trace.note("start encoder=$encoderName rate=$sampleRate channels=$channels bitrate=$bitrate")
        return try {
            val probe = AacTimingCorrelation.createProbe(sampleRate)
            val encoded = encode(key, probe.pcm, trace) ?: return null
            val decoded = decode(key, encoded, trace) ?: return null
            trace.stage = "correlation"
            val pcm = decoded.pcm() ?: return trace.reject("empty or invalid decoded timeline")
            val firstFrame = decoded.firstFrame ?: return trace.reject("missing first decoded frame")
            trace.note("decodedFrames=${pcm.size} firstFrame=$firstFrame markerFrame=${probe.markerFrame} markerFrames=${probe.marker.size} maxDelay=${sampleRate / 4}")
            val match = AacTimingCorrelation.findDelay(
                decoded = pcm,
                firstDecodedFrame = firstFrame,
                marker = probe.marker,
                markerFrame = probe.markerFrame,
                maxDelayFrames = sampleRate / 4,
                peakExclusionFrames = maxOf(2, sampleRate / 1_000),
                shouldContinue = trace::inTime,
                diagnostic = trace::note,
            ) ?: return trace.reject("correlation rejected (see preceding reason)")
            if (!trace.inTime()) return trace.reject("deadline after correlation")
            val result = Result(match.delayFrames, match.confidence)
            trace.note("success delayFrames=${result.delayFrames} confidence=${result.confidence}")
            successes.putIfAbsent(key, result) ?: result
        } catch (error: Exception) {
            // Unsupported codec/format, resource contention, or malformed output: preserve PTS.
            trace.exception(error)
            null
        } catch (error: LinkageError) {
            trace.exception(error)
            null
        }
    }

    private fun encode(key: Key, pcm: ShortArray, trace: Trace): Encoded? {
        trace.stage = "encoder.create"
        if (!trace.inTime()) return trace.reject("deadline before encoder creation")
        val codec = MediaCodec.createByCodecName(key.encoderName)
        var started = false
        try {
            if (!trace.inTime() || !codec.codecInfo.isEncoder) return trace.reject("deadline or named codec is not encoder")
            val format = MediaFormat.createAudioFormat(MIME, key.rate, key.channels).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, key.bitrate)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AAC_FRAMES * key.channels * 2)
            }
            trace.stage = "encoder.configure"
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            if (!trace.inTime()) return trace.reject("deadline after encoder configure")
            trace.stage = "encoder.start"
            codec.start()
            started = true
            trace.stage = "encoder.drain"
            var submittedFrames = 0
            var inputEos = false
            var outputEos = false
            var outputForDecoder: MediaFormat? = null
            var bytes = 0
            val units = ArrayList<ByteArray>()
            val maxUnits = (pcm.size + AAC_FRAMES - 1) / AAC_FRAMES + 16
            val info = MediaCodec.BufferInfo()
            while (!outputEos && trace.inTime()) {
                if (!inputEos) {
                    val index = codec.dequeueInputBuffer(POLL_US)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index) ?: return trace.reject("null encoder input buffer index=$index")
                        buffer.clear()
                        buffer.order(ByteOrder.LITTLE_ENDIAN)
                        val frames = minOf(AAC_FRAMES, pcm.size - submittedFrames, buffer.remaining() / (key.channels * 2))
                        if (frames <= 0 && submittedFrames < pcm.size) return trace.reject("encoder input buffer too small capacity=${buffer.capacity()}")
                        repeat(frames) { frame ->
                            repeat(key.channels) { buffer.putShort(pcm[submittedFrames + frame]) }
                        }
                        val flags = if (submittedFrames == pcm.size) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                        codec.queueInputBuffer(
                            index, 0, frames * key.channels * 2,
                            ORIGIN_US + submittedFrames * 1_000_000L / key.rate, flags,
                        )
                        submittedFrames += frames
                        inputEos = flags != 0
                    }
                }
                val index = codec.dequeueOutputBuffer(info, POLL_US)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        trace.note("encoder outputFormat=${codec.outputFormat}")
                        // Do not copy encoder-delay/padding: the decoder must return raw priming PCM.
                        if (outputForDecoder != null) return trace.reject("repeated encoder output format")
                        outputForDecoder = decoderFormat(codec.outputFormat, key, trace) ?: return null
                    }
                    index >= 0 -> {
                        try {
                            if (info.size < 0 || info.flags and PARTIAL_FRAME_FLAG != 0) return trace.reject("invalid encoder output size=${info.size} flags=${info.flags}")
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                if (units.size >= maxUnits || info.size > MAX_ENCODED_BYTES - bytes) return trace.reject("encoded output cap units=${units.size} bytes=$bytes next=${info.size}")
                                val buffer = codec.getOutputBuffer(index) ?: return trace.reject("null encoder output buffer index=$index")
                                val data = copyRange(buffer, info.offset, info.size) ?: return trace.reject("invalid encoder buffer range offset=${info.offset} size=${info.size} capacity=${buffer.capacity()}")
                                units.add(data)
                                bytes += data.size
                            }
                            outputEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        } finally {
                            codec.releaseOutputBuffer(index, false)
                        }
                    }
                    index != MediaCodec.INFO_TRY_AGAIN_LATER && index != MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> return trace.reject("unexpected encoder status=$index")
                }
            }
            trace.note("encoder drain submittedFrames=$submittedFrames inputEos=$inputEos outputEos=$outputEos units=${units.size} bytes=$bytes")
            if (!trace.inTime() || !inputEos || !outputEos || units.isEmpty()) return trace.reject("encoder incomplete")
            return Encoded(outputForDecoder ?: return trace.reject("missing encoder output format"), units)
        } finally {
            close(codec, started, trace)
        }
    }

    private fun decoderFormat(encoderOutput: MediaFormat, key: Key, trace: Trace): MediaFormat? {
        if (encoderOutput.getString(MediaFormat.KEY_MIME) != MIME ||
            encoderOutput.getInteger(MediaFormat.KEY_SAMPLE_RATE) != key.rate ||
            encoderOutput.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != key.channels
        ) return trace.reject("encoder output mime/rate/channel mismatch format=$encoderOutput")
        if (encoderOutput.containsKey(MediaFormat.KEY_AAC_PROFILE) &&
            encoderOutput.getInteger(MediaFormat.KEY_AAC_PROFILE) != MediaCodecInfo.CodecProfileLevel.AACObjectLC
        ) return trace.reject("encoder output is not AAC LC format=$encoderOutput")
        val result = MediaFormat.createAudioFormat(MIME, key.rate, key.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            setInteger(MediaFormat.KEY_ENCODER_DELAY, 0)
            setInteger(MediaFormat.KEY_ENCODER_PADDING, 0)
        }
        var configBytes = 0
        for (i in 0..3) {
            val name = "csd-$i"
            val data = encoderOutput.getByteBuffer(name)
            if (data == null) {
                if (i == 0) return trace.reject("missing csd-0 in encoder output")
                continue
            }
            val view = data.duplicate()
            val size = view.remaining()
            if (size <= 0 || size > MAX_CONFIG_BYTES - configBytes) return trace.reject("invalid $name size=$size totalConfigBytes=$configBytes")
            val copy = ByteArray(size)
            view.get(copy)
            result.setByteBuffer(name, ByteBuffer.wrap(copy))
            configBytes += size
        }
        trace.note("decoder inputFormat=$result configBytes=$configBytes trimDelay=0 trimPadding=0")
        return result
    }

    private fun decode(key: Key, encoded: Encoded, trace: Trace): AacTimingCorrelation.PcmTimeline? {
        trace.stage = "decoder.create"
        if (!trace.inTime()) return trace.reject("deadline before decoder creation")
        val codec = MediaCodec.createDecoderByType(MIME)
        var started = false
        try {
            trace.note("decoder name=${codec.name}")
            trace.stage = "decoder.configure"
            codec.configure(encoded.format, null, null, 0)
            if (!trace.inTime()) return trace.reject("deadline after decoder configure")
            trace.stage = "decoder.start"
            codec.start()
            started = true
            trace.stage = "decoder.drain"
            val timeline = AacTimingCorrelation.PcmTimeline(key.rate, ORIGIN_US, key.rate)
            val info = MediaCodec.BufferInfo()
            var ordinal = 0
            var inputEos = false
            var outputEos = false
            var outputFormatSeen = false
            var decodedFrames = 0
            var decodedBuffers = 0
            while (!outputEos && trace.inTime()) {
                if (!inputEos) {
                    val index = codec.dequeueInputBuffer(POLL_US)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index) ?: return trace.reject("null decoder input buffer index=$index")
                        buffer.clear()
                        val unit = encoded.accessUnits.getOrNull(ordinal)
                        if (unit != null && unit.size > buffer.remaining()) return trace.reject("decoder input too small ordinal=$ordinal unitBytes=${unit.size} capacity=${buffer.capacity()}")
                        if (unit != null) buffer.put(unit)
                        // Ignore encoder PTS. Each complete AAC-LC AU represents exactly 1024 frames.
                        val ptsUs = ORIGIN_US + ordinal * AAC_FRAMES * 1_000_000L / key.rate
                        codec.queueInputBuffer(
                            index, 0, unit?.size ?: 0, ptsUs,
                            if (unit == null) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                        )
                        if (unit == null) inputEos = true else ordinal++
                    }
                }
                val index = codec.dequeueOutputBuffer(info, POLL_US)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        trace.note("decoder outputFormat=${codec.outputFormat}")
                        // Repeated identical notifications are harmless; any rate/channel/PCM change fails.
                        if (!isExpectedPcm(codec.outputFormat, key, trace)) return null
                        outputFormatSeen = true
                    }
                    index >= 0 -> {
                        try {
                            if (info.size < 0 || info.flags and PARTIAL_FRAME_FLAG != 0 ||
                                info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            ) return trace.reject("invalid decoder output size=${info.size} flags=${info.flags}")
                            if (info.size > 0) {
                                if (!outputFormatSeen) return trace.reject("PCM arrived before decoder output format")
                                trace.stage = "decoder.bufferFormat"
                                val bufferFormat = codec.getOutputFormat(index)
                                trace.stage = "decoder.drain"
                                if (!isExpectedPcm(bufferFormat, key, trace)) return null
                                val frameBytes = key.channels * 2
                                if (info.size % frameBytes != 0 || info.size / frameBytes > key.rate) return trace.reject("invalid PCM byte count size=${info.size} frameBytes=$frameBytes")
                                val buffer = codec.getOutputBuffer(index) ?: return trace.reject("null decoder output buffer index=$index")
                                if (info.offset < 0 || info.offset > buffer.capacity() - info.size) return trace.reject("invalid PCM range offset=${info.offset} size=${info.size} capacity=${buffer.capacity()}")
                                val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                                view.clear()
                                view.position(info.offset)
                                view.limit(info.offset + info.size)
                                val mono = FloatArray(info.size / frameBytes)
                                for (i in mono.indices) {
                                    var sample = 0
                                    repeat(key.channels) { sample += view.short.toInt() }
                                    mono[i] = sample.toFloat() / (32768f * key.channels)
                                }
                                if (decodedBuffers == 0) trace.note("first PCM ptsUs=${info.presentationTimeUs} originUs=$ORIGIN_US frames=${mono.size} flags=${info.flags} format=$bufferFormat")
                                if (!timeline.append(info.presentationTimeUs, mono)) return trace.reject("PCM timeline rejected ptsUs=${info.presentationTimeUs} firstFrame=${timeline.firstFrame} previousFrames=$decodedFrames nextFrames=${mono.size} capFrames=${key.rate}")
                                decodedFrames += mono.size
                                decodedBuffers++
                            }
                            outputEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        } finally {
                            codec.releaseOutputBuffer(index, false)
                        }
                    }
                    index != MediaCodec.INFO_TRY_AGAIN_LATER && index != MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> return trace.reject("unexpected decoder status=$index")
                }
            }
            trace.note("decoder drain submittedUnits=$ordinal inputEos=$inputEos outputEos=$outputEos formatSeen=$outputFormatSeen decodedFrames=$decodedFrames buffers=$decodedBuffers firstFrame=${timeline.firstFrame}")
            if (!trace.inTime() || !inputEos || !outputEos || !outputFormatSeen) return trace.reject("decoder incomplete")
            return timeline
        } finally {
            close(codec, started, trace)
        }
    }

    private fun isExpectedPcm(format: MediaFormat, key: Key, trace: Trace): Boolean {
        val expected = format.getString(MediaFormat.KEY_MIME) == "audio/raw" &&
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == key.rate &&
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == key.channels &&
            // Android documents signed PCM16 when KEY_PCM_ENCODING is absent.
            (!format.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
        if (!expected) trace.reject("PCM format mismatch expected=audio/raw,rate=${key.rate},channels=${key.channels},pcmEncoding=${AudioFormat.ENCODING_PCM_16BIT} hasPcmEncoding=${format.containsKey(MediaFormat.KEY_PCM_ENCODING)} actual=$format")
        return expected
    }

    private fun copyRange(buffer: ByteBuffer, offset: Int, size: Int): ByteArray? {
        if (offset < 0 || size < 0 || offset > buffer.capacity() - size) return null
        val view = buffer.duplicate()
        view.clear()
        view.position(offset)
        view.limit(offset + size)
        return ByteArray(size).also { view.get(it) }
    }

    private fun close(codec: MediaCodec, started: Boolean, trace: Trace) {
        try {
            if (started) codec.stop()
        } catch (error: Exception) {
            trace.note("cleanup stop failed ${error.javaClass.simpleName}: ${error.message}")
        } finally {
            try {
                codec.release()
            } catch (error: Exception) {
                trace.note("cleanup release failed ${error.javaClass.simpleName}: ${error.message}")
            }
        }
    }
}
