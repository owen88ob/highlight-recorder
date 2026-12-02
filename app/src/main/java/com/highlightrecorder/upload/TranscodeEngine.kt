package com.highlightrecorder.upload

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.highlightrecorder.buffer.EncodedPacket
import com.highlightrecorder.buffer.SessionSegmentWriter
import com.highlightrecorder.capture.EglVideoBridge
import com.highlightrecorder.capture.EncodingCaps
import com.highlightrecorder.capture.VideoEncoder
import java.io.File
import java.nio.ByteBuffer

/**
 * App 端硬件转码:MediaExtractor 解封装 → 视频解码器渲染到 EglVideoBridge(可叠水印)
 * → VideoEncoder 硬件编码 → SessionSegmentWriter 封装;音轨 AAC 直通。
 * 服务端不再转码,产物即最终播放档。
 */
class TranscodeEngine(private val context: Context) {

    data class TierResult(
        val label: String,
        val file: File,
        val width: Int,
        val height: Int,
        val sizeBytes: Long,
    )

    fun transcodeTier(
        source: File,
        tier: TranscodeTier,
        sourceWidth: Int,
        sourceHeight: Int,
        sourceFps: Double,
        sourceBitrate: Long,
        watermark: Bitmap?,
        outFile: File,
        colorGain: FloatArray? = null,
        onProgress: (Float) -> Unit = {},
    ): TierResult {
        val extractor = MediaExtractor()
        var encoder: VideoEncoder? = null
        var renderer: OfflineTranscodeRenderer? = null
        var decoder: MediaCodec? = null
        var writer: SessionSegmentWriter? = null
        try {
            extractor.setDataSource(source.absolutePath)
            var videoTrack = -1
            var audioTrack = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") && videoTrack < 0 -> { videoTrack = i; videoFormat = f }
                    mime.startsWith("audio/") && audioTrack < 0 -> { audioTrack = i; audioFormat = f }
                }
            }
            val vf = checkNotNull(videoFormat) { "源文件无视频轨" }
            val videoMime = checkNotNull(vf.getString(MediaFormat.KEY_MIME))
            val durationUs = if (vf.containsKey(MediaFormat.KEY_DURATION)) vf.getLong(MediaFormat.KEY_DURATION) else 0L

            val (sw, sh) = TranscodeLadder.scaledSize(sourceWidth, sourceHeight, tier)
            val (w, h) = EncodingCaps.clampToEncoderCaps("video/avc", sw, sh)
            val fps = TranscodeLadder.cappedFps(sourceFps, tier)
            val bitrate = targetBitrate(w, h, fps, sourceBitrate, tier)

            val enc = VideoEncoder(w, h, fps, bitrate, "video/avc")
            encoder = enc
            enc.start()
            // 强制首帧为 IDR:MediaMuxer 必须以 IDR 起段,否则首包 require 抛异常→muxer 从未启动→空文件。
            enc.requestKeyFrame()
            // 离线转码渲染器:帧回调驱动渲染+合成PTS,不走实时桥的丢帧/系统时间戳(那是编码器只产1包的根因)。
            val br = OfflineTranscodeRenderer(w, h, fps, checkNotNull(enc.inputSurface), watermark, colorGain)
            renderer = br
            val producer = br.start()

            val dec = MediaCodec.createDecoderByType(videoMime)
            decoder = dec
            dec.configure(vf, producer, null, 0)
            dec.start()

            // 硬件编码器收到首帧后才产出输出格式,故 writer 延迟到格式就绪再建;
            // 先到的编码包暂存队列,格式就绪后按序落盘,避免丢首帧(关键帧)。
            // (旧实现在喂帧前 awaitFormat,静态/低 fps 源必超时→App 转码恒失败、恒回退服务端。)
            val gate = Object()
            val pending = ArrayDeque<EncodedPacket>()
            var encError: Throwable? = null
            var started = false
            var encPackets = 0
            var idrSeen = 0
            // 输出格式可能晚于首个 IDR 包到达:只要有格式就在首个 IDR 时即时建 writer,不空等 onOutputFormat。
            fun ensureWriter(): SessionSegmentWriter? {
                if (writer == null && started) {
                    val fmt = enc.outputFormat ?: return null
                    val w = SessionSegmentWriter(outFile, fmt, audioFormat)
                    writer = w
                    while (pending.isNotEmpty()) w.writeVideo(pending.removeFirst())
                }
                return writer
            }
            enc.listener = object : VideoEncoder.Listener {
                override fun onPacket(packet: EncodedPacket) = synchronized(gate) {
                    encPackets++
                    if (packet.isKeyFrame) idrSeen++
                    // 段必须从 IDR 起:首个 IDR 前的非 IDR 包一律丢弃(其内容引用缺失的 IDR,无法独立解码)。
                    if (!started && !packet.isKeyFrame) {
                        pending.clear()
                        return
                    }
                    if (!started && packet.isKeyFrame) started = true
                    ensureWriter()?.writeVideo(packet) ?: pending.addLast(packet)
                }
                override fun onOutputFormat(format: MediaFormat) = synchronized(gate) {
                    ensureWriter()
                    Unit
                }
                override fun onError(t: Throwable) { synchronized(gate) { encError = t } }
            }

