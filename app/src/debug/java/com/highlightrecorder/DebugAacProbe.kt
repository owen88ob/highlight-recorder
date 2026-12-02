package com.highlightrecorder

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** Encodes a known PCM timeline without AudioRecord or display scheduling. Debug only. */
internal object DebugAacProbe {
    fun run(context: Context) {
        val output = File(context.getExternalFilesDir(null), "aac-isolation-${System.currentTimeMillis()}.mp4")
        val codec = MediaCodec.createEncoderByType("audio/mp4a-latm")
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val rate = 44100
            val totalFrames = rate * 10
            val format = MediaFormat.createAudioFormat("audio/mp4a-latm", rate, 2).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 128000)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var frames = 0
            var inputEnded = false
            var track = -1
            val info = MediaCodec.BufferInfo()
            val deadlineNs = System.nanoTime() + 30_000_000_000L
            while (true) {
                check(System.nanoTime() < deadlineNs) { "AAC probe timed out" }
                if (!inputEnded) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = checkNotNull(codec.getInputBuffer(index)).order(ByteOrder.LITTLE_ENDIAN)
                        buffer.clear()
                        val count = minOf(buffer.remaining() / 4, totalFrames - frames)
                        repeat(count) { offset ->
                            val frame = frames + offset
                            val beep = frame >= rate && frame % rate < rate / 20
                            val value = if (beep) (sin(2 * PI * 1000 * frame / rate) * 0.6 * 32767).toInt().toShort() else 0.toShort()
                            buffer.putShort(value)
                            buffer.putShort(value)
                        }
                        val pts = frames * 1_000_000L / rate
                        frames += count
                        inputEnded = frames == totalFrames
                        codec.queueInputBuffer(
                            index, 0, count * 4, pts,
                            if (inputEnded) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                        )
                    }
                }
                while (true) {
                    val index = codec.dequeueOutputBuffer(info, 10_000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        Log.i("DebugAacProbe", "codec=${codec.name} format=${codec.outputFormat}")
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    } else if (index >= 0) {
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                muxer.writeSampleData(track, checkNotNull(codec.getOutputBuffer(index)), info)
                            }
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                muxer.stop()
                                muxerStarted = false
                                Log.i("DebugAacProbe", "complete path=${output.absolutePath} expectedBeepsSec=1..9")
                                return
                            }
                        } finally {
                            codec.releaseOutputBuffer(index, false)
                        }
                    } else break
                }
            }
        } catch (t: Throwable) {
            Log.e("DebugAacProbe", "probe failed", t)
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { codec.stop() }
            codec.release()
        }
    }
}