            extractor.selectTrack(videoTrack)
            decodeLoop(dec, extractor, durationUs, tier.label, br, onProgress)
            // 渲染由帧回调驱动,解码循环结束即全部帧已喂入编码器;随后送 EOS 排空。
            enc.signalEndOfInputStream()
            // 硬件编码器在 EOS 前缓冲大量帧、异步回调排空较慢:等到 outputEos,
            // 或包数连续 4 秒无新增(视为排空完成),硬上限 120s 防死等。
            val deadline = System.currentTimeMillis() + 120_000
            var lastCount = -1
            var stableSince = System.currentTimeMillis()
            while (System.currentTimeMillis() < deadline) {
                if (enc.outputEos) break
                val count = synchronized(gate) { encPackets }
                if (count != lastCount) {
                    lastCount = count
                    stableSince = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - stableSince >= 4000) {
                    break // 包数稳定 4 秒,视为已排空
                }
                Thread.sleep(100)
            }
            android.util.Log.i("TranscodeEngine", "档${tier.label} 编码包=$encPackets IDR=$idrSeen writer已建=${writer != null} outputEos=${enc.outputEos}")
            encError?.let { throw IllegalStateException("转码编码失败", it) }
            // 若一直未收到 IDR(编码器不支持/异常),writer 从未创建——不能产出空文件。
            val wr = synchronized(gate) { writer }
                ?: throw IllegalStateException("编码器未产出 IDR 关键帧,无法封装")
            // 音轨直通(视频已建立基准 PTS)
            if (audioTrack >= 0) {
                extractor.unselectTrack(videoTrack)
                extractor.selectTrack(audioTrack)
                extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val buf = ByteBuffer.allocate(1024 * 1024)
                while (true) {
                    buf.clear()
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) break
                    val data = ByteArray(size)
                    buf.position(0)
                    buf.get(data)
                    wr.writeAudio(EncodedPacket(data, extractor.sampleTime, false))
                    extractor.advance()
                }
            }
            wr.close()
            writer = null
            // 产物完整性校验:非空且至少有真实视频数据,否则视为转码失败回退服务端,绝不上传空文件。
            val produced = outFile.length()
            require(produced > 0 && wr.writtenBytes > 0) { "转码产物为空(${produced}B)" }
            return TierResult(tier.label, outFile, w, h, produced)
        } finally {
            runCatching { writer?.close() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { renderer?.release() }
            runCatching { encoder?.stop() }
            runCatching { extractor.release() }
        }
    }

    private fun decodeLoop(
        dec: MediaCodec,
        extractor: MediaExtractor,
        durationUs: Long,
        tierLabel: String,
        renderer: OfflineTranscodeRenderer,
        onProgress: (Float) -> Unit,
    ) {
        val info = MediaCodec.BufferInfo()
        var inputEos = false
        var outputEos = false
        var outFrames = 0
        var rendered = 0
        while (!outputEos) {
            if (!inputEos) {
                val inIdx = dec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = checkNotNull(dec.getInputBuffer(inIdx))
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEos = true
                    } else {
                        dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIdx = dec.dequeueOutputBuffer(info, 10_000)
            if (outIdx >= 0) {
                // 渲染判定:EOS 空帧 release(false) 收尾,真实解码帧渲染到编码器输入面。
                val render = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0 && info.size > 0
                if (render) {
                    dec.releaseOutputBuffer(outIdx, true) // 推到 SurfaceTexture
                    renderer.renderFrame()                // 渲染+以合成 PTS 喂编码器(逐帧不丢)
                    rendered++
                } else {
                    dec.releaseOutputBuffer(outIdx, false)
                }
                outFrames++
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputEos = true
                if (durationUs > 0) onProgress((info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f))
            }
        }
        android.util.Log.i("TranscodeEngine", "档$tierLabel 解码输出帧=$outFrames 渲染帧=$rendered 时长=${durationUs}us")
    }

    private fun targetBitrate(w: Int, h: Int, fps: Int, sourceBitrate: Long, tier: TranscodeTier): Int {
        val base = if (sourceBitrate > 0) sourceBitrate else (w.toLong() * h * fps * 0.07).toLong()
        val scale = if (tier.label == "orig") 1.0 else 0.8
        return (base * scale).toInt().coerceIn(1_000_000, 24_000_000)
    }
}
